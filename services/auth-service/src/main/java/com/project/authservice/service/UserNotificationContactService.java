package com.project.authservice.service;

import com.project.authservice.dto.response.NotificationContactResponse;
import org.springframework.security.access.prepost.PreAuthorize;

import java.util.Optional;
import java.util.UUID;

public interface UserNotificationContactService {

    @PreAuthorize("hasAuthority('SERVICE') and authentication.name == 'notification-service'")
    Optional<NotificationContactResponse> findContact(UUID userId);
}
