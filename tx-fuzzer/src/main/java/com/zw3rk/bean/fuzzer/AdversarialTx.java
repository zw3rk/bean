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
package com.zw3rk.bean.fuzzer;

/**
 * A generated adversarial transaction together with the validity layer its defect lives at and what
 * a strict mempool must do with it — the "by-construction oracle": because the generator injected
 * the defect, we know the verdict without a reference node (lode/research/fuzzing/ §3).
 *
 * @param name a short label for diagnostics / shrunk reproducers
 * @param cbor the standalone transaction bytes ({@code [body, wits, is_valid, aux/null]}, or
 *     deliberately malformed); defensively copied — {@link #cbor()} returns the internal array
 * @param layer the validity layer the defect sits at
 * @param expect what a strict mempool must do
 * @param note a human-readable description of the defect (and, for {@link Expect#ACCEPT}
 *     leniencies, why bean tolerates it)
 */
public record AdversarialTx(
    String name, byte[] cbor, ValidityLayer layer, Expect expect, String note) {
  public AdversarialTx {
    cbor = cbor.clone();
  }

  /**
   * The validity ladder (lode/research/fuzzing/ §3): the rung at which the defect is detectable.
   */
  public enum ValidityLayer {
    /** Not well-formed CBOR (RFC 8949): truncated, wrong major type, depth/length bomb. */
    L0_CBOR,
    /**
     * Well-formed CBOR but off the Conway {@code transaction} grammar (wrong key/type, bad tag).
     */
    L1_CDDL,
    /**
     * Decodes, but fails a state-independent phase-1 check (fee, network id, conservation arith).
     */
    L2_STATELESS,
    /** Fails a check needing the UTxO set / ledger state (missing input, double-spend). */
    L3_STATEFUL,
    /** A malformed/forged cryptographic field (wrong-length or wrong-key/message witness). */
    CRYPTO
  }

  /** What a STRICT mempool must do with this transaction. */
  public enum Expect {
    /**
     * Fundamentally invalid regardless of ledger state — a strict mempool must REJECT whether it is
     * relaxed (witness-only) or full (phase-1). Accepting one is the Dugite-class bug (C4).
     */
    REJECT_ANY,
    /**
     * Invalid only against ledger state / protocol parameters — only the FULL-validation mempool
     * can reject it; a relaxed mempool (no tip/pparams) cannot judge it, so we assert only that
     * relaxed does not misbehave.
     */
    REJECT_FULL_ONLY,
    /**
     * Valid — the baseline, or a deviation bean intentionally tolerates (a documented decoder
     * leniency). Both modes must accept; a rejection here is an over-strict (C7) finding that would
     * wedge the follower against the real chain.
     */
    ACCEPT
  }
}
