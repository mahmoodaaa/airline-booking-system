package com.project.notificationservice.delivery.store;

import com.project.notificationservice.config.NotificationDeliveryProperties;
import com.project.notificationservice.config.NotificationProperties;
import com.project.notificationservice.delivery.model.DeliveryClaim;
import com.project.notificationservice.delivery.model.PreparedEmail;
import com.project.notificationservice.delivery.model.SmtpResult;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;
import org.springframework.context.annotation.DependsOn;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.Optional;
import java.util.UUID;

/** Only short database operations; callers must use the Spring transaction proxy. */
@Repository
@DependsOn("notificationDestinationSafety")
@Transactional(propagation = Propagation.REQUIRES_NEW, isolation = Isolation.READ_COMMITTED, timeout = 5)
public class JdbcNotificationDeliveryStore {
    private final JdbcTemplate jdbc;
    private final NotificationDeliveryProperties settings;
    private final String destination;

    public JdbcNotificationDeliveryStore(JdbcTemplate jdbc, NotificationDeliveryProperties settings,
            NotificationProperties properties) {
        this.jdbc = jdbc;
        this.settings = settings;
        this.destination = properties.delivery().destinationId();
    }

    public Optional<DeliveryClaim> claim() {
        UUID token = UUID.randomUUID();
        return jdbc.query("""
                WITH candidate AS (
                    SELECT notification_id FROM email_notifications
                    WHERE destination_id=? AND status='PENDING' AND next_attempt_at <= statement_timestamp()
                    ORDER BY next_attempt_at, created_at, notification_id
                    FOR UPDATE SKIP LOCKED LIMIT 1
                ), claimed AS (
                    UPDATE email_notifications n SET status='PREPARING', lock_token=?,
                        locked_until=statement_timestamp() + (? * interval '1 millisecond'),
                        attempt_count=attempt_count+1, updated_at=statement_timestamp()
                    FROM candidate c WHERE n.notification_id=c.notification_id RETURNING n.*
                ) SELECT c.*, e.payload::text AS payload_json, e.occurred_at,
                    e.semantic_envelope->>'occurredAt' AS original_occurred_at
                    FROM claimed c JOIN consumed_events e ON e.event_id=c.event_id
                """, this::map, destination, token, settings.preparationLease().toMillis()).stream().findFirst();
    }

    public int recoverExpired() {
        // Bound recovery work too. A late SMTP worker can never be automatically replaced.
        return jdbc.update("""
                WITH expired AS (
                    SELECT notification_id FROM email_notifications
                    WHERE destination_id=? AND status IN ('PREPARING','SENDING')
                        AND locked_until <= statement_timestamp()
                    ORDER BY locked_until, notification_id FOR UPDATE SKIP LOCKED LIMIT 20
                ) UPDATE email_notifications n SET
                    status=CASE WHEN status='SENDING' THEN 'UNKNOWN'
                        WHEN attempt_count >= ? THEN 'FAILED' ELSE 'PENDING' END,
                    last_error_code=CASE WHEN status='SENDING' THEN 'SMTP_LEASE_EXPIRED'
                        ELSE 'PREPARATION_LEASE_EXPIRED' END,
                    next_attempt_at=statement_timestamp() + (? * interval '1 millisecond'),
                    lock_token=NULL, locked_until=NULL, updated_at=statement_timestamp()
                FROM expired e WHERE n.notification_id=e.notification_id
                """, destination, settings.maxAttempts(), settings.retryDelay().toMillis());
    }

    public boolean startSending(DeliveryClaim claim, PreparedEmail email) {
        // Equality on an existing snapshot forbids recipient/content changes during safe retry.
        return jdbc.update("""
                UPDATE email_notifications SET status='SENDING',
                    recipient_email=?, subject=?, body_text=?, body_html=?,
                    prepared_at=COALESCE(prepared_at, statement_timestamp()),
                    send_started_at=statement_timestamp(),
                    locked_until=statement_timestamp() + (? * interval '1 millisecond'),
                    last_error_code=NULL, updated_at=statement_timestamp()
                WHERE notification_id=? AND destination_id=? AND lock_token=? AND status='PREPARING'
                    AND locked_until > clock_timestamp()
                    AND (prepared_at IS NULL OR (recipient_email=? AND subject=? AND body_text=?
                        AND body_html IS NOT DISTINCT FROM ?))
                """, email.recipient(), email.subject(), email.text(), email.html(),
                settings.sendingLease().toMillis(), claim.notificationId(), destination, claim.lockToken(),
                email.recipient(), email.subject(), email.text(), email.html()) == 1;
    }

    public boolean finishPreparation(DeliveryClaim claim, PreparationResult result, String code) {
        String status = switch (result) {
            case RETRY -> claim.attempt() >= settings.maxAttempts() ? "FAILED" : "PENDING";
            case FAILED -> "FAILED";
            case SKIPPED -> "SKIPPED";
        };
        return finish(claim, "PREPARING", status, code);
    }

    public boolean finishSending(DeliveryClaim claim, SmtpResult result) {
        String status = switch (result) {
            case ACCEPTED -> "SENT";
            case RETRY -> claim.attempt() >= settings.maxAttempts() ? "FAILED" : "PENDING";
            case REJECTED -> "FAILED";
            case UNKNOWN -> "UNKNOWN";
        };
        return finish(claim, "SENDING", status, "SMTP_" + result.name());
    }

    private boolean finish(DeliveryClaim claim, String expected, String status, String code) {
        return jdbc.update("""
                UPDATE email_notifications SET status=?,
                    sent_at=CASE WHEN ?='SENT' THEN statement_timestamp() ELSE NULL END,
                    last_error_code=?, next_attempt_at=statement_timestamp() + (? * interval '1 millisecond'),
                    lock_token=NULL, locked_until=NULL, updated_at=statement_timestamp()
                WHERE notification_id=? AND destination_id=? AND lock_token=? AND status=?
                    AND locked_until > clock_timestamp()
                """, status, status, code, settings.retryMillis(claim.attempt()), claim.notificationId(),
                destination, claim.lockToken(), expected) == 1;
    }

    private DeliveryClaim map(ResultSet rs, int row) throws SQLException {
        PreparedEmail snapshot = rs.getTimestamp("prepared_at") == null ? null : new PreparedEmail(
                rs.getString("recipient_email"), rs.getString("subject"), rs.getString("body_text"), rs.getString("body_html"));
        return new DeliveryClaim(rs.getObject("notification_id", UUID.class), rs.getObject("lock_token", UUID.class),
                rs.getObject("user_id", UUID.class), rs.getString("template_code"), rs.getInt("template_version"),
                rs.getString("payload_json"), rs.getTimestamp("occurred_at").toInstant(),
                rs.getString("message_id"), rs.getInt("attempt_count"), snapshot,rs.getString("destination_id"),originalTime(rs.getString("original_occurred_at")));
    }

    private java.time.Instant originalTime(String text) {
        try { return text==null?null:java.time.Instant.parse(text); }
        catch(java.time.DateTimeException ex) { return null; } // legacy/manual evidence must fail closed in real mode.
    }

    public enum PreparationResult { RETRY, FAILED, SKIPPED }
}
