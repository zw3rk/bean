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
 * Answers a LocalStateQuery query: opaque query CBOR in, opaque result CBOR out. The protocol
 * server ({@link LocalStateQueryServer}) stays generic over the (HardFork/era-specific) query
 * encodings; the node supplies an implementation that decodes the query and produces the result
 * from genesis, the chain tip and (where loaded) the ledger state.
 */
@FunctionalInterface
public interface LocalStateQueryHandler {

  /**
   * Answer {@code queryCbor}, returning the result as one CBOR item (spliced verbatim into {@code
   * [4, result]}). Implementations should throw for a query they cannot serve; the server turns
   * that into a protocol error (tearing down just this connection).
   */
  byte[] answer(byte[] queryCbor);

  /**
   * As {@link #answer(byte[])}, for a caller that can say whether the client connection is still
   * open. A handler that may block (a query parked until the ledger is bound, ZD82) polls {@code
   * connectionOpen} and gives up with a {@link RuntimeException} once it turns false, so a gone
   * client does not hold its server thread and connection slot. The default ignores it.
   */
  default byte[] answer(byte[] queryCbor, java.util.function.BooleanSupplier connectionOpen) {
    return answer(queryCbor);
  }

  /**
   * Answer {@code queryCbor} by writing the full {@code [4, result]} message bytes to {@code
   * out} (framing included), returning true. A handler without a streamed form returns false
   * without writing anything, and the server falls back to {@link #answer(byte[])}. R4/B2: only
   * the GB-scale tag-8 reply streams (bounded heap); every other query keeps the materialised
   * path, so a false here never changes its bytes.
   */
  default boolean answerTo(
      byte[] queryCbor,
      java.io.OutputStream out,
      java.util.function.BooleanSupplier connectionOpen) {
    return false;
  }

  /** The outcome of an {@code MsgAcquire}/{@code MsgReAcquire} for a specific point. */
  enum AcquireOutcome {
    /** The point is the state this handler serves. */
    ACQUIRED(-1),
    /**
     * The point is older than the state this handler serves ({@code AcquireFailurePointTooOld}).
     */
    POINT_TOO_OLD(0),
    /** The point is not on the served chain ({@code AcquireFailurePointNotOnChain}). */
    POINT_NOT_ON_CHAIN(1);

    private final int failureCode;

    AcquireOutcome(int failureCode) {
      this.failureCode = failureCode;
    }

    /** The {@code MsgFailure} code, or {@code -1} for {@link #ACQUIRED}. */
    public int failureCode() {
      return failureCode;
    }
  }

  /**
   * Decide whether the state at {@code pointCbor} (one CBOR point, {@code []} or {@code [slot,
   * hash]}) can be acquired. The server answers {@code MsgAcquired} only for {@link
   * AcquireOutcome#ACQUIRED}; every {@link #answer} then reads the one state this handler serves,
   * so a handler that keeps only the tip must refuse any other point rather than answer from the
   * wrong state. The volatile-tip acquire never reaches here. The default accepts every point (a
   * handler with no notion of a served point, such as a test double).
   */
  default AcquireOutcome acquire(byte[] pointCbor) {
    return AcquireOutcome.ACQUIRED;
  }

  /**
   * Decide whether the immutable tip (N2C v16+, {@code MsgAcquireImmutableTip}/{@code
   * MsgReAcquireImmutableTip}) can be acquired. The default accepts it (a handler with no notion of
   * a served point, such as a test double).
   */
  default AcquireOutcome acquireImmutableTip() {
    return AcquireOutcome.ACQUIRED;
  }

  /**
   * Capture the session-pinned view for an {@code Acquire}/{@code ReAcquire} the server just
   * accepted (NET3-2): the server answers every {@code MsgQuery} of that session from the returned
   * handler — refreshed on the next {@code ReAcquire}, dropped on {@code Release}/{@code Done} — so
   * all queries in one {@code Acquired} session observe one ledger view even as the node adopts
   * blocks or rolls back between calls. The default returns {@code this} (a handler with no
   * retained live state, such as a test double); a handler reading mutable node state must return a
   * view frozen at this call.
   */
  default LocalStateQueryHandler snapshotForSession() {
    return this;
  }

  /**
   * HC22: the handler for a connection that negotiated NodeToClient {@code version} (16..23, the
   * number without bit 15). Upstream builds the state-query codec from the negotiated version, and
   * some results are encoded per version (ouroboros-consensus {@code 0ce94ef21} {@code
   * Shelley/Ledger/Query.hs:1105-1125}). The default returns {@code this} (a handler whose answers
   * do not depend on the version).
   */
  /**
   * HC21: the result of an atomic acquire — the outcome and, when acquired, the handler bound to
   * the acquired state for the whole session, plus what releases that state. Upstream opens a
   * read-only forker at the target and answers every query of the session from it, closing it on
   * {@code MsgRelease}, before a re-acquire, and when the connection ends (ouroboros-consensus
   * 0ce94ef21 {@code MiniProtocol/LocalStateQuery/Server.hs:43-81}).
   *
   * @param outcome {@link AcquireOutcome#ACQUIRED} or the failure
   * @param session the session's handler when acquired, else {@code null}
   * @param release releases the acquired state; idempotent; a no-op on failure
   */
  record Acquisition(AcquireOutcome outcome, LocalStateQueryHandler session, Runnable release) {
    public Acquisition {
      java.util.Objects.requireNonNull(outcome, "outcome");
      java.util.Objects.requireNonNull(release, "release");
      if ((outcome == AcquireOutcome.ACQUIRED) != (session != null)) {
        throw new IllegalArgumentException("a session exactly when acquired");
      }
    }

    /** A failed acquire: nothing is held. */
    public static Acquisition failed(AcquireOutcome outcome) {
      return new Acquisition(outcome, null, () -> {});
    }
  }

  /**
   * HC21: resolve the target and bind the session in one step, so the state the session answers
   * from is exactly the state the acquire resolved. {@code pointCbor} is the decoded point of a
   * {@code SpecificPoint} target, {@code null} for {@code VolatileTip}; {@code immutableTip} names
   * {@code ImmutableTip}. The default composes {@link #acquire}, {@link #acquireImmutableTip} and
   * {@link #snapshotForSession}; a handler that retains past states overrides it.
   */
  default Acquisition acquireSession(byte[] pointCbor, boolean immutableTip) {
    AcquireOutcome outcome =
        immutableTip
            ? acquireImmutableTip()
            : (pointCbor == null ? AcquireOutcome.ACQUIRED : acquire(pointCbor));
    if (outcome != AcquireOutcome.ACQUIRED) {
      return Acquisition.failed(outcome);
    }
    return new Acquisition(outcome, snapshotForSession(), () -> {});
  }

  default LocalStateQueryHandler forNodeToClientVersion(int version) {
    return this;
  }
}
