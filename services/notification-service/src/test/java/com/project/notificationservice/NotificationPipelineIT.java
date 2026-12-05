package com.project.notificationservice;

import com.project.notificationservice.config.NotificationContactProperties;
import com.project.notificationservice.config.NotificationDeliveryProperties;
import com.project.notificationservice.delivery.NotificationDeliveryWorker;
import com.project.notificationservice.delivery.NotificationDeliveryPolicy;
import com.project.notificationservice.delivery.model.DeliveryClaim;
import com.project.notificationservice.delivery.model.PreparedEmail;
import com.project.notificationservice.delivery.model.SmtpResult;
import com.project.notificationservice.delivery.smtp.ControlledSmtpServer;
import com.project.notificationservice.delivery.smtp.SmtpEmailSender;
import com.project.notificationservice.delivery.store.JdbcNotificationDeliveryStore;
import com.project.notificationservice.integration.IsolatedServiceProcess;
import com.project.notificationservice.service.NotificationContactService;
import com.project.notificationservice.service.NotificationTemplateService;
import com.project.notificationservice.service.impl.NotificationContactServiceImpl;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.clients.producer.KafkaProducer;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.serialization.ByteArraySerializer;
import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.kafka.KafkaContainer;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/** Publisher-based integration from seeded real Outbox rows. NOT Booking/Stripe business E2E.
 * Real producer JVMs, real Auth HTTP/security/JPA, real Kafka/PostgreSQL/SMTP/Mailpit.
 * Delivery is deliberately invoked only AFTER committed inbox/intent assertions. */
@Testcontainers
@DirtiesContext(classMode=DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(classes=NotificationServiceApplication.class,webEnvironment=SpringBootTest.WebEnvironment.NONE,
        properties={"notification.consumer.enabled=true","notification.consumer.group-id=notification-pipeline-it",
                "notification.contact.enabled=true","notification.delivery.enabled=false","debug=false",
                "logging.level.org.apache.kafka=ERROR","logging.level.org.springframework.kafka=ERROR"})
class NotificationPipelineIT {
    private static final String SECRET="phase56-pipeline-public-test-signing-key-at-least-256bits";
    private static final UUID USER=UUID.randomUUID();
    @Container static final PostgreSQLContainer POSTGRES=new PostgreSQLContainer("postgres:17.12-alpine3.23")
            .withDatabaseName("notification_db").withUsername("test").withPassword("test");
    @Container static final KafkaContainer KAFKA=new KafkaContainer("apache/kafka:4.2.1")
            .withEnv("KAFKA_HEAP_OPTS","-Xms256m -Xmx512m")
            .withEnv("KAFKA_AUTO_CREATE_TOPICS_ENABLE","false").withEnv("KAFKA_GROUP_INITIAL_REBALANCE_DELAY_MS","0");
    @Container static final GenericContainer<?> MAILPIT=new GenericContainer<>("axllent/mailpit:v1.34.0")
            .withExposedPorts(1025,8025).waitingFor(Wait.forHttp("/readyz").forPort(8025));
    private static IsolatedServiceProcess authProcess,bookingProcess,paymentProcess;
    private static JdbcTemplate authDb,bookingDb,paymentDb;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired JdbcNotificationDeliveryStore store;
    @Autowired NotificationTemplateService templates;
    @Autowired NotificationContactService contacts;
    @Autowired NotificationDeliveryProperties settings;
    @Autowired NotificationDeliveryPolicy policy;
    @Autowired KafkaListenerEndpointRegistry registry;
    private final List<SmtpEmailSender> senders=new ArrayList<>();
    private Map<String,String> businessBefore;

    @BeforeAll static void startActualApplications() throws Exception {
        try(var admin=admin()) {
            admin.createTopics(List.of(new NewTopic("booking.events.v1",2,(short)1),new NewTopic("payment.events.v1",2,(short)1)))
                    .all().get(15,TimeUnit.SECONDS);
        }
        for(String db:List.of("auth_e2e","booking_e2e","payment_e2e")) {
            var result=POSTGRES.execInContainer("psql","-U",POSTGRES.getUsername(),"-d",POSTGRES.getDatabaseName(),"-c","CREATE DATABASE "+db);
            assertThat(result.getExitCode()).as(result.getStderr()).isZero();
        }
        authDb=database("auth_e2e"); bookingDb=database("booking_e2e"); paymentDb=database("payment_e2e");
        authProcess=process("auth-service","com.project.authservice.AuthServiceApplication","auth_e2e");
        bookingProcess=process("booking-service","com.project.bookingservice.BookingServiceApplication","booking_e2e");
        paymentProcess=process("payment-service","com.project.paymentservice.PaymentServiceApplication","payment_e2e");
        try {
            authProcess.start(); bookingProcess.start(); paymentProcess.start();
            authDb.update("""
                    INSERT INTO users(id,first_name,last_name,email,password_hash,role,status,created_at,updated_at)
                    VALUES (?,'Pipeline','Customer','pipeline@example.invalid','test-only-unused-password','CUSTOMER','ACTIVE',now(),now())
                    """,USER);
            bookingDb.update("""
                    INSERT INTO bookings(id,user_id,flight_id,fare_class_id,status,passenger_count,idempotency_key,request_hash,
                        version,created_at,updated_at,expires_at)
                    VALUES (?,?,?,?,'CONFIRMED',1,'pipeline-sentinel','sentinel',0,now(),now(),now()+interval '1 day')
                    """,UUID.randomUUID(),USER,UUID.randomUUID(),UUID.randomUUID());
            paymentDb.update("""
                    INSERT INTO payments(id,booking_id,user_id,amount,currency,status,booking_confirmation_status,refund_status,
                        version,created_at,updated_at)
                    VALUES (?,?,?,100,'USD','PENDING','NOT_STARTED','NOT_STARTED',0,now(),now())
                    """,UUID.randomUUID(),UUID.randomUUID(),USER);
        } catch(Exception|AssertionError ex) { closeApplications(); throw ex; }
    }

    @AfterAll static void closeApplications() {
        if(paymentProcess!=null) paymentProcess.close();
        if(bookingProcess!=null) bookingProcess.close();
        if(authProcess!=null) authProcess.close();
    }

    @DynamicPropertySource static void isolated(DynamicPropertyRegistry properties) {
        properties.add("spring.datasource.url",POSTGRES::getJdbcUrl);
        properties.add("spring.datasource.username",POSTGRES::getUsername);
        properties.add("spring.datasource.password",POSTGRES::getPassword);
        properties.add("spring.kafka.bootstrap-servers",KAFKA::getBootstrapServers);
        properties.add("notification.contact.base-url",()->"http://127.0.0.1:"+authProcess.port());
        properties.add("notification.contact.jwt-secret",()->SECRET);
        properties.add("spring.mail.host",()->"127.0.0.1");
        properties.add("spring.mail.port",()->MAILPIT.getMappedPort(1025));
    }

    @BeforeEach void clearOwnedFixtures() throws Exception {
        await().atMost(Duration.ofSeconds(20)).until(()->registry.getListenerContainer("notification-events").getAssignedPartitions()!=null);
        awaitOffsetsCaughtUp();
        jdbc.execute("TRUNCATE email_notifications,consumed_events,rejected_messages RESTART IDENTITY");
        bookingDb.execute("TRUNCATE outbox_events"); paymentDb.execute("TRUNCATE outbox_events");
        authDb.update("UPDATE users SET email='pipeline@example.invalid',status='ACTIVE' WHERE id=?",USER);
        mailpit("DELETE","/api/v1/messages"); businessBefore=businessState();
    }

    @AfterEach void verifyBusinessIsolation() {
        senders.forEach(SmtpEmailSender::stop);
        assertThat(businessState()).isEqualTo(businessBefore);
    }

    @ParameterizedTest
    @ValueSource(strings={"BookingConfirmed","BookingExpired","BookingCancelled","PaymentSucceeded","PaymentRefunded"})
    void actualPublisherToKafkaInboxRealAuthAndMailpitForEveryContract(String type) throws Exception {
        var event=publishOutbox(type,USER);
        var pending=awaitIntent(event);
        assertThat(pending).containsEntry("status","PENDING").containsEntry("prepared_at",null).containsEntry("recipient_email",null);
        assertThat(messages().size()).isZero();
        var persisted=jdbc.queryForMap("SELECT payload::text AS payload,event_type,occurred_at,producer,aggregate_id,topic FROM consumed_events WHERE event_id=?",id(event));
        assertThat(mapper.readTree(persisted.get("payload").toString())).isEqualTo(event.path("payload"));
        assertThat(persisted).containsEntry("event_type",type).containsEntry("producer",event.path("producer").asString())
                .containsEntry("topic",topic(event)).containsEntry("aggregate_id",UUID.fromString(event.path("aggregateId").asString()));
        assertThat(((java.sql.Timestamp)persisted.get("occurred_at")).toInstant()).isEqualTo(Instant.parse(EventFixtures.TIME));
        worker(contacts,sender(MAILPIT.getMappedPort(1025))).runOnce();
        assertSent(event);
    }

    @Test void replayAcrossTwoRealConsumerInstancesAndRestartKeepsOneLogicalEmail() throws Exception {
        var event=publishOutbox("BookingConfirmed",USER); awaitIntent(event);
        worker(contacts,sender(MAILPIT.getMappedPort(1025))).runOnce(); assertSent(event);
        try(var second=notificationInstance()) {
            await().atMost(Duration.ofSeconds(20)).until(()->second.getBean(KafkaListenerEndpointRegistry.class)
                    .getListenerContainer("notification-events").getAssignedPartitions()!=null);
            var a=CompletableFuture.runAsync(()->replay(event,0));
            var b=CompletableFuture.runAsync(()->replay(event,1));
            CompletableFuture.allOf(a,b).get(15,TimeUnit.SECONDS); awaitOffsetsCaughtUp();
        }
        registry.getListenerContainer("notification-events").stop();
        try(var restarted=notificationInstance()) {
            replay(event,0); awaitOffsetsCaughtUp();
            var restartedWorker=new NotificationDeliveryWorker(restarted.getBean(JdbcNotificationDeliveryStore.class),
                    restarted.getBean(NotificationContactService.class),restarted.getBean(NotificationTemplateService.class),sender(MAILPIT.getMappedPort(1025)),restarted.getBean(NotificationDeliveryPolicy.class));
            restartedWorker.runOnce();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM consumed_events WHERE event_id=?",Integer.class,id(event))).isEqualTo(1);
            assertThat(jdbc.queryForObject("SELECT count(*) FROM email_notifications WHERE event_id=?",Integer.class,id(event))).isEqualTo(1);
            assertThat(messages().size()).isEqualTo(1);
        } finally { registry.getListenerContainer("notification-events").start(); }
    }

    @ParameterizedTest
    @CsvSource({"SUSPENDED,pipeline@example.invalid,SKIPPED,ACCOUNT_NOT_ELIGIBLE",
            "PENDING_VERIFICATION,pipeline@example.invalid,SKIPPED,ACCOUNT_NOT_ELIGIBLE",
            "ACTIVE,invalid-email,FAILED,INVALID_EMAIL"})
    void realAuthEligibilityIsEnforcedAfterActualPaymentPublisher(String account,String email,String status,String code) throws Exception {
        authDb.update("UPDATE users SET status=?,email=? WHERE id=?",account,email,USER);
        var event=publishOutbox("PaymentRefunded",USER); awaitIntent(event);
        worker(contacts,sender(MAILPIT.getMappedPort(1025))).runOnce();
        assertThat(intent(event)).containsEntry("status",status).containsEntry("last_error_code",code);
        assertThat(messages().size()).isZero();
    }

    @Test void missingUserAndRealSignatureRejectionNeverSendAndInternalEndpointRejectsOtherService() throws Exception {
        var absent=publishOutbox("BookingCancelled",UUID.randomUUID()); awaitIntent(absent);
        worker(contacts,sender(MAILPIT.getMappedPort(1025))).runOnce();
        assertThat(intent(absent)).containsEntry("status","FAILED").containsEntry("last_error_code","USER_NOT_FOUND");
        var wrongKey=new NotificationContactServiceImpl(new NotificationContactProperties(true,authOrigin(),Duration.ofSeconds(2),Duration.ofSeconds(2)),
                mapper,"different-public-test-signing-key-at-least-256bits");
        var bad=publishOutbox("PaymentSucceeded",USER); awaitIntent(bad);
        worker(wrongKey,sender(MAILPIT.getMappedPort(1025))).runOnce();
        assertThat(intent(bad)).containsEntry("status","FAILED").containsEntry("last_error_code","AUTH_CONTACT_UNAUTHORIZED");
        String token=Jwts.builder().subject("payment-service").claim("role","SERVICE").claim("type","SERVICE")
                .expiration(Date.from(Instant.now().plusSeconds(60))).signWith(Keys.hmacShaKeyFor(SECRET.getBytes(StandardCharsets.UTF_8))).compact();
        var response=HttpClient.newHttpClient().send(HttpRequest.newBuilder(authOrigin().resolve("/internal/users/"+USER+"/notification-contact"))
                .timeout(Duration.ofSeconds(3)).header("Authorization","Bearer "+token).GET().build(),HttpResponse.BodyHandlers.discarding());
        assertThat(response.statusCode()).isEqualTo(403); assertThat(messages().size()).isZero();
    }

    @Test void realAuthOutageAndRestartPreservePublishedEventAndDurableNotification() throws Exception {
        var event=publishOutbox("PaymentSucceeded",USER); awaitIntent(event);
        authProcess.close();
        try {
            worker(contacts,sender(MAILPIT.getMappedPort(1025))).runOnce();
            assertThat(intent(event)).containsEntry("status","PENDING").containsEntry("last_error_code","AUTH_CONTACT_UNAVAILABLE");
            assertThat(messages().size()).isZero();
        } finally { authProcess.start(); }
        due(event); worker(contacts,sender(MAILPIT.getMappedPort(1025))).runOnce(); assertSent(event);
    }

    @Test void definitiveSmtpFailureThenRestartUsesOriginalAuthSnapshotAndStableMessageId() throws Exception {
        var event=publishOutbox("BookingExpired",USER); awaitIntent(event);
        try(var smtp=new ControlledSmtpServer(ControlledSmtpServer.Mode.TEMPORARY_DATA)) {
            worker(contacts,sender(smtp.port())).runOnce();
            var before=intent(event); assertThat(before).containsEntry("status","PENDING");
            authDb.update("UPDATE users SET email='changed@example.invalid' WHERE id=?",USER);
            due(event); worker(contacts,sender(MAILPIT.getMappedPort(1025))).runOnce(); assertSent(event);
            var after=intent(event);
            for(String field:List.of("recipient_email","message_id","subject","body_text","body_html","prepared_at"))
                assertThat(after.get(field)).as(field).isEqualTo(before.get(field));
            assertThat(smtp.messages).hasValue(1);
        }
    }

    @Test void uncertainSmtpAfterRealPublisherAndKafkaCanNeverBeBlindlyResent() throws Exception {
        var event=publishOutbox("PaymentRefunded",USER); awaitIntent(event);
        try(var smtp=new ControlledSmtpServer(ControlledSmtpServer.Mode.DROP_AFTER_DATA)) {
            worker(contacts,sender(smtp.port())).runOnce();
            assertThat(intent(event)).containsEntry("status","UNKNOWN");
            replay(event,0); awaitOffsetsCaughtUp();
            due(event); worker(contacts,sender(MAILPIT.getMappedPort(1025))).runOnce();
            assertThat(intent(event)).containsEntry("status","UNKNOWN");
            assertThat(smtp.messages).hasValue(1); assertThat(messages().size()).isZero();
        }
    }

    @Test void actualPublisherRetainsOutboxDuringKafkaOutageAndRecoversToMailpit() throws Exception {
        bookingProcess.close();
        KAFKA.getDockerClient().pauseContainerCmd(KAFKA.getContainerId()).exec();
        ObjectNode event;
        try {
            event=seedOutbox("BookingCancelled",USER);
            bookingProcess.start();
            await().atMost(Duration.ofSeconds(20)).untilAsserted(()->assertThat(bookingDb.queryForObject("""
                    SELECT count(*) FROM outbox_events WHERE event_id=? AND status='PENDING'
                        AND attempt_count>=1 AND last_error IS NOT NULL
                    """,Integer.class,id(event))).isEqualTo(1));
            assertThat(jdbc.queryForObject("SELECT count(*) FROM consumed_events WHERE event_id=?",Integer.class,id(event))).isZero();
            assertThat(messages().size()).isZero();
        } finally { KAFKA.getDockerClient().unpauseContainerCmd(KAFKA.getContainerId()).exec(); }
        awaitPublished(event); awaitIntent(event);
        worker(contacts,sender(MAILPIT.getMappedPort(1025))).runOnce(); assertSent(event);
    }

    @Test void notificationDatabaseFailureCannotAckOrChangeProducerBusinessState() throws Exception {
        ObjectNode event=EventFixtures.event(mapper,"PaymentSucceeded"); ((ObjectNode)event.path("payload")).put("userId",USER.toString());
        jdbc.execute("CREATE OR REPLACE FUNCTION pipeline_ingest_failure() RETURNS trigger LANGUAGE plpgsql AS $$ BEGIN RAISE EXCEPTION 'controlled isolated ingestion failure'; END $$");
        jdbc.execute("CREATE TRIGGER pipeline_ingest_failure BEFORE INSERT ON consumed_events FOR EACH ROW EXECUTE FUNCTION pipeline_ingest_failure()");
        var attempted=new java.util.concurrent.CountDownLatch(1);
        var logger=(ch.qos.logback.classic.Logger)org.slf4j.LoggerFactory.getLogger(com.project.notificationservice.consumer.NotificationEventListener.class);
        var appender=new ch.qos.logback.core.AppenderBase<ch.qos.logback.classic.spi.ILoggingEvent>() {
            @Override protected void append(ch.qos.logback.classic.spi.ILoggingEvent log) {
                if(log.getFormattedMessage().contains(id(event).toString())&&log.getFormattedMessage().contains("Notification database failure")) attempted.countDown();
            }
        };
        appender.start(); logger.addAppender(appender);
        try {
            insertOutbox(event); awaitPublished(event);
            assertThat(attempted.await(10,TimeUnit.SECONDS)).isTrue();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM consumed_events WHERE event_id=?",Integer.class,id(event))).isZero();
            assertThat(jdbc.queryForObject("SELECT count(*) FROM email_notifications WHERE event_id=?",Integer.class,id(event))).isZero();
            try(var admin=admin()) {
                var offsets=admin.listConsumerGroupOffsets("notification-pipeline-it").partitionsToOffsetAndMetadata().get(5,TimeUnit.SECONDS);
                var partitions=List.of(new TopicPartition("payment.events.v1",0),new TopicPartition("payment.events.v1",1));
                var ends=admin.listOffsets(partitions.stream().collect(java.util.stream.Collectors.toMap(p->p,p->org.apache.kafka.clients.admin.OffsetSpec.latest())))
                        .all().get(5,TimeUnit.SECONDS);
                assertThat(partitions.stream().anyMatch(p->ends.get(p).offset()>(offsets.containsKey(p)?offsets.get(p).offset():0))).isTrue();
            }
            assertThat(businessState()).isEqualTo(businessBefore);
        } finally {
            jdbc.execute("DROP TRIGGER pipeline_ingest_failure ON consumed_events"); logger.detachAppender(appender); appender.stop();
        }
        awaitIntent(event); worker(contacts,sender(MAILPIT.getMappedPort(1025))).runOnce(); assertSent(event);
    }

    private ObjectNode publishOutbox(String type,UUID user) {
        ObjectNode event=seedOutbox(type,user); awaitPublished(event); return event;
    }
    private ObjectNode seedOutbox(String type,UUID user) {
        ObjectNode event=EventFixtures.event(mapper,type); ((ObjectNode)event.path("payload")).put("userId",user.toString());
        insertOutbox(event); return event;
    }
    private void insertOutbox(ObjectNode event) {
        String type=event.path("eventType").asString(); JdbcTemplate source=type.startsWith("Booking")?bookingDb:paymentDb;
        source.update("""
                INSERT INTO outbox_events(event_id,event_type,schema_version,producer,aggregate_type,aggregate_id,
                    deduplication_key,topic,message_key,payload,occurred_at,next_attempt_at)
                VALUES (?,?,1,?,?,?, ?,?,?,?::jsonb,?,clock_timestamp())
                """,id(event),type,event.path("producer").asString(),event.path("aggregateType").asString(),
                UUID.fromString(event.path("aggregateId").asString()),"pipeline:"+id(event),topic(event),event.path("aggregateId").asString(),
                mapper.writeValueAsString(event.path("payload")),Instant.parse(EventFixtures.TIME).atOffset(ZoneOffset.UTC));
    }
    private void awaitPublished(ObjectNode event) {
        JdbcTemplate source=event.path("eventType").asString().startsWith("Booking")?bookingDb:paymentDb;
        await().atMost(Duration.ofSeconds(20)).untilAsserted(()->assertThat(source.queryForObject(
                "SELECT status FROM outbox_events WHERE event_id=?",String.class,id(event))).isEqualTo("PUBLISHED"));
    }
    private Map<String,Object> awaitIntent(ObjectNode event) {
        await().atMost(Duration.ofSeconds(20)).untilAsserted(()->assertThat(jdbc.queryForObject(
                "SELECT count(*) FROM email_notifications WHERE event_id=?",Integer.class,id(event))).isEqualTo(1));
        return intent(event);
    }
    private Map<String,Object> intent(ObjectNode event) { return jdbc.queryForMap("SELECT * FROM email_notifications WHERE event_id=?",id(event)); }
    private void due(ObjectNode event) { jdbc.update("UPDATE email_notifications SET next_attempt_at=now()-interval '1 second' WHERE event_id=?",id(event)); }
    private void assertSent(ObjectNode event) throws Exception {
        var row=intent(event); assertThat(row).containsEntry("status","SENT").containsEntry("recipient_email","pipeline@example.invalid");
        var captured=messages(); assertThat(captured.size()).isEqualTo(1);
        var message=mapper.readTree(mailpit("GET","/api/v1/message/"+captured.get(0).path("ID").asString()));
        assertThat(message.path("To").get(0).path("Address").asString()).isEqualTo(row.get("recipient_email"));
        assertThat(message.path("Subject").asString()).isEqualTo(row.get("subject"));
        assertThat(message.path("Text").asString().replace("\r\n","\n")).isEqualTo(row.get("body_text"));
        assertThat(message.path("HTML").asString()).contains(row.get("body_html").toString());
        assertThat(message.path("MessageID").asString()).isEqualTo(row.get("message_id").toString().replace("<","").replace(">",""));
        assertThat(row.get("sent_at")).isNotNull();
    }
    private NotificationDeliveryWorker worker(NotificationContactService contact,SmtpEmailSender sender) {
        NotificationContactService observed=id->{
            assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
            return contact.resolve(id);
        };
        return new NotificationDeliveryWorker(store,observed,templates,sender,policy);
    }
    private SmtpEmailSender sender(int port) {
        var mail=new JavaMailSenderImpl(); mail.setHost("127.0.0.1"); mail.setPort(port);
        for(String timeout:List.of("connectiontimeout","timeout","writetimeout")) mail.getJavaMailProperties().setProperty("mail.smtp."+timeout,"3000");
        var sender=new SmtpEmailSender(mail,settings,policy) {
            @Override public SmtpResult send(DeliveryClaim claim,PreparedEmail email) {
                assertThat(TransactionSynchronizationManager.isActualTransactionActive()).isFalse();
                assertThat(jdbc.queryForObject("SELECT status FROM email_notifications WHERE notification_id=?",String.class,claim.notificationId())).isEqualTo("SENDING");
                return super.send(claim,email);
            }
        }; senders.add(sender); return sender;
    }
    private void replay(ObjectNode event,int partition) {
        try(var producer=new KafkaProducer<byte[],byte[]>(Map.of("bootstrap.servers",KAFKA.getBootstrapServers(),
                "key.serializer",ByteArraySerializer.class,"value.serializer",ByteArraySerializer.class,"acks","all","max.block.ms",5000))) {
            producer.send(new ProducerRecord<>(topic(event),partition,EventFixtures.bytes(event.path("aggregateId").asString()),
                    EventFixtures.bytes(mapper.writeValueAsString(event)))).get(10,TimeUnit.SECONDS);
        } catch(Exception ex) { throw new IllegalStateException("Fixture-driven replay failed",ex); }
    }
    private void awaitOffsetsCaughtUp() {
        try(var admin=admin()) {
            await().atMost(Duration.ofSeconds(20)).untilAsserted(()->{
                var partitions=List.of(new TopicPartition("booking.events.v1",0),new TopicPartition("booking.events.v1",1),
                        new TopicPartition("payment.events.v1",0),new TopicPartition("payment.events.v1",1));
                var ends=admin.listOffsets(partitions.stream().collect(java.util.stream.Collectors.toMap(p->p,p->org.apache.kafka.clients.admin.OffsetSpec.latest())))
                        .all().get(5,TimeUnit.SECONDS);
                var offsets=admin.listConsumerGroupOffsets("notification-pipeline-it").partitionsToOffsetAndMetadata().get(5,TimeUnit.SECONDS);
                for(var partition:partitions) if(ends.get(partition).offset()>0) {
                    assertThat(offsets).containsKey(partition);
                    assertThat(offsets.get(partition).offset()).isEqualTo(ends.get(partition).offset());
                }
            });
        }
    }
    private ConfigurableApplicationContext notificationInstance() {
        return new SpringApplicationBuilder(NotificationServiceApplication.class).web(WebApplicationType.NONE).run(
                "--spring.datasource.url="+POSTGRES.getJdbcUrl(),"--spring.datasource.username="+POSTGRES.getUsername(),
                "--spring.datasource.password="+POSTGRES.getPassword(),"--notification.consumer.enabled=true",
                "--notification.consumer.group-id=notification-pipeline-it","--spring.kafka.bootstrap-servers="+KAFKA.getBootstrapServers(),
                "--notification.contact.enabled=true","--notification.contact.base-url="+authOrigin(),"--notification.contact.jwt-secret="+SECRET,
                "--notification.delivery.enabled=false","--spring.mail.host=127.0.0.1","--spring.mail.port="+MAILPIT.getMappedPort(1025),
                "--debug=false","--logging.level.root=WARN","--logging.level.org.apache.kafka=ERROR","--logging.level.org.springframework.kafka=ERROR");
    }
    private JsonNode messages() throws Exception { return mapper.readTree(mailpit("GET","/api/v1/messages")).path("messages"); }
    private String mailpit(String method,String path) throws Exception {
        var response=HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+MAILPIT.getMappedPort(8025)+path))
                .timeout(Duration.ofSeconds(5)).method(method,HttpRequest.BodyPublishers.noBody()).build(),HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isBetween(200,299); return response.body();
    }
    private static UUID id(ObjectNode event) { return UUID.fromString(event.path("eventId").asString()); }
    private static String topic(ObjectNode event) { return event.path("producer").asString().equals("booking-service")?"booking.events.v1":"payment.events.v1"; }
    private static URI authOrigin() { return URI.create("http://127.0.0.1:"+authProcess.port()); }
    private static AdminClient admin() { return AdminClient.create(Map.of("bootstrap.servers",KAFKA.getBootstrapServers(),
            "default.api.timeout.ms",10000,"request.timeout.ms",10000)); }
    private static String url(String name) { return "jdbc:postgresql://"+POSTGRES.getHost()+":"+POSTGRES.getMappedPort(5432)+"/"+name; }
    private static JdbcTemplate database(String name) { return new JdbcTemplate(new DriverManagerDataSource(url(name),POSTGRES.getUsername(),POSTGRES.getPassword())); }
    private Map<String,String> businessState() {
        Map<String,String> result=new TreeMap<>();
        result.put("bookings",bookingDb.queryForObject("SELECT jsonb_agg(to_jsonb(b) ORDER BY id)::text FROM bookings b",String.class));
        for(String table:List.of("payments","payment_attempts","stripe_webhook_events","payment_idempotency_records"))
            result.put(table,paymentDb.queryForObject("SELECT COALESCE(jsonb_agg(to_jsonb(p) ORDER BY id)::text,'[]') FROM "+table+" p",String.class));
        return result;
    }
    private static IsolatedServiceProcess process(String service,String main,String db) throws Exception {
        Map<String,String> settings=new HashMap<>();
        settings.put("spring.datasource.url",url(db)); settings.put("spring.datasource.username",POSTGRES.getUsername());
        settings.put("spring.datasource.password",POSTGRES.getPassword()); settings.put("jwt.secret",SECRET);
        settings.put("spring.flyway.url",url(db)); settings.put("spring.flyway.user",POSTGRES.getUsername()); settings.put("spring.flyway.password",POSTGRES.getPassword());
        settings.put("spring.flyway.baseline-on-migrate","false"); settings.put("spring.flyway.clean-disabled","true");
        settings.put("spring.jpa.hibernate.ddl-auto",db.equals("auth_e2e")?"update":"validate");
        settings.put("spring.kafka.bootstrap-servers",KAFKA.getBootstrapServers());
        settings.put("booking.outbox.publisher.enabled","true"); settings.put("payment.outbox.publisher.enabled","true");
        settings.put("booking.outbox.publisher.fixed-delay","100ms"); settings.put("payment.outbox.publisher.fixed-delay","100ms");
        settings.put("stripe.secret-key","sk_test_not_a_real_key_pipeline_fixture"); settings.put("stripe.webhook-secret","whsec_public_pipeline_fixture");
        settings.put("flight-service.url","http://127.0.0.1:1"); settings.put("booking.service.url","http://127.0.0.1:1");
        return new IsolatedServiceProcess(service,main,settings);
    }
}
