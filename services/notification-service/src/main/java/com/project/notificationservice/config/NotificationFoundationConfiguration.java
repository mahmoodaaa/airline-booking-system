package com.project.notificationservice.config;

import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.mail.autoconfigure.MailProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.env.Environment;
import org.springframework.mail.javamail.JavaMailSenderImpl;
import com.project.notificationservice.delivery.NotificationDeliveryPolicy;

import java.util.Set;

@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties({NotificationProperties.class, NotificationContactProperties.class,
        NotificationDeliveryProperties.class, NotificationSmtpProperties.class})
public class NotificationFoundationConfiguration {

    @Bean
    NotificationDeliveryPolicy notificationDeliveryPolicy(NotificationProperties properties,NotificationSmtpProperties smtp) {
        return new NotificationDeliveryPolicy(properties,smtp);
    }

    @Bean
    InitializingBean notificationFoundationSafety(NotificationProperties properties, Environment environment,
            NotificationDeliveryProperties delivery, NotificationContactProperties contact,NotificationDeliveryPolicy policy) {
        return () -> {
            if (properties.delivery().enabled()) {
                if (!contact.enabled()) throw new IllegalStateException("Delivery requires Auth contact resolution");
            }
            requireRange(delivery.preparationLease().toMillis(), 1000, 300000, "Preparation lease");
            requireRange(delivery.sendingLease().toMillis(), 1000, 300000, "Sending lease");
            requireRange(delivery.smtpDeadline().toMillis(), 1000, 60000, "SMTP deadline");
            requireRange(delivery.retryDelay().toMillis(), 1, 3600000, "Retry delay");
            requireRange(delivery.maxRetryDelay().toMillis(), delivery.retryDelay().toMillis(), 86400000, "Maximum retry delay");
            requireRange(delivery.pollDelay().toMillis(), 100, 60000, "Poll delay");
            requireRange(delivery.maxAttempts(), 1, 100, "Maximum attempts");
            if (delivery.preparationLease().toMillis() < contact.connectTimeout().toMillis()
                    + contact.requestTimeout().toMillis() + 15000
                    || delivery.sendingLease().toMillis() < delivery.smtpDeadline().toMillis() + 10000) {
                throw new IllegalStateException("Delivery leases must cover network deadlines and database margin");
            }
            if (properties.consumer().groupId() == null || properties.consumer().groupId().isBlank()) {
                throw new IllegalStateException("Notification consumer group ID must not be blank");
            }
            long retryDelay = properties.consumer().retryDelay().toMillis();
            if (retryDelay < 1 || retryDelay > 60000) {
                throw new IllegalStateException("Notification ingestion retry delay must be between 1 and 60000 milliseconds");
            }
            policy.validateSettings();
            // Bind the SAME effective Spring Mail properties used by Boot, without network I/O.
            var effective=Binder.get(environment).bind("spring.mail",MailProperties.class).orElseGet(MailProperties::new);
            if (environment.getProperty("spring.mail.test-connection", Boolean.class, false)) {
                throw new IllegalStateException("SMTP startup connection testing must remain disabled");
            }
            if(effective.getJndiName()!=null||effective.getSsl().isEnabled()||effective.getSsl().getBundle()!=null) {
                throw new IllegalStateException("Use explicit SMTP TLS properties and the normal JVM truststore; JNDI/SSL bundles are unsupported");
            }
            var view=new JavaMailSenderImpl();
            view.setHost(effective.getHost()==null?"127.0.0.1":effective.getHost());
            view.setPort(effective.getPort()==null?1025:effective.getPort());
            view.setProtocol(effective.getProtocol());
            view.setUsername(effective.getUsername()); view.setPassword(effective.getPassword());
            for (String timeout : Set.of("connectiontimeout", "timeout", "writetimeout")) {
                view.getJavaMailProperties().setProperty("mail.smtp."+timeout,"5000");
            }
            view.getJavaMailProperties().putAll(effective.getProperties());
            policy.validateTransport(view);
        };
    }

    private static void requireRange(long value, long minimum, long maximum, String name) {
        if (value < minimum || value > maximum) throw new IllegalStateException(name + " is outside its safe range");
    }
}
