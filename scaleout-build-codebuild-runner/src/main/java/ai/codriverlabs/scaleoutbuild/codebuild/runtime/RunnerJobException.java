/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.runtime;

/** A control-plane operation failed before it could produce a terminal job result. */
public class RunnerJobException extends RuntimeException {

    public RunnerJobException(String message) {
        super(message);
    }

    public RunnerJobException(String message, Throwable cause) {
        super(message, cause);
    }
}