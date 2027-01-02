/*
 * Copyright © 2026 Plasticity.Cloud. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.dockersession.spi;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.Duration;
import org.junit.jupiter.api.Test;

class DefaultDockerLeasePolicyTest {

    private final DockerLeaseSubject alice = new DockerLeaseSubject("caller/alice",
            "arn:aws:iam::123456789012:role/Developer", "123456789012");

    @Test
    void onlyAllowsTheImplicitCommunityLeaseName() {
        DefaultDockerLeasePolicy policy = new DefaultDockerLeasePolicy();

        assertThat(policy.authorizeCreate(alice, "default").permitted()).isTrue();
        assertThat(policy.authorizeCreate(alice, "cache-heavy").permitted()).isFalse();
    }

    @Test
    void rejectsIdlePolicyBelowTheMicrovmPlatformMinimum() {
        assertThatThrownBy(() -> new DockerLeaseLimits(Duration.ofSeconds(59), Duration.ofMinutes(1),
                Duration.ofHours(1))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("60 seconds");
    }

    @Test
    void rejectsLifetimeAboveEightHours() {
        assertThatThrownBy(() -> new DockerLeaseLimits(Duration.ofMinutes(1), Duration.ofMinutes(1),
                Duration.ofHours(8).plusSeconds(1))).isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("eight hours");
    }
}
