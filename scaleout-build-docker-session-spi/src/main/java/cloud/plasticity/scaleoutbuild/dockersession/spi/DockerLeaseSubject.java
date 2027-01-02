/*
 * Copyright © 2026 Plasticity.Cloud. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.dockersession.spi;

import java.util.Objects;

/**
 * A server-derived subject for Docker session authorization.
 *
 * <p>All fields originate from a verified Lambda Function URL request context. None may be accepted
 * from a client request body or query string.
 */
public record DockerLeaseSubject(String callerKey, String roleArn, String accountId) {

    public DockerLeaseSubject {
        require(callerKey, "callerKey");
        require(roleArn, "roleArn");
        require(accountId, "accountId");
    }

    private static void require(String value, String name) {
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException(name + " must not be blank");
        }
    }
}
