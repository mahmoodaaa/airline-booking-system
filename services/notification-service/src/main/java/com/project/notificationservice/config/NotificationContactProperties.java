package com.project.notificationservice.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

import java.net.URI;
import java.time.Duration;

/** Secret is injected separately; it must never appear in a configuration record's toString. */
@ConfigurationProperties("notification.contact")
public record NotificationContactProperties(@DefaultValue("false") boolean enabled,
                                            @DefaultValue("http://127.0.0.1:7171") URI baseUrl,
                                            @DefaultValue("5s") Duration connectTimeout,
                                            @DefaultValue("5s") Duration requestTimeout) {}
