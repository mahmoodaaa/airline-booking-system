package com.project.flightservice.service;

import com.project.common.exception.BadRequestException;
import com.project.common.exception.ConflictException;
import com.project.flightservice.dto.request.FareClassRequest;
import com.project.flightservice.dto.request.FlightRequest;
import com.project.flightservice.entity.*;
import com.project.flightservice.enums.*;
import com.project.flightservice.mapper.FareClassMapper;
import com.project.flightservice.mapper.FlightMapper;
import com.project.flightservice.repository.*;
import com.project.flightservice.service.impl.FlightServiceImpl;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.*;
import org.mockito.junit.jupiter.MockitoExtension;
import java.math.BigDecimal;
import java.time.*;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

@ExtendWith(MockitoExtension.class)
class FlightFoundationTest {
    @Mock FlightRepository flights;
    @Mock AirportRepository airports;
    @Mock AircraftRepository aircraft;
    @Mock FareClassRepository fares;
    @Mock AirlineRepository airlines;
    @Mock FlightMapper mapper;
    @Spy FareClassMapper fareMapper = new FareClassMapper();
    @InjectMocks FlightServiceImpl service;

    Airline airline;
    Airport origin;
    Airport destination;
    Aircraft plane;

    @BeforeEach void fixtures() {
        airline = Airline.builder().id(UUID.randomUUID()).code("CDA").name("Cedar Demo Air").build();
        origin = Airport.builder().id(UUID.randomUUID()).iataCode("AMM").timezone("Asia/Amman").build();
        destination = Airport.builder().id(UUID.randomUUID()).iataCode("DXB").timezone("Asia/Dubai").build();
        plane = Aircraft.builder().id(UUID.randomUUID()).totalCapacity(10).build();
        lenient().when(airlines.findById(airline.getId())).thenReturn(Optional.of(airline));
        lenient().when(airports.findById(origin.getId())).thenReturn(Optional.of(origin));
        lenient().when(airports.findById(destination.getId())).thenReturn(Optional.of(destination));
        lenient().when(aircraft.findById(plane.getId())).thenReturn(Optional.of(plane));
        lenient().when(flights.saveAndFlush(any())).thenAnswer(inv -> inv.getArgument(0));
    }

    private FlightRequest request(String departure) {
        OffsetDateTime time = OffsetDateTime.parse(departure);
        return FlightRequest.builder().airlineId(airline.getId()).flightNumber(" different-101 ")
                .originAirportId(origin.getId()).destinationAirportId(destination.getId()).aircraftId(plane.getId())
                .departureTime(time).arrivalTime(time.plusHours(3))
                .fares(List.of(FareClassRequest.builder().classType(FareClassType.ECONOMY)
                        .price(new BigDecimal("150.00")).currency(Currency.USD).totalSeats(10).build())).build();
    }

    @Test void storesUtcButUsesDepartureAirportDateAndDoesNotInferAirlineFromNumber() {
        service.createFlight(request("2027-01-10T22:30:00Z"));
        ArgumentCaptor<Flight> saved = ArgumentCaptor.forClass(Flight.class);
        verify(flights).saveAndFlush(saved.capture());
        Flight f = saved.getValue();
        assertThat(f.getDepartureTime()).isEqualTo(LocalDateTime.parse("2027-01-10T22:30:00"));
        assertThat(f.getServiceDate()).isEqualTo(LocalDate.of(2027, 1, 11));
        assertThat(f.getDepartureTimezone()).isEqualTo("Asia/Amman");
        assertThat(f.getFlightNumber()).isEqualTo("DIFFERENT-101");
        assertThat(f.getAirline().getId()).isEqualTo(airline.getId());
    }

    @Test void equivalentOffsetsProduceTheSameUtcInstantAndServiceDate() {
        service.createFlight(request("2027-01-11T01:30:00+03:00"));
        ArgumentCaptor<Flight> saved = ArgumentCaptor.forClass(Flight.class);
        verify(flights).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getDepartureTime()).isEqualTo(LocalDateTime.parse("2027-01-10T22:30:00"));
        assertThat(saved.getValue().getServiceDate()).isEqualTo(LocalDate.of(2027, 1, 11));
    }

    @Test void summerTimezoneRulesAreUsedInsteadOfTheCurrentOffset() {
        origin.setTimezone("Europe/London");
        service.createFlight(request("2027-06-20T23:30:00Z"));
        ArgumentCaptor<Flight> saved = ArgumentCaptor.forClass(Flight.class);
        verify(flights).saveAndFlush(saved.capture());
        assertThat(saved.getValue().getServiceDate()).isEqualTo(LocalDate.of(2027, 6, 21));
    }

    @Test void invalidTimezoneFailsBeforeAnyWrite() {
        origin.setTimezone("string");
        assertThatThrownBy(() -> service.createFlight(request("2027-01-10T10:00:00Z")))
                .isInstanceOf(BadRequestException.class);
        verify(flights, never()).saveAndFlush(any());
    }

    @Test void inactiveAirlineCannotScheduleNewFlights() {
        airline.setStatus(AirlineStatus.INACTIVE);
        assertThatThrownBy(() -> service.createFlight(request("2027-01-10T10:00:00Z")))
                .isInstanceOf(BadRequestException.class);
        verify(flights, never()).saveAndFlush(any());
    }

    @Test void duplicateCheckIncludesAirlineAndLocalDate() {
        when(flights.existsByAirline_IdAndFlightNumberAndServiceDate(
                airline.getId(), "DIFFERENT-101", LocalDate.of(2027, 1, 11))).thenReturn(true);
        assertThatThrownBy(() -> service.createFlight(request("2027-01-10T22:30:00Z")))
                .isInstanceOf(ConflictException.class);
        verify(flights, never()).saveAndFlush(any());
    }

    @Test void cannotAllocateMoreInventoryThanAircraftCapacity() {
        plane.setTotalCapacity(9);
        assertThatThrownBy(() -> service.createFlight(request("2027-01-10T10:00:00Z")))
                .isInstanceOf(BadRequestException.class);
        verify(flights, never()).saveAndFlush(any());
    }

    @Test void arrivalMustBeAfterDepartureAsAnInstant() {
        try (var validator = jakarta.validation.Validation.buildDefaultValidatorFactory()) {
            FlightRequest request = request("2027-01-10T10:00:00Z");
            request.setArrivalTime(request.getDepartureTime().minusMinutes(1));
            assertThat(validator.getValidator().validate(request)).anyMatch(v ->
                    v.getMessage().equals("Arrival time must be after departure time"));
        }
    }
}
