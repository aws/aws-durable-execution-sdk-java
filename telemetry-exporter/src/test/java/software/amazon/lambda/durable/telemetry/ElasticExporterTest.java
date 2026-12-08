// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.telemetry;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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
    @SuppressWarnings("unchecked")
    void honorsMaxRecordSizeAndInjectedClient() throws Exception {
        HttpClient client = mock(HttpClient.class);
        HttpResponse<String> ok = mock(HttpResponse.class);
        when(ok.statusCode()).thenReturn(200);
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(ok);
        ElasticExporter exporter = ElasticExporter.builder()
                .endpoint("https://e.example")
                .apiKey("k")
                .maxRecordSizeBytes(1234)
                .httpClient(client)
                .build();
        assertEquals(1234, exporter.maxRecordSizeBytes());

        exporter.export(sampleRecord());

        ArgumentCaptor<HttpRequest> sent = ArgumentCaptor.forClass(HttpRequest.class);
        verify(client).send(sent.capture(), any(HttpResponse.BodyHandler.class));
        assertEquals(
                "https://e.example/durable-execution-telemetry/_doc/" + ENCODED_ARN,
                sent.getValue().uri().toString());
    }

    @Test
    @SuppressWarnings("unchecked")
    void restoresInterruptFlagWhenExportIsInterrupted() throws Exception {
        HttpClient client = mock(HttpClient.class);
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenThrow(new InterruptedException("stop"));
        ElasticExporter exporter = ElasticExporter.builder()
                .endpoint("https://e.example")
                .apiKey("k")
                .httpClient(client)
                .build();
        try {
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> exporter.export(sampleRecord()));
            assertEquals("Elastic index request interrupted", e.getMessage());
            assertTrue(e.getCause() instanceof InterruptedException);
            assertTrue(Thread.currentThread().isInterrupted());
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void omitsDetailWhenErrorBodyIsEmpty() throws Exception {
        try (LocalHttpServer server = new LocalHttpServer()) {
            server.status = 403;
            server.replyBody = "";
            ElasticExporter exporter = ElasticExporter.builder()
                    .endpoint(server.url(""))
                    .apiKey("k")
                    .build();
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> exporter.export(sampleRecord()));
            assertEquals("Elastic index failed: 403", e.getMessage());
        }
    }

    @Test
    void truncatesErrorDetailTo500Characters() throws Exception {
        try (LocalHttpServer server = new LocalHttpServer()) {
            server.status = 500;
            server.replyBody = "a".repeat(500) + "b".repeat(100);
            ElasticExporter exporter = ElasticExporter.builder()
                    .endpoint(server.url(""))
                    .apiKey("k")
                    .build();
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> exporter.export(sampleRecord()));
            assertEquals("Elastic index failed: 500 \u2014 " + "a".repeat(500), e.getMessage());
        }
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
    void rejectsBlankCredentialsForTheChosenAuth() {
        assertThrows(
                IllegalArgumentException.class,
                () -> ElasticExporter.builder()
                        .endpoint("https://e.example")
                        .apiKey("")
                        .build());
        assertThrows(
                IllegalArgumentException.class,
                () -> ElasticExporter.builder()
                        .endpoint("https://e.example")
                        .auth(ElasticExporter.Auth.BASIC)
                        .username("")
                        .password("p")
                        .build());
        assertThrows(
                IllegalArgumentException.class,
                () -> ElasticExporter.builder()
                        .endpoint("https://e.example")
                        .auth(ElasticExporter.Auth.BASIC)
                        .username("u")
                        .password("")
                        .build());
    }

    @Test
    void rejectsInvalidEndpointsAtBuildTime() {
        assertThrows(
                IllegalArgumentException.class,
                () -> ElasticExporter.builder()
                        .endpoint("e.example")
                        .apiKey("k")
                        .build());
        assertThrows(
                IllegalArgumentException.class,
                () -> ElasticExporter.builder()
                        .endpoint("ftp://e.example")
                        .apiKey("k")
                        .build());
        assertThrows(
                IllegalArgumentException.class,
                () -> ElasticExporter.builder()
                        .endpoint("https:///path")
                        .apiKey("k")
                        .build());
        assertThrows(
                IllegalArgumentException.class,
                () -> ElasticExporter.builder()
                        .endpoint("https://e.example:bad")
                        .apiKey("k")
                        .build());
        assertThrows(
                IllegalArgumentException.class,
                () -> ElasticExporter.builder()
                        .endpoint("https://e.example:99999")
                        .apiKey("k")
                        .build());
        assertThrows(
                IllegalArgumentException.class,
                () -> ElasticExporter.builder()
                        .endpoint("https://e.example:0")
                        .apiKey("k")
                        .build());
        assertThrows(
                IllegalArgumentException.class,
                () -> ElasticExporter.builder()
                        .endpoint("https://e.example?token=x")
                        .apiKey("k")
                        .build());
        assertThrows(
                IllegalArgumentException.class,
                () -> ElasticExporter.builder()
                        .endpoint("https://e.example#frag")
                        .apiKey("k")
                        .build());
    }

    @Test
    void acceptsUppercaseScheme() {
        String text = ElasticExporter.builder()
                .endpoint("HTTPS://e.example:9243")
                .apiKey("k")
                .build()
                .toString();
        assertTrue(text.contains("HTTPS://e.example:9243"), text);
    }

    @Test
    void rejectsInvalidIndexNamesAtBuildTime() {
        for (String indexName : new String[] {"", " ", "bad/index", "bad?index", "bad#index"}) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> ElasticExporter.builder()
                            .endpoint("https://e.example")
                            .apiKey("k")
                            .indexName(indexName)
                            .build());
        }
    }

    @Test
    void rejectsNonPositiveMaxRecordSizeBytes() {
        assertThrows(
                IllegalArgumentException.class,
                () -> ElasticExporter.builder()
                        .endpoint("https://e.example")
                        .apiKey("k")
                        .maxRecordSizeBytes(0)
                        .build());
        assertThrows(
                IllegalArgumentException.class,
                () -> ElasticExporter.builder()
                        .endpoint("https://e.example")
                        .apiKey("k")
                        .maxRecordSizeBytes(-1)
                        .build());
    }

    @Test
    void trimsEndpoint() throws Exception {
        try (LocalHttpServer server = new LocalHttpServer()) {
            ElasticExporter exporter = ElasticExporter.builder()
                    .endpoint("  " + server.url("/") + "  ")
                    .apiKey("k")
                    .build();
            exporter.export(sampleRecord());
            assertEquals(1, server.requests.size());
        }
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

    @Test
    void toStringOmitsEndpointUserinfoAndPath() {
        String text = ElasticExporter.builder()
                .endpoint("https://user:pass@e.example:9243/secretpath")
                .apiKey("topsecretkey")
                .build()
                .toString();
        assertFalse(text.contains("user"), text);
        assertFalse(text.contains("pass"), text);
        assertFalse(text.contains("secret"), text);
        assertTrue(text.contains("https://e.example:9243"), text);
    }

    @Test
    void invalidAuthorizationHeaderErrorDoesNotLeakApiKey() throws Exception {
        for (String key : new String[] {"SECRETKEY\n", "SECRET\nKEY"}) {
            try (LocalHttpServer server = new LocalHttpServer()) {
                ElasticExporter exporter = ElasticExporter.builder()
                        .endpoint(server.url("/"))
                        .apiKey(key)
                        .build();
                IllegalStateException ex =
                        assertThrows(IllegalStateException.class, () -> exporter.export(sampleRecord()));
                assertEquals(
                        "Elastic request could not be built: the Authorization header value is not valid in an HTTP header",
                        ex.getMessage());
                assertEquals(null, ex.getCause());
                java.io.StringWriter sw = new java.io.StringWriter();
                ex.printStackTrace(new java.io.PrintWriter(sw));
                assertFalse(sw.toString().contains("SECRET"), sw.toString());
                assertEquals(0, ex.getSuppressed().length);
                assertTrue(server.requests.isEmpty());
            }
        }
    }

    @Test
    void timesOutWhenTheEndpointIsSlow() throws Exception {
        try (LocalHttpServer server = new LocalHttpServer()) {
            server.delayMillis = 2_000;
            ElasticExporter exporter = ElasticExporter.builder()
                    .endpoint(server.url("/"))
                    .apiKey("aWQ6a2V5")
                    .timeoutMs(200L)
                    .build();
            long start = System.nanoTime();
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> exporter.export(sampleRecord()));
            assertInstanceOf(HttpTimeoutException.class, e.getCause());
            assertTrue((System.nanoTime() - start) / 1_000_000 < 1_500);
        }
    }

    @Test
    void requestTimeoutAppliesToInjectedClient() throws Exception {
        try (LocalHttpServer server = new LocalHttpServer()) {
            server.delayMillis = 2_000;
            ElasticExporter exporter = ElasticExporter.builder()
                    .endpoint(server.url("/"))
                    .apiKey("aWQ6a2V5")
                    .timeoutMs(200L)
                    .httpClient(HttpClient.newHttpClient())
                    .build();
            IllegalStateException e = assertThrows(IllegalStateException.class, () -> exporter.export(sampleRecord()));
            assertInstanceOf(HttpTimeoutException.class, e.getCause());
        }
    }
}
