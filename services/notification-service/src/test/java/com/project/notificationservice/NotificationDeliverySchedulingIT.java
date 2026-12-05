package com.project.notificationservice;

import com.project.notificationservice.delivery.NotificationDeliveryJob;
import com.project.notificationservice.delivery.NotificationDeliveryWorker;
import com.project.notificationservice.consumer.NotificationEventValidator;
import com.project.notificationservice.service.NotificationIngestionService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.wait.strategy.Wait;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;
import tools.jackson.databind.ObjectMapper;

import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.*;
import static org.awaitility.Awaitility.await;

/** Proves actual opt-in lifecycle/scheduling, not a manual invocation of the job. */
@Testcontainers
@DirtiesContext
@SpringBootTest(classes=NotificationServiceApplication.class,webEnvironment=SpringBootTest.WebEnvironment.NONE,
        properties={"notification.delivery.enabled=true","notification.contact.enabled=true","notification.delivery.poll-delay=100ms"})
class NotificationDeliverySchedulingIT {
    @Container static final PostgreSQLContainer POSTGRES=new PostgreSQLContainer("postgres:17.12-alpine3.23");
    @Container static final GenericContainer<?> MAILPIT=new GenericContainer<>("axllent/mailpit:v1.34.0")
            .withExposedPorts(1025,8025).waitingFor(Wait.forHttp("/readyz").forPort(8025));
    static HttpServer auth;
    static final AtomicInteger requests=new AtomicInteger();

    @DynamicPropertySource static void isolated(DynamicPropertyRegistry registry) throws Exception {
        auth=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        auth.createContext("/",exchange -> {
            requests.incrementAndGet();
            String id=exchange.getRequestURI().getPath().split("/")[3];
            String body="{\"success\":true,\"data\":{\"userId\":\""+id+"\",\"status\":\"ACTIVE\",\"email\":\"scheduler@example.invalid\"}}";
            byte[] bytes=body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200,bytes.length);
            try(var output=exchange.getResponseBody()){output.write(bytes);}
        }); auth.start();
        registry.add("spring.datasource.url",POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username",POSTGRES::getUsername);
        registry.add("spring.datasource.password",POSTGRES::getPassword);
        registry.add("spring.mail.host",()->"127.0.0.1");
        registry.add("spring.mail.port",()->MAILPIT.getMappedPort(1025));
        registry.add("notification.contact.base-url",()->"http://127.0.0.1:"+auth.getAddress().getPort());
        registry.add("notification.contact.jwt-secret",()->"phase4-scheduler-public-fake-signing-key-at-least-256bits");
        registry.add("spring.kafka.bootstrap-servers",()->"127.0.0.1:1");
    }
    @AfterAll static void close() { if(auth!=null) auth.stop(0); }
    @Autowired NotificationIngestionService ingestion;
    @Autowired NotificationEventValidator validator;
    @Autowired JdbcTemplate jdbc;
    @Autowired ObjectMapper mapper;
    @Autowired ApplicationContext context;

    @Test void explicitFlagStartsJobAndSendsPersistedIntentWithoutManualRun() throws Exception {
        assertThat(context.getBeansOfType(NotificationDeliveryJob.class)).hasSize(1);
        assertThat(context.getBeansOfType(NotificationDeliveryWorker.class)).hasSize(1);
        assertThat(context.containsBean("notificationDeliveryScheduler")).isTrue();
        var event=EventFixtures.event(mapper,"BookingConfirmed"); var record=EventFixtures.record(mapper,event,1);
        ingestion.ingest(record,validator.validate(record)); UUID id=UUID.fromString(event.path("eventId").asString());
        await().atMost(Duration.ofSeconds(10)).untilAsserted(()->
                assertThat(jdbc.queryForMap("SELECT status,attempt_count FROM email_notifications WHERE event_id=?",id))
                        .containsEntry("status","SENT").containsEntry("attempt_count",1));
        var request=HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+MAILPIT.getMappedPort(8025)+"/api/v1/messages"))
                .timeout(Duration.ofSeconds(5)).GET().build();
        var response=HttpClient.newHttpClient().send(request,HttpResponse.BodyHandlers.ofString());
        assertThat(mapper.readTree(response.body()).path("messages").size()).isEqualTo(1);
        assertThat(requests).hasValue(1);
    }
}
