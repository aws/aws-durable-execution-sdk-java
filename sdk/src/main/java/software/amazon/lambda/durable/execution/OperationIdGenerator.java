// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.execution;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.concurrent.atomic.AtomicInteger;

/** Generates operation IDs for the durable operations. */
public class OperationIdGenerator {
    private final AtomicInteger operationCounter;
    private final String operationIdPrefix;
    private final String logicalOperationIdPrefix;

    public OperationIdGenerator(String contextId) {
        this(contextId, contextId);
    }

    /**
     * Creates a generator with separate native and logical prefixes. The native prefix is the context's hashed ID. The
     * logical prefix is the context's un-hashed logical ID. A null logical ID falls back to the native context ID.
     *
     * @param contextId the hashed operation ID of the context, or null for the root context
     * @param logicalContextId the un-hashed logical ID of the context, or null for the root context
     */
    public OperationIdGenerator(String contextId, String logicalContextId) {
        this.operationCounter = new AtomicInteger(0);
        this.operationIdPrefix = toPrefix(contextId);
        this.logicalOperationIdPrefix = toPrefix(logicalContextId != null ? logicalContextId : contextId);
    }

    private static String toPrefix(String contextId) {
        return contextId != null ? contextId + "-" : "";
    }

    /**
     * Hashes the given string using SHA-256
     *
     * @param rawId the string to hash
     * @return the hashed string
     */
    public static String hashOperationId(String rawId) {
        try {
            var messageDigest = MessageDigest.getInstance("SHA-256");
            var hash = messageDigest.digest(rawId.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new RuntimeException("failed to get next operation id, SHA-256 not available", e);
        }
    }

    /**
     * Returns the next logical operation ID before hashing. Increments an internal counter and concatenates it with the
     * logical context ID prefix ({@code logicalContextId + "-" + counter}). For root contexts the prefix is empty.
     *
     * @return the un-hashed logical operation ID
     */
    public String nextLogicalOperationId() {
        return logicalOperationIdPrefix + nextCounter();
    }

    /**
     * Returns the next native operation ID. Increments an internal counter, concatenates it with the hashed context ID
     * prefix, and SHA-256 hashes the result. This keeps the existing operation IDs for native operations.
     *
     * @return the hashed native operation ID
     */
    public String nextOperationId() {
        return hashOperationId(operationIdPrefix + nextCounter());
    }

    /** Returns the next native operation ID and its matching logical ID from one counter value. */
    public OperationIds nextOperationIds() {
        var counter = nextCounter();
        return new OperationIds(hashOperationId(operationIdPrefix + counter), logicalOperationIdPrefix + counter);
    }

    private String nextCounter() {
        return String.valueOf(operationCounter.incrementAndGet());
    }

    /** The native and logical operation IDs produced from the same counter value. */
    public record OperationIds(String operationId, String logicalOperationId) {}
}
