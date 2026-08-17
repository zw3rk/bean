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
package com.zw3rk.bean.diagnostics.checkpoint;


import com.zw3rk.bean.network.protocols.Point;
import java.util.Objects;

/**
 * A consistent ledger-state checkpoint bundle (task #157, work-package B): the settled point it was
 * captured at, plus the two components that only the codecs in the later wiring layer understand.
 *
 * <p><b>Scope — WP-B is opaque-blob plumbing only.</b> {@link #sigma()} and {@link #governance()}
 * are caller-supplied {@code byte[]} blobs; this record and {@link LedgerCheckpointStore} never
 * inspect, decode, or interpret their contents — they are produced by {@code
 * LedgerStateCheckpointCodec} (σ) and the WP-A governance codec, and decoded again only by the
 * WP-C/D/F wiring layer. That separation is deliberate: the bundle store's correctness (atomicity,
 * integrity, fail-safe reload) is independent of whatever ledger schema the codecs evolve to.
 *
 * <p><b>η and UTxO are intentionally NOT carried here.</b> Per {@code
 * lode/plan/157-ledger-checkpoint-resume.md} §Design, the Praos nonce state keeps its own existing
 * settled-tip sidecar ({@code PraosNonceCheckpoint}, task #78) and the live UTxO keeps its own
 * point-file ({@code SnapshotUtxoLsm}); the wiring layer cross-validates all three by comparing
 * {@link #settledPoint()} against those sidecars' points rather than duplicating their payloads
 * into this bundle.
 *
 * @param settledPoint the settled (ImmutableDb) chain point this bundle is consistent at — never
 *     rolled back, and expected to equal the #78 η checkpoint's point and the UTxO overlay's {@code
 *     highestFlushedSlot()} at cross-validation time (a wiring-layer concern, not enforced here)
 * @param sigma the opaque σ / stake-accounting blob ({@code
 *     LedgerStateCheckpointCodec.encode(LedgerState.Snapshot)}); never decoded by this type
 * @param governance the opaque governance-state blob (the WP-A {@code GovStateCheckpointCodec}
 *     output); never decoded by this type
 */
public record LedgerCheckpoint(Point settledPoint, byte[] sigma, byte[] governance) {

  /**
   * Defensive copies: the record shares no mutable array with its caller, and {@link Point} already
   * defensively copies its own hash in its compact constructor.
   */
  public LedgerCheckpoint {
    Objects.requireNonNull(settledPoint, "settledPoint");
    Objects.requireNonNull(sigma, "sigma");
    Objects.requireNonNull(governance, "governance");
    sigma = sigma.clone();
    governance = governance.clone();
  }

  /**
   * The opaque σ blob. <b>Returns a live reference, not a copy</b> — callers must not mutate the
   * returned array (it aliases this record's internal state; cloning on every read would be
   * wasteful for a blob that can be hundreds of megabytes on mainnet). A {@code byte[]}-carrying
   * record normally copies on both read and write; where a read copy is too expensive, the accessor
   * must say so explicitly — this warning is that documented exception, in place of a per-read
   * clone. The compact constructor above still copies on the way in.
   */
  @Override
  public byte[] sigma() {
    return sigma;
  }

  /**
   * The opaque governance blob. <b>Returns a live reference, not a copy</b> — callers must not
   * mutate the returned array (see {@link #sigma()}).
   */
  @Override
  public byte[] governance() {
    return governance;
  }
}
