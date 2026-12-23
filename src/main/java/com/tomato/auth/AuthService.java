package com.tomato.auth;

import com.tomato.auth.dto.AuthResponse;
import com.tomato.auth.dto.LoginRequest;
import com.tomato.auth.dto.RegisterRequest;
import com.tomato.common.exception.ApiException;
import com.tomato.customer.CustomerService;
import com.tomato.restaurant.RestaurantService;
import com.tomato.rider.RiderService;
import org.springframework.http.HttpStatus;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.UUID;

@Service
public class AuthService {

    private final UserRepository userRepository;
    private final PasswordEncoder passwordEncoder;
    private final JwtService jwtService;
    private final CustomerService customerService;
    private final RestaurantService restaurantService;
    private final RiderService riderService;

    public AuthService(UserRepository userRepository, PasswordEncoder passwordEncoder, JwtService jwtService,
                       CustomerService customerService, RestaurantService restaurantService, RiderService riderService) {
        this.userRepository = userRepository;
        this.passwordEncoder = passwordEncoder;
        this.jwtService = jwtService;
        this.customerService = customerService;
        this.restaurantService = restaurantService;
        this.riderService = riderService;
    }

    @Transactional
    public AuthResponse register(RegisterRequest request) {
        if (request.role() == Role.ADMIN) {
            throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Administrators cannot self-register");
        }
        String email = request.email().trim().toLowerCase();
        if (userRepository.existsByEmailIgnoreCase(email)) {
            throw ApiException.conflict("EMAIL_TAKEN", "An account with this email already exists");
        }

        User user = new User();
        user.setId(UUID.randomUUID());
        user.setEmail(email);
        user.setPasswordHash(passwordEncoder.encode(request.password()));
        user.setRole(request.role());
        user.setEnabled(true);
        userRepository.save(user);

        UUID profileId = switch (request.role()) {
            case CUSTOMER -> customerService.createProfile(user.getId(),
                    request.name() == null || request.name().isBlank() ? "Customer" : request.name(),
                    request.phone()).getId();
            case RESTAURANT -> {
                if (request.restaurantName() == null || request.restaurantName().isBlank()) {
                    throw ApiException.badRequest("VALIDATION_ERROR", "restaurant_name is required for restaurant accounts");
                }
                if (request.lat() == null || request.lng() == null) {
                    throw ApiException.badRequest("VALIDATION_ERROR", "lat and lng are required for restaurant accounts");
                }
                yield restaurantService.createProfile(user.getId(), request.restaurantName(), request.address(),
                        request.lat(), request.lng()).getId();
            }
            case RIDER -> riderService.createProfile(user.getId(),
                    request.name() == null || request.name().isBlank() ? "Rider" : request.name(),
                    request.phone(), request.capacity() == null ? 1 : request.capacity()).getId();
            case ADMIN -> throw new ApiException(HttpStatus.FORBIDDEN, "FORBIDDEN", "Administrators cannot self-register");
        };

        return issue(user, profileId);
    }

    @Transactional(readOnly = true)
    public AuthResponse login(LoginRequest request) {
        User user = userRepository.findByEmailIgnoreCase(request.email().trim())
                .orElseThrow(() -> new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid email or password"));
        if (!user.isEnabled() || !passwordEncoder.matches(request.password(), user.getPasswordHash())) {
            throw new ApiException(HttpStatus.UNAUTHORIZED, "INVALID_CREDENTIALS", "Invalid email or password");
        }
        return issue(user, profileIdOf(user));
    }

    @Transactional(readOnly = true)
    public AuthResponse.UserView me(UUID userId) {
        User user = userRepository.findById(userId)
                .orElseThrow(() -> ApiException.notFound("USER_NOT_FOUND", "User no longer exists"));
        return new AuthResponse.UserView(user.getId(), user.getEmail(), user.getRole().name(), profileIdOf(user));
    }

    private UUID profileIdOf(User user) {
        return switch (user.getRole()) {
            case CUSTOMER -> customerService.findByUserId(user.getId()).map(c -> c.getId()).orElse(null);
            case RESTAURANT -> restaurantService.findByUserId(user.getId()).map(r -> r.getId()).orElse(null);
            case RIDER -> riderService.findByUserId(user.getId()).map(r -> r.getId()).orElse(null);
            case ADMIN -> null;
        };
    }

    private AuthResponse issue(User user, UUID profileId) {
        String token = jwtService.generate(user.getId(), user.getEmail(), user.getRole());
        return new AuthResponse(token, "Bearer", jwtService.ttlSeconds(),
                new AuthResponse.UserView(user.getId(), user.getEmail(), user.getRole().name(), profileId));
    }
}
