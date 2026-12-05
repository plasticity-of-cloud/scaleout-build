/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

import ai.codriverlabs.scaleoutbuild.codebuild.JobStatus;
import ai.codriverlabs.scaleoutbuild.codebuild.Json;
import ai.codriverlabs.scaleoutbuild.codebuild.RunState;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Lambda MicroVM lifecycle hook server.
 *
 * <p>Routes are registered under the platform's required
 * {@code /aws/lambda-microvms/runtime/v1} prefix. The {@code /run} hook acknowledges immediately
 * and executes the job on a non-daemon thread, because a build can run far longer than the hook
 * timeout. {@code /terminate}, {@code /suspend} and {@code /resume} cooperate with the job through
 * {@link JobControl}.
 */
public final class MicroVmHookServer implements AutoCloseable {

    private static final String HOOK_PREFIX = "/aws/lambda-microvms/runtime/v1/";
    private static final ObjectMapper MAPPER = Json.jsonMapper();
    private static final boolean EXIT_AFTER_RUN = !"false".equalsIgnoreCase(
            System.getenv("SCALEOUT_RUNNER_EXIT_AFTER_RUN"));

    private final WorkerJob job;
    private final JobControl control;
    private final AtomicBoolean runActive = new AtomicBoolean();
    private HttpServer server;

    public MicroVmHookServer(WorkerJob job, JobControl control) {
        this.job = job;
        this.control = control;
    }

    public void start(int port) throws IOException {
        server = HttpServer.create(new InetSocketAddress(port), 0);
        register("ready", this::ready);
        register("validate", this::validate);
        register("run", this::run);
        register("terminate", this::terminate);
        register("suspend", this::suspend);
        register("resume", this::resume);
        server.start();
        WorkerLog.info("MicroVM hook server listening on port " + port + " under " + HOOK_PREFIX);
    }

    /** Returns the bound port, useful when started with port 0. */
    public int boundPort() {
        return server == null ? -1 : server.getAddress().getPort();
    }

    private void register(String name, com.sun.net.httpserver.HttpHandler handler) {
        server.createContext(HOOK_PREFIX + name, handler);
        // Older image definitions used bare hook paths; registering both is harmless and avoids a
        // 404 if an image was built with the earlier convention.
        server.createContext("/" + name, handler);
    }

    private void ready(HttpExchange exchange) throws IOException {
        respondEmpty(exchange, 200);
    }

    private void validate(HttpExchange exchange) throws IOException {
        respondEmpty(exchange, 200);
    }

    private record RunRequest(String planUri, String tableName, String statusBucket,
            boolean platformEnvelope) {
    }

    private void run(HttpExchange exchange) throws IOException {
        byte[] body;
        try {
            body = exchange.getRequestBody().readAllBytes();
        } catch (IOException e) {
            WorkerLog.error("Failed to read /run hook body: " + e.getMessage());
            respondEmpty(exchange, 400);
            return;
        }
        if (!runActive.compareAndSet(false, true)) {
            WorkerLog.warn("Ignoring /run: a job is already active in this worker");
            respondEmpty(exchange, 409);
            return;
        }
        control.reset();
        // Acknowledge before doing any AWS work: the hook budget covers startup, not the build.
        respondEmpty(exchange, 200);

        Thread worker = new Thread(() -> {
            try {
                RunRequest request = requestFromPayload(body);
                if (request == null || request.planUri() == null) {
                    WorkerLog.error("run hook payload did not contain a plan S3 URI; set "
                            + "planUri, planBucket/planKey, or SCALEOUT_RUNNER_PLAN_URI");
                    return;
                }
                JobStatus status = job.run(request.planUri(), request.tableName(),
                        request.statusBucket());
                WorkerLog.info("MicroVM job completed with " + status.status());
                if (EXIT_AFTER_RUN && request.platformEnvelope()) {
                    // The worker has published status.json; exiting the entrypoint lets the
                    // MicroVM platform tear down the one-shot VM instead of leaving it idle until
                    // the maximum-duration timer fires. Set SCALEOUT_RUNNER_EXIT_AFTER_RUN=false
                    // for a warm-pool style image.
                    System.out.flush();
                    System.err.flush();
                    Runtime.getRuntime().exit(
                            RunState.SUCCEEDED.name().equals(status.status()) ? 0 : 1);
                }
            } catch (Throwable t) {
                WorkerLog.error("MicroVM job failed", t);
            } finally {
                runActive.set(false);
            }
        }, "scaleout-runner-job");
        worker.setDaemon(false);
        worker.start();
    }

    private void terminate(HttpExchange exchange) throws IOException {
        WorkerLog.info("Received /terminate hook");
        control.requestCancel();
        respondEmpty(exchange, 200);
    }

    private void suspend(HttpExchange exchange) throws IOException {
        WorkerLog.info("Received /suspend hook");
        control.suspend();
        respondEmpty(exchange, 200);
    }

    private void resume(HttpExchange exchange) throws IOException {
        WorkerLog.info("Received /resume hook");
        control.resume();
        respondEmpty(exchange, 200);
    }

    private static RunRequest requestFromPayload(byte[] body) {
        String fallback = environmentPlanUri();
        String envTable = System.getenv("SCALEOUT_RUNNER_TABLE");
        if (body == null || body.length == 0) {
            return fallback == null ? null : new RunRequest(fallback, envTable,
                    System.getenv("SCALEOUT_RUNNER_STATUS_BUCKET"), false);
        }
        try {
            JsonNode root = MAPPER.readTree(body);
            if (root == null) {
                return fallback == null ? null : new RunRequest(fallback, envTable,
                        System.getenv("SCALEOUT_RUNNER_STATUS_BUCKET"), false);
            }
            boolean platformEnvelope = root.has("microvmId") || root.has("microvmID")
                    || root.has("microvm_id");
            JsonNode payload = unwrap(root);
            String uri = findUri(payload);
            if (uri == null && payload != null && payload.isTextual()
                    && payload.textValue().startsWith("s3://")) {
                uri = payload.textValue();
            }
            if (uri == null) {
                uri = fallback;
            }
            String table = findTable(payload);
            if (table == null) {
                table = findTable(root);
            }
            if (table == null) {
                table = envTable;
            }
            String statusBucket = findText(payload, "statusBucket", "status_bucket");
            if (statusBucket == null) {
                statusBucket = findText(root, "statusBucket", "status_bucket");
            }
            if (statusBucket == null) {
                statusBucket = System.getenv("SCALEOUT_RUNNER_STATUS_BUCKET");
            }
            return uri == null ? null : new RunRequest(uri, table, statusBucket,
                    platformEnvelope);
        } catch (IOException e) {
            // The platform may be configured to send the payload as a bare string.
            String text = new String(body, StandardCharsets.UTF_8).trim();
            if (text.startsWith("s3://")) {
                return new RunRequest(text, envTable,
                        System.getenv("SCALEOUT_RUNNER_STATUS_BUCKET"), false);
            }
            return fallback == null ? null : new RunRequest(fallback, envTable,
                    System.getenv("SCALEOUT_RUNNER_STATUS_BUCKET"), false);
        }
    }

    private static JsonNode unwrap(JsonNode root) throws IOException {
        JsonNode payload = root;
        if (payload.has("runHookPayload")) {
            payload = payload.get("runHookPayload");
        } else if (payload.has("run_hook_payload")) {
            payload = payload.get("run_hook_payload");
        } else if (payload.has("payload")) {
            payload = payload.get("payload");
        }
        if (payload.isTextual()) {
            String text = payload.textValue();
            if (text.startsWith("s3://")) {
                return payload;
            }
            return MAPPER.readTree(text);
        }
        return payload;
    }

    private static String environmentPlanUri() {
        for (String name : new String[] {"SCALEOUT_RUNNER_PLAN_URI",
            "SCALEOUT_RUNNER_PLAN_S3_URI", "SCALEOUT_RUNNER_PLAN"}) {
            String value = System.getenv(name);
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    private static String findUri(JsonNode node) {
        if (node == null || node.isMissingNode() || node.isNull()) {
            return null;
        }
        if (node.isTextual()) {
            String text = node.textValue();
            return text.startsWith("s3://") ? text : null;
        }
        if (!node.isObject()) {
            return null;
        }
        String[] directFields = {"planUri", "planURI", "plan_uri", "plan-uri", "planLocation",
            "planS3Uri", "plan_location", "s3Uri", "s3_uri", "uri"};
        for (String field : directFields) {
            JsonNode value = node.get(field);
            if (value != null && value.isTextual() && value.textValue().startsWith("s3://")) {
                return value.textValue();
            }
        }
        String direct = fromBucketAndKey(node, "planBucket", "planKey");
        if (direct != null) {
            return direct;
        }
        direct = fromBucketAndKey(node, "s3Bucket", "s3Key");
        if (direct != null) {
            return direct;
        }
        direct = fromBucketAndKey(node, "bucket", "key");
        if (direct != null) {
            return direct;
        }
        JsonNode plan = node.get("plan");
        if (plan != null) {
            if (plan.isTextual() && plan.textValue().startsWith("s3://")) {
                return plan.textValue();
            }
            String nested = findUri(plan);
            if (nested != null) {
                return nested;
            }
        }
        JsonNode planLocation = node.get("planLocation");
        if (planLocation != null) {
            String nested = findUri(planLocation);
            if (nested != null) {
                return nested;
            }
        }
        JsonNode environment = node.get("environment");
        if (environment != null && environment.isObject()) {
            String fromEnv = findEnvironmentUri(environment);
            if (fromEnv != null) {
                return fromEnv;
            }
        }
        return findEnvironmentUri(node);
    }

    private static String fromBucketAndKey(JsonNode node, String bucketField, String keyField) {
        JsonNode bucket = node.get(bucketField);
        JsonNode key = node.get(keyField);
        if (bucket != null && key != null && bucket.isTextual() && key.isTextual()
                && !bucket.textValue().isBlank() && !key.textValue().isBlank()) {
            return "s3://" + bucket.textValue() + "/" + key.textValue();
        }
        return null;
    }

    private static String findText(JsonNode node, String... fields) {
        if (node == null || !node.isObject()) {
            return null;
        }
        for (String field : fields) {
            JsonNode value = node.get(field);
            if (value != null && value.isTextual() && !value.textValue().isBlank()) {
                return value.textValue();
            }
        }
        return null;
    }

    private static String findTable(JsonNode node) {
        if (node == null || !node.isObject()) {
            return null;
        }
        String[] names = {"tableName", "table", "dynamoDbTable", "dynamodbTable",
            "SCALEOUT_RUNNER_TABLE", "SCALEOUT_RUNNER_TABLE_NAME"};
        for (String name : names) {
            JsonNode value = node.get(name);
            if (value != null && value.isTextual() && !value.textValue().isBlank()) {
                return value.textValue();
            }
        }
        JsonNode environment = node.get("environment");
        if (environment != null && environment.isObject()) {
            return findTable(environment);
        }
        return null;
    }

    private static String findEnvironmentUri(JsonNode node) {
        String[] names = {"SCALEOUT_RUNNER_PLAN_URI", "SCALEOUT_RUNNER_PLAN", "PLAN_URI"};
        for (String name : names) {
            JsonNode value = node.get(name);
            if (value != null && value.isTextual() && value.textValue().startsWith("s3://")) {
                return value.textValue();
            }
        }
        // Also accept a list of {name,value} environment entries.
        JsonNode variables = node.get("environmentVariables");
        if (variables != null && variables.isArray()) {
            for (JsonNode variable : variables) {
                String name = variable.path("name").asText("");
                for (String candidate : names) {
                    if (candidate.equals(name)) {
                        String value = variable.path("value").asText("");
                        if (value.startsWith("s3://")) {
                            return value;
                        }
                    }
                }
            }
        }
        return null;
    }

    private static void respondEmpty(HttpExchange exchange, int status) throws IOException {
        exchange.sendResponseHeaders(status, -1);
        exchange.close();
    }

    @Override
    public void close() {
        control.requestCancel();
        if (server != null) {
            server.stop(0);
        }
    }
}