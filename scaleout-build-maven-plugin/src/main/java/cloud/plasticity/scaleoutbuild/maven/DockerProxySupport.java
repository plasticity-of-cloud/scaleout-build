/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package cloud.plasticity.scaleoutbuild.maven;

import cloud.plasticity.scaleoutbuild.controlplane.api.client.DockerLocalProxy;
import cloud.plasticity.scaleoutbuild.controlplane.api.client.DockerSessionClient;
import cloud.plasticity.scaleoutbuild.controlplane.api.client.DockerSessionTokenSupplier;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Process-wide registry for Maven Docker proxy goals.
 *
 * <p>A proxy started by {@code docker-proxy} must outlive that goal so a later Docker Maven plugin
 * goal in the same JVM can use it. The same registry lets {@code docker-proxy-stop} and a JVM
 * shutdown hook clean it up.
 */
final class DockerProxySupport {

    private static final Map<String, Running> RUNNING = new ConcurrentHashMap<>();
    private static volatile boolean shutdownHookInstalled;

    private DockerProxySupport() {
    }

    static Running start(String key, String functionArn, String region, int waitSeconds) {
        installShutdownHook();
        Running existing = RUNNING.get(key);
        if (existing != null) {
            return existing;
        }
        DockerSessionClient sessions = new DockerSessionClient(functionArn, region);
        String sessionId = null;
        try {
            DockerSessionClient.Session created = sessions.create();
            sessionId = created.sessionId();
            DockerSessionClient.Session ready = sessions.awaitToken(
                    sessionId, Duration.ofSeconds(waitSeconds));
            DockerSessionTokenSupplier tokens =
                    new DockerSessionTokenSupplier(sessions, sessionId, ready);
            DockerLocalProxy proxy = new DockerLocalProxy(ready.endpoint(), tokens);
            proxy.start();
            Running running = new Running(sessions, sessionId, proxy);
            Running raced = RUNNING.putIfAbsent(key, running);
            if (raced != null) {
                running.close();
                return raced;
            }
            return running;
        } catch (RuntimeException | java.io.IOException e) {
            if (sessionId != null) {
                sessions.close(sessionId);
            }
            sessions.close();
            throw new IllegalStateException("failed to start Docker proxy: " + e.getMessage(), e);
        }
    }

    static Running get(String key) {
        return RUNNING.get(key);
    }

    static void stop(String key) {
        Running running = RUNNING.remove(key);
        if (running != null) {
            running.close();
        }
    }

    private static void installShutdownHook() {
        if (shutdownHookInstalled) {
            return;
        }
        synchronized (DockerProxySupport.class) {
            if (shutdownHookInstalled) {
                return;
            }
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                for (String key : RUNNING.keySet()) {
                    stop(key);
                }
            }, "scaleout-docker-proxy-shutdown"));
            shutdownHookInstalled = true;
        }
    }

    record Running(DockerSessionClient sessions, String sessionId, DockerLocalProxy proxy) {
        void close() {
            try {
                proxy.close();
            } finally {
                try {
                    sessions.close(sessionId);
                } finally {
                    sessions.close();
                }
            }
        }
    }
}