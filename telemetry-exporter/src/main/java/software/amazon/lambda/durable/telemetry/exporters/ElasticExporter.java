// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.telemetry.exporters;

import static java.util.Objects.requireNonNull;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import software.amazon.lambda.durable.telemetry.DurableExecutionTelemetryRecord;
import software.amazon.lambda.durable.telemetry.Json;
import software.amazon.lambda.durable.telemetry.TelemetryExporter;

/**
 * Exports workflow telemetry records to Elastic (Elastic Cloud Hosted, Elastic Cloud Serverless, or self-managed
 * Elasticsearch) with the index API, using the execution ARN as the document id so later exports overwrite the same
 * document. Authenticates with an Elastic API key (default) or HTTP basic auth.
 */
public final class ElasticExporter implements TelemetryExporter {

    /** Authentication method. */
    public enum Auth {
        /** Elastic API key (default). */
        API_KEY("apiKey"),
        /** Username and password. */
        BASIC("basic");

        private final String value;

        Auth(String value) {
            this.value = value;
        }

        /** The configuration string for this method. */
        public String value() {
            return value;
        }

        /** Parses a configuration string; unknown values are rejected. */
        public static Auth fromValue(String value) {
            for (Auth a : values()) {
                if (a.value.equals(value)) {
                    return a;
                }
            }
            throw new IllegalArgumentException("Unknown auth: \"" + value + "\". Expected apiKey or basic.");
        }
    }

    private final String endpoint;
    private final URI endpointUri;
    private final String indexName;
    private final Auth auth;
    private final String apiKey;
    private final String username;
    private final String password;
    private final Duration timeout;
    private final Integer maxRecordSizeBytes;
    private final HttpClient httpClient;

    private ElasticExporter(Builder b) {
        this.endpoint = requireNonNull(b.endpoint, "endpoint").trim().replaceAll("/$", "");
        this.endpointUri = parseEndpoint(this.endpoint);
        this.indexName = b.indexName != null ? b.indexName : "durable-execution-telemetry";
        this.auth = b.auth != null ? b.auth : Auth.API_KEY;
        this.apiKey = b.apiKey;
        this.username = b.username;
        this.password = b.password;
        this.maxRecordSizeBytes = b.maxRecordSizeBytes != null ? b.maxRecordSizeBytes : 10_000_000;
        this.timeout = Duration.ofMillis(b.timeoutMs != null ? b.timeoutMs : 10_000L);
        this.httpClient = b.httpClient != null
                ? b.httpClient
                : HttpClient.newBuilder().connectTimeout(timeout).build();
        validateIndexName(indexName);
        if (maxRecordSizeBytes <= 0) {
            throw new IllegalArgumentException("maxRecordSizeBytes must be > 0");
        }
        if (auth == Auth.API_KEY) {
            requireNonNull(apiKey, "apiKey is required for apiKey auth");
            if (apiKey.isBlank()) {
                throw new IllegalArgumentException("apiKey must not be blank for apiKey auth");
            }
        } else {
            requireNonNull(username, "username is required for basic auth");
            requireNonNull(password, "password is required for basic auth");
            if (username.isBlank()) {
                throw new IllegalArgumentException("username must not be blank for basic auth");
            }
            if (password.isBlank()) {
                throw new IllegalArgumentException("password must not be blank for basic auth");
            }
        }
    }

    private static URI parseEndpoint(String endpoint) {
        URI uri;
        try {
            uri = URI.create(endpoint);
        } catch (IllegalArgumentException e) {
            throw new IllegalArgumentException("endpoint must be a valid URI", e);
        }
        if (!"http".equalsIgnoreCase(uri.getScheme()) && !"https".equalsIgnoreCase(uri.getScheme())) {
            throw new IllegalArgumentException("endpoint must use the http or https scheme");
        }
        if (uri.getHost() == null) {
            throw new IllegalArgumentException("endpoint must include a host");
        }
        if (uri.getPort() == 0 || uri.getPort() > 65535) {
            throw new IllegalArgumentException("endpoint port must be between 1 and 65535");
        }
        if (uri.getRawQuery() != null || uri.getRawFragment() != null) {
            throw new IllegalArgumentException("endpoint must not include a query or fragment");
        }
        return uri;
    }

    private static void validateIndexName(String indexName) {
        if (indexName.isBlank()) {
            throw new IllegalArgumentException("indexName must not be blank");
        }
        if (indexName.indexOf('/') >= 0 || indexName.indexOf('?') >= 0 || indexName.indexOf('#') >= 0) {
            throw new IllegalArgumentException("indexName must not contain '/', '?' or '#'");
        }
    }

    public static Builder builder() {
        return new Builder();
    }

    @Override
    public Integer maxRecordSizeBytes() {
        return maxRecordSizeBytes;
    }

    @Override
    public void export(DurableExecutionTelemetryRecord record) {
        URI url = URI.create(
                endpoint + "/" + indexName + "/_doc/" + OpenSearchExporter.encodeComponent(record.executionArn()));
        String body = Json.stringify(record.toWireMap());
        String authorization;
        if (auth == Auth.BASIC) {
            String token =
                    Base64.getEncoder().encodeToString((username + ":" + password).getBytes(StandardCharsets.UTF_8));
            authorization = "Basic " + token;
        } else {
            authorization = "ApiKey " + apiKey;
        }
        HttpRequest.Builder requestBuilder = HttpRequest.newBuilder(url)
                .PUT(HttpRequest.BodyPublishers.ofString(body, StandardCharsets.UTF_8))
                .timeout(timeout)
                .setHeader("Content-Type", "application/json");
        try {
            requestBuilder.setHeader("Authorization", authorization);
        } catch (IllegalArgumentException e) {
            // The JDK message quotes the header value, so the cause is dropped on purpose to keep the key out of logs.
            throw new IllegalStateException(
                    "Elastic request could not be built: the Authorization header value is not valid in an HTTP header");
        }
        HttpRequest request = requestBuilder.build();
        HttpResponse<String> response = send(request);
        int status = response.statusCode();
        if (status / 100 != 2) {
            String detail = response.body();
            throw new IllegalStateException("Elastic index failed: " + status
                    + (detail.isEmpty() ? "" : " — " + detail.substring(0, Math.min(500, detail.length()))));
        }
    }

    private HttpResponse<String> send(HttpRequest request) {
        try {
            return httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        } catch (IOException e) {
            throw new IllegalStateException("Elastic index request failed", e);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("Elastic index request interrupted", e);
        }
    }

    /** Secrets and the endpoint's userinfo, query and fragment are left out so the exporter is safe to log. */
    @Override
    public String toString() {
        return "ElasticExporter{endpoint=" + sanitizedEndpoint() + ", indexName=" + indexName + ", auth=" + auth.value()
                + ", maxRecordSizeBytes=" + maxRecordSizeBytes + "}";
    }

    private String sanitizedEndpoint() {
        int port = endpointUri.getPort();
        return endpointUri.getScheme() + "://" + endpointUri.getHost() + (port == -1 ? "" : ":" + port);
    }

    /** Builder for {@link ElasticExporter}. */
    public static final class Builder {
        private String endpoint;
        private String indexName;
        private Auth auth;
        private String apiKey;
        private String username;
        private String password;
        private Long timeoutMs;
        private Integer maxRecordSizeBytes;
        private HttpClient httpClient;

        /** Elasticsearch endpoint, for example {@code https://my-deployment.es.us-east-1.aws.elastic-cloud.com}. */
        public Builder endpoint(String endpoint) {
            this.endpoint = endpoint;
            return this;
        }

        /** Index name. Default {@code durable-execution-telemetry}. */
        public Builder indexName(String indexName) {
            this.indexName = indexName;
            return this;
        }

        /** Default {@code API_KEY}. */
        public Builder auth(Auth auth) {
            this.auth = auth;
            return this;
        }

        /** Elastic's base64-encoded {@code id:api_key} (the {@code encoded} field); required for {@code API_KEY}. */
        public Builder apiKey(String apiKey) {
            this.apiKey = apiKey;
            return this;
        }

        public Builder username(String username) {
            this.username = username;
            return this;
        }

        public Builder password(String password) {
            this.password = password;
            return this;
        }

        /** Request timeout in milliseconds. Default 10000. */
        public Builder timeoutMs(Long timeoutMs) {
            this.timeoutMs = timeoutMs;
            return this;
        }

        public Builder maxRecordSizeBytes(Integer maxRecordSizeBytes) {
            this.maxRecordSizeBytes = maxRecordSizeBytes;
            return this;
        }

        /** Test seam: inject an HTTP client. */
        public Builder httpClient(HttpClient httpClient) {
            this.httpClient = httpClient;
            return this;
        }

        public ElasticExporter build() {
            return new ElasticExporter(this);
        }
    }
}
