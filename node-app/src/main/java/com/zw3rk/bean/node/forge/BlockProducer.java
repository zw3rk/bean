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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.EpochSchedule;
import java.time.Clock;
import java.util.Optional;
import java.util.function.LongFunction;

/**
 * The G7 producer core: drives the {@link ForgeLoop}/{@code ForgeService} per slot while
 * <b>maintaining the live Praos nonces across epoch boundaries</b> — the piece the standalone
 * {@code ForgeServeMain} devnet driver lacked (it forged with a single static epoch nonce, so it
 * could not produce a correct chain past the first boundary).
 *
 * <p>Each {@link #produce} tick: (1) advances the maintained nonces to the wall-clock slot's epoch
 * ({@link PraosNonces#tickEpoch}), so the epoch nonce η handed to the forge is the one this epoch's
 * leadership VRF uses; (2) forges the slot if this pool leads it (delegating leadership + KES/VRF to
 * the injected {@link ForgeFn}); (3) on a forged block, folds its VRF output + prev-hash back into
 * the nonces ({@link PraosNonces#applyBlock}) — exactly as a follower derives them from the header —
 * so η evolves correctly into the next epoch.
 *
 * <p><b>Scope.</b> The maintained nonces fold the blocks THIS producer forges. That is exact for a
 * sole-producer chain (a private devnet, every block bean's). On a multi-producer network the
 * followed blocks of OTHER producers must also be folded into a shared chain-state — the unified
 * follow+produce nonce source — which is the remaining G7 step. {@code sigmaForEpoch} supplies this
 * pool's relative active stake σ for an epoch (the live ledger tracker on a real network, or a fixed
 * value on a sole-pool devnet); σ = 0 ⇒ leads nothing.
 *
 * <p>Single-owner (the node's producer thread); {@code produce} is {@code synchronized} as a guard.
 */
public final class BlockProducer {

  /** The leadership + forge step, injected so the nonce maintenance is testable without crypto. */
  @FunctionalInterface
  public interface ForgeFn {
    Optional<ForgeLoop.Forged> forge(Clock wallClock, byte[] epochNonce, Ratio sigma, Ratio f);
  }

  private final ForgeFn forge;
  private final SlotSource slots;
  private final EpochSchedule epochs;
  private final long stabilityWindow;
  private final Ratio activeSlotCoeff;
  private final LongFunction<Ratio> sigmaForEpoch;

  private PraosNonces nonces;
  private long currentEpoch;

  /** The current wall-clock slot — the same source the forge step uses, so they agree. */
  @FunctionalInterface
  public interface SlotSource {
    long currentSlot(Clock wallClock);
  }

  public BlockProducer(
      ForgeFn forge,
      SlotSource slots,
      EpochSchedule epochs,
      long stabilityWindow,
      Ratio activeSlotCoeff,
      PraosNonces seedNonces,
      long seedEpoch,
      LongFunction<Ratio> sigmaForEpoch) {
    this.forge = forge;
    this.slots = slots;
    this.epochs = epochs;
    this.stabilityWindow = stabilityWindow;
    this.activeSlotCoeff = activeSlotCoeff;
    this.nonces = seedNonces;
    this.currentEpoch = seedEpoch;
    this.sigmaForEpoch = sigmaForEpoch;
  }

  /**
   * Produce the current wall-clock slot if this pool leads it, maintaining the Praos nonces across
   * any epoch boundary crossed. Returns the forged block, or empty when not led / already handled.
   */
  public synchronized Optional<ForgeLoop.Forged> produce(Clock wallClock) {
    long slot = slots.currentSlot(wallClock);
    long epoch = epochs.epochOf(slot);
    while (currentEpoch < epoch) {
      nonces = nonces.tickEpoch(); // η_{E+1} = candidate ⭒ lastEpochBlock; candidate/evolving carry
      currentEpoch++;
    }
    byte[] epochNonce = nonces.epoch().value();
    Ratio sigma = sigmaForEpoch.apply(currentEpoch);

    Optional<ForgeLoop.Forged> forged = forge.forge(wallClock, epochNonce, sigma, activeSlotCoeff);
    forged.ifPresent(
        fg -> {
          byte[] prev = fg.prevHash();
          Nonce lab = (prev == null || prev.length == 0) ? Nonce.NEUTRAL : new Nonce(prev);
          nonces =
              nonces.applyBlock(
                  fg.vrfOutput(),
                  lab,
                  fg.slot(),
                  epochs.firstSlotOf(currentEpoch + 1),
                  stabilityWindow);
        });
    return forged;
  }

  /** The maintained Praos nonces (for tests / diagnostics). */
  public PraosNonces nonces() {
    return nonces;
  }

  /** The epoch the producer is currently in (advanced as boundaries are crossed). */
  public long currentEpoch() {
    return currentEpoch;
  }
}
