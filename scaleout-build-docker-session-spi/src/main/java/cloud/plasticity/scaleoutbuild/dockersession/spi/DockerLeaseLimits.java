/*
 * Copyright © 2026 Plasticity.Cloud. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.dockersession.spi;

import java.time.Duration;
import java.util.Objects;

/**
 * Server-selected limits for one Docker MicroVM lease.
 *
 * <p>The Lambda MicroVM service enforces the lower idle bound and maximum lifetime as well, but
 * validating them here keeps an invalid deployment policy from reaching an AWS API call.
 */
public record DockerLeaseLimits(Duration idleSuspendAfter, Duration suspendedRetention,
                                Duration maximumLifetime) {
    public static final Duration MINIMUM_IDLE_SUSPEND = Duration.ofSeconds(60);
    public static final Duration MAXIMUM_LIFETIME = Duration.ofHours(8);

    public DockerLeaseLimits {
        Objects.requireNonNull(idleSuspendAfter, "idleSuspendAfter");
        Objects.requireNonNull(suspendedRetention, "suspendedRetention");
        Objects.requireNonNull(maximumLifetime, "maximumLifetime");
        if (idleSuspendAfter.compareTo(MINIMUM_IDLE_SUSPEND) < 0) {
            throw new IllegalArgumentException("idleSuspendAfter must be at least 60 seconds");
        }
        if (suspendedRetention.isNegative() || suspendedRetention.isZero()) {
            throw new IllegalArgumentException("suspendedRetention must be positive");
        }
        if (maximumLifetime.isNegative() || maximumLifetime.isZero()
                || maximumLifetime.compareTo(MAXIMUM_LIFETIME) > 0) {
            throw new IllegalArgumentException("maximumLifetime must be between one second and eight hours");
        }
    }
}
