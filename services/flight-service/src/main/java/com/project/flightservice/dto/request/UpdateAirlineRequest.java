package com.project.flightservice.dto.request;

import com.project.flightservice.enums.AirlineStatus;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class UpdateAirlineRequest {
    @NotBlank @Size(max = 120)
    private String name;
    @NotNull
    private AirlineStatus status;
}
