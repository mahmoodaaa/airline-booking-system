package com.project.bookingservice.mapper;

import com.project.bookingservice.client.dto.SeatReservationResult;
import com.project.bookingservice.entity.Booking;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.ObjectMapper;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;

class AirlineSnapshotContractTest {
    @Test void internalReservationJsonCarriesAirlineIdentityWithoutChangingUtcLocalTimes() {
        String id = "55555555-5555-5555-5555-555555555555";
        SeatReservationResult result = new ObjectMapper().readValue("""
                {"flightId":"22222222-2222-2222-2222-222222222222",
                 "fareClassId":"33333333-3333-3333-3333-333333333333",
                 "flightNumber":"CDA101","departureTime":"2027-01-10T22:30:00",
                 "arrivalTime":"2027-01-11T01:00:00","price":150,"currency":"USD","availableSeats":9,
                 "fareClassType":"ECONOMY","originIata":"AMM","destinationIata":"DXB",
                 "airlineId":"55555555-5555-5555-5555-555555555555",
                 "airlineCode":"CDA","airlineName":"Cedar Demo Air"}
                """, SeatReservationResult.class);
        assertThat(result.getAirlineId()).isEqualTo(UUID.fromString(id));
        assertThat(result.getAirlineCode()).isEqualTo("CDA");
        assertThat(result.getAirlineName()).isEqualTo("Cedar Demo Air");
        assertThat(result.getDepartureTime().toString()).isEqualTo("2027-01-10T22:30");
    }

    @Test void bookingReadUsesItsPersistedSnapshotAndAllowsMissingHistoricalMetadata() {
        Booking booking = Booking.builder().id(UUID.randomUUID()).flightNumber("CDA101").build();
        BookingMapper mapper = new BookingMapper();
        assertThat(mapper.toResponse(booking).getAirlineSnapshot()).isNull();
        booking.setAirlineIdSnapshot(UUID.randomUUID());
        booking.setAirlineCodeSnapshot("CDA");
        booking.setAirlineNameSnapshot("Original Demo Air");
        var first = mapper.toResponse(booking);
        booking.setAirlineNameSnapshot("Changed test entity");
        assertThat(first.getAirlineSnapshot().name()).isEqualTo("Original Demo Air");
    }
}
