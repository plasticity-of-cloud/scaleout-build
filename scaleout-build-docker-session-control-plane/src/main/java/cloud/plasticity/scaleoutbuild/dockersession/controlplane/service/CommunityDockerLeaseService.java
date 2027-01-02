/* Copyright © 2027 Plasticity.Cloud Limited. All rights reserved. */
package cloud.plasticity.scaleoutbuild.dockersession.controlplane.service;

import cloud.plasticity.scaleoutbuild.controlplane.auth.CallerIdentity;
import cloud.plasticity.scaleoutbuild.dockersession.controlplane.config.DockerControlPlaneConfig;
import cloud.plasticity.scaleoutbuild.dockersession.controlplane.resource.DockerLeaseResponse;
import cloud.plasticity.scaleoutbuild.dockersession.runtime.DockerLeaseRuntime;
import cloud.plasticity.scaleoutbuild.dockersession.runtime.DockerLeaseRuntimeSettings;
import cloud.plasticity.scaleoutbuild.dockersession.runtime.DynamoDbDockerLeaseStore;
import cloud.plasticity.scaleoutbuild.dockersession.runtime.DockerLeaseRuntimeView;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DefaultDockerLeasePolicy;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLeaseSubject;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;
import software.amazon.awssdk.http.urlconnection.UrlConnectionHttpClient;
import software.amazon.awssdk.services.dynamodb.DynamoDbClient;
import software.amazon.awssdk.services.lambdamicrovms.LambdaMicrovmsClient;

/** Quarkus adapter for the framework-neutral community lease runtime. */
@ApplicationScoped
public class CommunityDockerLeaseService {
    private final DockerLeaseRuntime runtime;

    @Inject
    public CommunityDockerLeaseService(DockerControlPlaneConfig config) {
        this(new DockerLeaseRuntime(settings(config),
                new DynamoDbDockerLeaseStore(DynamoDbClient.builder().httpClient(UrlConnectionHttpClient.create()).build(),
                        config.sessionsTable()),
                LambdaMicrovmsClient.builder().httpClient(UrlConnectionHttpClient.create()).build(),
                new DefaultDockerLeasePolicy()));
    }

    CommunityDockerLeaseService(DockerLeaseRuntime runtime) {
        this.runtime = runtime;
    }

    public DockerLeaseResponse create(CallerIdentity caller) {
        return response(runtime.create(subject(caller), DefaultDockerLeasePolicy.DEFAULT_LEASE_NAME));
    }
    public DockerLeaseResponse status(String leaseId, CallerIdentity caller) {
        return response(runtime.status(leaseId, subject(caller)));
    }
    public DockerLeaseResponse token(String leaseId, CallerIdentity caller) {
        return response(runtime.token(leaseId, subject(caller)));
    }
    public DockerLeaseResponse suspend(String leaseId, CallerIdentity caller) {
        return response(runtime.suspend(leaseId, subject(caller)));
    }
    public DockerLeaseResponse resume(String leaseId, CallerIdentity caller) {
        return response(runtime.resume(leaseId, subject(caller)));
    }
    public DockerLeaseResponse close(String leaseId, CallerIdentity caller) {
        return response(runtime.close(leaseId, subject(caller)));
    }

    private static DockerLeaseRuntimeSettings settings(DockerControlPlaneConfig config) {
        return new DockerLeaseRuntimeSettings(config.sessionsTable(), config.imageArn(), config.imageVersion(),
                config.executionRoleArn(), config.httpIngressArn(), config.vpcEgressConnectorArn(), config.logGroupName());
    }
    private static DockerLeaseSubject subject(CallerIdentity caller) {
        return new DockerLeaseSubject(caller.ownerKey(), caller.roleArn(), caller.accountId());
    }
    private static DockerLeaseResponse response(DockerLeaseRuntimeView view) {
        return new DockerLeaseResponse(view.leaseId(), view.endpoint(), view.state(), view.expiresAt(), view.authToken());
    }
}
