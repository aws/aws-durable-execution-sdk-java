// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.operation;

import software.amazon.awssdk.services.lambda.model.Operation;
import software.amazon.lambda.durable.model.OperationIdentifier;
import software.amazon.lambda.durable.plugin.OperationEndInfo;
import software.amazon.lambda.durable.plugin.OperationInfo;
import software.amazon.lambda.durable.plugin.PluginInfoConverter;
import software.amazon.lambda.durable.plugin.UserFunctionStartInfo;

/**
 * Builds plugin hook payloads from the operation's effective type and sub-type. The callback container overrides
 * {@code getSubType()} because its identifier uses an internal enum constant with the CONTEXT operation type. The
 * conversion in {@link PluginInfoConverter} only sees the identifier enum, so this class replaces the type and sub-type
 * fields.
 *
 * <p>For every operation without an override the values are identical to the enum values.
 */
final class OperationPluginInfoFactory {
    private OperationPluginInfoFactory() {}

    static OperationInfo operationInfo(
            Operation operation, OperationIdentifier identifier, String parentId, String type, String subType) {
        var info = PluginInfoConverter.toOperationInfo(operation, identifier, parentId);
        return new OperationInfo(
                info.id(),
                info.name(),
                type,
                subType,
                info.parentId(),
                info.startTimestamp(),
                info.endTimestamp(),
                info.status(),
                info.isReplay());
    }

    static OperationEndInfo operationEndInfo(
            Operation operation,
            OperationIdentifier identifier,
            String parentId,
            boolean isReplay,
            Throwable error,
            String type,
            String subType) {
        var info = PluginInfoConverter.toOperationEndInfo(operation, identifier, parentId, isReplay, error);
        return new OperationEndInfo(
                info.id(),
                info.name(),
                type,
                subType,
                info.parentId(),
                info.startTimestamp(),
                info.endTimestamp(),
                info.status(),
                info.attempt(),
                info.isReplay(),
                info.error(),
                info.result());
    }

    static UserFunctionStartInfo userFunctionStartInfo(
            OperationIdentifier identifier,
            String parentId,
            boolean isReplay,
            Integer attempt,
            String type,
            String subType) {
        var info = PluginInfoConverter.toUserFunctionStartInfo(identifier, parentId, isReplay, attempt);
        return new UserFunctionStartInfo(
                info.id(),
                info.name(),
                type,
                subType,
                info.parentId(),
                info.startTimestamp(),
                info.isReplay(),
                info.attempt());
    }
}
