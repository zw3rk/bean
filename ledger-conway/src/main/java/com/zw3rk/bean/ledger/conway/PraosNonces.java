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

/**
 * The Praos chain-level nonces (the {@code PraosState} in a snapshot's
 * headerState), which drive randomness and VRF leader election:
 *
 * <ul>
 *   <li>{@code epoch} — seeds {@code mkInputVRF} for leadership this epoch;
 *   <li>{@code evolving} — accumulates each applied block's VRF contribution;
 *   <li>{@code candidate} — the evolving nonce, frozen a randomness-stability
 *       window before the epoch ends; it seeds the next epoch;
 *   <li>{@code lab} — the last applied block's header hash, as a nonce;
 *   <li>{@code lastEpochBlock} — the previous epoch's last-block nonce, combined
 *       with {@code candidate} to form the next epoch nonce.
 * </ul>
 *
 * Verified against ouroboros-consensus {@code Ouroboros.Consensus.Protocol.Praos}
 * (tickChainDepState / reupdateChainDepState).
 */
public record PraosNonces(
    Nonce epoch, Nonce evolving, Nonce candidate, Nonce lab, Nonce lastEpochBlock) {

  /**
   * Apply a block: the evolving nonce absorbs the block's VRF output
   * ({@code evolving ⭒ fromVrfOutput(output)}). The candidate-nonce freeze
   * (slot-dependent) and the lab update are handled by the full header rule.
   */
  public PraosNonces evolveWith(byte[] vrfOutput) {
    return new PraosNonces(
        epoch, evolving.combine(Nonce.fromVrfOutput(vrfOutput)), candidate, lab, lastEpochBlock);
  }

  /** The next epoch's nonce at a boundary: {@code candidate ⭒ lastEpochBlock}. */
  public Nonce nextEpochNonce() {
    return candidate.combine(lastEpochBlock);
  }
}
