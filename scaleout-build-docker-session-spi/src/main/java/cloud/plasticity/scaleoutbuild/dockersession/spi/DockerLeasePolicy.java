/*
 * Copyright © 2026 Plasticity.Cloud. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.dockersession.spi;

/**
 * Commercial-policy extension point for a Docker lease operation.
 *
 * <p>Community deployments provide a safe default. Pro supplies a CDI alternative that evaluates
 * organization mapping, quotas, named-lease entitlement, and resume authorization.
 */
public interface DockerLeasePolicy {

    LeaseAuthorization authorizeCreate(DockerLeaseSubject subject, String requestedLeaseName);

    LeaseAuthorization authorizeResume(DockerLease lease, DockerLeaseSubject subject);

    /** A denial reason is safe to audit but should not be returned verbatim to an untrusted client. */
    record LeaseAuthorization(boolean permitted, String organizationId, DockerLeaseLimits limits,
                              String denialReason) {
        public static LeaseAuthorization allow(String organizationId, DockerLeaseLimits limits) {
            return new LeaseAuthorization(true, organizationId, limits, null);
        }

        public static LeaseAuthorization deny(String reason) {
            return new LeaseAuthorization(false, null, null, reason);
        }
    }
}
