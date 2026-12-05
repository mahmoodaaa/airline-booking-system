package com.project.authservice.config;

import com.project.authservice.entity.User;
import com.project.authservice.enums.UserRole;
import com.project.authservice.enums.UserStatus;
import com.project.authservice.repository.UserRepository;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.security.crypto.password.PasswordEncoder;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.*;

@ExtendWith(OutputCaptureExtension.class)
class DataInitializerTest {
    private final UserRepository users = mock(UserRepository.class);
    private final PasswordEncoder encoder = mock(PasswordEncoder.class);
    private final MockEnvironment environment = new MockEnvironment();

    @Test
    void missingBootstrapPasswordDoesNotCreateAnAdministrator() {
        new DataInitializer(users, encoder, environment).run();

        verify(users).existsByEmail("admin@example.com");
        verify(users, never()).save(any());
        verifyNoInteractions(encoder);
    }

    @Test
    void explicitlyConfiguredPasswordIsEncodedWithoutBeingLogged(CapturedOutput output) {
        String password = "public-test-bootstrap-password";
        environment.withProperty("auth.bootstrap.admin.password", password);
        when(encoder.encode(password)).thenReturn("encoded-test-value");

        new DataInitializer(users, encoder, environment).run();

        var saved = ArgumentCaptor.forClass(User.class);
        verify(users).save(saved.capture());
        assertThat(saved.getValue().getPasswordHash()).isEqualTo("encoded-test-value");
        assertThat(saved.getValue().getRole()).isEqualTo(UserRole.ADMIN);
        assertThat(saved.getValue().getStatus()).isEqualTo(UserStatus.ACTIVE);
        assertThat(output.getAll()).doesNotContain(password, "encoded-test-value");
    }

    @Test
    void existingAdministratorIsNeverReset() {
        when(users.existsByEmail("admin@example.com")).thenReturn(true);
        environment.withProperty("auth.bootstrap.admin.password", "public-test-replacement-value");

        new DataInitializer(users, encoder, environment).run();

        verify(users, never()).save(any());
        verifyNoInteractions(encoder);
    }
}
