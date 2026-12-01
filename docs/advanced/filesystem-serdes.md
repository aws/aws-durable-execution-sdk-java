# Filesystem SerDes

`FileSystemSerDes` stores durable operation payloads on a shared filesystem and
checkpoints a small JSON file reference. It follows the .NET SDK's per-operation
serializer model and the JavaScript/Python SDKs' always/overflow storage modes.

## Availability

`FileSystemSerDes` is included in the main SDK artifact:

```xml
<dependency>
    <groupId>software.amazon.lambda.durable</groupId>
    <artifactId>aws-durable-execution-sdk-java</artifactId>
    <version>VERSION</version>
</dependency>
```

## Usage

```java
import java.nio.file.Path;
import java.util.Map;
import software.amazon.lambda.durable.config.StepConfig;
import software.amazon.lambda.durable.serde.FileSystemPathEncoding;
import software.amazon.lambda.durable.serde.FileSystemSerDes;
import software.amazon.lambda.durable.serde.FileSystemStorageMode;

var files = FileSystemSerDes.builder(Path.of("/mnt/efs/durable-payloads"))
        .storageMode(FileSystemStorageMode.OVERFLOW)
        .pathEncoding(FileSystemPathEncoding.HASH)
        .previewGenerator(value -> Map.of("characters", ((String) value).length()))
        .build();

var payload = context.step("load-document", String.class,
        stepContext -> documentStore.load(documentId),
        StepConfig.builder().serDes(files).build());
```

The serializer defaults to `ALWAYS`, `URI`, and `JacksonSerDes`. Set
`.delegate(customSerDes)` to preserve a custom serializer's encoding. The delegate
receives the explicit serialization context, and its returned string is stored
unchanged as UTF-8. A null serialized string remains null without creating a file.
Custom delegates and preview generators must support concurrent use.

| Option | Behavior |
| --- | --- |
| `ALWAYS` | Write every non-null serialized payload to a file. |
| `OVERFLOW` | Store an inline envelope up to 255 KiB; offload larger envelopes. The size includes JSON escaping and UTF-8 encoding. |
| `URI` | Percent-encode each slash-separated ARN segment and the entire entity ID. Human-readable paths retain the full ARN identity. Long names may exceed filesystem limits. |
| `HASH` | SHA-256 the full ARN and entity ID into fixed-length path segments. |
| `previewGenerator` | Add a small JSON object alongside a file pointer. Return null to omit it. Previews are visible in checkpoint APIs; include only intended fields. |

A pointer plus preview must also fit within 255 KiB. Oversized previews fail
serialization before any file is written. Preview failures propagate.

## Operations and external boundaries

Configure `serDes(files)` on `StepConfig`, `RunInChildContextConfig`, `MapConfig`,
`ParallelBranchConfig`, or `WaitForConditionConfig`. Step exceptions are offloaded
through the same serializer with a separate entity identity. Polling states
share one file, so each poll replaces the previous state (last write wins).

Like the .NET filesystem serializer, this implementation requires operation
context. Do not use it as `DurableConfig.withSerDes(files)`: the global serializer
also handles ordinary Lambda input and final output without operation identity.
Keep handler inputs/outputs small and normally encoded. Calling the two original
context-free SerDes methods throws a descriptive `SerDesException`.

`CallbackConfig.serDes(files)` and `InvokeConfig.serDes(files)` expect the producer
to supply a filesystem envelope. The consumer reads a `file` envelope from the path
it builds for its own execution and operation, so a producer should send an inline
`{"data":"<JSON>"}` envelope, for example from an `OVERFLOW` serializer. `OVERFLOW`
stores an inline envelope up to 255 KiB, including escaping; a larger payload still
overflows to a `file` envelope under the producer's identity. The consumer reads its
own file, so this inline route only carries payloads under that
limit:

```java
import software.amazon.lambda.durable.serde.FileSystemSerDes;
import software.amazon.lambda.durable.serde.FileSystemStorageMode;
import software.amazon.lambda.durable.serde.SerDesContext;

var inline = FileSystemSerDes.builder(base).storageMode(FileSystemStorageMode.OVERFLOW).build();
var envelope = inline.serialize(value,
        new SerDesContext(durableExecutionArn, "external/approval/result"));
// Send envelope as the callback result, or return it from the invoked function.
```

A producer can still offload a payload over that limit, by serializing it with a
`SerDesContext` naming the **consumer's own** execution ARN and the exact entity
value the consumer reads: `operation/<id>/result` for a callback or invoke result,
`operation/<id>/invoke-payload` for an invoke request. The producer also needs the
same `basePath` and `pathEncoding`. A `file` envelope written under any other
identity, including the producer's own, is not read. Ordinary JSON
callback/invoke results are not automatically interpreted as filesystem envelopes.
For a normal JSON invoke request with an offloaded response, explicitly set
`InvokeConfig.payloadSerDes(new JacksonSerDes())` and `.serDes(files)`. Offloading
the request itself with `.payloadSerDes(files)` means the invoked function must
decode that envelope with the **caller's** execution ARN and operation ID, the
identity `InvokeOperation` wrote the payload under, not its own.

Test runners support an explicit serializer when inspecting a step result:

```java
var document = result.getOperation("load-document").getStepResult(String.class, files);
```

The runner supplies the execution ARN and operation entity ID. This works with
local and cloud snapshots, including asynchronous cloud executions; cloud reads
require access to the same mounted payload files. The global serializer still
handles ordinary handler input/output and result reads without an override.
Use `getStepDetails().result()` to inspect the raw checkpoint string. See
[custom SerDes inspection](testing.md#inspecting-results-with-a-custom-serdes).

## Storage and replay

Use a durable, shared mount such as EFS, with the same `basePath` on every
execution environment. Lambda `/tmp` is ephemeral and unsuitable for production
replay. Filesystems with delayed remote synchronization, including S3 Files, can
lose recent writes on runtime failure; local flush completion does not remove
that storage-specific durability limitation.

Each entity has one file. A successful serialization writes it, closes and flushes
it, then returns its pointer. A later write for the same execution and entity
replaces the file (last write wins), so an earlier envelope reads the newer value.
For example, if a polling state is written but its checkpoint then fails, replay
reads that newer state. Concurrent writes to one entity can leave a torn file.
New files are created with owner-only permissions where the filesystem supports them.
A failed write never deletes the file, but one that fails partway can leave it
partial or empty.

Files are never automatically deleted, including after completion. Retain them
for the complete execution and replay lifetime and arrange external cleanup for
completed and abandoned executions.

The `file` path in an envelope is for people who browse the mount. Readers do not
open that path. They rebuild it from the base path, the execution ARN and the entity
ID, the same way the writer did. An envelope that names another execution's or
entity's file reads this execution's and entity's file instead, and fails if there
is none. A callback or invoke producer that sends a `file` envelope must have written
it with a `FileSystemSerDes` that used the consumer's execution ARN and entity ID and
the same `basePath` and `pathEncoding`. The `basePath` and `pathEncoding`
must stay the same for an execution's replay lifetime, because the path is rebuilt
from them.

The mount and base directory must be controlled by the application. Readers ignore the
envelope's file path and reject symlinks in the rebuilt path; writers reject
symlink execution directories and symlink files. These checks do not isolate the application from
other processes that can modify its mount. Filesystem permissions and retention
remain the application's responsibility. Missing files and I/O failures surface
as `SerDesException` with their original cause.

Executions that wrote files with an earlier SDK version cannot be read after
upgrading, because those file names carry a write ID. Let in-flight executions
finish before upgrading.

## Checkpoint format

```json
{"data":"<delegate-serialized string>"}
{"file":"<absolute path to the entity's payload file>"}
{"file":"<absolute path>","preview":{"characters":400000}}
```

The writer emits an absolute path. Readers ignore it, so any non-blank string is accepted.

Exactly one string field, `data` or `file`, is required. Inline data is a JSON
string containing the delegate payload, not an embedded JSON object. A file
contains the delegate payload itself. Null values use the existing null SerDes
representation. Switching serializers for a running execution requires preserving
its original checkpoint format and storage access.

This matches the JavaScript/Python envelope shape with JSON delegates; it is not
a claim of cross-language replay compatibility. In particular, .NET's inline
format uses base64 bytes.

## Validation

```bash
mvn -pl sdk-integration-tests -am \
    -Dtest=FileSystemSerDesTest,FileSystemSerDesIntegrationTest \
    -Dsurefire.failIfNoSpecifiedTests=false test
```

These tests use temporary local directories to validate serialization and replay.
They do not validate deployed EFS permissions or a mount's remote persistence.
