// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.http.HttpClient;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import software.amazon.lambda.durable.telemetry.exporters.ElasticExporter;

class ElasticExporterTest {

    private static final String ARN = "arn:aws:lambda:us-east-1:123456789012:function:fn:$LATEST";
    private static final String ENCODED_ARN =
            "arn%3Aaws%3Alambda%3Aus-east-1%3A123456789012%3Afunction%3Afn%3A%24LATEST";

    private DurableExecutionTelemetryRecord sampleRecord() {
        DurableExecutionTelemetryRecord r = new DurableExecutionTelemetryRecord();
        r.emittedAt = "2026-07-15T12:00:00.000Z";
        r.executionArn = ARN;
        r.functionName = "fn";
        r.status = "SUCCEEDED";
        r.startTime = "2026-07-15T11:59:00.000Z";
        r.addOperation(
                new OperationRecord().id("op-1").name("fetch-user").type("STEP").status("SUCCEEDED"));
        return r;
    }

    @Test
    void putsDocumentWithApiKeyByDefault() throws Exception {
        try (LocalHttpServer server = new LocalHttpServer()) {
            DurableExecutionTelemetryRecord record = sampleRecord();
            ElasticExporter exporter = ElasticExporter.builder()
                    .endpoint(server.url("/"))
                    .apiKey("aWQ6a2V5")
                    .build();
            exporter.export(record);

            LocalHttpServer.Captured req = server.only();
            assertEquals("PUT", req.method);
            assertEquals("/durable-execution-telemetry/_doc/" + ENCODED_ARN, req.path);
            assertEquals("application/json", req.headers.getFirst("Content-Type"));
            assertEquals("ApiKey aWQ6a2V5", req.headers.getFirst("Authorization"));
            assertEquals(Json.stringify(record.toWireMap()), req.body);
            assertEquals(10_000_000, exporter.maxRecordSizeBytes());
        }
    }

    @Test
    void usesBasicAuthAndCustomIndex() throws Exception {
        try (LocalHttpServer server = new LocalHttpServer()) {
            ElasticExporter.builder()
                    .endpoint(server.url(""))
                    .auth(ElasticExporter.Auth.BASIC)
                    .username("elastic")
                    .password("secret")
                    .indexName("custom-index")
                    .maxRecordSizeBytes(1234)
                    .build()
                    .export(sampleRecord());

            LocalHttpServer.Captured req = server.only();
            assertEquals("/custom-index/_doc/" + ENCODED_ARN, req.path);
            String expected =
                    "Basic " + Base64.getEncoder().encodeToString("elastic:secret".getBytes(StandardCharsets.UTF_8));
            assertEquals(expected, req.headers.getFirst("Authorization"));
        }
    }

    @Test
    void honorsMaxRecordSizeAndInjectedClient() {
        ElasticExporter exporter = ElasticExporter.builder()
                .endpoint("https://e.example")
                .apiKey("k")
                .maxRecordSizeBytes(1234)
                .httpClient(HttpClient.newHttpClient())
                .build();
        assertEquals(1234, exporter.maxRecordSizeBytes());
    }

    @Test
    void acceptsAnyTwoXxStatus() throws Exception {
        try (LocalHttpServer server = new LocalHttpServer()) {
            server.status = 201;
            ElasticExporter.builder()
                    .endpoint(server.url(""))
                    .apiKey("k")
                    .build()
                    .export(sampleRecord());
            assertEquals(1, server.requests.size());
        }
    }

    @Test
    void throwsWithStatusAndDetailOnFailure() throws Exception {
        try (LocalHttpServer server = new LocalHttpServer()) {
            server.status = 403;
            ElasticExporter exporter = ElasticExporter.builder()
                    .endpoint(server.url(""))
                    .apiKey("k")
                    .build();
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> exporter.export(sampleRecord()));
            assertTrue(e.getMessage().startsWith("Elastic index failed: 403"), e.getMessage());
            assertTrue(e.getMessage().contains("denied"), e.getMessage());
        }
    }

    @Test
    void requiresCredentialsForTheChosenAuth() {
        assertThrows(
                NullPointerException.class,
                () -> ElasticExporter.builder().endpoint("https://e.example").build());
        assertThrows(
                NullPointerException.class,
                () -> ElasticExporter.builder().apiKey("k").build());
        assertThrows(
                NullPointerException.class,
                () -> ElasticExporter.builder()
                        .endpoint("https://e.example")
                        .auth(ElasticExporter.Auth.BASIC)
                        .password("p")
                        .build());
        assertThrows(
                NullPointerException.class,
                () -> ElasticExporter.builder()
                        .endpoint("https://e.example")
                        .auth(ElasticExporter.Auth.BASIC)
                        .username("u")
                        .build());
    }

    @Test
    void parsesAuthValues() {
        assertEquals(ElasticExporter.Auth.BASIC, ElasticExporter.Auth.fromValue("basic"));
        assertEquals(ElasticExporter.Auth.API_KEY, ElasticExporter.Auth.fromValue("apiKey"));
        assertEquals("apiKey", ElasticExporter.Auth.API_KEY.value());
        IllegalArgumentException e =
                assertThrows(IllegalArgumentException.class, () -> ElasticExporter.Auth.fromValue("oauth"));
        assertTrue(e.getMessage().contains("Expected apiKey or basic."), e.getMessage());
    }

    @Test
    void wrapsTransportFailures() throws Exception {
        String url;
        try (LocalHttpServer server = new LocalHttpServer()) {
            url = server.url("");
        }
        ElasticExporter exporter =
                ElasticExporter.builder().endpoint(url).apiKey("k").build();
        IllegalStateException e = assertThrows(IllegalStateException.class, () -> exporter.export(sampleRecord()));
        assertEquals("Elastic index request failed", e.getMessage());
    }

    @Test
    void toStringOmitsSecrets() {
        String text = ElasticExporter.builder()
                .endpoint("https://e.example/")
                .apiKey("topsecretkey")
                .username("u")
                .password("topsecretpw")
                .build()
                .toString();
        assertFalse(text.contains("topsecret"), text);
        assertTrue(text.contains("https://e.example") && text.contains("apiKey"), text);
    }
}
