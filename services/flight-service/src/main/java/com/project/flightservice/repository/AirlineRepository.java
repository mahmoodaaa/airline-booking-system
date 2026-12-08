package com.project.flightservice.repository;

import com.project.flightservice.entity.Airline;
import org.springframework.data.jpa.repository.JpaRepository;
import java.util.UUID;

public interface AirlineRepository extends JpaRepository<Airline, UUID> {
    boolean existsByCode(String code);
}
