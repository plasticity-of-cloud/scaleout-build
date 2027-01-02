/*
 * Copyright © 2026 Plasticity.Cloud. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.dockersession.spi;

import java.time.Duration;

/**
 * Conservative community policy used when no commercial policy is installed.
 *
 * <p>It permits only the implicit {@value #DEFAULT_LEASE_NAME} lease and limits suspension to one
 * minute. A deployment that wants longer cache retention, custom names, groups, or organization
 * quotas must replace it with a server-side policy implementation.
 */
public final class DefaultDockerLeasePolicy implements DockerLeasePolicy {
    public static final String DEFAULT_LEASE_NAME = "default";

    private static final DockerLeaseLimits LIMITS = new DockerLeaseLimits(Duration.ofSeconds(60),
            Duration.ofMinutes(1), Duration.ofHours(8));

    @Override
    public LeaseAuthorization authorizeCreate(DockerLeaseSubject subject, String requestedLeaseName) {
        if (!DEFAULT_LEASE_NAME.equals(requestedLeaseName)) {
            return LeaseAuthorization.deny("named leases require a commercial policy");
        }
        return LeaseAuthorization.allow(subject.accountId(), LIMITS);
    }

    @Override
    public LeaseAuthorization authorizeResume(DockerLease lease, DockerLeaseSubject subject) {
        if (!lease.subject().callerKey().equals(subject.callerKey())) {
            return LeaseAuthorization.deny("lease is not owned by caller");
        }
        return LeaseAuthorization.allow(lease.organizationId(), LIMITS);
    }
}
