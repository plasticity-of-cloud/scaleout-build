/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.asl;

/** Renders the fixed Standard-workflow definition used by the runner. */
public interface StepFunctionsRenderer {

    String render(String startJobFunctionArn, String checkJobFunctionArn,
                  String cancelJobFunctionArn);
}
