package com.project.flightservice.entity;

import com.project.flightservice.enums.AirlineStatus;
import jakarta.persistence.*;
import lombok.*;

@Entity
@Table(name = "airlines", uniqueConstraints = @UniqueConstraint(name = "uk_airline_code", columnNames = "code"))
@Getter @Setter @NoArgsConstructor @AllArgsConstructor @Builder
public class Airline {
    @Id @GeneratedValue(strategy = GenerationType.UUID)
    private java.util.UUID id;

    @Column(nullable = false, length = 8, updatable = false)
    private String code;

    @Column(nullable = false, length = 120)
    private String name;

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, length = 8)
    @Builder.Default
    private AirlineStatus status = AirlineStatus.ACTIVE;
}
