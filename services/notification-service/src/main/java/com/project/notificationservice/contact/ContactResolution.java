package com.project.notificationservice.contact;

import java.util.UUID;

/** A lookup decision only; Phase 3 does not mutate delivery state or send email. */
public record ContactResolution(Outcome outcome, UUID userId, String email, String reasonCode) {
    public enum Outcome { AVAILABLE, SKIPPED, FAILED, RETRY }

    @Override
    public String toString() {
        return "ContactResolution[outcome=" + outcome + ", userId=" + userId + ", reasonCode=" + reasonCode + "]";
    }
}
