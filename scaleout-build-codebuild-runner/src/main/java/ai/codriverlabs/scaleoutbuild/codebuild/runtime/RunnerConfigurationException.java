/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.runtime;

/** A deployment is missing configuration required by the selected backend. */
public class RunnerConfigurationException extends RuntimeException {

    public RunnerConfigurationException(String message) {
        super(message);
    }

    public RunnerConfigurationException(String message, Throwable cause) {
        super(message, cause);
    }
}