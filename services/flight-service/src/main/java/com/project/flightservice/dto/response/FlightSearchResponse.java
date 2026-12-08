package com.project.flightservice.dto.response;

import com.project.flightservice.enums.FlightStatus;
import lombok.AllArgsConstructor;
import lombok.Builder;
import lombok.Data;
import lombok.NoArgsConstructor;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.UUID;

@Data
@Builder
@NoArgsConstructor
@AllArgsConstructor
public class FlightSearchResponse {
    private UUID id;
    private String flightNumber;
    private AirlineResponse airline;
    private LocalDate serviceDate;
    private String departureTimezone;
    private SimpleAirportResponse origin;
    private SimpleAirportResponse destination;
    private OffsetDateTime departureTime;
    private OffsetDateTime arrivalTime;
    private FlightStatus status;
    private List<FareClassResponse> fares;
}
