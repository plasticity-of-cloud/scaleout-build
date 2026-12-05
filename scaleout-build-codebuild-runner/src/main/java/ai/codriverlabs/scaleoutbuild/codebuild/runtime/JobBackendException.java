/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.runtime;

/** Backend launch, polling, or termination failed. */
public class JobBackendException extends RuntimeException {

    public JobBackendException(String message) {
        super(message);
    }

    public JobBackendException(String message, Throwable cause) {
        super(message, cause);
    }
}