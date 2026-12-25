package com.tomato.dispatch;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Demand side of surge-aware assignment: how many READY orders in the same ~1.1 km pickup
 * zone are still waiting for a rider. Supply is counted from the live candidate scan
 * (fresh riders inside the zone), so the ratio reflects both sides of the market.
 */
@Service
public class SurgeService {

    private final JdbcTemplate jdbc;

    public SurgeService(JdbcTemplate jdbc) {
        this.jdbc = jdbc;
    }

    /** READY, unassigned orders whose restaurant is in the same 0.01° grid cell as (lat, lng). */
    public int waitingReadyOrdersInZone(double lat, double lng) {
        Integer count = jdbc.queryForObject("""
                SELECT count(*)
                  FROM orders o
                  JOIN restaurants r ON r.id = o.restaurant_id
                 WHERE o.status = 'READY'
                   AND o.rider_id IS NULL
                   AND round(r.lat::numeric, 2) = round(?::numeric, 2)
                   AND round(r.lng::numeric, 2) = round(?::numeric, 2)
                """, Integer.class, lat, lng);
        return count == null ? 0 : count;
    }
}
