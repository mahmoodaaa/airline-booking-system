package com.project.flightservice.dto.response;

import com.project.flightservice.entity.Airline;
import com.project.flightservice.enums.AirlineStatus;
import java.util.UUID;

public record AirlineResponse(UUID id, String code, String name, AirlineStatus status) {
    public static AirlineResponse from(Airline airline) {
        return new AirlineResponse(airline.getId(), airline.getCode(), airline.getName(), airline.getStatus());
    }
}
