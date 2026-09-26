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

import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.math.BigInteger;
import java.util.Optional;

/**
 * The per-network Praos protocol constants this node validates and forges with, resolved ONCE from
 * the network's {@code shelley-genesis.json} (K-FPARAM, C-KESGEN).
 *
 * <p>Each of these used to be a compiled mainnet constant on at least one path: the active-slot
 * coefficient f was {@code 1/20} on the follow validators while the forge read the genesis, so one
 * process held two values of f; the randomness-stabilisation window was {@code 80·k}, which is
 * {@code ⌈4k/f⌉} only when f = 1/20; and {@code slotsPerKESPeriod}/{@code maxKESEvolutions} were
 * mainnet's 129 600 / 62 on both validate and forge. All coincide on the public networks. On a
 * genesis with f = 0.1 half the legitimate headers fail the leader threshold under ENFORCE and the
 * candidate nonce freezes at the wrong slot; on a genesis with {@code maxKESEvolutions: 60} bean
 * forges blocks at KES periods 60 and 61 that every other node rejects as {@code KESAfterEndOCERT}.
 *
 * <p><b>One value, threaded.</b> The composition root resolves this record once and hands the same
 * instance to the follow validators ({@code HeaderMonitor}, the multi-peer {@code
 * PeerHeaderValidator}s), the forge ({@code ProducerWiring}) and the leadership-schedule emitter.
 * {@link #requireSameActiveSlotCoeff} asserts the agreement at wiring, so a future second source
 * fails the boot instead of splitting the node's view of f.
 *
 * <p><b>Resolution</b> follows {@link SecurityParam}: the genesis is the only source and a boot
 * without one fails closed. The published values of the public networks survive only as a
 * cross-check that warns when a supplied genesis disagrees with its magic.
 *
 * @param securityParam k, the common-prefix bound (see {@link SecurityParam})
 * @param activeSlotCoeff f, as the exact rational the genesis decimal denotes ({@code 0.05 → 1/20},
 *     as cardano-node parses it), not the binary double nearest to it
 * @param slotsPerKesPeriod {@code slotsPerKESPeriod}
 * @param maxKesEvolutions {@code maxKESEvolutions}, the op-cert validity bound in KES periods
 */
public record PraosParams(
    int securityParam, Ratio activeSlotCoeff, long slotsPerKesPeriod, int maxKesEvolutions) {

  private static final System.Logger LOG = System.getLogger(PraosParams.class.getName());

  /** The active-slot coefficient the public Cardano networks publish (0.05). */
  static final Ratio PUBLISHED_ACTIVE_SLOT_COEFF = Ratio.of(1, 20);

  /** The {@code slotsPerKESPeriod} the public Cardano networks publish. */
  static final long PUBLISHED_SLOTS_PER_KES_PERIOD = 129_600L;

  /** The {@code maxKESEvolutions} the public Cardano networks publish. */
  static final int PUBLISHED_MAX_KES_EVOLUTIONS = 62;

  public PraosParams {
    if (securityParam < 1) {
      throw new IllegalStateException("securityParam must be at least 1, got " + securityParam);
    }
    if (activeSlotCoeff.numerator().signum() <= 0
        || activeSlotCoeff.numerator().compareTo(activeSlotCoeff.denominator()) > 0) {
      throw new IllegalStateException(
          "activeSlotsCoeff must lie in (0, 1], got " + describe(activeSlotCoeff));
    }
    if (slotsPerKesPeriod < 1) {
      throw new IllegalStateException(
          "slotsPerKESPeriod must be at least 1, got " + slotsPerKesPeriod);
    }
    if (maxKesEvolutions < 1) {
      throw new IllegalStateException(
          "maxKESEvolutions must be at least 1, got " + maxKesEvolutions);
    }
  }

  /**
   * Resolve this network's Praos constants from its genesis.
   *
   * @throws IllegalStateException when no genesis was supplied (via {@link SecurityParam#resolve},
   *     so the refusal names the security parameter and {@code --shelley-genesis}), or when the
   *     genesis declares a value out of range
   */
  public static PraosParams resolve(long magic, Optional<ShelleyGenesis> genesis) {
    int k = SecurityParam.resolve(magic, genesis);
    ShelleyGenesis g = genesis.orElseThrow();
    if (g.maxKesEvolutions() > Integer.MAX_VALUE) {
      throw new IllegalStateException(
          "shelley-genesis maxKESEvolutions is out of range: " + g.maxKesEvolutions());
    }
    PraosParams p =
        new PraosParams(
            k, g.activeSlotCoeffRatio(), g.slotsPerKesPeriod(), (int) g.maxKesEvolutions());
    p.crossCheckPublished(magic);
    return p;
  }

  /**
   * The Praos randomness-stabilisation window {@code ⌈4k/f⌉} (cardano-ledger {@code
   * computeRandomnessStabilisationWindow}): the slots before an epoch's end at which the candidate
   * nonce freezes. {@code 80·k} when f = 1/20.
   */
  public long randomnessStabilisationWindow() {
    BigInteger num = BigInteger.valueOf(4L * securityParam).multiply(activeSlotCoeff.denominator());
    BigInteger[] qr = num.divideAndRemainder(activeSlotCoeff.numerator());
    BigInteger ceil = qr[1].signum() == 0 ? qr[0] : qr[0].add(BigInteger.ONE);
    return ceil.longValueExact();
  }

  /**
   * {@code 1/f} as the integer the reward calculation takes ({@code
   * LedgerState.computeRewardUpdate} divides the expected block count by it). The snapshot path
   * used a compiled 20 — a third copy of f beside the validators' and the forge's (KGP-RESIDUE).
   *
   * @throws IllegalStateException when f is not {@code 1/n}: the reward engine cannot represent any
   *     other f, and truncating {@code 1/f} would compute every pool's expected blocks, and so its
   *     rewards, wrong without a word
   */
  public static long rewardSlotCoeffInverse(Ratio activeSlotCoeff) {
    if (!activeSlotCoeff.numerator().equals(BigInteger.ONE)) {
      throw new IllegalStateException(
          "the reward calculation needs f = 1/n, but the genesis declares f = "
              + describe(activeSlotCoeff)
              + " (KGP-RESIDUE)");
    }
    return activeSlotCoeff.denominator().longValueExact();
  }

  /**
   * Fail the boot unless {@code other} — the f some other component was wired with — is exactly
   * this node's f. Two values of f in one process mean the forge elects itself on slots its own
   * validator (and every peer) rejects, or the reverse.
   *
   * @param site names the component, for the error message
   */
  public void requireSameActiveSlotCoeff(Ratio other, String site) {
    if (!activeSlotCoeff.equals(other)) {
      throw new IllegalStateException(
          "active-slot coefficient mismatch (K-FPARAM): "
              + site
              + " was wired with f = "
              + describe(other)
              + " but the genesis declares f = "
              + describe(activeSlotCoeff)
              + ". The forge and the validators must use one value of f.");
    }
  }

  private void crossCheckPublished(long magic) {
    if (SecurityParam.published(magic).isEmpty()) {
      return; // not a published Cardano network: nothing to cross-check against
    }
    boolean agrees =
        activeSlotCoeff.equals(PUBLISHED_ACTIVE_SLOT_COEFF)
            && slotsPerKesPeriod == PUBLISHED_SLOTS_PER_KES_PERIOD
            && maxKesEvolutions == PUBLISHED_MAX_KES_EVOLUTIONS;
    if (!agrees) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "⚠️  the supplied shelley-genesis declares f=%s, slotsPerKESPeriod=%d,"
                  + " maxKESEvolutions=%d for magic %d, but that network publishes f=1/20, %d, %d"
                  + " — using the genesis values; check the genesis file is the right one for"
                  + " this network",
              describe(activeSlotCoeff),
              slotsPerKesPeriod,
              maxKesEvolutions,
              magic,
              PUBLISHED_SLOTS_PER_KES_PERIOD,
              PUBLISHED_MAX_KES_EVOLUTIONS));
    }
  }

  /** One log line describing the resolved constants. */
  public String describe() {
    return String.format(
        "k=%d, f=%s, stability window=%d slots, slotsPerKESPeriod=%d, maxKESEvolutions=%d",
        securityParam,
        describe(activeSlotCoeff),
        randomnessStabilisationWindow(),
        slotsPerKesPeriod,
        maxKesEvolutions);
  }

  private static String describe(Ratio r) {
    return r.numerator() + "/" + r.denominator();
  }
}
