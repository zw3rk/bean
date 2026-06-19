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
package com.zw3rk.bean.ledger.conway;

import java.util.Optional;

/**
 * A sink notified of every {@link Mempool#admit} attempt, in any {@link AdmissionMode}, with the
 * mempool's verdict. It is the seam a passive sentry/listener plugs into to record transactions —
 * including invalid ones — without the node having to admit or forge them.
 *
 * <p>The default is {@link #NONE}: admission then builds no {@link Observation} at all, so there is
 * zero overhead on the hot path until an observer is registered.
 */
@FunctionalInterface
public interface TxObserver {

  /**
   * Notified once per admission attempt, after the mempool has decided. Implementations must not
   * throw — the mempool catches and ignores any exception so an observer can never break admission
   * — and should not block the admit path (a sentry should hand off to its own queue).
   */
  void observed(Observation observation);

  /** A no-op observer — the default; admission builds no {@link Observation} when it is set. */
  TxObserver NONE = observation -> {};

  /** The mempool's classification of a submitted transaction. */
  enum Verdict {
    /** Admitted (or already held): decodes and passes every check for the current mode. */
    ACCEPTED,
    /** Could not be decoded as a Conway transaction — fails CBOR/structure (validity layer L0). */
    MALFORMED,
    /**
     * Decoded, but failed validation (witness, phase-1, …): fundamentally or contextually invalid.
     */
    INVALID,
    /**
     * Refused on resource grounds, before/independent of validity: oversized blob or full mempool.
     */
    RESOURCE
  }

  /**
   * A classified submission.
   *
   * @param rawTx the exact bytes submitted (defensively copied; {@link #rawTx()} returns the
   *     internal array — do not mutate it)
   * @param txId the transaction id (Blake2b-256 of the body), empty when the bytes could not be
   *     decoded
   * @param verdict the mempool's classification
   * @param mode the admission mode in force when the transaction was submitted
   * @param reason the human-readable rejection text, empty ({@code ""}) for {@link
   *     Verdict#ACCEPTED}
   * @param structured the modelled {@link ConwayApplyTxErr} when one is available, else empty
   */
  record Observation(
      byte[] rawTx,
      Optional<byte[]> txId,
      Verdict verdict,
      AdmissionMode mode,
      String reason,
      Optional<ConwayApplyTxErr> structured) {
    public Observation {
      rawTx = rawTx.clone();
      // The id is an Optional<byte[]>; copy the wrapped array too so the observation is immutable.
      txId = txId.map(id -> id.clone());
    }
  }
}
