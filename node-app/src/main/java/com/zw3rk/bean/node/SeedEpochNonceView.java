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
package com.zw3rk.bean.node;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import java.util.function.LongSupplier;

/**
 * The {@link EpochNonceView} for the <b>single-peer from-genesis devnet</b> producer path — the
 * case with <em>no snapshot</em> (so no {@link HeaderMonitor}) and no multi-peer {@link
 * LiveEpochNonce}.
 *
 * <p>There, bean's block producer self-maintains the <b>genesis seed epoch nonce</b> (the neutral
 * nonce — proto-devnet {@code extraEntropy NeutralNonce}) and folds only its own forged blocks
 * ({@code ProducerWiring.resolveFollowEpochNonce} returns {@code null} on this path). So the
 * leadership-schedule emitter must compute leader slots with that <em>same</em> seed η to
 * faithfully mirror what the producer forges. This view yields the seed η for the chain's current
 * epoch (read from the live tip slot via {@code tipSlot}) and {@code null} for any other epoch —
 * the same {@link LiveEpochNonce#forEpoch} contract.
 *
 * <p><b>Note (η provenance).</b> On a from-genesis devnet there is no network-derived η without a
 * snapshot, so this seed η is the neutral nonce, not a network-folded one — the schedule is "what
 * bean's producer forges", which on an all-bean chain is also the network's, but on a chain whose η
 * has evolved from non-bean blocks would differ. Immutable + thread-safe (the seed bytes are
 * copied; {@code tipSlot} is read live).
 */
public final class SeedEpochNonceView implements EpochNonceView {

  private final byte[] seedEta; // the genesis seed epoch nonce (neutral on a from-genesis devnet)
  private final EpochSchedule epochs;
  private final LongSupplier tipSlot; // the chain tip's absolute slot (< 0 ⇒ origin / no block yet)

  /**
   * @param seedEta the producer's seed epoch nonce (defensively copied)
   * @param epochs the from-genesis epoch schedule ({@link EpochSchedule#fromGenesis})
   * @param tipSlot the live chain-tip absolute slot; a value {@code < 0} means no block yet
   */
  public SeedEpochNonceView(byte[] seedEta, EpochSchedule epochs, LongSupplier tipSlot) {
    this.seedEta = seedEta.clone();
    this.epochs = epochs;
    this.tipSlot = tipSlot;
  }

  @Override
  public long currentEpoch() {
    long slot = tipSlot.getAsLong();
    return slot < 0 ? Long.MIN_VALUE : epochs.epochOf(slot);
  }

  @Override
  public byte[] forEpoch(long epoch) {
    long cur = currentEpoch();
    return (cur != Long.MIN_VALUE && epoch == cur) ? seedEta.clone() : null;
  }

  @Override
  public byte[] nextEpochNonce() {
    // On a from-genesis devnet the candidate stays neutral until a bean block is folded, so the
    // next
    // epoch's projected η is the same seed. The emitter withholds it until the next epoch's
    // randomness window has frozen anyway, so this is only a placeholder.
    return seedEta.clone();
  }

  @Override
  public long networkTipSlot() {
    long slot = tipSlot.getAsLong();
    return slot < 0 ? Long.MIN_VALUE : slot;
  }
}
