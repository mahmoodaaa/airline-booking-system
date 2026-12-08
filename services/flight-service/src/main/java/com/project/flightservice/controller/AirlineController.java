package com.project.flightservice.controller;

import com.project.common.response.ApiResponse;
import com.project.flightservice.dto.request.AirlineRequest;
import com.project.flightservice.dto.request.UpdateAirlineRequest;
import com.project.flightservice.dto.response.AirlineResponse;
import com.project.flightservice.service.AirlineService;
import jakarta.validation.Valid;
import lombok.RequiredArgsConstructor;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;
import java.util.List;
import java.util.UUID;

@RestController @RequestMapping("/api/airlines") @RequiredArgsConstructor
public class AirlineController {
    private final AirlineService service;

    @GetMapping
    public ResponseEntity<ApiResponse<List<AirlineResponse>>> list() {
        return ResponseEntity.ok(ApiResponse.success(service.list()));
    }

    @PostMapping
    public ResponseEntity<ApiResponse<AirlineResponse>> create(@Valid @RequestBody AirlineRequest request) {
        return ResponseEntity.status(HttpStatus.CREATED).body(ApiResponse.success(service.create(request)));
    }

    @PutMapping("/{id}")
    public ResponseEntity<ApiResponse<AirlineResponse>> update(@PathVariable UUID id,
            @Valid @RequestBody UpdateAirlineRequest request) {
        return ResponseEntity.ok(ApiResponse.success(service.update(id, request)));
    }
}
