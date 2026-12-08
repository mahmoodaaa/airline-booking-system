package com.project.flightservice.service.impl;

import com.project.common.exception.ConflictException;
import com.project.common.exception.RecordNotFoundException;
import com.project.flightservice.dto.request.AirlineRequest;
import com.project.flightservice.dto.request.UpdateAirlineRequest;
import com.project.flightservice.dto.response.AirlineResponse;
import com.project.flightservice.entity.Airline;
import com.project.flightservice.repository.AirlineRepository;
import com.project.flightservice.service.AirlineService;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import java.util.List;
import java.util.Locale;
import java.util.UUID;

@Service @RequiredArgsConstructor
public class AirlineServiceImpl implements AirlineService {
    private final AirlineRepository repository;

    @Override @Transactional
    public AirlineResponse create(AirlineRequest request) {
        String code = request.getCode().trim().toUpperCase(Locale.ROOT);
        if (repository.existsByCode(code)) throw new ConflictException("Airline code already exists");
        try {
            return AirlineResponse.from(repository.saveAndFlush(Airline.builder()
                    .code(code).name(request.getName().trim()).build()));
        } catch (DataIntegrityViolationException ex) {
            for (Throwable cause = ex; cause != null; cause = cause.getCause()) {
                if (cause instanceof org.hibernate.exception.ConstraintViolationException constraint
                        && "uk_airline_code".equals(constraint.getConstraintName())) {
                    throw new ConflictException("Airline code already exists");
                }
            }
            throw ex;
        }
    }

    @Override @Transactional(readOnly = true)
    public List<AirlineResponse> list() {
        return repository.findAll(org.springframework.data.domain.Sort.by("code")).stream()
                .map(AirlineResponse::from).toList();
    }

    @Override @Transactional
    public AirlineResponse update(UUID id, UpdateAirlineRequest request) {
        Airline airline = repository.findById(id)
                .orElseThrow(() -> new RecordNotFoundException("Airline not found"));
        airline.setName(request.getName().trim());
        airline.setStatus(request.getStatus());
        return AirlineResponse.from(repository.saveAndFlush(airline));
    }
}
