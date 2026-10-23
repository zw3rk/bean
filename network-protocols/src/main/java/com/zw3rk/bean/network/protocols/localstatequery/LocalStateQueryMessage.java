/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.zw3rk.bean.network.protocols.localstatequery;

/**
 * The Node-to-Client LocalStateQuery messages (mini-protocol 7), per {@code
 * local-state-query.cddl}:
 *
 * <pre>
 *   msgAcquire   = [0, point] / [8]   ; client: acquire a state at a point, or [8] the volatile tip
 *   msgAcquired  = [1]                ; server: acquired
 *   msgFailure   = [2, failure]       ; server: 0 = pointTooOld, 1 = pointNotOnChain
 *   msgQuery     = [3, query]         ; client: a (block-specific) query
 *   msgResult    = [4, result]        ; server: the (block-specific) result
 *   msgRelease   = [5]                ; client: release the acquired state
 *   msgReAcquire = [6, point] / [9]   ; client: re-acquire at a point, or [9] the volatile tip
 *   msgDone      = [7]                ; client: close the protocol
 * </pre>
 *
 * <p>The {@code query} and {@code result} payloads are opaque CBOR at the protocol level (the CDDL
 * leaves them unspecified — they are HardFork/era-specific); a {@link LocalStateQueryHandler}
 * interprets them. {@code point = [] / [slot, hash]}; a {@code null} {@code pointCbor} below is the
 * {@code [8]}/{@code [9]} "volatile tip" variant (no point), which is what a modern {@code
 * cardano-cli} sends.
 */
public sealed interface LocalStateQueryMessage {

  /**
   * {@code [0, point]} (acquire a specific point), {@code [8]}, or {@code [10]} (immutable tip).
   */
  record Acquire(byte[] pointCbor, boolean immutableTip) implements LocalStateQueryMessage {
    public Acquire {
      if (pointCbor != null) pointCbor = pointCbor.clone();
      if (pointCbor != null && immutableTip) {
        throw new IllegalArgumentException(
            "acquire cannot name both a point and the immutable tip");
      }
    }

    /**
     * {@code [0, point]} (acquire a specific point) or {@code [8]} when {@code pointCbor} is null.
     */
    public Acquire(byte[] pointCbor) {
      this(pointCbor, false);
    }

    /** {@code [10]} — acquire the immutable tip. */
    public static Acquire ofImmutableTip() {
      return new Acquire(null, true);
    }
  }

  /** {@code [1]} — the state was acquired. */
  record Acquired() implements LocalStateQueryMessage {}

  /** {@code [2, failure]} — {@code 0} pointTooOld, {@code 1} pointNotOnChain. */
  record Failure(int code) implements LocalStateQueryMessage {}

  /** {@code [3, query]} — a query, opaque CBOR for the handler to interpret. */
  record Query(byte[] queryCbor) implements LocalStateQueryMessage {
    public Query {
      queryCbor = queryCbor.clone();
    }
  }

  /** {@code [4, result]} — the query result, opaque CBOR. */
  record Result(byte[] resultCbor) implements LocalStateQueryMessage {
    public Result {
      resultCbor = resultCbor.clone();
    }
  }

  /** {@code [5]} — release the acquired state (back to idle, still connected). */
  record Release() implements LocalStateQueryMessage {}

  /** {@code [6, point]}, {@code [9]}, or {@code [11]} (re-acquire the immutable tip). */
  record ReAcquire(byte[] pointCbor, boolean immutableTip) implements LocalStateQueryMessage {
    public ReAcquire {
      if (pointCbor != null) pointCbor = pointCbor.clone();
      if (pointCbor != null && immutableTip) {
        throw new IllegalArgumentException(
            "re-acquire cannot name both a point and the immutable tip");
      }
    }

    /** {@code [6, point]} (re-acquire a specific point) or {@code [9]} when null. */
    public ReAcquire(byte[] pointCbor) {
      this(pointCbor, false);
    }

    /** {@code [11]} — re-acquire the immutable tip. */
    public static ReAcquire ofImmutableTip() {
      return new ReAcquire(null, true);
    }
  }

  /** {@code [7]} — close the protocol. */
  record Done() implements LocalStateQueryMessage {}

  /** {@code failure} codes (acquire failure reasons). */
  int FAILURE_POINT_TOO_OLD = 0;

  int FAILURE_POINT_NOT_ON_CHAIN = 1;
}
