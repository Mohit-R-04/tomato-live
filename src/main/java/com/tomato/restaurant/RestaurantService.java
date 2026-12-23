package com.tomato.restaurant;

import com.tomato.common.exception.ApiException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.List;
import java.util.Optional;
import java.util.UUID;

@Service
public class RestaurantService {

    private final RestaurantRepository restaurantRepository;
    private final MenuItemRepository menuItemRepository;

    public RestaurantService(RestaurantRepository restaurantRepository, MenuItemRepository menuItemRepository) {
        this.restaurantRepository = restaurantRepository;
        this.menuItemRepository = menuItemRepository;
    }

    @Transactional
    public Restaurant createProfile(UUID userId, String name, String address, double lat, double lng) {
        Restaurant restaurant = new Restaurant();
        restaurant.setId(UUID.randomUUID());
        restaurant.setUserId(userId);
        restaurant.setName(name);
        restaurant.setAddress(address);
        restaurant.setLat(lat);
        restaurant.setLng(lng);
        return restaurantRepository.save(restaurant);
    }

    @Transactional(readOnly = true)
    public Restaurant getById(UUID id) {
        return restaurantRepository.findById(id)
                .orElseThrow(() -> ApiException.notFound("RESTAURANT_NOT_FOUND", "Restaurant not found"));
    }

    @Transactional(readOnly = true)
    public Optional<Restaurant> findByUserId(UUID userId) {
        return restaurantRepository.findByUserId(userId);
    }

    @Transactional(readOnly = true)
    public boolean isOwner(UUID restaurantId, UUID userId) {
        return restaurantRepository.findById(restaurantId).map(r -> r.getUserId().equals(userId)).orElse(false);
    }

    @Transactional(readOnly = true)
    public Restaurant getOwned(UUID restaurantId, UUID userId) {
        Restaurant restaurant = getById(restaurantId);
        if (!restaurant.getUserId().equals(userId)) {
            throw ApiException.forbidden("You do not own this restaurant");
        }
        return restaurant;
    }

    @Transactional(readOnly = true)
    public List<MenuItem> listMenu(UUID restaurantId) {
        return menuItemRepository.findByRestaurantIdOrderByName(restaurantId);
    }

    @Transactional
    public MenuItem addMenuItem(UUID restaurantId, String name, BigDecimal price) {
        MenuItem item = new MenuItem();
        item.setId(UUID.randomUUID());
        item.setRestaurantId(restaurantId);
        item.setName(name);
        item.setPrice(price);
        item.setAvailable(true);
        return menuItemRepository.save(item);
    }

    @Transactional(readOnly = true)
    public MenuItem getMenuItem(UUID restaurantId, UUID menuItemId) {
        return menuItemRepository.findByIdAndRestaurantId(menuItemId, restaurantId)
                .orElseThrow(() -> ApiException.badRequest("INVALID_ITEM", "Menu item does not belong to this restaurant"));
    }
}
