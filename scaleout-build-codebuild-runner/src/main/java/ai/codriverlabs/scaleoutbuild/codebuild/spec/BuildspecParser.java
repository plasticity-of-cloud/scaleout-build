/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.spec;

import java.io.IOException;

/** Parses and validates buildspec YAML. */
public interface BuildspecParser {

    Buildspec parse(String yaml) throws IOException;

    ValidationResult validate(Buildspec buildspec);

    ValidationResult validate(String yaml) throws IOException;
}
