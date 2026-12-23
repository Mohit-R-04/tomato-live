package com.tomato.rider;

import java.util.UUID;

/** Published when a rider has been silent for longer than the offline threshold. */
public record RiderOfflineEvent(UUID riderId) {
}
