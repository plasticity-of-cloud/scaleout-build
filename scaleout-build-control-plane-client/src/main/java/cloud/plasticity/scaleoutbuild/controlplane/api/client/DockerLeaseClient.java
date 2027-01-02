/* Copyright © 2026 Plasticity.Cloud. All rights reserved. */
package cloud.plasticity.scaleoutbuild.controlplane.api.client;

import tools.jackson.core.type.TypeReference;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import tools.jackson.databind.json.JsonMapper;

/**
 * SigV4 HTTP client for the authenticated Docker lease Function URL.
 *
 * <p>This is intentionally separate from {@link DockerSessionClient}, which remains the temporary
 * direct-Lambda compatibility client. New callers must use this Function URL client so the service
 * can derive an owner from the verified request context.
 */
public final class DockerLeaseClient {
    public record Lease(String leaseId, String endpoint, String state, Instant expiresAt, String authToken) { }

    private final URI endpoint;
    private final HttpClient http;
    private final SigV4Signer signer;
    private final tools.jackson.databind.ObjectMapper mapper = JsonMapper.builder().build();

    public DockerLeaseClient(URI endpoint) {
        this(endpoint, HttpClient.newHttpClient(), new SigV4Signer());
    }

    DockerLeaseClient(URI endpoint, HttpClient http, SigV4Signer signer) {
        if (endpoint == null || endpoint.getScheme() == null || endpoint.getHost() == null) {
            throw new IllegalArgumentException("Function URL endpoint is required");
        }
        this.endpoint = endpoint.toString().endsWith("/") ? endpoint : URI.create(endpoint + "/");
        this.http = http;
        this.signer = signer;
    }

    public Lease create() { return request("POST", "docker-leases", null); }
    public Lease status(String leaseId) { return request("GET", "docker-leases/" + requireId(leaseId), null); }
    public Lease token(String leaseId) { return request("POST", "docker-leases/" + requireId(leaseId) + "/token", null); }
    public Lease suspend(String leaseId) { return request("POST", "docker-leases/" + requireId(leaseId) + "/suspend", null); }
    public Lease resume(String leaseId) { return request("POST", "docker-leases/" + requireId(leaseId) + "/resume", null); }
    public Lease close(String leaseId) { return request("DELETE", "docker-leases/" + requireId(leaseId), null); }

    private Lease request(String method, String path, byte[] body) {
        URI uri = endpoint.resolve(path);
        HttpRequest.Builder request = HttpRequest.newBuilder(uri)
                .method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofByteArray(body));
        signer.sign(request, method, uri, body, SigV4Signer.regionOf(endpoint));
        try {
            HttpResponse<String> response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                throw new DockerLeaseException("Docker lease control plane returned HTTP " + response.statusCode());
            }
            Map<String, Object> value = mapper.readValue(response.body(), new TypeReference<LinkedHashMap<String, Object>>() { });
            return new Lease(text(value.get("leaseId")), text(value.get("endpoint")), text(value.get("state")),
                    instant(value.get("expiresAt")), text(value.get("authToken")));
        } catch (DockerLeaseException e) {
            throw e;
        } catch (Exception e) {
            throw new DockerLeaseException("Docker lease control-plane request failed", e);
        }
    }

    private static String requireId(String value) {
        if (value == null || value.isBlank() || value.contains("/")) throw new IllegalArgumentException("leaseId");
        return value;
    }
    private static String text(Object value) { return value == null ? null : String.valueOf(value); }
    private static Instant instant(Object value) { String valueText = text(value); return valueText == null || valueText.isBlank() ? null : Instant.parse(valueText); }

    public static final class DockerLeaseException extends RuntimeException {
        public DockerLeaseException(String message) { super(message); }
        public DockerLeaseException(String message, Throwable cause) { super(message, cause); }
    }
}
