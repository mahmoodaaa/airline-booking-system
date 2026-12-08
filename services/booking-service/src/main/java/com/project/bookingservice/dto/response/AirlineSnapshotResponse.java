package com.project.bookingservice.dto.response;

import java.util.UUID;

public record AirlineSnapshotResponse(UUID id, String code, String name) {}
