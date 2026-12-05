package com.project.authservice.dto.response;

import com.project.authservice.enums.UserStatus;

import java.util.UUID;

/** Minimal internal contact; inactive accounts never expose their email here. */
public record NotificationContactResponse(UUID userId, UserStatus status, String email) {
    @Override
    public String toString() {
        return "NotificationContactResponse[userId=" + userId + ", status=" + status + "]";
    }
}
