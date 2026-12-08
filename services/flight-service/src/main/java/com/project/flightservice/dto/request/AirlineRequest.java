package com.project.flightservice.dto.request;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;
import lombok.Data;

@Data
public class AirlineRequest {
    @NotBlank @Pattern(regexp = "[A-Za-z0-9]{2,8}")
    private String code;
    @NotBlank @Size(max = 120)
    private String name;
}
