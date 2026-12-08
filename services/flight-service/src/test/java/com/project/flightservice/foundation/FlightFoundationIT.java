package com.project.flightservice.foundation;

import com.project.common.exception.ConflictException;
import com.project.flightservice.dto.request.*;
import com.project.flightservice.dto.response.*;
import com.project.flightservice.entity.*;
import com.project.flightservice.enums.*;
import com.project.flightservice.repository.*;
import com.project.flightservice.service.*;
import io.jsonwebtoken.Jwts;
import io.jsonwebtoken.security.Keys;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import java.math.BigDecimal;
import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.Date;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import static org.assertj.core.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {"spring.jpa.open-in-view=false", "spring.jpa.show-sql=false", "logging.level.com.project.flightservice=INFO"})
class FlightFoundationIT {
    private static final String JWT = "foundation-test-only-signing-secret-at-least-32-bytes-long";

    @DynamicPropertySource static void isolatedDatabase(DynamicPropertyRegistry r) {
        r.add("spring.datasource.url", () -> FoundationDatabase.url("flight"));
        r.add("spring.datasource.username", FoundationDatabase::username);
        r.add("spring.datasource.password", FoundationDatabase::password);
        r.add("jwt.secret", () -> JWT);
        r.add("spring.flyway.baseline-on-migrate", () -> "false");
        r.add("spring.jpa.hibernate.ddl-auto", () -> "validate");
    }

    @Autowired JdbcTemplate jdbc;
    @Autowired AirlineRepository airlines;
    @Autowired AirportRepository airports;
    @Autowired AircraftRepository aircraft;
    @Autowired FlightRepository flights;
    @Autowired FareClassRepository fares;
    @Autowired FlightService flightService;
    @Autowired AirlineService airlineService;
    @LocalServerPort int port;
    Airline airline;
    Airport origin;
    Airport destination;
    Aircraft plane;

    @BeforeEach void fixturesInTheExplicitlyGuardedTestDatabaseOnly() {
        assertThat(jdbc.queryForObject("SELECT current_database()", String.class)).startsWith("flight_foundation_test_");
        jdbc.execute("TRUNCATE fare_classes, flights, aircraft, airports, airlines");
        airline = airlines.saveAndFlush(Airline.builder().code("CDA").name("Cedar Demo Air").build());
        origin = airport("AMM", "Asia/Amman");
        destination = airport("DXB", "Asia/Dubai");
        plane = aircraft.saveAndFlush(Aircraft.builder().registrationNumber("DEMO-01").manufacturer("Demo")
                .model("A320").totalCapacity(10).build());
    }

    private Airport airport(String code, String zone) {
        UUID id = UUID.randomUUID();
        jdbc.update("INSERT INTO airports(id,iata_code,name,city,country,timezone,status,created_at,updated_at) "
                + "VALUES (?,?,?,?,?,?,'ACTIVE',timezone('UTC',now()),timezone('UTC',now()))", id, code, code, code, "Demo", zone);
        return airports.findById(id).orElseThrow();
    }

    private FlightRequest request(String number, OffsetDateTime departure, int count) {
        return FlightRequest.builder().airlineId(airline.getId()).flightNumber(number)
                .originAirportId(origin.getId()).destinationAirportId(destination.getId()).aircraftId(plane.getId())
                .departureTime(departure).arrivalTime(departure.plusHours(3))
                .fares(List.of(FareClassRequest.builder().classType(FareClassType.ECONOMY)
                        .price(new BigDecimal("150.00")).currency(Currency.USD).totalSeats(count).build())).build();
    }

    private OffsetDateTime future() { return OffsetDateTime.now(ZoneOffset.UTC).plusDays(30).withNano(0); }

    @Test void freshV1AndHibernateValidationAgree() {
        assertThat(jdbc.queryForList("SELECT version FROM flyway_schema_history ORDER BY installed_rank", String.class)).containsExactly("1");
        assertThat(jdbc.queryForObject("SELECT type FROM flyway_schema_history", String.class)).isEqualTo("SQL");
        assertThat(jdbc.queryForObject("SELECT pg_get_constraintdef(oid) FROM pg_constraint WHERE conname='uk_flight_airline_number_service_date'", String.class))
                .contains("airline_id, flight_number, service_date");
        assertThat(jdbc.queryForObject("SELECT count(*) FROM pg_indexes WHERE indexname='idx_flight_search'", Integer.class)).isOne();
    }

    @Test void seedCreatesFutureFlightsWithConsistentInventoryAndRefusesToOverwrite() throws Exception {
        jdbc.execute("TRUNCATE fare_classes, flights, aircraft, airports, airlines");
        java.nio.file.Path root = java.nio.file.Path.of(System.getProperty("foundation.repository-root", "../..")).toAbsolutePath().normalize();
        String sql = java.nio.file.Files.readString(root.resolve("infra/dev/seed-multi-airline.sql"));
        try (var connection = FoundationDatabase.dataSource("flight").getConnection(); var statement = connection.createStatement()) {
            statement.execute(sql);
        }
        assertThat(airlines.count()).isEqualTo(2);
        assertThat(airports.count()).isEqualTo(2);
        assertThat(aircraft.count()).isEqualTo(2);
        assertThat(flights.count()).isEqualTo(6);
        assertThat(fares.count()).isEqualTo(12);
        assertThat(jdbc.queryForObject("SELECT count(*) FROM flights WHERE departure_time <= timezone('UTC',now())", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM fare_classes WHERE available_seats<>total_seats", Integer.class)).isZero();
        assertThat(jdbc.queryForObject("SELECT count(*) FROM flights WHERE service_date<>((departure_time AT TIME ZONE 'UTC') AT TIME ZONE departure_timezone)::date", Integer.class)).isZero();
        assertThatThrownBy(() -> {
            try (var connection = FoundationDatabase.dataSource("flight").getConnection(); var statement = connection.createStatement()) {
                statement.execute(sql);
            }
        }).isInstanceOf(java.sql.SQLException.class).hasMessageContaining("empty master and flight tables");
        assertThat(flights.count()).isEqualTo(6);
    }

    @Test void searchUsesLocalServiceDateAndPublicTimesHaveUtcOffsets() {
        OffsetDateTime departure = future().withHour(22).withMinute(30).withSecond(0);
        FlightResponse response = flightService.createFlight(request("OTHER-101", departure, 3));
        LocalDate localDate = departure.atZoneSameInstant(ZoneId.of("Asia/Amman")).toLocalDate();
        assertThat(response.getServiceDate()).isEqualTo(localDate).isEqualTo(departure.toLocalDate().plusDays(1));
        assertThat(response.getDepartureTime().getOffset()).isEqualTo(ZoneOffset.UTC);
        assertThat(response.getAirline().code()).isEqualTo("CDA");
        assertThat(flightService.searchFlights("amm", "dxb", localDate)).hasSize(1);
        assertThat(flightService.searchFlights("AMM", "DXB", localDate.minusDays(1))).isEmpty();
    }

    @Test void numberCanRepeatOnAnotherDayOrAirlineButCancellationDoesNotFreeItsIdentity() {
        OffsetDateTime departure = future();
        FlightResponse first = flightService.createFlight(request("CDA101", departure, 3));
        flightService.createFlight(request("CDA101", departure.plusDays(1), 3));
        Airline other = airlines.saveAndFlush(Airline.builder().code("DDW").name("Dune Demo Wings").build());
        FlightRequest otherRequest = request("CDA101", departure, 3);
        otherRequest.setAirlineId(other.getId());
        flightService.createFlight(otherRequest);
        UpdateFlightStatusRequest status = new UpdateFlightStatusRequest();
        status.setStatus(FlightStatus.CANCELLED);
        flightService.updateFlightStatus(first.getId(), status);
        assertThatThrownBy(() -> flightService.createFlight(request("CDA101", departure, 3))).isInstanceOf(ConflictException.class);
        assertThat(flights.count()).isEqualTo(3);
    }

    @Test void databaseUniquenessProtectsConcurrentInsertsEvenWithoutJavaPrecheck() throws Exception {
        OffsetDateTime departure = future();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Callable<Boolean> insert = () -> {
            start.await();
            try {
                jdbc.update("INSERT INTO flights(id,airline_id,flight_number,service_date,departure_timezone,origin_airport_id,destination_airport_id,aircraft_id,departure_time,arrival_time,status,created_at,updated_at) "
                        + "VALUES (?,?,'RACE-101',?,'Asia/Amman',?,?,?,?,?,'SCHEDULED',timezone('UTC',now()),timezone('UTC',now()))",
                        UUID.randomUUID(), airline.getId(), departure.atZoneSameInstant(ZoneId.of("Asia/Amman")).toLocalDate(),
                        origin.getId(), destination.getId(), plane.getId(), departure.toLocalDateTime(), departure.plusHours(3).toLocalDateTime());
                return true;
            } catch (org.springframework.dao.DataIntegrityViolationException ex) { return false; }
        };
        try {
            Future<Boolean> a = pool.submit(insert), b = pool.submit(insert);
            start.countDown();
            assertThat(List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS))).containsExactlyInAnyOrder(true, false);
            assertThat(flights.count()).isOne();
        } finally { pool.shutdownNow(); }
    }

    @Test void concurrentReservationCannotSellTheLastSeatTwice() throws Exception {
        FlightResponse flight = flightService.createFlight(request("LAST-1", future(), 1));
        UUID fare = flight.getFares().get(0).getId();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(2);
        Callable<Boolean> reserve = () -> {
            start.await();
            try {
                SeatReservationResponse result = flightService.reserveSeats(flight.getId(), fare, 1);
                assertThat(result.getAirlineId()).isEqualTo(airline.getId());
                assertThat(result.getAirlineName()).isEqualTo("Cedar Demo Air");
                return true;
            } catch (ConflictException | org.springframework.dao.OptimisticLockingFailureException ex) { return false; }
        };
        try {
            Future<Boolean> a = pool.submit(reserve), b = pool.submit(reserve);
            start.countDown();
            assertThat(List.of(a.get(15, TimeUnit.SECONDS), b.get(15, TimeUnit.SECONDS))).containsExactlyInAnyOrder(true, false);
            assertThat(fares.findById(fare).orElseThrow().getAvailableSeats()).isZero();
        } finally { pool.shutdownNow(); }
    }

    @Test void airlineRenameDoesNotMutateAReservationSnapshotAndInactiveAirlineKeepsExistingFlights() {
        FlightResponse flight = flightService.createFlight(request("CDA101", future(), 3));
        UUID fare = flight.getFares().get(0).getId();
        SeatReservationResponse oldSnapshot = flightService.reserveSeats(flight.getId(), fare, 1);
        UpdateAirlineRequest update = new UpdateAirlineRequest();
        update.setName("Renamed Demo Air"); update.setStatus(AirlineStatus.INACTIVE);
        airlineService.update(airline.getId(), update);
        SeatReservationResponse current = flightService.reserveSeats(flight.getId(), fare, 1);
        assertThat(oldSnapshot.getAirlineName()).isEqualTo("Cedar Demo Air");
        assertThat(current.getAirlineName()).isEqualTo("Renamed Demo Air");
        flightService.releaseSeats(flight.getId(), fare, 2);
        assertThatThrownBy(() -> flightService.releaseSeats(flight.getId(), fare, 1)).isInstanceOf(ConflictException.class);
        assertThat(fares.findById(fare).orElseThrow().getAvailableSeats()).isEqualTo(3);
    }

    @Test void airlineAdministrationIsProtectedAndSearchIsPublic() throws Exception {
        assertThat(get("/api/airlines", null).statusCode()).isEqualTo(401);
        assertThat(get("/api/airlines", token("CUSTOMER", UUID.randomUUID().toString())).statusCode()).isEqualTo(403);
        assertThat(get("/api/airlines", token("ADMIN", UUID.randomUUID().toString())).statusCode()).isEqualTo(200);
        assertThat(get("/api/flights/search?origin=AMM&destination=DXB&date=" + future().toLocalDate(), null).statusCode()).isEqualTo(200);
    }

    @Test void publicCreationRejectsOffsetlessTimesBeforeWritingAFlight() throws Exception {
        String body = """
                {"airlineId":"%s","flightNumber":"CDA101","originAirportId":"%s",
                 "destinationAirportId":"%s","aircraftId":"%s",
                 "departureTime":"2027-01-10T10:00:00","arrivalTime":"2027-01-10T13:00:00",
                 "fares":[{"classType":"ECONOMY","price":150,"currency":"USD","totalSeats":2}]}
                """.formatted(airline.getId(), origin.getId(), destination.getId(), plane.getId());
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/flights"))
                .header("Authorization", "Bearer " + token("ADMIN", UUID.randomUUID().toString()))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build();
        var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(400);
        assertThat(flights.count()).isZero();
    }

    @Test void internalReserveReturnsTrustedAirlineMetadataOverHttp() throws Exception {
        FlightResponse flight = flightService.createFlight(request("CDA101", future(), 2));
        String path = "/internal/flights/" + flight.getId() + "/fare-classes/" + flight.getFares().get(0).getId() + "/reserve";
        HttpRequest request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                .header("Authorization", "Bearer " + token("SERVICE", "booking-service"))
                .header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString("{\"count\":1}")).build();
        HttpResponse<String> response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
        assertThat(response.statusCode()).isEqualTo(200);
        assertThat(response.body()).contains("\"airlineId\":\"" + airline.getId() + "\"", "\"airlineCode\":\"CDA\"", "\"airlineName\":\"Cedar Demo Air\"");
    }

    private HttpResponse<String> get(String path, String token) throws Exception {
        HttpRequest.Builder request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path));
        if (token != null) request.header("Authorization", "Bearer " + token);
        return HttpClient.newHttpClient().send(request.GET().build(), HttpResponse.BodyHandlers.ofString());
    }

    private String token(String role, String subject) {
        return Jwts.builder().subject(subject).claim("role", role).claim("type", role)
                .expiration(Date.from(Instant.now().plusSeconds(120)))
                .signWith(Keys.hmacShaKeyFor(JWT.getBytes(StandardCharsets.UTF_8))).compact();
    }
}
