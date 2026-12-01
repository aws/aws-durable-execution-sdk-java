// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.serde;

import static org.junit.jupiter.api.Assertions.*;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.Executors;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import software.amazon.lambda.durable.TypeToken;
import software.amazon.lambda.durable.exception.SerDesException;

class FileSystemSerDesTest {
    private static final SerDesContext CONTEXT = new SerDesContext(
            "arn:aws:lambda:us-east-1:123456789012:function:test:1/durable-execution/order/invocation",
            "operation/1/result");
    private static final SerDesContext OTHER_EXECUTION = new SerDesContext(
            "arn:aws:lambda:us-east-1:123456789012:function:test:1/durable-execution/other/invocation",
            "operation/1/result");
    private static final TypeToken<String> STRING = TypeToken.get(String.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    @TempDir
    Path directory;

    @ParameterizedTest
    @EnumSource(FileSystemPathEncoding.class)
    void roundTripsGenericValues(FileSystemPathEncoding encoding) throws Exception {
        var serDes = FileSystemSerDes.builder(directory).pathEncoding(encoding).build();
        var envelope = serDes.serialize(List.of("first", "日本語"), CONTEXT);
        var type = new TypeToken<List<String>>() {};
        assertEquals(List.of("first", "日本語"), serDes.deserialize(envelope, type, CONTEXT));
        assertEquals("[\"first\",\"日本語\"]", Files.readString(file(envelope)));
        assertTrue(file(envelope).isAbsolute());
    }

    @ParameterizedTest
    @EnumSource(FileSystemPathEncoding.class)
    void secondWriteOverwritesTheFirst(FileSystemPathEncoding encoding) throws Exception {
        var serDes = FileSystemSerDes.builder(directory).pathEncoding(encoding).build();
        var first = serDes.serialize("first", CONTEXT);
        var second = serDes.serialize("second", CONTEXT);
        assertEquals(file(first), file(second));
        assertEquals("second", serDes.deserialize(second, STRING, CONTEXT));
        assertEquals("second", serDes.deserialize(first, STRING, CONTEXT));
        try (var files = Files.walk(directory)) {
            assertEquals(1, files.filter(Files::isRegularFile).count());
        }
    }

    @Test
    void overflowMeasuresEscapedUtf8EnvelopeRatherThanCharacterCount() throws Exception {
        var serDes = FileSystemSerDes.builder(directory)
                .storageMode(FileSystemStorageMode.OVERFLOW)
                .build();
        for (var value : List.of("small", "x".repeat(260000), "é".repeat(140000), "\"".repeat(100000))) {
            var envelope = serDes.serialize(value, CONTEXT);
            boolean shouldOffload =
                    JSON.writeValueAsBytes(Map.of("data", JSON.writeValueAsString(value))).length > 255 * 1024;
            assertEquals(shouldOffload, JSON.readTree(envelope).has("file"));
            assertEquals(value, serDes.deserialize(envelope, STRING, CONTEXT));
        }
    }

    @Test
    void overflowBoundaryAndSmallPayloadsDoNotTouchFilesystem() throws Exception {
        var base = directory.resolve("unused");
        var serDes = FileSystemSerDes.builder(base)
                .storageMode(FileSystemStorageMode.OVERFLOW)
                .build();
        int overhead = JSON.writeValueAsBytes(Map.of("data", "\"\"")).length;
        var value = "x".repeat(255 * 1024 - overhead);
        assertTrue(JSON.readTree(serDes.serialize(value, CONTEXT)).has("data"));
        assertFalse(Files.exists(base));
        assertTrue(JSON.readTree(serDes.serialize(value + "x", CONTEXT)).has("file"));
    }

    @Test
    void preservesNullWithoutCreatingFiles() {
        var base = directory.resolve("unused");
        var serDes = FileSystemSerDes.builder(base).build();
        assertNull(serDes.serialize(null, CONTEXT));
        assertNull(serDes.deserialize(null, STRING, CONTEXT));
        assertFalse(Files.exists(base));
    }

    @Test
    void wrapsCustomEncodingAndGeneratesPreviewOnlyForFiles() throws Exception {
        var delegate = new JacksonSerDes() {
            @Override
            public String serialize(Object value) {
                return "prefix:" + super.serialize(value);
            }

            @Override
            public <T> T deserialize(String data, TypeToken<T> type) {
                return super.deserialize(data.substring("prefix:".length()), type);
            }
        };
        var serDes = FileSystemSerDes.builder(directory)
                .delegate(delegate)
                .previewGenerator(value -> Map.of("summary", "redacted"))
                .build();
        var envelope = serDes.serialize("secret", CONTEXT);
        assertEquals(
                "redacted",
                JSON.readTree(envelope).path("preview").path("summary").asText());
        assertEquals("prefix:\"secret\"", Files.readString(file(envelope)));
        assertEquals("secret", serDes.deserialize(envelope, STRING, CONTEXT));
        var inline = FileSystemSerDes.builder(directory)
                .delegate(delegate)
                .storageMode(FileSystemStorageMode.OVERFLOW)
                .previewGenerator(value -> {
                    throw new AssertionError("Inline values do not need previews");
                })
                .build();
        assertEquals("small", inline.deserialize(inline.serialize("small", CONTEXT), STRING, CONTEXT));
    }

    @Test
    void rejectsOversizedPreviewAndKeepsEarlierFile() throws Exception {
        var serDes = FileSystemSerDes.builder(directory)
                .previewGenerator(value -> Map.of("large", "big".equals(value) ? "x".repeat(256 * 1024) : "x"))
                .build();
        var first = serDes.serialize("small", CONTEXT);
        assertThrows(SerDesException.class, () -> serDes.serialize("big", CONTEXT));
        assertEquals("small", serDes.deserialize(first, STRING, CONTEXT));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "null",
                "[]",
                "{}",
                "not-json",
                "{\"data\":null}",
                "{\"file\":7}",
                "{\"file\":\"\"}",
                "{\"file\":\"a\",\"data\":\"b\"}"
            })
    void rejectsMalformedEnvelopes(String envelope) {
        var serDes = FileSystemSerDes.builder(directory).build();
        assertThrows(SerDesException.class, () -> serDes.deserialize(envelope, STRING, CONTEXT));
    }

    @Test
    void rejectsAmbiguousJsonAndPreservesWriteFailureCauses() throws Exception {
        var serDes = FileSystemSerDes.builder(directory).build();
        for (var envelope : List.of("{\"data\":\"1\"} {}", "{\"data\":\"1\",\"data\":\"2\"}")) {
            assertThrows(SerDesException.class, () -> serDes.deserialize(envelope, STRING, CONTEXT));
        }
        var blocked = FileSystemSerDes.builder(Files.writeString(directory.resolve("not-a-directory"), "file"))
                .build();
        var failure = assertThrows(SerDesException.class, () -> blocked.serialize("value", CONTEXT));
        assertInstanceOf(IOException.class, failure.getCause());
    }

    @Test
    void requiresExplicitIdentityEvenForNullAndInlineValues() {
        var serDes = FileSystemSerDes.builder(directory)
                .storageMode(FileSystemStorageMode.OVERFLOW)
                .build();
        assertThrows(SerDesException.class, () -> serDes.serialize("value"));
        assertThrows(SerDesException.class, () -> serDes.deserialize("{}", STRING));
        assertThrows(SerDesException.class, () -> serDes.serialize(null, null));
        assertThrows(SerDesException.class, () -> serDes.serialize("value", new SerDesContext("", "entity")));
        assertThrows(SerDesException.class, () -> serDes.serialize("value", new SerDesContext("arn", " ")));
    }

    @Test
    void ignoresEnvelopePathsAndRejectsMissingFiles() throws Exception {
        var base = directory.resolve("payloads");
        var serDes = FileSystemSerDes.builder(base).build();
        var outside = Files.writeString(directory.resolve("outside.json"), "\"outside\"");
        var paths = List.of(outside.toString(), base.resolve("../outside.json").toString(), "relative.json");
        for (var path : paths) {
            var error = assertThrows(SerDesException.class, () -> serDes.deserialize(envelope(path), STRING, CONTEXT));
            assertInstanceOf(IOException.class, error.getCause());
        }
        var own = serDes.serialize("self", CONTEXT);
        for (var path : paths) assertEquals("self", serDes.deserialize(envelope(path), STRING, CONTEXT));
        Files.delete(file(own));
        var error = assertThrows(SerDesException.class, () -> serDes.deserialize(own, STRING, CONTEXT));
        assertInstanceOf(IOException.class, error.getCause());
    }

    @Test
    void rejectsSymlinkFilesAndExecutionDirectories() throws Exception {
        var serDes = FileSystemSerDes.builder(directory).build();
        var envelope = serDes.serialize("value", CONTEXT);
        var path = file(envelope);
        Files.delete(path);
        Files.createSymbolicLink(path, Files.writeString(directory.resolve("other.json"), "\"other\""));
        assertThrows(SerDesException.class, () -> serDes.deserialize(envelope, STRING, CONTEXT));

        var base = directory.resolve("base");
        Files.createDirectory(base);
        Files.createSymbolicLink(base.resolve("execution"), directory);
        var other = FileSystemSerDes.builder(base).build();
        assertThrows(SerDesException.class, () -> other.serialize("value", new SerDesContext("execution", "entity")));
    }

    @Test
    void createsFilesWithOwnerOnlyPermissions() throws Exception {
        assumeTrue(directory.getFileSystem().supportedFileAttributeViews().contains("posix"));
        var serDes = FileSystemSerDes.builder(directory).build();
        var path = file(serDes.serialize("value", CONTEXT));
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(path));
    }

    @Test
    void rejectsSymlinkAtTheEntityFileOnOverwrite() throws Exception {
        var serDes = FileSystemSerDes.builder(directory).build();
        var path = file(serDes.serialize("value", CONTEXT));
        var other = Files.writeString(directory.resolve("other.json"), "\"other\"");
        Files.delete(path);
        Files.createSymbolicLink(path, other);
        assertThrows(SerDesException.class, () -> serDes.serialize("new", CONTEXT));
        assertEquals("\"other\"", Files.readString(other));
        var missing = directory.resolve("missing.json");
        Files.delete(path);
        Files.createSymbolicLink(path, missing);
        assertThrows(SerDesException.class, () -> serDes.serialize("new", CONTEXT));
        assertFalse(Files.exists(missing));
    }

    @Test
    void encodesTraversalAndSeparatesExecutionsAndRoles() throws Exception {
        var serDes = FileSystemSerDes.builder(directory).build();
        var paths = new ArrayList<Path>();
        for (var context : List.of(
                new SerDesContext("..", "../../result"),
                new SerDesContext(".", "../../result"),
                CONTEXT,
                new SerDesContext(CONTEXT.durableExecutionArn(), "operation/1/exception"),
                new SerDesContext(
                        CONTEXT.durableExecutionArn().replace("123456789012", "999999999999"), CONTEXT.entityId()))) {
            paths.add(file(serDes.serialize("value", context)));
        }
        assertEquals(paths.size(), paths.stream().distinct().count());
        assertTrue(paths.stream().allMatch(path -> path.normalize().startsWith(directory)));
    }

    @Test
    void hashSupportsLongIdentitiesAndConcurrentWrites() throws Exception {
        var serDes = FileSystemSerDes.builder(directory)
                .pathEncoding(FileSystemPathEncoding.HASH)
                .build();
        var context = new SerDesContext("arn/".repeat(1000), "entity/".repeat(1000));
        var executor = Executors.newFixedThreadPool(4);
        try {
            var tasks = new ArrayList<Callable<String>>();
            var contexts = new ArrayList<SerDesContext>();
            for (int i = 0; i < 16; i++) {
                var value = "value-" + i;
                var entity = new SerDesContext(context.durableExecutionArn(), context.entityId() + i);
                contexts.add(entity);
                tasks.add(() -> serDes.serialize(value, entity));
            }
            var results = executor.invokeAll(tasks);
            for (int i = 0; i < results.size(); i++) {
                var envelope = results.get(i).get();
                assertEquals("value-" + i, serDes.deserialize(envelope, STRING, contexts.get(i)));
                assertEquals(
                        64, file(envelope).getParent().getFileName().toString().length());
            }
        } finally {
            executor.shutdownNow();
        }
    }

    @ParameterizedTest
    @EnumSource(FileSystemPathEncoding.class)
    void readsOwnFileWhenEnvelopePointsToAnotherExecutionOrEntity(FileSystemPathEncoding encoding) throws Exception {
        var serDes = FileSystemSerDes.builder(directory).pathEncoding(encoding).build();
        var otherEntity = new SerDesContext(CONTEXT.durableExecutionArn(), "operation/2/result");
        for (var other : List.of(OTHER_EXECUTION, otherEntity)) {
            var otherEnvelope = serDes.serialize("other", other);
            assertThrows(SerDesException.class, () -> serDes.deserialize(otherEnvelope, STRING, CONTEXT));
            var own = file(serDes.serialize("self", CONTEXT));
            assertEquals("self", serDes.deserialize(otherEnvelope, STRING, CONTEXT));
            Files.delete(own);
        }
    }

    private static String envelope(String file) throws Exception {
        return JSON.writeValueAsString(Map.of("file", file));
    }

    private static Path file(String envelope) throws Exception {
        return Path.of(JSON.readTree(envelope).get("file").asText());
    }
}
