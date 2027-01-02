/*
 * Copyright © 2026 Plasticity.Cloud Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.docker.infra;

import static org.assertj.core.api.Assertions.assertThat;

import software.amazon.awscdk.App;
import software.amazon.awscdk.StackProps;
import software.amazon.awscdk.assertions.Template;
import org.junit.jupiter.api.Test;

class DockerMicrovmInfraStackTest {

    @Test
    void imageContextCreatesLegacyAndAuthenticatedControlPlaneFunctions() {
        App app = new App();
        app.getNode().setContext("dockerMicrovmImageArn",
                "arn:aws:lambda:eu-west-1:123456789012:microvm-image:scaleout-docker-session");
        app.getNode().setContext("dockerMicrovmImageVersion", "1");
        // The unit test validates the template, not deployable Lambda archives.
        app.getNode().setContext("dockerSessionJar", "target/test-classes");
        app.getNode().setContext("dockerControlPlaneZip", "target/test-classes");
        DockerMicrovmInfraStack stack = new DockerMicrovmInfraStack(app, "Test", StackProps.builder().build());

        Template template = Template.fromStack(stack);
        template.resourceCountIs("AWS::Lambda::Function", 2);
        template.resourceCountIs("AWS::Lambda::Url", 1);
        template.resourceCountIs("AWS::DynamoDB::Table", 1);
        String json = template.toJSON().toString();
        assertThat(json).contains("DockerSessionHandler::handleRequest")
                .contains("run.sh")
                .contains("AWS_IAM")
                .contains("response_stream")
                .contains("lambda:CreateMicrovmAuthToken")
                .contains("lambda:RunMicrovm");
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
