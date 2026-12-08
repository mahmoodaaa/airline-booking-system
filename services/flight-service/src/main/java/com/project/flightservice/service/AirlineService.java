package com.project.flightservice.service;

import com.project.flightservice.dto.request.AirlineRequest;
import com.project.flightservice.dto.request.UpdateAirlineRequest;
import com.project.flightservice.dto.response.AirlineResponse;
import java.util.List;
import java.util.UUID;

public interface AirlineService {
    AirlineResponse create(AirlineRequest request);
    List<AirlineResponse> list();
    AirlineResponse update(UUID id, UpdateAirlineRequest request);
}
