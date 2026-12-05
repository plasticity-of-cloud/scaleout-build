/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.plan;

import com.fasterxml.jackson.annotation.JsonCreator;
import com.fasterxml.jackson.annotation.JsonValue;

/** Execution backend selected for an entire job. */
public enum Backend {
    FARGATE("fargate"),
    MICROVM("microvm");

    private final String value;

    Backend(String value) {
        this.value = value;
    }

    @JsonValue
    public String value() {
        return value;
    }

    @JsonCreator
    public static Backend fromValue(String value) {
        for (Backend backend : values()) {
            if (backend.value.equalsIgnoreCase(value)) {
                return backend;
            }
        }
        throw new IllegalArgumentException("Unknown backend: " + value);
    }
}
