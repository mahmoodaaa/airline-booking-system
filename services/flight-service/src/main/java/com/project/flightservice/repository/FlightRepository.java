package com.project.flightservice.repository;

import com.project.flightservice.entity.Flight;
import org.springframework.data.jpa.repository.JpaRepository;
import org.springframework.stereotype.Repository;

import java.time.LocalDate;
import java.util.List;
import java.util.UUID;

@Repository
public interface FlightRepository extends JpaRepository<Flight, UUID> {
    List<Flight> findByOriginAirport_IataCodeAndDestinationAirport_IataCodeAndServiceDateOrderByDepartureTimeAsc(
            String origin, String destination, LocalDate serviceDate
    );
    boolean existsByAirline_IdAndFlightNumberAndServiceDate(UUID airlineId, String flightNumber, LocalDate serviceDate);
}
