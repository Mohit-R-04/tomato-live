package com.tomato.common.security;

import com.tomato.auth.Role;

import java.util.UUID;

/**
 * Authenticated caller: the user row plus the role carried in the JWT.
 * Profile ids (customer/restaurant/rider) are resolved by the owning module.
 */
public record AuthPrincipal(UUID userId, String email, Role role) {
}
