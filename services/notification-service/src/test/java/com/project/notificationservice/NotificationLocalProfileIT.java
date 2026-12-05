package com.project.notificationservice;

import com.project.notificationservice.config.NotificationProperties;
import com.project.notificationservice.delivery.NotificationDeliveryWorker;
import com.project.notificationservice.delivery.smtp.SmtpEmailSender;
import com.project.notificationservice.service.NotificationContactService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.WebApplicationType;
import org.springframework.boot.builder.SpringApplicationBuilder;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.web.context.support.StandardServletEnvironment;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.zip.ZipFile;

import static org.assertj.core.api.Assertions.*;

/** Real ConfigData profile selection and HTTP startup. Never reads a developer's private file. */
@Testcontainers
class NotificationLocalProfileIT {
    @Container static final PostgreSQLContainer POSTGRES=new PostgreSQLContainer("postgres:17.12-alpine3.23");
    @TempDir Path configuration;

    @ParameterizedTest @ValueSource(booleans={false,true})
    void actualHttpStartupWithAndWithoutLocalProfileKeepsNetworksDisabled(boolean local)throws Exception {
        copyPublicConfiguration();
        try(var context=start(local,true)) {
            var environment=context.getEnvironment();
            var properties=context.getBean(NotificationProperties.class);
            assertThat(properties.consumer().enabled()).isFalse();
            assertThat(properties.delivery().enabled()).isFalse();
            assertThat(properties.delivery().mode()).isEqualTo("LOCAL_MAILPIT");
            assertThat(properties.delivery().destinationId()).isEqualTo("local-mailpit");
            assertThat(environment.getProperty("notification.delivery.real-enabled",Boolean.class)).isFalse();
            assertThat(context.getBeansOfType(NotificationDeliveryWorker.class)).isEmpty();
            assertThat(context.getBeansOfType(SmtpEmailSender.class)).isEmpty();
            assertThat(context.getBeansOfType(NotificationContactService.class)).isEmpty();
            context.getBeansOfType(KafkaListenerEndpointRegistry.class).values()
                    .forEach(registry->assertThat(registry.getListenerContainers()).isEmpty());
            assertThat(environment.getProperty("spring.mail.host")).isEqualTo("127.0.0.1");
            assertThat(environment.getProperty("spring.mail.port",Integer.class)).isEqualTo(local?1025:1);
            assertThat(environment.getProperty("spring.kafka.bootstrap-servers")).isEqualTo(local?"127.0.0.1:19092":"127.0.0.1:1");
            assertThat(environment.getProperty("notification.contact.base-url")).isEqualTo(local?"http://127.0.0.1:7171":"http://127.0.0.1:1");
            assertThat(List.of(environment.getActiveProfiles()).contains("local")).isEqualTo(local);
            assertThat(environment.getProperty("spring.datasource.url")).isEqualTo(POSTGRES.getJdbcUrl());
            assertThat(context.getBean(JdbcTemplate.class).queryForObject("SELECT count(*) FROM email_notifications",Integer.class)).isZero();
            var response=HttpClient.newHttpClient().send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"
                    +environment.getRequiredProperty("local.server.port")+"/actuator/health"))
                    .timeout(Duration.ofSeconds(5)).GET().build(),HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);assertThat(response.body()).contains("UP");
        }
    }

    @ParameterizedTest @ValueSource(strings={"spring.mail.host=smtp.external.example.test",
            "spring.mail.properties.mail.smtp.auth=true","notification.delivery.mode=REAL_SMTP"})
    void localProfileCannotSilentlyEnableExternalOrRealSmtp(String override)throws Exception {
        copyPublicConfiguration();
        assertThatThrownBy(()->{try(var ignored=start(true,true,override)) { /* must fail before any mail network call */ }})
                .isInstanceOf(RuntimeException.class).hasRootCauseInstanceOf(IllegalStateException.class);
    }

    @Test void defaultProfileRequiresAnExplicitDatabaseRatherThanGuessingAWindowsDatasource()throws Exception {
        copyPublicConfiguration();
        assertThatThrownBy(()->{try(var ignored=start(false,false)) {}}).isInstanceOf(RuntimeException.class)
                .hasStackTraceContaining("Failed to determine a suitable driver class");
    }

    @Test void privateLocalFileIsAbsentFromPackagedJarWhileSafeExamplesAreAvailable()throws Exception {
        try(var files=Files.list(Path.of("target"))) {
            Path artifact=files.filter(path->path.getFileName().toString().endsWith(".jar")).findFirst().orElseThrow();
            try(var jar=new ZipFile(artifact.toFile())) {
                var names=jar.stream().map(entry->entry.getName()).toList();
                assertThat(names).noneMatch(name->name.endsWith("/application-local.properties")||name.equals("application-local.properties"));
                assertThat(names).anyMatch(name->name.endsWith("application-local.example.properties"));
                assertThat(names).anyMatch(name->name.endsWith("application-real-smtp.example.properties"));
            }
        }
    }

    private void copyPublicConfiguration()throws Exception {
        for(String name:List.of("application.properties","application-local.example.properties")) {
            try(var input=getClass().getClassLoader().getResourceAsStream(name)) {
                assertThat(input).isNotNull();
                Files.copy(input,configuration.resolve(name.equals("application.properties")?name:"application-local.properties"));
            }
        }
    }

    private ConfigurableApplicationContext start(boolean local,boolean database,String... overrides) {
        // Explicit temporary ConfigData files and a clean environment exclude private IDE files,
        // machine profiles, real credentials and user-provided network/activation environment variables.
        var environment=new StandardServletEnvironment();
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
        environment.getPropertySources().remove(StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
        List<String> arguments=new ArrayList<>(List.of("--spring.config.location="+configuration.toUri(),
                "--spring.profiles.active="+(local?"local":""),"--server.port=0","--debug=false","--logging.level.root=WARN"));
        if(database)arguments.addAll(List.of("--spring.datasource.url="+POSTGRES.getJdbcUrl(),
                "--spring.datasource.username="+POSTGRES.getUsername(),"--spring.datasource.password="+POSTGRES.getPassword()));
        for(String override:overrides)arguments.add("--"+override);
        return new SpringApplicationBuilder(NotificationServiceApplication.class).environment(environment)
                .web(WebApplicationType.SERVLET).run(arguments.toArray(String[]::new));
    }
}
