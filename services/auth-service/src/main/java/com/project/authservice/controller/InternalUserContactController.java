package com.project.authservice.controller;

import com.project.authservice.dto.response.NotificationContactResponse;
import com.project.authservice.service.UserNotificationContactService;
import com.project.common.response.ApiResponse;
import io.swagger.v3.oas.annotations.Hidden;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.UUID;

@Hidden
@RestController
@RequestMapping("/internal/users")
public class InternalUserContactController {
    private final UserNotificationContactService contacts;

    public InternalUserContactController(UserNotificationContactService contacts) {
        this.contacts = contacts;
    }

    @GetMapping("/{userId}/notification-contact")
    public ResponseEntity<ApiResponse<NotificationContactResponse>> contact(@PathVariable UUID userId) {
        return contacts.findContact(userId)
                .map(contact -> ResponseEntity.ok(ApiResponse.success(contact)))
                .orElseGet(() -> ResponseEntity.status(HttpStatus.NOT_FOUND)
                        .body(ApiResponse.failure(HttpStatus.NOT_FOUND, "User not found")));
    }
}
