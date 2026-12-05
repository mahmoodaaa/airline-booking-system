package com.project.notificationservice.delivery;

import com.project.notificationservice.config.NotificationProperties;
import com.project.notificationservice.config.NotificationSmtpProperties;
import com.project.notificationservice.delivery.model.DeliveryClaim;
import com.project.notificationservice.delivery.model.PreparedEmail;
import jakarta.mail.internet.AddressException;
import jakarta.mail.internet.InternetAddress;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import java.time.Instant;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

/** Narrow delivery eligibility/SMTP safety shared by startup, worker and final sender boundary. */
public class NotificationDeliveryPolicy {
    private static final Set<String> LOCAL_HOSTS=Set.of("localhost","127.0.0.1","::1","mailpit");
    private final NotificationProperties properties;
    private final NotificationSmtpProperties smtp;

    public NotificationDeliveryPolicy(NotificationProperties properties,NotificationSmtpProperties smtp) {
        this.properties=properties; this.smtp=smtp;
    }

    public boolean real() { return "REAL_SMTP".equals(properties.delivery().mode()); }
    public String destination() { return properties.delivery().destinationId(); }
    public String sender() { return smtp.sender(); }
    public Instant cutoff() { return Instant.parse(smtp.emailNotBefore()); }

    public void validateSettings() {
        if(!Set.of("LOCAL_MAILPIT","REAL_SMTP").contains(properties.delivery().mode())) fail("Unsupported delivery mode");
        if(!mailbox(smtp.sender())) fail("SMTP sender must be one exact mailbox");
        if(!real()) {
            if(!"local-mailpit".equals(destination())||smtp.realEnabled()) fail("Local mode requires its local destination and disabled real activation");
            return;
        }
        if(!smtp.realEnabled()) fail("Real SMTP requires explicit activation");
        if(destination()==null||!destination().matches("real-smtp-[a-z0-9][a-z0-9-]{0,79}")) fail("Real SMTP requires a distinct real destination ID");
        if(!smtp.senderVerified()||smtp.sender().toLowerCase(Locale.ROOT).endsWith(".invalid")) fail("Real SMTP requires an explicitly verified sender");
        if(smtp.recipientAllowlist().size()!=1||!smtp.recipientAllowlist().stream().allMatch(NotificationDeliveryPolicy::mailbox)) {
            fail("Controlled real SMTP requires one exact recipient allowlist entry");
        }
        try {
            if(smtp.emailNotBefore()==null||!smtp.emailNotBefore().endsWith("Z")
                    ||cutoff().atOffset(java.time.ZoneOffset.UTC).getYear()<1
                    ||cutoff().atOffset(java.time.ZoneOffset.UTC).getYear()>9999) fail("Real SMTP requires a fixed UTC email-not-before");
        } catch(java.time.DateTimeException ex) { fail("Real SMTP requires a fixed UTC email-not-before"); }
    }

    /** Validate effective Spring Mail values, and reuse the same checks on a directly constructed sender. */
    public void validateTransport(JavaMailSenderImpl mail) {
        Properties p=mail.getJavaMailProperties();
        String host=mail.getHost();
        if(host==null||host.isBlank()||host.length()>253||host.matches(".*[\\s/@\\\\].*")) fail("SMTP host must be a hostname or IP address");
        if(mail.getPort()<1||mail.getPort()>65535||mail.getProtocol()!=null&&!"smtp".equals(mail.getProtocol())) fail("SMTP requires a valid port and the smtp protocol");
        for(String key:Set.of("proxy.host","socks.host","socketFactory","socketFactory.class","ssl.socketFactory",
                "ssl.socketFactory.class","localhost","localaddress","ssl.trust")) {
            if(p.containsKey("mail.smtp."+key)) fail("SMTP routing and trust overrides are not supported");
        }
        for(String key:Set.of("sendpartial","reportsuccess","allow8bitmime")) if(flag(p,key)) fail("Unsupported SMTP acceptance semantics");
        for(String key:Set.of("mail.debug","mail.debug.auth","mail.debug.auth.password")) {
            if(Boolean.parseBoolean(p.getProperty(key,"false"))) fail("SMTP protocol/auth debug must remain disabled");
        }
        for(String key:Set.of("connectiontimeout","timeout","writetimeout")) {
            try {
                int value=Integer.parseInt(p.getProperty("mail.smtp."+key,"0"));
                if(value<1||value>30000) fail("SMTP timeouts must be between 1 and 30000 milliseconds");
            } catch(NumberFormatException ex) { fail("SMTP timeouts must be bounded integers"); }
        }
        boolean ssl=flag(p,"ssl.enable"),starttls=flag(p,"starttls.enable"),required=flag(p,"starttls.required");
        if(!real()) {
            if(!LOCAL_HOSTS.contains(host.toLowerCase(Locale.ROOT))||flag(p,"auth")||ssl||starttls||required
                    ||nonblank(mail.getUsername())||nonblank(mail.getPassword())) fail("Local Mailpit requires local unauthenticated plaintext SMTP");
            return;
        }
        if(!flag(p,"auth")||!nonblank(mail.getUsername())||!nonblank(mail.getPassword())) fail("Real SMTP requires authentication and configured credentials");
        if(!flag(p,"ssl.checkserveridentity")||!(ssl&&!starttls&&!required||!ssl&&starttls&&required)) {
            fail("Real SMTP requires hostname-verified implicit TLS or mandatory STARTTLS");
        }
        String protocols=p.getProperty("mail.smtp.ssl.protocols","TLSv1.2 TLSv1.3").strip();
        if(protocols.isEmpty()||!Set.of("TLSv1.2","TLSv1.3").containsAll(java.util.List.of(protocols.split("\\s+")))) {
            fail("Real SMTP requires TLSv1.2 or TLSv1.3");
        }
    }

    /** Called before Auth, again with the resolved/frozen recipient, and before SMTP submission. */
    public String suppression(DeliveryClaim claim,PreparedEmail email) {
        if(!destination().equals(claim.destinationId())) return "DESTINATION_MISMATCH";
        if(claim.snapshot()!=null&&email!=null&&!claim.snapshot().equals(email)) return "SNAPSHOT_MISMATCH";
        if(!real()) return null;
        if(!smtp.realEnabled()) return "REAL_SMTP_DISABLED";
        if(claim.originalOccurredAt()==null) return "EVENT_TIME_UNVERIFIABLE";
        if(claim.originalOccurredAt().isBefore(cutoff())) return "HISTORICAL_EVENT";
        if(email!=null&&!smtp.recipientAllowlist().contains(email.recipient())) return "RECIPIENT_NOT_ALLOWLISTED";
        return null;
    }

    private static boolean flag(Properties properties,String key) { return Boolean.parseBoolean(properties.getProperty("mail.smtp."+key,"false")); }
    private static boolean nonblank(String text) { return text!=null&&!text.isBlank(); }
    private static boolean mailbox(String email) {
        if(email==null||email.isBlank()||email.length()>320||email.contains("*")||email.contains("\r")||email.contains("\n")||email.indexOf('@')<=0) return false;
        try { var address=new InternetAddress(email,true); address.validate(); return address.getPersonal()==null&&email.equals(address.getAddress()); }
        catch(AddressException ex) { return false; }
    }
    private static void fail(String code) { throw new IllegalStateException(code); }
}
