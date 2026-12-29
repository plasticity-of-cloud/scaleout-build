/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.docker.infra;

import static org.assertj.core.api.Assertions.assertThat;

import software.amazon.awscdk.App;
import software.amazon.awscdk.StackProps;
import software.amazon.awscdk.assertions.Template;
import org.junit.jupiter.api.Test;

class DockerMicrovmInfraStackTest {

    @Test
    void imageContextCreatesOnlyAnIamInvokedSessionFunction() {
        App app = new App();
        app.getNode().setContext("dockerMicrovmImageArn",
                "arn:aws:lambda:eu-west-1:123456789012:microvm-image:scaleout-docker-session");
        app.getNode().setContext("dockerMicrovmImageVersion", "1");
        // The unit test validates the template, not a deployable Lambda archive.
        app.getNode().setContext("dockerSessionJar", "target/test-classes");
        DockerMicrovmInfraStack stack = new DockerMicrovmInfraStack(app, "Test", StackProps.builder().build());

        Template template = Template.fromStack(stack);
        template.resourceCountIs("AWS::Lambda::Function", 1);
        template.resourceCountIs("AWS::DynamoDB::Table", 1);
        String json = template.toJSON().toString();
        assertThat(json).contains("DockerSessionHandler::handleRequest")
                .contains("lambda:CreateMicrovmAuthToken")
                .contains("lambda:RunMicrovm")
                .doesNotContain("AWS::Lambda::Url");
    }

    @Test
    void bootstrapModeCreatesOnlyImageBuildPrerequisites() {
        App app = new App();
        DockerMicrovmInfraStack stack = new DockerMicrovmInfraStack(app, "Bootstrap", StackProps.builder().build());

        Template template = Template.fromStack(stack);
        template.resourceCountIs("AWS::Lambda::Function", 0);
        template.resourceCountIs("AWS::DynamoDB::Table", 0);
        template.resourceCountIs("AWS::S3::Bucket", 1);
    }
}
