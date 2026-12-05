package com.project.notificationservice.config;

import com.project.notificationservice.delivery.NotificationDeliveryPolicy;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.boot.sql.init.dependency.DependsOnDatabaseInitialization;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.DependsOn;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

import java.util.Locale;

/** Pins real destination identity BEFORE ingestion or delivery can start. Never stores credentials. */
@Configuration(proxyBeanMethods=false)
public class NotificationDestinationConfiguration {
    @Bean
    @DependsOn("notificationFoundationSafety")
    @DependsOnDatabaseInitialization
    InitializingBean notificationDestinationSafety(JdbcTemplate jdbc,PlatformTransactionManager manager,
            NotificationDeliveryPolicy policy,Environment environment) {
        return ()->{
            if(!policy.real()) return;
            var transaction=new TransactionTemplate(manager);
            transaction.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
            transaction.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
            transaction.setTimeout(5);
            String host=environment.getRequiredProperty("spring.mail.host").toLowerCase(Locale.ROOT);
            int port=environment.getRequiredProperty("spring.mail.port",Integer.class);
            String tls=environment.getProperty("spring.mail.properties.mail.smtp.ssl.enable",Boolean.class,false)?"IMPLICIT_TLS":"STARTTLS";
            try {
                transaction.executeWithoutResult(status->{
                    jdbc.update("""
                            INSERT INTO notification_destinations(destination_id,mode,smtp_host,smtp_port,tls_mode,sender_email,email_not_before_utc)
                            VALUES (?,'REAL_SMTP',?,?,?,?,?) ON CONFLICT (destination_id) DO NOTHING
                            """,policy.destination(),host,port,tls,policy.sender(),policy.cutoff().toString());
                    Boolean matching=jdbc.queryForObject("""
                            SELECT mode='REAL_SMTP' AND smtp_host=? AND smtp_port=? AND tls_mode=? AND sender_email=?
                                AND email_not_before_utc=? FROM notification_destinations WHERE destination_id=?
                            """,Boolean.class,host,port,tls,policy.sender(),policy.cutoff().toString(),policy.destination());
                    if(!Boolean.TRUE.equals(matching)) throw new IllegalStateException("Destination binding mismatch");
                });
            } catch(RuntimeException ex) {
                throw new IllegalStateException("Real SMTP destination registration failed or binding differs; do not rebind an existing destination");
            }
        };
    }
}
