package com.project.notificationservice.service;

import com.project.notificationservice.contact.ContactResolution;

import java.util.UUID;

public interface NotificationContactService {
    /** One bounded authenticated GET outside any DB transaction; no automatic HTTP retries. */
    ContactResolution resolve(UUID userId);
}
