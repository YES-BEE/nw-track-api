package com.yesbee.nwtrack.notification;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.time.Duration;

@Component
public record NotificationRetryPolicy(int maxAttempts, Duration initialDelay, Duration maxDelay) {
    public NotificationRetryPolicy(
            @Value("${nwtrack.outbox.max-attempts:5}") int maxAttempts,
            @Value("${nwtrack.outbox.initial-retry-delay:5s}") Duration initialDelay,
            @Value("${nwtrack.outbox.max-retry-delay:5m}") Duration maxDelay) {
        if (maxAttempts < 1 || maxAttempts > 100 || initialDelay.isNegative() || initialDelay.isZero()
                || maxDelay.compareTo(initialDelay) < 0 || maxDelay.compareTo(Duration.ofDays(1)) > 0) {
            throw new IllegalArgumentException("Invalid notification retry policy");
        }
        this.maxAttempts = maxAttempts;
        this.initialDelay = initialDelay;
        this.maxDelay = maxDelay;
    }

    public Duration delay(int attempt) {
        long multiplier = 1L << Math.min(Math.max(attempt - 1, 0), 20);
        return Duration.ofMillis(Math.min(maxDelay.toMillis(), initialDelay.toMillis() * multiplier));
    }
}
