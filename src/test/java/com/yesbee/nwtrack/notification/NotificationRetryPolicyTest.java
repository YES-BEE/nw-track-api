package com.yesbee.nwtrack.notification;

import org.junit.jupiter.api.Test;

import java.time.Duration;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class NotificationRetryPolicyTest {
    @Test void givenRepeatedFailureWhenSchedulingRetryThenDelayGrowsAndRemainsBounded() {
        var policy = new NotificationRetryPolicy(5, Duration.ofSeconds(5), Duration.ofMinutes(5));
        assertThat(policy.delay(1)).isEqualTo(Duration.ofSeconds(5));
        assertThat(policy.delay(2)).isEqualTo(Duration.ofSeconds(10));
        assertThat(policy.delay(100)).isEqualTo(Duration.ofMinutes(5));
    }

    @Test void givenInvalidLimitsWhenConfiguringThenStartupRejectsThePolicy() {
        assertThatThrownBy(() -> new NotificationRetryPolicy(0, Duration.ofSeconds(5), Duration.ofMinutes(5)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NotificationRetryPolicy(5, Duration.ZERO, Duration.ofMinutes(5)))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new NotificationRetryPolicy(5, Duration.ofMinutes(10), Duration.ofMinutes(5)))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
