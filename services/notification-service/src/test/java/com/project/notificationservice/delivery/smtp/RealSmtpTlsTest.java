package com.project.notificationservice.delivery.smtp;

import com.project.notificationservice.config.NotificationDeliveryProperties;
import com.project.notificationservice.config.NotificationProperties;
import com.project.notificationservice.config.NotificationSmtpProperties;
import com.project.notificationservice.delivery.NotificationDeliveryPolicy;
import com.project.notificationservice.delivery.model.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.mail.javamail.JavaMailSenderImpl;

import javax.net.ssl.SSLContext;
import java.time.*;
import java.util.*;

import static org.assertj.core.api.Assertions.*;

class RealSmtpTlsTest {
    static ControlledTlsSmtpServer.Material material;
    static SSLContext original;
    private final PreparedEmail email=new PreparedEmail("recipient@example.test","Controlled TLS test","Stored text","<p>Stored text</p>");
    private final DeliveryClaim claim=new DeliveryClaim(UUID.randomUUID(),UUID.randomUUID(),UUID.randomUUID(),"BookingCancelled",1,"{}",
            Instant.parse("2026-12-02T01:00:00Z"),"<durable@notifications.airline.invalid>",1,email,"real-smtp-fixture-v1",Instant.parse("2026-12-02T01:00:00Z"));
    @BeforeAll static void init()throws Exception {original=SSLContext.getDefault();material=new ControlledTlsSmtpServer.Material();}
    @BeforeEach void trustOnlyFixture(){SSLContext.setDefault(material.client);}
    @AfterEach void restore(){SSLContext.setDefault(original);}
    @AfterAll static void close()throws Exception{material.close();}

    @ParameterizedTest @ValueSource(booleans={false,true})
    void actualStarttlsAndImplicitTlsAuthenticateAndReceiveConfirmedAck(boolean implicit)throws Exception {
        try(var server=new ControlledTlsSmtpServer(material.server,implicit,true)) {
            var sender=sender(server,implicit,"localhost","fixture-password");
            try {assertThat(sender.send(claim,email)).isEqualTo(SmtpResult.ACCEPTED);}
            finally{sender.stop();}
            assertThat(server.authentications).hasValue(1);assertThat(server.messages).hasValue(1);
            assertThat(server.bodies.get(0)).contains("Message-ID: "+claim.messageId(),"From: sender@example.test","To: recipient@example.test");
        }
    }

    @Test void failedAuthenticationNeverSendsData()throws Exception {
        try(var server=new ControlledTlsSmtpServer(material.server,false,true)){
            var sender=sender(server,false,"localhost","incorrect-fixture-password");
            try{assertThat(sender.send(claim,email)).isEqualTo(SmtpResult.REJECTED);}finally{sender.stop();}
            assertThat(server.messages).hasValue(0);assertThat(server.authentications).hasValue(1);
        }
    }

    @Test void missingStarttlsCannotDowngradeOrSendCredentials()throws Exception {
        try(var server=new ControlledTlsSmtpServer(material.server,false,false)){
            var sender=sender(server,false,"localhost","fixture-password");
            try{assertThat(sender.send(claim,email)).isEqualTo(SmtpResult.RETRY);}finally{sender.stop();}
            assertThat(server.authentications).hasValue(0);assertThat(server.messages).hasValue(0);
        }
    }

    @Test void trustedCertificateWithWrongHostnameIsStillRejectedBeforeAuth()throws Exception {
        try(var server=new ControlledTlsSmtpServer(material.server,false,true)){
            var sender=sender(server,false,"127.0.0.1","fixture-password");
            try{assertThat(sender.send(claim,email)).isEqualTo(SmtpResult.RETRY);}finally{sender.stop();}
            assertThat(server.authentications).hasValue(0);assertThat(server.messages).hasValue(0);
        }
    }

    @Test void untrustedCertificateIsRejectedWithoutTrustAllBypass()throws Exception {
        SSLContext.setDefault(original);
        try(var server=new ControlledTlsSmtpServer(material.server,false,true)){
            var sender=sender(server,false,"localhost","fixture-password");
            try{assertThat(sender.send(claim,email)).isEqualTo(SmtpResult.RETRY);}finally{sender.stop();}
            assertThat(server.authentications).hasValue(0);assertThat(server.messages).hasValue(0);
        }
    }

    @Test void tlsAcceptedDataWithLostReplyRemainsUnknown()throws Exception {
        try(var server=new ControlledTlsSmtpServer(material.server,false,true)){
            server.dropAfterData=true;var sender=sender(server,false,"localhost","fixture-password");
            try{assertThat(sender.send(claim,email)).isEqualTo(SmtpResult.UNKNOWN);}finally{sender.stop();}
            assertThat(server.messages).hasValue(1);
        }
    }

    private SmtpEmailSender sender(ControlledTlsSmtpServer server,boolean implicit,String host,String password) {
        var mail=new JavaMailSenderImpl();mail.setHost(host);mail.setPort(server.port());mail.setUsername("fixture-user");mail.setPassword(password);
        var p=mail.getJavaMailProperties();
        for(String timeout:List.of("connectiontimeout","timeout","writetimeout"))p.setProperty("mail.smtp."+timeout,"3000");
        p.setProperty("mail.smtp.auth","true");p.setProperty("mail.smtp.auth.mechanisms","PLAIN");
        p.setProperty("mail.smtp.ssl.enable",Boolean.toString(implicit));p.setProperty("mail.smtp.starttls.enable",Boolean.toString(!implicit));
        p.setProperty("mail.smtp.starttls.required",Boolean.toString(!implicit));p.setProperty("mail.smtp.ssl.checkserveridentity","true");
        p.setProperty("mail.smtp.ssl.protocols","TLSv1.2 TLSv1.3");
        var policy=new NotificationDeliveryPolicy(new NotificationProperties(new NotificationProperties.Consumer(false,"tls-test",Duration.ofSeconds(1)),
                new NotificationProperties.Delivery(false,"REAL_SMTP","real-smtp-fixture-v1")),
                new NotificationSmtpProperties(true,"sender@example.test",true,Set.of(email.recipient()),"2026-12-02T00:00:00Z"));
        return new SmtpEmailSender(mail,new NotificationDeliveryProperties(Duration.ofSeconds(60),Duration.ofSeconds(60),Duration.ofSeconds(10),
                Duration.ofSeconds(10),Duration.ofMinutes(15),5,Duration.ofSeconds(1)),policy);
    }
}
