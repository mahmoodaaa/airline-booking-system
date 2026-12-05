package com.project.notificationservice;

import com.project.notificationservice.config.*;
import com.project.notificationservice.consumer.NotificationEventValidator;
import com.project.notificationservice.delivery.*;
import com.project.notificationservice.delivery.model.*;
import com.project.notificationservice.delivery.smtp.*;
import com.project.notificationservice.delivery.store.JdbcNotificationDeliveryStore;
import com.project.notificationservice.contact.ContactResolution;
import com.project.notificationservice.service.*;
import org.apache.kafka.clients.admin.*;
import org.apache.kafka.clients.producer.*;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.testcontainers.junit.jupiter.*;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import javax.net.ssl.SSLContext;
import java.time.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/** REAL_SMTP policy + actual Kafka/PostgreSQL/TLS/AUTH; loopback capture only, no real email/provider. */
@Testcontainers
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(classes=NotificationServiceApplication.class,webEnvironment=SpringBootTest.WebEnvironment.NONE,
        properties={"notification.delivery.mode=REAL_SMTP","notification.delivery.real-enabled=true",
                "notification.delivery.destination-id=real-smtp-fixture-v1","notification.delivery.enabled=false",
                "notification.delivery.sender=sender@example.test","notification.delivery.sender-verified=true",
                "notification.delivery.recipient-allowlist=recipient@example.test","notification.delivery.email-not-before=2026-12-02T00:00:00Z",
                "notification.consumer.enabled=true","notification.consumer.group-id=real-smtp-policy-it",
                "spring.mail.username=fixture-user","spring.mail.password=fixture-password",
                "spring.mail.properties.mail.smtp.auth=true","spring.mail.properties.mail.smtp.auth.mechanisms=PLAIN",
                "spring.mail.properties.mail.smtp.starttls.enable=true","spring.mail.properties.mail.smtp.starttls.required=true",
                "spring.mail.properties.mail.smtp.ssl.checkserveridentity=true","debug=false",
                "logging.level.org.apache.kafka=ERROR","logging.level.org.springframework.kafka=ERROR"})
class RealSmtpDeliveryIT {
    private static final String CUTOFF="2026-12-02T00:00:00Z",FRESH="2026-12-03T01:00:00Z";
    private static final ControlledTlsSmtpServer.Material MATERIAL;
    private static final ControlledTlsSmtpServer SMTP;
    static {try{MATERIAL=new ControlledTlsSmtpServer.Material();SMTP=new ControlledTlsSmtpServer(MATERIAL.server,false,true);}
        catch(Exception ex){throw new ExceptionInInitializerError(ex);}}
    @Container static final PostgreSQLContainer POSTGRES=new PostgreSQLContainer("postgres:17.12-alpine3.23");
    @Container static final KafkaContainer KAFKA=new KafkaContainer("apache/kafka:4.2.1")
            .withEnv("KAFKA_HEAP_OPTS","-Xms256m -Xmx512m").withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE","false")
            .withEnv("KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS","0");
    private static SSLContext original;

    @BeforeAll static void setup()throws Exception {
        original=SSLContext.getDefault();SSLContext.setDefault(MATERIAL.client);
        try(var admin=AdminClient.create(Map.of("bootstrap.servers",KAFKA.getBootstrapServers()))) {
            admin.createTopics(List.of(new NewTopic("booking.events.v1",1,(short)1),new NewTopic("payment.events.v1",1,(short)1)))
                    .all().get(15,TimeUnit.SECONDS);
        }
    }
    @AfterAll static void stop()throws Exception{SSLContext.setDefault(original);SMTP.close();MATERIAL.close();}
    @DynamicPropertySource static void settings(DynamicPropertyRegistry p) {
        p.add("spring.datasource.url",POSTGRES::getJdbcUrl);p.add("spring.datasource.username",POSTGRES::getUsername);p.add("spring.datasource.password",POSTGRES::getPassword);
        p.add("spring.mail.host",()->"localhost");p.add("spring.mail.port",SMTP::port);p.add("spring.kafka.bootstrap-servers",KAFKA::getBootstrapServers);
    }
    @Autowired JdbcTemplate jdbc;
    @Autowired JdbcNotificationDeliveryStore store;
    @Autowired NotificationDeliveryPolicy policy;
    @Autowired NotificationDeliveryProperties timing;
    @Autowired NotificationTemplateService templates;
    @Autowired ObjectMapper mapper;
    @Autowired JavaMailSenderImpl mail;
    @Autowired PlatformTransactionManager transactions;
    @Autowired ApplicationContext context;
    @Autowired org.springframework.kafka.config.KafkaListenerEndpointRegistry listeners;
    private final List<SmtpEmailSender> senders=new ArrayList<>();
    private final AtomicInteger lookups=new AtomicInteger();
    private String recipient;

    @BeforeEach void reset() {
        await().atMost(Duration.ofSeconds(15)).until(()->listeners.getListenerContainer("notification-events").getAssignedPartitions()!=null);
        jdbc.execute("TRUNCATE email_notifications,consumed_events,rejected_messages");
        SMTP.messages.set(0);SMTP.connections.set(0);SMTP.authentications.set(0);SMTP.bodies.clear();SMTP.dropAfterData=false;SMTP.temporaryData=false;
        mail.setPassword("fixture-password");recipient="recipient@example.test";lookups.set(0);
    }
    @AfterEach void cleanup(){senders.forEach(SmtpEmailSender::stop);}

    @ParameterizedTest @ValueSource(strings={"BookingConfirmed","BookingExpired","BookingCancelled","PaymentSucceeded","PaymentRefunded"})
    void allowlistedExistingContractUsesAuthenticatedTlsAndCommitsSent(String type)throws Exception {
        UUID id=publish(type,FRESH);assertThat(row(id)).containsEntry("status","PENDING").containsEntry("prepared_at",null);
        worker(policy).runOnce();
        assertThat(row(id)).containsEntry("status","SENT").containsEntry("recipient_email",recipient).containsEntry("destination_id",policy.destination());
        assertThat(SMTP.messages).hasValue(1);assertThat(SMTP.authentications).hasValue(1);
        assertThat(SMTP.bodies.get(0)).contains("Message-ID: "+row(id).get("message_id"),"From: sender@example.test");
    }

    @ParameterizedTest @ValueSource(strings={"other@example.test","Recipient@example.test","recipient+alias@example.test"})
    void exactAllowlistNeverSubstitutesARecipient(String excluded)throws Exception {
        recipient=excluded;UUID id=publish("BookingCancelled",FRESH);worker(policy).runOnce();
        assertThat(row(id)).containsEntry("status","SKIPPED").containsEntry("last_error_code","RECIPIENT_NOT_ALLOWLISTED");
        assertThat(SMTP.connections).hasValue(0);
    }

    @ParameterizedTest @ValueSource(strings={"2026-12-01T10:00:00Z","2026-12-01T23:59:59.999999999Z"})
    void delayedHistoricalKafkaEventsAreSkippedUsingExactOriginalTime(String time)throws Exception {
        UUID id=publish("BookingCancelled",time);worker(policy).runOnce();
        assertThat(row(id)).containsEntry("status","SKIPPED").containsEntry("last_error_code","HISTORICAL_EVENT");
        assertThat(lookups).hasValue(0);assertThat(SMTP.connections).hasValue(0);
        if(time.endsWith("999999999Z")) {
            var original=jdbc.queryForObject("SELECT semantic_envelope->>'occurredAt' FROM consumed_events WHERE event_id=(SELECT event_id FROM email_notifications WHERE notification_id=?)",String.class,id);
            assertThat(Instant.parse(original)).isBefore(Instant.parse(CUTOFF));
            assertThat(jdbc.queryForObject("SELECT occurred_at FROM consumed_events WHERE event_id=(SELECT event_id FROM email_notifications WHERE notification_id=?)",
                    java.sql.Timestamp.class,id).toInstant()).isEqualTo(Instant.parse(CUTOFF));
        }
    }

    @Test void cutoffBoundaryItselfIsEligibleAndUnverifiableLegacyTimeFailsClosed()throws Exception {
        UUID boundary=publish("BookingCancelled",CUTOFF);worker(policy).runOnce();assertThat(row(boundary)).containsEntry("status","SENT");
        UUID legacy=publish("BookingCancelled",FRESH);
        jdbc.update("UPDATE consumed_events SET semantic_envelope=NULL WHERE event_id=(SELECT event_id FROM email_notifications WHERE notification_id=?)",legacy);
        worker(policy).runOnce();assertThat(row(legacy)).containsEntry("status","SKIPPED").containsEntry("last_error_code","EVENT_TIME_UNVERIFIABLE");
        assertThat(SMTP.messages).hasValue(1);
    }

    @Test void existingLocalMailpitBacklogIsNotClaimedOrPromoted() {
        var event=event("BookingCancelled",FRESH);var record=EventFixtures.record(mapper,event,0);
        var local=new NotificationProperties(new NotificationProperties.Consumer(false,"fixture",Duration.ofSeconds(1)),
                new NotificationProperties.Delivery(false,"LOCAL_MAILPIT","local-mailpit"));
        new TransactionTemplate(transactions).executeWithoutResult(tx->new com.project.notificationservice.service.impl.NotificationIngestionServiceImpl(jdbc,local)
                .ingest(record,new NotificationEventValidator(mapper).validate(record)));
        UUID id=jdbc.queryForObject("SELECT notification_id FROM email_notifications WHERE event_id=?",UUID.class,UUID.fromString(event.path("eventId").asString()));
        var before=row(id);worker(policy).runOnce();
        assertThat(row(id)).isEqualTo(before);assertThat(store.claim()).isEmpty();assertThat(SMTP.connections).hasValue(0);
    }

    @Test void realQueuesCannotBeClaimedByALocalStoreAfterConfigurationSwitch()throws Exception {
        UUID id=publish("BookingCancelled",FRESH);var before=row(id);
        var local=new NotificationProperties(new NotificationProperties.Consumer(false,"fixture",Duration.ofSeconds(1)),
                new NotificationProperties.Delivery(false,"LOCAL_MAILPIT","local-mailpit"));
        var localStore=new JdbcNotificationDeliveryStore(jdbc,timing,local);
        new TransactionTemplate(transactions).executeWithoutResult(tx->assertThat(localStore.claim()).isEmpty());
        assertThat(row(id)).isEqualTo(before);assertThat(SMTP.connections).hasValue(0);
    }

    @Test void safeRetryKeepsSnapshotAndChangedAllowlistCannotRedirectIt()throws Exception {
        UUID id=publish("BookingCancelled",FRESH);SMTP.temporaryData=true;worker(policy).runOnce();var before=row(id);
        assertThat(before).containsEntry("status","PENDING").containsEntry("recipient_email","recipient@example.test");
        recipient="different-current-auth@example.test";SMTP.temporaryData=false;due(id);
        worker(policy).runOnce();var after=row(id);
        assertThat(after).containsEntry("status","SENT").containsEntry("recipient_email","recipient@example.test");
        assertThat(after.get("message_id")).isEqualTo(before.get("message_id"));assertThat(after.get("prepared_at")).isEqualTo(before.get("prepared_at"));
        assertThat(lookups).hasValue(1);
        UUID next=publish("BookingCancelled",FRESH);recipient="recipient@example.test";SMTP.temporaryData=true;worker(policy).runOnce();due(next);
        int attempts=SMTP.messages.get();
        var changed=realPolicy("other@example.test");worker(changed).runOnce();
        assertThat(row(next)).containsEntry("status","SKIPPED").containsEntry("last_error_code","RECIPIENT_NOT_ALLOWLISTED")
                .containsEntry("recipient_email","recipient@example.test");assertThat(SMTP.messages).hasValue(attempts);
    }

    @Test void ambiguousTlsSmtpAcceptanceIsUnknownAndNeverAutomaticallyResent()throws Exception {
        UUID id=publish("PaymentRefunded",FRESH);SMTP.dropAfterData=true;worker(policy).runOnce();
        assertThat(row(id)).containsEntry("status","UNKNOWN");due(id);SMTP.dropAfterData=false;worker(policy).runOnce();
        assertThat(SMTP.messages).hasValue(1);assertThat(row(id)).containsEntry("status","UNKNOWN");
    }

    @Test void authenticationFailurePersistsDefinitiveFailureWithoutData()throws Exception {
        UUID id=publish("BookingCancelled",FRESH);mail.setPassword("wrong-test-password");worker(policy).runOnce();
        assertThat(row(id)).containsEntry("status","FAILED").containsEntry("last_error_code","SMTP_REJECTED");assertThat(SMTP.messages).hasValue(0);
    }

    @Test void manualUnknownReviewRequiresTheExactRealDestinationAndPreservesSnapshot()throws Exception {
        UUID id=publish("BookingCancelled",FRESH);SMTP.dropAfterData=true;worker(policy).runOnce();var before=row(id);
        assertThat(before).containsEntry("status","UNKNOWN");
        POSTGRES.copyFileToContainer(org.testcontainers.images.builder.Transferable.of(java.nio.file.Files.readString(
                java.nio.file.Path.of("../../docs/SPRINT-7/UNKNOWN_REVIEW.sql"))),"/tmp/real-unknown-review.sql");
        List<String> command=new ArrayList<>(List.of("psql","-U",POSTGRES.getUsername(),"-d",POSTGRES.getDatabaseName(),
                "-v","notification_id="+id,"-v","decision=SKIPPED","-v","operator=fixture-operator",
                "-v","expected_updated_at="+((java.sql.Timestamp)before.get("updated_at")).toInstant(),
                "-v","accepted_at="+FRESH,"-v","reason=Fixture acceptance uncertain; workers quiescent; suppress",
                "-f","/tmp/real-unknown-review.sql"));
        var wrong=POSTGRES.execInContainer(command.toArray(String[]::new));
        assertThat(wrong.getExitCode()).as(wrong.getStderr()).isZero();assertThat(wrong.getStdout()).contains("UPDATE 0");
        assertThat(row(id)).containsEntry("status","UNKNOWN");
        command.addAll(List.of("-v","destination_id="+policy.destination()));
        var reviewed=POSTGRES.execInContainer(command.toArray(String[]::new));
        assertThat(reviewed.getExitCode()).as(reviewed.getStderr()).isZero();assertThat(reviewed.getStdout()).contains("UPDATE 1");
        assertThat(row(id)).containsEntry("status","SKIPPED").containsEntry("reviewed_by","fixture-operator")
                .containsEntry("message_id",before.get("message_id")).containsEntry("recipient_email",before.get("recipient_email"));
        SMTP.dropAfterData=false;worker(policy).runOnce();assertThat(SMTP.messages).hasValue(1);
    }

    @Test void originalSnapshotAndDestinationAreRecheckedAtFinalSenderBoundary()throws Exception {
        UUID id=publish("BookingCancelled",FRESH);var claim=store.claim().orElseThrow();
        var snapshot=new PreparedEmail("not-allowlisted@example.test","subject","text",null);
        assertThat(store.startSending(claim,snapshot)).isTrue();var sender=sender(policy);
        assertThat(sender.send(claim,snapshot)).isEqualTo(SmtpResult.REJECTED);
        var localClaim=new DeliveryClaim(claim.notificationId(),claim.lockToken(),claim.userId(),claim.templateCode(),1,claim.payload(),claim.occurredAt(),
                claim.messageId(),1,null,"local-mailpit",claim.originalOccurredAt());
        assertThat(sender.send(localClaim,new PreparedEmail("recipient@example.test","subject","text",null))).isEqualTo(SmtpResult.REJECTED);
        var frozen=new DeliveryClaim(claim.notificationId(),claim.lockToken(),claim.userId(),claim.templateCode(),1,claim.payload(),claim.occurredAt(),
                claim.messageId(),1,snapshot,claim.destinationId(),claim.originalOccurredAt());
        assertThat(sender.send(frozen,new PreparedEmail("recipient@example.test","subject","text",null))).isEqualTo(SmtpResult.REJECTED);
        assertThat(SMTP.connections).hasValue(0);
    }

    @Test void deliveryDisabledStillCreatesNoScheduledWorkerOrSender() {
        assertThat(context.getBeansOfType(NotificationDeliveryWorker.class)).isEmpty();assertThat(context.getBeansOfType(SmtpEmailSender.class)).isEmpty();
        assertThat(context.getBeansOfType(NotificationDeliveryJob.class)).isEmpty();assertThat(SMTP.connections).hasValue(0);
    }

    @Test void realDestinationMetadataIsStableAndDoesNotStoreCredentials() {
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification_destinations WHERE destination_id=?",Integer.class,policy.destination())).isEqualTo(1);
        assertThat(jdbc.queryForList("SELECT column_name FROM information_schema.columns WHERE table_name='notification_destinations'",String.class))
                .doesNotContain("username","password","credentials");
        bindingRunner().run(c->assertThat(c).hasNotFailed());
    }

    @ParameterizedTest @ValueSource(strings={"notification.delivery.email-not-before=2026-12-01T00:00:00Z",
            "notification.delivery.sender=other-sender@example.test","spring.mail.host=127.0.0.1","spring.mail.port=587",
            "spring.mail.properties.mail.smtp.starttls.enable=false"})
    void restartCannotRebindAnExistingDestination(String changed) {
        var before=jdbc.queryForMap("SELECT * FROM notification_destinations WHERE destination_id=?",policy.destination());
        bindingRunner().withPropertyValues(changed).run(c->assertThat(c).hasFailed());
        assertThat(jdbc.queryForMap("SELECT * FROM notification_destinations WHERE destination_id=?",policy.destination())).isEqualTo(before);
        assertThat(SMTP.connections).hasValue(0);
    }

    @Test void validTlsModeChangeStillCannotRebindTheDestination() {
        bindingRunner().withPropertyValues("spring.mail.properties.mail.smtp.ssl.enable=true",
                "spring.mail.properties.mail.smtp.starttls.enable=false","spring.mail.properties.mail.smtp.starttls.required=false")
                .run(c->{assertThat(c).hasFailed();assertThat(c.getStartupFailure()).hasRootCauseMessage(
                        "Real SMTP destination registration failed or binding differs; do not rebind an existing destination");});
        assertThat(jdbc.queryForObject("SELECT tls_mode FROM notification_destinations WHERE destination_id=?",String.class,policy.destination())).isEqualTo("STARTTLS");
    }

    @Test void concurrentMatchingRegistrationsCommitOneDestinationBinding()throws Exception {
        var barrier=new java.util.concurrent.CyclicBarrier(2);
        Runnable registration=()->{
            try{barrier.await(5,TimeUnit.SECONDS);}catch(Exception ex){throw new IllegalStateException(ex);}
            bindingRunner().withPropertyValues("notification.delivery.destination-id=real-smtp-concurrent-v1").run(c->assertThat(c).hasNotFailed());
        };
        java.util.concurrent.CompletableFuture.allOf(java.util.concurrent.CompletableFuture.runAsync(registration),
                java.util.concurrent.CompletableFuture.runAsync(registration)).get(10,TimeUnit.SECONDS);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM notification_destinations WHERE destination_id='real-smtp-concurrent-v1'",Integer.class)).isEqualTo(1);
        assertThat(SMTP.connections).hasValue(0);
    }

    @Test void restartDoesNotResetCutoffOrReactivateHistoricalAndDelayedEvents()throws Exception {
        UUID old=publish("BookingCancelled","2026-12-01T10:00:00Z");worker(policy).runOnce();
        listeners.getListenerContainer("notification-events").stop();
        List<String> args=new ArrayList<>(List.of(realSettings()));
        args.addAll(List.of("spring.datasource.url="+POSTGRES.getJdbcUrl(),"spring.datasource.username="+POSTGRES.getUsername(),
                "spring.datasource.password="+POSTGRES.getPassword(),"notification.consumer.enabled=true","notification.consumer.group-id=real-smtp-policy-it",
                "spring.kafka.bootstrap-servers="+KAFKA.getBootstrapServers(),"notification.delivery.enabled=false","debug=false","logging.level.root=WARN"));
        try(var restarted=new SpringApplicationBuilder(NotificationServiceApplication.class).web(WebApplicationType.NONE)
                .run(args.stream().map(v->"--"+v).toArray(String[]::new))) {
            UUID delayed=publish("BookingCancelled","2026-12-01T11:00:00Z");
            var newWorker=new NotificationDeliveryWorker(restarted.getBean(JdbcNotificationDeliveryStore.class),contact(),
                    restarted.getBean(NotificationTemplateService.class),sender(restarted.getBean(NotificationDeliveryPolicy.class)),restarted.getBean(NotificationDeliveryPolicy.class));
            newWorker.runOnce();
            assertThat(row(old)).containsEntry("status","SKIPPED");assertThat(row(delayed)).containsEntry("status","SKIPPED");assertThat(SMTP.messages).hasValue(0);
        } finally{listeners.getListenerContainer("notification-events").start();}
    }

    private ApplicationContextRunner bindingRunner() {
        return new ApplicationContextRunner().withUserConfiguration(NotificationFoundationConfiguration.class,NotificationDestinationConfiguration.class)
                .withBean(JdbcTemplate.class,()->jdbc).withBean(PlatformTransactionManager.class,()->transactions).withPropertyValues(realSettings());
    }
    private static String[] realSettings(){return new String[]{"notification.delivery.mode=REAL_SMTP","notification.delivery.real-enabled=true",
            "notification.delivery.destination-id=real-smtp-fixture-v1","notification.delivery.sender=sender@example.test","notification.delivery.sender-verified=true",
            "notification.delivery.recipient-allowlist=recipient@example.test","notification.delivery.email-not-before="+CUTOFF,
            "spring.mail.host=localhost","spring.mail.port="+SMTP.port(),"spring.mail.username=fixture-user","spring.mail.password=fixture-password",
            "spring.mail.properties.mail.smtp.auth=true","spring.mail.properties.mail.smtp.starttls.enable=true",
            "spring.mail.properties.mail.smtp.starttls.required=true","spring.mail.properties.mail.smtp.ssl.checkserveridentity=true"};}
    private NotificationDeliveryPolicy realPolicy(String allowed){return new NotificationDeliveryPolicy(
            new NotificationProperties(new NotificationProperties.Consumer(false,"fixture",Duration.ofSeconds(1)),
                    new NotificationProperties.Delivery(false,"REAL_SMTP",policy.destination())),
            new NotificationSmtpProperties(true,policy.sender(),true,Set.of(allowed),CUTOFF));}
    private NotificationContactService contact(){return user->{assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();lookups.incrementAndGet();
        return new ContactResolution(ContactResolution.Outcome.AVAILABLE,user,recipient,"CONTACT_AVAILABLE");};}
    private NotificationDeliveryWorker worker(NotificationDeliveryPolicy p){return new NotificationDeliveryWorker(store,contact(),templates,sender(p),p);}
    private SmtpEmailSender sender(NotificationDeliveryPolicy p){var sender=new SmtpEmailSender(mail,timing,p){
        @Override public SmtpResult send(DeliveryClaim claim,PreparedEmail email){
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();return super.send(claim,email);
        }};senders.add(sender);return sender;}
    private ObjectNode event(String type,String time){var e=EventFixtures.event(mapper,type);e.put("occurredAt",time);
        for(String field:List.of("confirmedAt","succeededAt","refundedAt"))if(e.path("payload").has(field))((ObjectNode)e.path("payload")).put(field,time);return e;}
    private UUID publish(String type,String time)throws Exception{
        var e=event(type,time);var input=EventFixtures.record(mapper,e,0);
        try(var producer=new KafkaProducer<byte[],byte[]>(Map.of("bootstrap.servers",KAFKA.getBootstrapServers(),"key.serializer",ByteArraySerializer.class,
                "value.serializer",ByteArraySerializer.class,"acks","all","max.block.ms",5000))) {
            producer.send(new ProducerRecord<>(input.topic(),input.key(),input.value())).get(10,TimeUnit.SECONDS);
        }
        UUID event=UUID.fromString(e.path("eventId").asString());
        await().atMost(Duration.ofSeconds(15)).untilAsserted(()->assertThat(jdbc.queryForObject("SELECT count(*) FROM email_notifications WHERE event_id=?",Integer.class,event)).isEqualTo(1));
        return jdbc.queryForObject("SELECT notification_id FROM email_notifications WHERE event_id=?",UUID.class,event);
    }
    private Map<String,Object> row(UUID id){return jdbc.queryForMap("SELECT * FROM email_notifications WHERE notification_id=?",id);}
    private void due(UUID id){jdbc.update("UPDATE email_notifications SET next_attempt_at=now()-interval '1 second' WHERE notification_id=?",id);}
}
