package com.project.notificationservice;

import com.project.notificationservice.config.NotificationContactProperties;
import com.project.notificationservice.config.NotificationDeliveryProperties;
import com.project.notificationservice.delivery.NotificationDeliveryJob;
import com.project.notificationservice.delivery.NotificationDeliveryWorker;
import com.project.notificationservice.delivery.NotificationDeliveryPolicy;
import com.project.notificationservice.delivery.model.DeliveryClaim;
import com.project.notificationservice.delivery.model.PreparedEmail;
import com.project.notificationservice.delivery.model.SmtpResult;
import com.project.notificationservice.delivery.smtp.ControlledSmtpServer;
import com.project.notificationservice.delivery.smtp.SmtpEmailSender;
import com.project.notificationservice.delivery.store.JdbcNotificationDeliveryStore;
import com.project.notificationservice.service.NotificationContactService;
import com.project.notificationservice.service.NotificationIngestionService;
import com.project.notificationservice.service.NotificationTemplateService;
import com.project.notificationservice.service.impl.NotificationContactServiceImpl;
import com.project.notificationservice.consumer.NotificationEventValidator;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import org.testcontainers.images.builder.Transferable;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;

/** Phase 4 only: persisted intents -> contact HTTP fixture -> real Mailpit/controlled SMTP. */
@Testcontainers
@SpringBootTest(classes = NotificationServiceApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
class NotificationDeliveryIT {
    @Container static final PostgreSQLContainer POSTGRES = new PostgreSQLContainer("postgres:17.12-alpine3.23");
    @Container static final GenericContainer<?> MAILPIT = new GenericContainer<>("axllent/mailpit:v1.34.0")
            .withExposedPorts(1025, 8025).waitingFor(Wait.forHttp("/readyz").forPort(8025));

    @DynamicPropertySource static void isolated(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.mail.host", () -> "127.0.0.1");
        registry.add("spring.mail.port", () -> "1");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired JdbcNotificationDeliveryStore store;
    @Autowired NotificationIngestionService ingestion;
    @Autowired NotificationEventValidator validator;
    @Autowired NotificationTemplateService templates;
    @Autowired ObjectMapper mapper;
    @Autowired PlatformTransactionManager transactionManager;
    @Autowired NotificationDeliveryProperties settings;
    @Autowired NotificationDeliveryPolicy policy;
    @Autowired ApplicationContext context;
    private HttpServer auth;
    private NotificationContactService contacts;
    private final AtomicInteger contactCalls = new AtomicInteger();
    private final ArrayList<SmtpEmailSender> senders = new ArrayList<>();
    private volatile int authStatus;
    private volatile String accountStatus;
    private volatile String email;
    private volatile boolean blockAuth;
    private CountDownLatch contactEntered;
    private CountDownLatch releaseContact;

    @BeforeEach void setup() throws Exception {
        jdbc.execute("DROP TRIGGER IF EXISTS fail_delivery ON email_notifications");
        jdbc.execute("TRUNCATE email_notifications, consumed_events, rejected_messages RESTART IDENTITY");
        http("DELETE", "/api/v1/messages");
        contactCalls.set(0); authStatus=200; accountStatus="ACTIVE"; email="customer@example.invalid"; blockAuth=false;
        contactEntered=new CountDownLatch(1); releaseContact=new CountDownLatch(1);
        auth=HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        auth.createContext("/internal/users/", exchange -> {
            contactCalls.incrementAndGet();
            contactEntered.countDown();
            if (blockAuth) {
                try { releaseContact.await(5, TimeUnit.SECONDS); }
                catch (InterruptedException ex) { Thread.currentThread().interrupt(); }
            }
            String id=exchange.getRequestURI().getPath().split("/")[3];
            String body="{\"success\":true,\"data\":{\"userId\":\"" + id + "\",\"status\":\"" + accountStatus
                    + "\",\"email\":\"" + email + "\"}}";
            byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(authStatus, bytes.length);
            try (var output=exchange.getResponseBody()) { output.write(bytes); }
        });
        auth.start();
        var client=new NotificationContactServiceImpl(new NotificationContactProperties(true,
                URI.create("http://127.0.0.1:" + auth.getAddress().getPort()), Duration.ofSeconds(2), Duration.ofSeconds(3)),
                mapper, "phase4-contact-tests-public-fake-signing-key-at-least-256bits");
        contacts=id -> {
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM email_notifications WHERE status='PREPARING'", Integer.class))
                    .isGreaterThanOrEqualTo(1); // another connection sees committed claim before HTTP.
            return client.resolve(id);
        };
    }

    @AfterEach void close() {
        releaseContact.countDown();
        auth.stop(0);
        senders.forEach(SmtpEmailSender::stop);
        Thread.interrupted();
    }

    @ParameterizedTest
    @ValueSource(strings={"BookingConfirmed","BookingExpired","BookingCancelled","PaymentSucceeded","PaymentRefunded"})
    void deliversAllFivePersistedContractsToMailpitAndCommitsSent(String type) throws Exception {
        UUID id=intent(type);
        worker(mailpit()).runOnce();
        Map<String,Object> row=row(id);
        assertThat(row).containsEntry("status","SENT").containsEntry("recipient_email",email)
                .containsEntry("lock_token",null).containsEntry("locked_until",null);
        assertThat(row.get("sent_at")).isNotNull();
        assertThat(row.get("prepared_at")).isNotNull();
        var messages=mapper.readTree(http("GET","/api/v1/messages")).path("messages");
        assertThat(messages.size()).isEqualTo(1);
        var message=mapper.readTree(http("GET","/api/v1/message/" + messages.get(0).path("ID").asString()));
        assertThat(message.path("To").get(0).path("Address").asString()).isEqualTo(email);
        assertThat(message.path("MessageID").asString()).isEqualTo(row.get("message_id").toString().replace("<", "").replace(">", ""));
        assertThat(message.path("Subject").asString()).isEqualTo(row.get("subject"));
        assertThat(message.path("Text").asString().replace("\r\n","\n")).isEqualTo(row.get("body_text"));
        assertThat(message.path("HTML").asString()).contains(row.get("body_html").toString());
        worker(mailpit()).runOnce();
        assertThat(mapper.readTree(http("GET","/api/v1/messages")).path("messages").size()).isEqualTo(1);
    }

    @ParameterizedTest
    @CsvSource({"503,ACTIVE,customer@example.invalid,PENDING,AUTH_CONTACT_TEMPORARY_FAILURE",
            "404,ACTIVE,customer@example.invalid,FAILED,USER_NOT_FOUND",
            "401,ACTIVE,customer@example.invalid,FAILED,AUTH_CONTACT_UNAUTHORIZED",
            "403,ACTIVE,customer@example.invalid,FAILED,AUTH_CONTACT_UNAUTHORIZED",
            "200,SUSPENDED,customer@example.invalid,SKIPPED,ACCOUNT_NOT_ELIGIBLE",
            "200,PENDING_VERIFICATION,customer@example.invalid,SKIPPED,ACCOUNT_NOT_ELIGIBLE",
            "200,ACTIVE,not-an-address,FAILED,INVALID_EMAIL"})
    void contactOutcomesCommitWithoutAnySmtp(int status,String account,String address,String expected,String code) throws Exception {
        UUID id=intent("BookingCancelled"); authStatus=status; accountStatus=account; email=address;
        worker(mailpit()).runOnce();
        assertThat(row(id)).containsEntry("status",expected).containsEntry("last_error_code",code)
                .containsEntry("prepared_at",null).containsEntry("lock_token",null);
        assertThat(mapper.readTree(http("GET","/api/v1/messages")).path("messages").size()).isZero();
        if (expected.equals("PENDING")) {
            assertThat(jdbc.queryForObject("SELECT next_attempt_at > clock_timestamp() FROM email_notifications WHERE notification_id=?",
                    Boolean.class,id)).isTrue();
        }
    }

    @Test void unavailableAuthKeepsDurableRetryableIntent() throws Exception {
        UUID id=intent("BookingCancelled"); auth.stop(0);
        worker(mailpit()).runOnce();
        assertThat(row(id)).containsEntry("status","PENDING").containsEntry("last_error_code","AUTH_CONTACT_UNAVAILABLE");
        assertThat(mapper.readTree(http("GET","/api/v1/messages")).path("messages").size()).isZero();
    }

    @Test void twoWorkersCannotClaimAndEmailSameIntent() throws Exception {
        UUID id=intent("BookingCancelled"); blockAuth=true;
        var first=worker(mailpit()); var second=worker(mailpit());
        var execution=CompletableFuture.runAsync(first::runOnce);
        try {
            assertThat(contactEntered.await(3,TimeUnit.SECONDS)).isTrue();
            assertThat(row(id)).containsEntry("status","PREPARING");
            var competitor=CompletableFuture.runAsync(second::runOnce);
            competitor.get(3,TimeUnit.SECONDS);
            assertThat(contactCalls).hasValue(1);
        } finally { releaseContact.countDown(); }
        execution.get(5,TimeUnit.SECONDS);
        assertThat(row(id)).containsEntry("status","SENT").containsEntry("attempt_count",1);
        assertThat(mapper.readTree(http("GET","/api/v1/messages")).path("messages").size()).isEqualTo(1);
    }

    @Test void safeRetryAfterRestartReusesRecipientContentAndMessageIdentity() throws Exception {
        UUID id=intent("PaymentSucceeded");
        try(var server=new ControlledSmtpServer(ControlledSmtpServer.Mode.TEMPORARY_DATA)) {
            worker(scripted(server)).runOnce();
            Map<String,Object> before=row(id);
            assertThat(before).containsEntry("status","PENDING");
            assertThat(contactCalls).hasValue(1);
            email="changed-in-auth@example.invalid";
            server.mode=ControlledSmtpServer.Mode.ACCEPT;
            due(id);
            worker(scripted(server)).runOnce(); // a new worker simulates restart.
            Map<String,Object> after=row(id);
            assertThat(after).containsEntry("status","SENT").containsEntry("attempt_count",2);
            for (var key:new String[]{"message_id","recipient_email","subject","body_text","body_html","prepared_at"}) {
                assertThat(after.get(key)).as(key).isEqualTo(before.get(key));
            }
            assertThat(contactCalls).hasValue(1);
            assertThat(server.messages).hasValue(2); // first DATA was explicitly rejected, second accepted.
            assertThat(server.bodies).allSatisfy(body -> assertThat(body).contains("Message-ID: " + before.get("message_id")));
        }
    }

    @Test void permanentSmtpRejectionFailsWithoutAutomaticRetry() throws Exception {
        UUID id=intent("BookingCancelled");
        try(var server=new ControlledSmtpServer(ControlledSmtpServer.Mode.PERMANENT_RCPT)) {
            worker(scripted(server)).runOnce();
            assertThat(row(id)).containsEntry("status","FAILED");
            worker(scripted(server)).runOnce();
            assertThat(row(id)).containsEntry("attempt_count",1);
            assertThat(server.messages).hasValue(0);
        }
    }

    @Test void ambiguousSmtpAcceptanceIsNeverAutomaticallyResent() throws Exception {
        UUID id=intent("BookingCancelled");
        try(var server=new ControlledSmtpServer(ControlledSmtpServer.Mode.DROP_AFTER_DATA)) {
            worker(scripted(server)).runOnce();
            assertThat(row(id)).containsEntry("status","UNKNOWN").containsEntry("lock_token",null);
            due(id); worker(scripted(server)).runOnce(); store.recoverExpired();
            assertThat(server.messages).hasValue(1);
            assertThat(row(id)).containsEntry("status","UNKNOWN").containsEntry("attempt_count",1);
        }
    }

    @Test void boundedSmtpTimeoutPersistsUnknownAndNeverResends() throws Exception {
        UUID id=intent("BookingCancelled");
        try(var server=new ControlledSmtpServer(ControlledSmtpServer.Mode.HOLD_AFTER_DATA)) {
            var mail=new JavaMailSenderImpl(); mail.setHost("127.0.0.1"); mail.setPort(server.port());
            for(var property:new String[]{"connectiontimeout","timeout","writetimeout"}) {
                mail.getJavaMailProperties().setProperty("mail.smtp."+property,"3000");
            }
            var deadline=new NotificationDeliveryProperties(settings.preparationLease(),settings.sendingLease(),
                    Duration.ofSeconds(1),settings.retryDelay(),settings.maxRetryDelay(),settings.maxAttempts(),settings.pollDelay());
            var sender=new SmtpEmailSender(mail,deadline,policy);
            senders.add(sender);
            worker(sender).runOnce();
            assertThat(server.dataReceived.getCount()).isZero();
            assertThat(row(id)).containsEntry("status","UNKNOWN");
            worker(scripted(server)).runOnce();
            assertThat(server.messages).hasValue(1);
        }
    }

    @Test void smtpAckThenDatabaseFailureLeavesSendingAndRecoversUnknownWithoutResending() throws Exception {
        UUID id=intent("PaymentRefunded"); failTransition("SENT");
        worker(mailpit()).runOnce();
        assertThat(row(id)).containsEntry("status","SENDING");
        assertThat(mapper.readTree(http("GET","/api/v1/messages")).path("messages").size()).isEqualTo(1);
        jdbc.execute("DROP TRIGGER fail_delivery ON email_notifications");
        expire(id); store.recoverExpired(); worker(mailpit()).runOnce();
        assertThat(row(id)).containsEntry("status","UNKNOWN");
        assertThat(mapper.readTree(http("GET","/api/v1/messages")).path("messages").size()).isEqualTo(1);
    }

    @Test void sendingTransitionRollbackPreventsSmtpAndDoesNotPartiallySaveSnapshot() throws Exception {
        UUID id=intent("BookingCancelled"); failTransition("SENDING");
        worker(mailpit()).runOnce();
        assertThat(row(id)).containsEntry("status","PREPARING").containsEntry("prepared_at",null)
                .containsEntry("recipient_email",null).containsEntry("send_started_at",null);
        assertThat(mapper.readTree(http("GET","/api/v1/messages")).path("messages").size()).isZero();
    }

    @Test void concurrentClaimsUseSkipLockedAndFreshTokens() throws Exception {
        UUID id=intent("BookingCancelled");
        var gate=new CyclicBarrier(2);
        Callable<java.util.Optional<DeliveryClaim>> claim=() -> { gate.await(3,TimeUnit.SECONDS); return store.claim(); };
        var executor=Executors.newFixedThreadPool(2);
        try {
            var a=executor.submit(claim); var b=executor.submit(claim);
            var claims=java.util.stream.Stream.of(a.get(3,TimeUnit.SECONDS),b.get(3,TimeUnit.SECONDS)).flatMap(java.util.Optional::stream).toList();
            assertThat(claims).hasSize(1);
            var first=claims.get(0);
            expire(id); assertThat(store.recoverExpired()).isEqualTo(1); due(id);
            var next=store.claim().orElseThrow();
            assertThat(next.lockToken()).isNotEqualTo(first.lockToken());
            assertThat(store.startSending(first,new PreparedEmail(email,"old","old",null))).isFalse();
            assertThat(store.finishPreparation(first,JdbcNotificationDeliveryStore.PreparationResult.FAILED,"STALE_TEST")).isFalse();
            assertThat(row(id)).containsEntry("status","PREPARING").containsEntry("lock_token",next.lockToken());
        } finally { executor.shutdownNow(); }
    }

    @Test void expiredSendingBecomesUnknownAndFencesAllStaleResults() {
        UUID id=intent("BookingCancelled"); var claim=store.claim().orElseThrow();
        var snapshot=new PreparedEmail(email,"Stored subject","Stored body","<p>Stored body</p>");
        assertThat(store.startSending(claim,snapshot)).isTrue();
        expire(id);
        assertThat(store.finishSending(claim,SmtpResult.ACCEPTED)).isFalse();
        assertThat(store.recoverExpired()).isEqualTo(1);
        assertThat(row(id)).containsEntry("status","UNKNOWN").containsEntry("recipient_email",email);
        assertThat(store.finishSending(claim,SmtpResult.RETRY)).isFalse();
        assertThat(store.claim()).isEmpty();
    }

    @Test void recoveryWhileOldSmtpIsStillRunningCannotCauseAnotherSendOrAcceptStaleAck() throws Exception {
        UUID id=intent("BookingCancelled");
        try(var server=new ControlledSmtpServer(ControlledSmtpServer.Mode.HOLD_AFTER_DATA)) {
            var first=worker(scripted(server)); var second=worker(scripted(server));
            var execution=CompletableFuture.runAsync(first::runOnce);
            try {
                assertThat(server.dataReceived.await(3,TimeUnit.SECONDS)).isTrue();
                expire(id); second.runOnce();
                assertThat(row(id)).containsEntry("status","UNKNOWN");
                assertThat(server.messages).hasValue(1);
            } finally { server.release.countDown(); }
            execution.get(5,TimeUnit.SECONDS);
            assertThat(row(id)).containsEntry("status","UNKNOWN").containsEntry("sent_at",null);
            assertThat(server.messages).hasValue(1);
        }
    }

    @Test void existingSnapshotCannotBeReplacedOnSafeRetry() {
        UUID id=intent("BookingCancelled"); var claim=store.claim().orElseThrow();
        var snapshot=new PreparedEmail(email,"Stored subject","Stored body",null);
        assertThat(store.startSending(claim,snapshot)).isTrue();
        assertThat(store.finishSending(claim,SmtpResult.RETRY)).isTrue();
        due(id); var next=store.claim().orElseThrow();
        assertThat(store.startSending(next,new PreparedEmail("other@example.invalid","new","changed",null))).isFalse();
        assertThat(row(id)).containsEntry("status","PREPARING").containsEntry("recipient_email",email)
                .containsEntry("body_text","Stored body");
    }

    @Test void skipsLockedHeadWithoutBlockingOtherDueWork() throws Exception {
        UUID first=intent("BookingCancelled"); UUID second=intent("PaymentSucceeded");
        var locked=new CountDownLatch(1); var release=new CountDownLatch(1);
        var holder=CompletableFuture.runAsync(() -> new TransactionTemplate(transactionManager).executeWithoutResult(tx -> {
            jdbc.queryForObject("SELECT notification_id FROM email_notifications WHERE notification_id=? FOR UPDATE",UUID.class,first);
            locked.countDown();
            try { assertThat(release.await(5,TimeUnit.SECONDS)).isTrue(); }
            catch(InterruptedException ex) { Thread.currentThread().interrupt(); throw new IllegalStateException(ex); }
        }));
        try {
            assertThat(locked.await(3,TimeUnit.SECONDS)).isTrue();
            assertThat(store.claim().orElseThrow().notificationId()).isEqualTo(second);
        } finally { release.countDown(); holder.get(5,TimeUnit.SECONDS); }
    }

    @Test void exhaustedSafeRetriesFailAndDoNotLoseSnapshot() {
        UUID id=intent("BookingCancelled");
        jdbc.update("UPDATE email_notifications SET attempt_count=4 WHERE notification_id=?",id);
        var claim=store.claim().orElseThrow();
        assertThat(store.startSending(claim,new PreparedEmail(email,"subject","text",null))).isTrue();
        assertThat(store.finishSending(claim,SmtpResult.RETRY)).isTrue();
        assertThat(row(id)).containsEntry("status","FAILED").containsEntry("attempt_count",5)
                .containsEntry("recipient_email",email);
        assertThat(store.claim()).isEmpty();
    }

    @Test void shutdownAndAmbientTransactionCannotStartNetworkOrNewClaim() throws Exception {
        UUID id=intent("BookingCancelled"); var worker=worker(mailpit()); worker.stop(); worker.runOnce();
        assertThat(row(id)).containsEntry("status","PENDING");
        assertThat(contactCalls).hasValue(0);
        new TransactionTemplate(transactionManager).executeWithoutResult(tx ->
                assertThatThrownBy(() -> worker(mailpit()).runOnce()).isInstanceOf(IllegalStateException.class));
        assertThat(row(id)).containsEntry("attempt_count",0);
    }

    @Test void deliveryAndSchedulerAreAbsentByDefault() {
        assertThat(context.getBeansOfType(NotificationDeliveryWorker.class)).isEmpty();
        assertThat(context.getBeansOfType(NotificationDeliveryJob.class)).isEmpty();
        assertThat(context.containsBean("notificationDeliveryScheduler")).isFalse();
        assertThat(context.getBeansOfType(SmtpEmailSender.class)).isEmpty();
    }

    @ParameterizedTest
    @ValueSource(strings={"SENT","PENDING","SKIPPED"})
    void manualUnknownRunbookIsConditionalAuditedAndPreservesSnapshot(String decision) throws Exception {
        UUID id=intent("BookingCancelled"); var claim=store.claim().orElseThrow();
        assertThat(store.startSending(claim,new PreparedEmail(email,"Stored subject","Stored text",null))).isTrue();
        assertThat(store.finishSending(claim,SmtpResult.UNKNOWN)).isTrue();
        var before=row(id);
        String script=Files.readString(Path.of("../../docs/SPRINT-7/UNKNOWN_REVIEW.sql"));
        POSTGRES.copyFileToContainer(Transferable.of(script),"/tmp/unknown-review.sql");
        var result=POSTGRES.execInContainer("psql","-U",POSTGRES.getUsername(),"-d",POSTGRES.getDatabaseName(),
                "-v","notification_id="+id,"-v","decision="+decision,"-v","operator=test-reviewer",
                "-v","expected_updated_at="+((java.sql.Timestamp)before.get("updated_at")).toInstant(),
                "-v","reason=Controlled test evidence; duplicate risk reviewed","-v","accepted_at=2026-12-02T10:00:00Z",
                "-f","/tmp/unknown-review.sql");
        assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        var after=row(id);
        assertThat(after).containsEntry("status",decision).containsEntry("reviewed_by","test-reviewer")
                .containsEntry("last_error_code","MANUAL_UNKNOWN_REVIEW");
        assertThat(after.get("reviewed_at")).isNotNull();
        assertThat(after.get("review_reason")).isEqualTo("Controlled test evidence; duplicate risk reviewed");
        for(var key:new String[]{"event_id","destination_id","message_id","recipient_email","subject","body_text","prepared_at"}) {
            assertThat(after.get(key)).as(key).isEqualTo(before.get(key));
        }
        if(decision.equals("SENT")) assertThat(after.get("sent_at")).isNotNull();
        else assertThat(after.get("sent_at")).isNull();
        assertThat(result.getStdout()).contains("UPDATE 1");
        var replay=POSTGRES.execInContainer("psql","-U",POSTGRES.getUsername(),"-d",POSTGRES.getDatabaseName(),
                "-v","notification_id="+id,"-v","decision=SKIPPED","-v","operator=other-reviewer",
                "-v","expected_updated_at="+((java.sql.Timestamp)before.get("updated_at")).toInstant(),
                "-v","reason=Must not overwrite resolved state","-v","accepted_at=2026-12-02T10:00:00Z",
                "-f","/tmp/unknown-review.sql");
        assertThat(replay.getExitCode()).isZero();
        assertThat(replay.getStdout()).contains("UPDATE 0");
        assertThat(row(id)).containsEntry("status",decision).containsEntry("reviewed_by","test-reviewer");
    }

    @Test void manualReviewCannotOverrideSendingOrApplyEvidenceFromAnOlderUnknownAttempt() throws Exception {
        UUID id=intent("BookingCancelled"); var first=store.claim().orElseThrow();
        var snapshot=new PreparedEmail(email,"Reviewed subject","Reviewed content",null);
        assertThat(store.startSending(first,snapshot)).isTrue();
        var sending=row(id);
        assertThat(review(id,sending,"PENDING").getStdout()).contains("UPDATE 0");
        assertThat(row(id)).containsEntry("status","SENDING").containsEntry("lock_token",first.lockToken());
        assertThat(store.finishSending(first,SmtpResult.UNKNOWN)).isTrue();
        var earlierUnknown=row(id);
        assertThat(review(id,earlierUnknown,"PENDING").getStdout()).contains("UPDATE 1");
        var second=store.claim().orElseThrow();
        assertThat(store.startSending(second,snapshot)).isTrue();
        assertThat(store.finishSending(second,SmtpResult.UNKNOWN)).isTrue();
        var laterUnknown=row(id);
        assertThat(review(id,earlierUnknown,"SENT").getStdout()).contains("UPDATE 0");
        assertThat(row(id)).containsEntry("status","UNKNOWN").containsEntry("sent_at",null)
                .containsEntry("updated_at",laterUnknown.get("updated_at"));
        assertThat(review(id,laterUnknown,"SKIPPED").getStdout()).contains("UPDATE 1");
        assertThat(store.finishSending(first,SmtpResult.ACCEPTED)).isFalse();
        assertThat(store.finishSending(second,SmtpResult.ACCEPTED)).isFalse();
    }

    private org.testcontainers.containers.Container.ExecResult review(UUID id,Map<String,Object> expected,String decision) throws Exception {
        POSTGRES.copyFileToContainer(Transferable.of(Files.readString(Path.of("../../docs/SPRINT-7/UNKNOWN_REVIEW.sql"))),"/tmp/unknown-review.sql");
        var result=POSTGRES.execInContainer("psql","-U",POSTGRES.getUsername(),"-d",POSTGRES.getDatabaseName(),
                "-v","notification_id="+id,"-v","decision="+decision,"-v","operator=test-reviewer",
                "-v","expected_updated_at="+((java.sql.Timestamp)expected.get("updated_at")).toInstant(),
                "-v","reason=Controlled review evidence; workers stopped for manual resolution",
                "-v","accepted_at=2026-12-02T10:00:00Z","-f","/tmp/unknown-review.sql");
        assertThat(result.getExitCode()).as(result.getStderr()).isZero(); return result;
    }

    private UUID intent(String type) {
        var event=EventFixtures.event(mapper,type); var record=EventFixtures.record(mapper,event,1);
        ingestion.ingest(record,validator.validate(record));
        return jdbc.queryForObject("SELECT notification_id FROM email_notifications WHERE event_id=?",UUID.class,
                UUID.fromString(event.path("eventId").asString()));
    }
    private Map<String,Object> row(UUID id) { return jdbc.queryForMap("SELECT * FROM email_notifications WHERE notification_id=?",id); }
    private void due(UUID id) { jdbc.update("UPDATE email_notifications SET next_attempt_at=clock_timestamp()-interval '1 second' WHERE notification_id=?",id); }
    private void expire(UUID id) { jdbc.update("UPDATE email_notifications SET locked_until=clock_timestamp()-interval '1 second' WHERE notification_id=?",id); }
    private NotificationDeliveryWorker worker(SmtpEmailSender smtp) { return new NotificationDeliveryWorker(store,contacts,templates,smtp,policy); }
    private SmtpEmailSender mailpit() {
        var mail=new JavaMailSenderImpl(); mail.setHost(MAILPIT.getHost()); mail.setPort(MAILPIT.getMappedPort(1025));
        for(var property:new String[]{"connectiontimeout","timeout","writetimeout"}) mail.getJavaMailProperties().setProperty("mail.smtp."+property,"3000");
        return observedSender(mail);
    }
    private SmtpEmailSender scripted(ControlledSmtpServer server) {
        var mail=new JavaMailSenderImpl(); mail.setHost("127.0.0.1"); mail.setPort(server.port());
        for(var property:new String[]{"connectiontimeout","timeout","writetimeout"}) mail.getJavaMailProperties().setProperty("mail.smtp."+property,"3000");
        return observedSender(mail);
    }
    private SmtpEmailSender observedSender(JavaMailSenderImpl mail) {
        var sender=new SmtpEmailSender(mail,settings,policy) {
            @Override public SmtpResult send(DeliveryClaim claim,PreparedEmail email) {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                assertThat(row(claim.notificationId())).containsEntry("status","SENDING")
                        .containsEntry("recipient_email",email.recipient()).containsEntry("body_text",email.text());
                return super.send(claim,email);
            }
        };
        senders.add(sender); return sender;
    }
    private void failTransition(String status) {
        jdbc.execute("CREATE OR REPLACE FUNCTION fail_delivery_test() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN IF NEW.status='"+status+"' THEN RAISE EXCEPTION 'deliberate test failure'; END IF; RETURN NEW; END $$");
        // Fail at COMMIT after the SQL statement itself succeeded, not merely before the UPDATE.
        jdbc.execute("CREATE CONSTRAINT TRIGGER fail_delivery AFTER UPDATE ON email_notifications DEFERRABLE INITIALLY DEFERRED FOR EACH ROW EXECUTE FUNCTION fail_delivery_test()");
    }
    private String http(String method,String path) throws Exception {
        var request=HttpRequest.newBuilder(URI.create("http://"+MAILPIT.getHost()+":"+MAILPIT.getMappedPort(8025)+path))
                .timeout(Duration.ofSeconds(5)).method(method,HttpRequest.BodyPublishers.noBody()).build();
        var response=HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isBetween(200,299); return response.body();
    }
}
