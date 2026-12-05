package com.project.authservice.service.impl;

import com.project.authservice.dto.response.NotificationContactResponse;
import com.project.authservice.enums.UserStatus;
import com.project.authservice.repository.UserRepository;
import com.project.authservice.service.UserNotificationContactService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.Optional;
import java.util.UUID;

@Service
public class UserNotificationContactServiceImpl implements UserNotificationContactService {
    private final UserRepository users;

    public UserNotificationContactServiceImpl(UserRepository users) {
        this.users = users;
    }

    @Override
    @Transactional(readOnly = true)
    public Optional<NotificationContactResponse> findContact(UUID userId) {
        return users.findById(userId).map(user -> new NotificationContactResponse(user.getId(), user.getStatus(),
                user.getStatus() == UserStatus.ACTIVE ? user.getEmail() : null));
    }
}
