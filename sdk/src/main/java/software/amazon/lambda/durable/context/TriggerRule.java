// Copyright Amazon.com, Inc. or its affiliates. All Rights Reserved.
// SPDX-License-Identifier: Apache-2.0
package software.amazon.lambda.durable.context;

import software.amazon.lambda.durable.annotations.Experimental;

/** Decides from the states of its upstream tasks whether a DAG task runs. */
@Experimental
public enum TriggerRule {
    /** Runs when every upstream task succeeded. */
    ALL_SUCCESS
}
