package com.project.bookingservice.schema;

import com.project.bookingservice.dto.request.BookingRequest;
import com.project.bookingservice.dto.request.PassengerRequest;
import com.project.bookingservice.entity.Booking;
import com.project.bookingservice.enums.BookingStatus;
import com.project.bookingservice.exception.BookingFinalizationException;
import com.project.bookingservice.mapper.BookingMapper;
import com.project.bookingservice.repository.BookingRepository;
import com.project.bookingservice.service.BookingService;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"booking.outbox.publisher.enabled=false", "spring.kafka.admin.auto-create=false",
                "spring.kafka.bootstrap-servers=127.0.0.1:1", "logging.level.com.project.bookingservice=INFO"})
class BookingAirlineSnapshotIT {
    private static final UUID USER = UUID.randomUUID();
    private static final UUID FLIGHT = UUID.randomUUID();
    private static final UUID FARE = UUID.randomUUID();
    private static final UUID AIRLINE = UUID.randomUUID();
    private static final AtomicBoolean OMIT_NAME = new AtomicBoolean();
    private static final AtomicInteger RESERVES = new AtomicInteger();
    private static final AtomicInteger RELEASES = new AtomicInteger();
    private static final HttpServer FLIGHT_FIXTURE = flightFixture();

    private static HttpServer flightFixture() {
        try {
            HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/internal/flights/", exchange -> {
                exchange.getRequestBody().readAllBytes();
                if (exchange.getRequestURI().getPath().endsWith("/release")) {
                    RELEASES.incrementAndGet(); exchange.sendResponseHeaders(204, -1);
                } else {
                    RESERVES.incrementAndGet();
                    String name = OMIT_NAME.get() ? "null" : "\"Cedar Demo Air\"";
                    String json = "{\"success\":true,\"data\":{\"flightId\":\"" + FLIGHT
                            + "\",\"fareClassId\":\"" + FARE + "\",\"flightNumber\":\"CDA101\","
                            + "\"originIata\":\"AMM\",\"destinationIata\":\"DXB\","
                            + "\"departureTime\":\"" + LocalDateTime.now(ZoneOffset.UTC).plusDays(30).withNano(0)
                            + "\",\"arrivalTime\":\"" + LocalDateTime.now(ZoneOffset.UTC).plusDays(30).plusHours(3).withNano(0)
                            + "\",\"fareClassType\":\"ECONOMY\",\"price\":150,\"currency\":\"USD\",\"availableSeats\":9,"
                            + "\"airlineId\":\"" + AIRLINE + "\",\"airlineCode\":\"CDA\",\"airlineName\":" + name + "}}";
                    byte[] bytes = json.getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    exchange.getResponseBody().write(bytes);
                }
                exchange.close();
            });
            server.start();
            return server;
        } catch (java.io.IOException ex) { throw new IllegalStateException(ex); }
    }

    @DynamicPropertySource static void isolatedDatabase(DynamicPropertyRegistry r) {
        String url = System.getProperty("foundation.booking.jdbc-url", "");
        if (!url.startsWith("jdbc:postgresql://")) throw new IllegalStateException("Explicit Booking rehearsal database required");
        URI uri = URI.create(url.substring(5));
        if (!("localhost".equals(uri.getHost()) || "127.0.0.1".equals(uri.getHost()))
                || !uri.getPath().matches("/booking_foundation_test_[a-z0-9_]+")
                || uri.getQuery() != null || uri.getUserInfo() != null) throw new IllegalStateException("Refusing non-rehearsal Booking database");
        String password = System.getenv("FOUNDATION_TEST_DB_PASSWORD");
        if (password == null || password.isBlank()) throw new IllegalStateException("Rehearsal credential required");
        r.add("spring.datasource.url", () -> url);
        r.add("spring.datasource.username", () -> System.getProperty("foundation.test.db-user", "postgres"));
        r.add("spring.datasource.password", () -> password);
        r.add("spring.flyway.baseline-on-migrate", () -> "false");
        r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
        r.add("flight-service.url", () -> "http://127.0.0.1:" + FLIGHT_FIXTURE.getAddress().getPort());
        r.add("jwt.secret", () -> "foundation-test-only-signing-secret-at-least-32-bytes-long");
    }

    @Autowired BookingService service;
    @Autowired BookingRepository repository;
    @Autowired BookingMapper mapper;
    @Autowired JdbcTemplate jdbc;
    @Autowired PlatformTransactionManager transactions;

    @BeforeEach void resetFixture() {
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).startsWith("booking_foundation_test_");
        OMIT_NAME.set(false); RESERVES.set(0); RELEASES.set(0);
    }

    @AfterAll static void stopFixture() { FLIGHT_FIXTURE.stop(0); }

    private BookingRequest request() {
        return BookingRequest.builder().flightId(FLIGHT).fareClassId(FARE).passengers(List.of(
                PassengerRequest.builder().firstName("Demo").lastName("Passenger").nationality("JO")
                        .dateOfBirth(LocalDate.of(1990,1,1)).passportNumber("DEMO-001").build())).build();
    }

    @Test void realFeignAndDatabasePersistTheTrustedSnapshot() {
        var result = service.createBooking(USER, "snapshot-" + UUID.randomUUID(), request());
        assertThat(result.created()).isTrue();
        assertThat(result.booking().getAirlineSnapshot().id()).isEqualTo(AIRLINE);
        assertThat(result.booking().getTotalAmount()).isEqualByComparingTo("150.00");
        var read = new TransactionTemplate(transactions).execute(status -> mapper.toResponse(
                repository.findById(result.booking().getId()).orElseThrow()));
        assertThat(read.getAirlineSnapshot().name()).isEqualTo("Cedar Demo Air");
        assertThat(RESERVES.get()).isOne(); assertThat(RELEASES.get()).isZero();
    }

    @Test void realDatabaseClaimIsRemovedOnlyAfterConfirmedCompensationForInvalidMetadata() {
        OMIT_NAME.set(true);
        String key = "invalid-snapshot-" + UUID.randomUUID();
        assertThatThrownBy(() -> service.createBooking(USER, key, request())).isInstanceOf(BookingFinalizationException.class);
        assertThat(repository.findByUserIdAndIdempotencyKey(USER, key)).isEmpty();
        assertThat(RESERVES.get()).isOne(); assertThat(RELEASES.get()).isOne();
    }

    @Test void v4AllowsAClaimWithoutHistoricalAirlineDataAndHibernateValidatesIt() {
        Booking claim = Booking.builder().userId(USER).flightId(FLIGHT).fareClassId(FARE)
                .status(BookingStatus.IN_PROGRESS).passengerCount(1).idempotencyKey("claim-" + UUID.randomUUID())
                .requestHash("0".repeat(64)).build();
        UUID id = repository.saveAndFlush(claim).getId();
        var read = new TransactionTemplate(transactions).execute(status -> mapper.toResponse(repository.findById(id).orElseThrow()));
        assertThat(read.getAirlineSnapshot()).isNull();
        assertThat(jdbc.queryForList("SELECT version FROM flyway_schema_history ORDER BY installed_rank", String.class))
                .containsExactly("1", "2", "3", "4");
    }
}
