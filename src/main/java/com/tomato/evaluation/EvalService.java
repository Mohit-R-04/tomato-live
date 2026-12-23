package com.tomato.evaluation;

import com.tomato.auth.JwtService;
import com.tomato.auth.Role;
import com.tomato.auth.User;
import com.tomato.auth.UserRepository;
import com.tomato.customer.CustomerService;
import com.tomato.restaurant.RestaurantService;
import com.tomato.rider.Rider;
import com.tomato.rider.RiderService;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Seeds real, persisted actors (users + profiles + live rider pings) and hands back JWTs
 * so an automated evaluator can drive the system as 100 riders / N customers. Enabled only
 * when EVAL_MODE=true.
 */
@Service
public class EvalService {

    private static final String EVAL_PASSWORD = "EvalPass123!";
    private static final double JITTER_DEGREES = 0.02; // roughly a 2 km box around `near`

    private final UserRepository userRepository;
    private final CustomerService customerService;
    private final RestaurantService restaurantService;
    private final RiderService riderService;
    private final JwtService jwtService;
    private final PasswordEncoder passwordEncoder;

    public EvalService(UserRepository userRepository, CustomerService customerService, RestaurantService restaurantService,
                       RiderService riderService, JwtService jwtService, PasswordEncoder passwordEncoder) {
        this.userRepository = userRepository;
        this.customerService = customerService;
        this.restaurantService = restaurantService;
        this.riderService = riderService;
        this.jwtService = jwtService;
        this.passwordEncoder = passwordEncoder;
    }

    public record RiderActor(String id, String token, int capacity) {
    }

    public record Actor(String id, String token) {
    }

    public record EvalActorsResponse(List<RiderActor> riders, List<Actor> restaurants, List<Actor> customers) {
    }

    @Transactional
    public EvalActorsResponse createActors(EvalActorsRequest request) {
        int riderCount = request.riders() == null ? 0 : request.riders();
        int restaurantCount = request.restaurants() == null ? 0 : request.restaurants();
        int customerCount = request.customers() == null ? 0 : request.customers();
        int capacity = request.riderCapacity() == null ? 1 : request.riderCapacity();
        double nearLat = request.near() == null || request.near().lat() == null ? 13.0827 : request.near().lat();
        double nearLng = request.near() == null || request.near().lng() == null ? 80.2707 : request.near().lng();

        // One BCrypt hash reused for all seeded accounts keeps seeding fast; these are eval-only accounts.
        String sharedHash = passwordEncoder.encode(EVAL_PASSWORD);
        String batch = UUID.randomUUID().toString().substring(0, 8);
        OffsetDateTime now = OffsetDateTime.now(ZoneOffset.UTC);

        List<User> users = new ArrayList<>(riderCount + restaurantCount + customerCount);
        for (int i = 0; i < riderCount; i++) {
            users.add(buildUser("eval-rider-" + batch + "-" + i + "@eval.tomato.local", sharedHash, Role.RIDER));
        }
        for (int i = 0; i < restaurantCount; i++) {
            users.add(buildUser("eval-restaurant-" + batch + "-" + i + "@eval.tomato.local", sharedHash, Role.RESTAURANT));
        }
        for (int i = 0; i < customerCount; i++) {
            users.add(buildUser("eval-customer-" + batch + "-" + i + "@eval.tomato.local", sharedHash, Role.CUSTOMER));
        }
        userRepository.saveAll(users);
        userRepository.flush();

        List<RiderActor> riders = new ArrayList<>();
        List<Actor> restaurants = new ArrayList<>();
        List<Actor> customers = new ArrayList<>();
        int index = 0;
        for (int i = 0; i < riderCount; i++) {
            User user = users.get(index++);
            Rider rider = riderService.createProfile(user.getId(), "Eval Rider " + i, null, capacity);
            double lat = jitter(nearLat);
            double lng = jitter(nearLng);
            riderService.bringOnline(rider.getId(), lat, lng, now);
            riders.add(new RiderActor(rider.getId().toString(), jwtService.generate(user.getId(), user.getEmail(), Role.RIDER), capacity));
        }
        for (int i = 0; i < restaurantCount; i++) {
            User user = users.get(index++);
            var restaurant = restaurantService.createProfile(user.getId(), "Eval Restaurant " + i, "Eval address",
                    jitter(nearLat), jitter(nearLng));
            restaurants.add(new Actor(restaurant.getId().toString(), jwtService.generate(user.getId(), user.getEmail(), Role.RESTAURANT)));
        }
        for (int i = 0; i < customerCount; i++) {
            User user = users.get(index++);
            var customer = customerService.createProfile(user.getId(), "Eval Customer " + i, null);
            customers.add(new Actor(customer.getId().toString(), jwtService.generate(user.getId(), user.getEmail(), Role.CUSTOMER)));
        }
        return new EvalActorsResponse(riders, restaurants, customers);
    }

    private User buildUser(String email, String hash, Role role) {
        User user = new User();
        user.setId(UUID.randomUUID());
        user.setEmail(email);
        user.setPasswordHash(hash);
        user.setRole(role);
        user.setEnabled(true);
        return user;
    }

    private double jitter(double center) {
        return center + (ThreadLocalRandom.current().nextDouble() * 2 - 1) * JITTER_DEGREES;
    }
}
