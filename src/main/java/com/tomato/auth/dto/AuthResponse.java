package com.tomato.auth.dto;

import java.util.UUID;

public record AuthResponse(
        String accessToken,
        String tokenType,
        long expiresIn,
        UserView user) {

    public record UserView(UUID id, String email, String role, UUID profileId) {
    }
}
