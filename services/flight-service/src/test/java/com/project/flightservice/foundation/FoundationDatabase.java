package com.project.flightservice.foundation;

import org.springframework.jdbc.datasource.DriverManagerDataSource;
import java.net.URI;

/** Explicit disposable test databases only; never falls back to application datasource settings. */
final class FoundationDatabase {
    private FoundationDatabase() {}

    static String url(String service) {
        String value = System.getProperty("foundation." + service + ".jdbc-url", "");
        if (!value.startsWith("jdbc:postgresql://")) throw new IllegalStateException("Explicit rehearsal JDBC URL required for " + service);
        URI uri = URI.create(value.substring(5));
        if (!("localhost".equals(uri.getHost()) || "127.0.0.1".equals(uri.getHost()))
                || uri.getUserInfo() != null || uri.getQuery() != null
                || !uri.getPath().matches("/" + service + "_foundation_test_[a-z0-9_]+")) {
            throw new IllegalStateException("Refusing non-rehearsal database for " + service);
        }
        return value;
    }

    static String username() { return System.getProperty("foundation.test.db-user", "postgres"); }

    static String password() {
        String password = System.getenv("FOUNDATION_TEST_DB_PASSWORD");
        if (password == null || password.isBlank()) throw new IllegalStateException("Test database credential must be supplied through the environment");
        return password;
    }

    static DriverManagerDataSource dataSource(String service) {
        return new DriverManagerDataSource(url(service), username(), password());
    }
}
