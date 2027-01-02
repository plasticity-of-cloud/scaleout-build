// Copyright © 2027 Plasticity.Cloud Limited. All rights reserved.
package cloud.plasticity.scaleoutbuild.dockersession.runtime;

import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLease;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLeaseLimits;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLeasePolicy;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLeaseState;
import cloud.plasticity.scaleoutbuild.dockersession.spi.DockerLeaseSubject;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import software.amazon.awssdk.services.lambdamicrovms.LambdaMicrovmsClient;
import software.amazon.awssdk.services.lambdamicrovms.model.CloudWatchLogging;
import software.amazon.awssdk.services.lambdamicrovms.model.CreateMicrovmAuthTokenRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.GetMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.IdlePolicy;
import software.amazon.awssdk.services.lambdamicrovms.model.Logging;
import software.amazon.awssdk.services.lambdamicrovms.model.MicrovmState;
import software.amazon.awssdk.services.lambdamicrovms.model.PortSpecification;
import software.amazon.awssdk.services.lambdamicrovms.model.ResumeMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.RunMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.SuspendMicrovmRequest;
import software.amazon.awssdk.services.lambdamicrovms.model.TerminateMicrovmRequest;

/** Framework-neutral, policy-driven Docker MicroVM lease lifecycle. */
public final class DockerLeaseRuntime {
    private final DockerLeaseRuntimeSettings settings;
    private final DockerLeaseStore leases;
    private final LambdaMicrovmsClient microvms;
    private final DockerLeasePolicy policy;
    private final Clock clock;

    public DockerLeaseRuntime(DockerLeaseRuntimeSettings settings, DockerLeaseStore leases,
                              LambdaMicrovmsClient microvms, DockerLeasePolicy policy) {
        this(settings, leases, microvms, policy, Clock.systemUTC());
    }

    DockerLeaseRuntime(DockerLeaseRuntimeSettings settings, DockerLeaseStore leases,
                       LambdaMicrovmsClient microvms, DockerLeasePolicy policy, Clock clock) {
        this.settings = java.util.Objects.requireNonNull(settings, "settings");
        this.leases = java.util.Objects.requireNonNull(leases, "leases");
        this.microvms = java.util.Objects.requireNonNull(microvms, "microvms");
        this.policy = java.util.Objects.requireNonNull(policy, "policy");
        this.clock = java.util.Objects.requireNonNull(clock, "clock");
    }

    public DockerLeaseRuntimeView create(DockerLeaseSubject subject, String leaseName) {
        DockerLeasePolicy.LeaseAuthorization authorization = policy.authorizeCreate(subject, leaseName);
        if (!authorization.permitted()) throw new SecurityException("Docker lease creation is not permitted");
        DockerLeaseLimits limits = authorization.limits();
        Instant createdAt = clock.instant();
        DockerLease initial = new DockerLease(deterministicId(subject.callerKey(), leaseName), leaseName, subject,
                authorization.organizationId(), null, null, DockerLeaseState.CREATING, createdAt,
                createdAt.plus(limits.maximumLifetime()), null, 0);
        if (!leases.create(initial)) return view(owned(initial.leaseId(), subject));
        try {
            RunMicrovmRequest.Builder launch = RunMicrovmRequest.builder()
                    .imageIdentifier(settings.imageArn()).imageVersion(settings.imageVersion())
                    .executionRoleArn(settings.executionRoleArn())
                    .ingressNetworkConnectors(List.of(settings.httpIngressArn())).runHookPayload("{}")
                    .idlePolicy(IdlePolicy.builder().maxIdleDurationSeconds((int) limits.idleSuspendAfter().toSeconds())
                            .suspendedDurationSeconds((int) limits.suspendedRetention().toSeconds())
                            .autoResumeEnabled(false).build())
                    .maximumDurationInSeconds((int) limits.maximumLifetime().toSeconds())
                    .clientToken(UUID.nameUUIDFromBytes(initial.leaseId().getBytes(StandardCharsets.UTF_8)).toString());
            settings.vpcEgressConnectorArn().filter(value -> !value.isBlank())
                    .ifPresent(value -> launch.egressNetworkConnectors(List.of(value)));
            settings.logGroupName().filter(value -> !value.isBlank()).ifPresent(value -> launch.logging(
                    Logging.builder().cloudWatch(CloudWatchLogging.builder()
                            .logGroup(value).logStream("docker-lease-" + initial.leaseId()).build()).build()));
            var result = microvms.runMicrovm(launch.build());
            transition(initial, DockerLeaseState.RUNNING, result.microvmId(), result.endpoint());
        } catch (RuntimeException failure) {
            transition(initial, DockerLeaseState.FAILED, null, null);
            throw failure;
        }
        return view(owned(initial.leaseId(), subject));
    }

    public DockerLeaseRuntimeView status(String leaseId, DockerLeaseSubject subject) {
        return view(reconcile(owned(leaseId, subject)));
    }

    public DockerLeaseRuntimeView token(String leaseId, DockerLeaseSubject subject) {
        DockerLease lease = reconcile(owned(leaseId, subject));
        ensureNotExpired(lease);
        if (lease.state() != DockerLeaseState.RUNNING) throw new IllegalStateException("lease is not running");
        var live = microvms.getMicrovm(GetMicrovmRequest.builder().microvmIdentifier(lease.microvmId()).build());
        if (live.state() != MicrovmState.RUNNING) throw new IllegalStateException("MicroVM is " + live.state());
        var token = microvms.createMicrovmAuthToken(CreateMicrovmAuthTokenRequest.builder()
                .microvmIdentifier(lease.microvmId()).expirationInMinutes(60)
                .allowedPorts(PortSpecification.builder().port(8080).build()).build());
        String auth = token.authToken() == null ? null : token.authToken().get("X-aws-proxy-auth");
        if (auth == null || auth.isBlank()) throw new IllegalStateException("MicroVM did not issue an ingress token");
        return new DockerLeaseRuntimeView(lease.leaseId(), endpoint(lease, live.endpoint()), DockerLeaseState.RUNNING.name(),
                lease.expiresAt(), auth);
    }

    public DockerLeaseRuntimeView suspend(String leaseId, DockerLeaseSubject subject) {
        DockerLease lease = owned(leaseId, subject);
        ensureNotExpired(lease);
        if (lease.state() != DockerLeaseState.RUNNING) throw new IllegalStateException("lease is not running");
        transition(lease, DockerLeaseState.SUSPENDING, null, null);
        microvms.suspendMicrovm(SuspendMicrovmRequest.builder().microvmIdentifier(lease.microvmId()).build());
        return view(owned(leaseId, subject));
    }

    public DockerLeaseRuntimeView resume(String leaseId, DockerLeaseSubject subject) {
        DockerLease lease = owned(leaseId, subject);
        ensureNotExpired(lease);
        if (lease.state() != DockerLeaseState.SUSPENDED) throw new IllegalStateException("lease is not suspended");
        DockerLeasePolicy.LeaseAuthorization authorization = policy.authorizeResume(lease, subject);
        if (!authorization.permitted()) throw new SecurityException("Docker lease resume is not permitted");
        transition(lease, DockerLeaseState.RESUMING, null, null);
        microvms.resumeMicrovm(ResumeMicrovmRequest.builder().microvmIdentifier(lease.microvmId()).build());
        return view(owned(leaseId, subject));
    }

    public DockerLeaseRuntimeView close(String leaseId, DockerLeaseSubject subject) {
        DockerLease lease = owned(leaseId, subject);
        if (lease.state() == DockerLeaseState.TERMINATED || lease.state() == DockerLeaseState.TERMINATING) return view(lease);
        transition(lease, DockerLeaseState.TERMINATING, null, null);
        microvms.terminateMicrovm(TerminateMicrovmRequest.builder().microvmIdentifier(lease.microvmId()).build());
        DockerLease transitioning = owned(leaseId, subject);
        transition(transitioning, DockerLeaseState.TERMINATED, null, null);
        return view(owned(leaseId, subject));
    }

    private DockerLease owned(String leaseId, DockerLeaseSubject subject) {
        DockerLease lease = leases.get(leaseId).orElseThrow(() -> new IllegalArgumentException("Docker lease not found"));
        if (!subject.callerKey().equals(lease.subject().callerKey())) throw new IllegalArgumentException("Docker lease not found");
        return lease;
    }

    private DockerLease reconcile(DockerLease lease) {
        if (lease.microvmId() == null || (lease.state() != DockerLeaseState.SUSPENDING && lease.state() != DockerLeaseState.RESUMING)) {
            return lease;
        }
        MicrovmState actual = microvms.getMicrovm(GetMicrovmRequest.builder().microvmIdentifier(lease.microvmId()).build()).state();
        DockerLeaseState next = lease.state() == DockerLeaseState.SUSPENDING && actual == MicrovmState.SUSPENDED
                ? DockerLeaseState.SUSPENDED
                : lease.state() == DockerLeaseState.RESUMING && actual == MicrovmState.RUNNING ? DockerLeaseState.RUNNING : null;
        return next == null ? lease : transition(lease, next, null, null);
    }

    private DockerLease transition(DockerLease expected, DockerLeaseState state, String microvmId, String endpoint) {
        DockerLease updated = new DockerLease(expected.leaseId(), expected.leaseName(), expected.subject(),
                expected.organizationId(), microvmId == null ? expected.microvmId() : microvmId,
                endpoint == null ? expected.endpoint() : endpoint, state, expected.createdAt(), expected.expiresAt(),
                expected.suspendedUntil(), expected.version() + 1);
        leases.replace(expected, updated);
        return updated;
    }

    private static DockerLeaseRuntimeView view(DockerLease lease) {
        return new DockerLeaseRuntimeView(lease.leaseId(), lease.endpoint(), lease.state().name(), lease.expiresAt(), null);
    }
    private void ensureNotExpired(DockerLease lease) {
        if (!lease.expiresAt().isAfter(clock.instant())) throw new IllegalStateException("lease has expired");
    }
    private static String deterministicId(String caller, String name) {
        return UUID.nameUUIDFromBytes((caller + "\u0000" + name).getBytes(StandardCharsets.UTF_8)).toString();
    }
    private static String endpoint(DockerLease lease, String liveEndpoint) {
        return liveEndpoint == null || liveEndpoint.isBlank() ? lease.endpoint() : liveEndpoint;
    }
}
