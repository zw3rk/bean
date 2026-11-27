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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;

/**
 * TPraos overlay (BFT/{@code d}-schedule) leadership — the genesis-sync plan's M8.2 leadership
 * layer, first slice. While decentralisation {@code d > 0}, a fraction of slots are <b>overlay</b>
 * slots issued by the federated genesis delegates rather than won by the stake VRF lottery; at
 * {@code d == 1} (e.g. Preview at genesis) <b>every</b> block is an overlay block. The necessary
 * leadership condition for an overlay block is that its issuer's cold key is a registered genesis
 * delegate.
 *
 * <p>{@link #isRegisteredGenesisDelegate} checks the membership condition; {@link
 * #expectedActiveOverlayDelegate} computes the <em>exact</em> slot→delegate assignment (faithful to
 * cardano-ledger {@code lookupInOverlaySchedule} = {@code isOverlaySlot} + {@code
 * classifyOverlaySlot}), verified to match real Preview blocks at {@code d == 1}. The {@code
 * 0 < d < 1} overlay-vs-stake split is now exact: {@link #isOverlaySlot} applies the exact-rational
 * {@code ceil(s·d)} step-up gate (per-epoch {@code d}) before the active-slot assignment, so a stake
 * slot is never mistaken for an overlay slot across the decentralisation transition. The
 * complementary stake VRF lottery (at {@code d == 0}) is {@link GenesisLeadership}.
 *
 * <p><b>QUARANTINE — off the production path (Bean Hardening Plan T11, finding F3).</b> Nothing
 * reachable from {@code FullNodeMain} calls this class; it is driven by {@link GenesisLeadership}, itself reached only from tests. Its output is
 * a leadership-schedule report — a <b>harness result, not consensus evidence</b>: the node never consults it to
 * accept, reject, forge or serve anything, and a divergence here cannot by itself corrupt node
 * state.
 *
 * <p>Keep it that way. This package is a <em>second</em> implementation of ledger semantics that
 * has to track Conway/Dijkstra rule changes by hand, in the module with no ledger test depth, so
 * wiring it into a follow or resume path puts a shadow ledger on the consensus path — the exact
 * hazard F3 names. If a production path needs this rule, take it from {@code ledger-conway} (or
 * {@code ledger-dijkstra}) instead of reaching in here.
 */
public final class OverlayLeadership {

  private OverlayLeadership() {}

  /**
   * Whether {@code issuerColdVkey} (a TPraos header's {@code issuer_vkey}) is a registered genesis
   * delegate of {@code genesis} — the necessary leadership condition for an overlay slot.
   */
  public static boolean isRegisteredGenesisDelegate(byte[] issuerColdVkey, ShelleyGenesis genesis) {
    String coldKeyHash = HexFormat.of().formatHex(Blake2b.hash224(issuerColdVkey));
    return genesis.delegateKeyHashes().contains(coldKeyHash);
  }

  /**
   * The cold-key hash of the genesis delegate the TPraos overlay schedule assigns to {@code slot},
   * or empty if {@code slot} is not an <em>active</em> overlay slot. Faithful to cardano-ledger
   * {@code classifyOverlaySlot}: with {@code d = decentralisationParam}, {@code asc =
   * activeSlotsCoeff}, and the epoch's first slot,
   *
   * <pre>
   *   ascInv     = floor(1 / asc)
   *   position   = ceil((slot - firstSlotOfEpoch) * d)
   *   active     = position mod ascInv == 0
   *   delegate   = sorted(genDelegs.keys)[(position / ascInv) mod n]  -&gt; its delegate cold-key hash
   * </pre>
   *
   * <p>Exact for {@code d == 1} (every slot is an overlay slot — Preview at genesis). For {@code 0
   * < d < 1} the overlay-vs-stake distinction also needs {@code isOverlaySlot} and exact-rational
   * {@code d}; that, and the stake VRF lottery at {@code d == 0}, are the remaining leadership
   * work.
   */
  public static Optional<String> expectedActiveOverlayDelegate(long slot, ShelleyGenesis genesis) {
    return expectedActiveOverlayDelegate(slot, genesis.decentralisationParam(), genesis);
  }

  /**
   * As {@link #expectedActiveOverlayDelegate(long, ShelleyGenesis)} but with an explicit <b>{@code
   * d}</b> — the decentralisation parameter <em>in force for {@code slot}'s epoch</em>, not the
   * genesis value. {@code d} falls 1→0 over the chain via pre-Conway pparam updates (which the
   * from-genesis replay tracks), so a from-genesis leadership check past the first epoch must pass
   * the per-epoch {@code d} here. Exact at {@code d == 1} (all overlay) and {@code d == 0} (none);
   * the exact-rational overlay-vs-stake split for {@code 0 < d < 1} is the remaining increment (see
   * class doc).
   */
  public static Optional<String> expectedActiveOverlayDelegate(
      long slot, double d, ShelleyGenesis genesis) {
    return expectedActiveOverlayDelegate(slot, asRatio(d), genesis);
  }

  /**
   * Exact-rational overlay classification — faithful to cardano-ledger {@code
   * lookupInOverlaySchedule} = {@code isOverlaySlot} + {@code classifyOverlaySlot}. {@code d} is the
   * decentralisation parameter in force for {@code slot}'s epoch, as an <b>exact ratio</b> (it falls
   * 1→0 via pre-Conway pparam updates). A slot is an overlay slot iff the running ceiling {@code
   * ceil((slot-first)·d)} steps up at it ({@link #isOverlaySlot}); an overlay slot is <em>active</em>
   * (assigned to a genesis delegate) iff that {@code position} is a multiple of {@code floor(1/asc)}.
   * Returns the assigned delegate's cold-key hash, or empty for a <b>stake</b> slot (won by the VRF
   * lottery) or a <b>non-active</b> overlay slot. Unlike the earlier {@code double}-only form this
   * applies the {@code isOverlaySlot} gate, so it is correct across the {@code 0 < d < 1}
   * decentralisation transition, not only at {@code d ∈ {0,1}}.
   */
  public static Optional<String> expectedActiveOverlayDelegate(
      long slot, Ratio d, ShelleyGenesis genesis) {
    // Anchored at slot 0: right for a chain whose Shelley epochs start there (a devnet), wrong on
    // a Byron-prefixed network. Use the EpochSchedule overload there (ZD210).
    long epochLength = genesis.epochLength();
    return expectedActiveOverlayDelegate(
        slot, d, genesis, Math.floorDiv(slot, epochLength) * epochLength, genesis.genDelegs());
  }

  /**
   * Exact overlay assignment using the genesis-delegation mapping in force at the candidate's
   * epoch. The map is keyed by genesis cold-key hash; keys are sorted before schedule assignment,
   * matching cardano-ledger. This overload lets historical replay use state reconstructed at the
   * candidate parent instead of assuming the immutable genesis mapping still applies.
   */
  public static Optional<String> expectedActiveOverlayDelegate(
      long slot,
      Ratio d,
      ShelleyGenesis genesis,
      long firstSlotOfEpoch,
      java.util.Map<String, ShelleyGenesis.GenDelegate> epochGenDelegs) {
    return expectedActiveOverlayDelegateForMapping(
        slot, d, genesis, firstSlotOfEpoch, epochGenDelegs);
  }

  /**
   * As {@link #expectedActiveOverlayDelegate(long, Ratio, ShelleyGenesis)}, with the epoch's first
   * slot taken from the network's {@link EpochSchedule} — cardano-ledger's {@code epochInfoFirst} —
   * so a Byron-prefixed network (mainnet, preprod) gets its real Shelley epoch starts (ZD210).
   */
  public static Optional<String> expectedActiveOverlayDelegate(
      long slot, Ratio d, ShelleyGenesis genesis, EpochSchedule epochs) {
    return expectedActiveOverlayDelegate(
        slot,
        d,
        genesis,
        epochs.firstSlotOf(epochs.epochOf(slot)),
        genesis.genDelegs());
  }

  /** The {@code double d} form of the {@link EpochSchedule} overload (ZD210). */
  public static Optional<String> expectedActiveOverlayDelegate(
      long slot, double d, ShelleyGenesis genesis, EpochSchedule epochs) {
    return expectedActiveOverlayDelegate(slot, asRatio(d), genesis, epochs);
  }

  private static Optional<String> expectedActiveOverlayDelegateForMapping(
      long slot,
      Ratio d,
      ShelleyGenesis genesis,
      long firstSlotOfEpoch,
      java.util.Map<String, ShelleyGenesis.GenDelegate> epochGenDelegs) {
    double asc = genesis.activeSlotsCoeff();
    if (d.numerator().signum() <= 0 || asc <= 0.0) {
      return Optional.empty(); // d == 0: fully decentralised — every slot is a stake slot
    }
    if (!isOverlaySlot(slot, firstSlotOfEpoch, d)) {
      return Optional.empty(); // a stake slot (the VRF lottery decides it), not an overlay slot
    }
    long ascInv = (long) Math.floor(1.0 / asc);
    long position = ceilMul(slot - firstSlotOfEpoch, d);
    if (ascInv <= 0 || Math.floorMod(position, ascInv) != 0) {
      return Optional.empty(); // an overlay slot, but non-active (no genesis delegate scheduled)
    }
    List<String> gkeys = epochGenDelegs.keySet().stream().sorted().toList();
    if (gkeys.isEmpty()) {
      return Optional.empty();
    }
    int index = (int) Math.floorMod(position / ascInv, (long) gkeys.size());
    return Optional.of(epochGenDelegs.get(gkeys.get(index)).delegateKeyHash());
  }

  /**
   * cardano-ledger {@code isOverlaySlot}: with {@code s = slot - firstSlotOfEpoch}, the slot is an
   * overlay slot iff {@code ceil(s·d) < ceil((s+1)·d)} (the running ceiling steps up at it).
   * Exact-rational ({@code d} a non-negative ratio); the {@code double} path rounds, this does not.
   */
  public static boolean isOverlaySlot(long slot, long firstSlotOfEpoch, Ratio d) {
    long s = slot - firstSlotOfEpoch;
    return ceilMul(s, d) < ceilMul(s + 1, d);
  }

  /** {@code ceil(x · d)} for {@code x ≥ 0} and a non-negative ratio {@code d}, in exact arithmetic. */
  private static long ceilMul(long x, Ratio d) {
    java.math.BigInteger den = d.denominator();
    java.math.BigInteger num = d.numerator().multiply(java.math.BigInteger.valueOf(x));
    // ceil(num/den) for num ≥ 0, den > 0 = floor((num + den - 1) / den).
    return num.add(den).subtract(java.math.BigInteger.ONE).divide(den).longValueExact();
  }

  /** A {@code double d ∈ [0,1]} as a ratio: exact for 0 and 1; a 1e6-denominator rational otherwise. */
  private static Ratio asRatio(double d) {
    if (d <= 0.0) {
      return Ratio.of(0, 1);
    }
    if (d >= 1.0) {
      return Ratio.of(1, 1);
    }
    return Ratio.of(Math.round(d * 1_000_000.0), 1_000_000);
  }

  /** The cold-key hash (hex) of a TPraos header's issuer vkey. */
  public static String issuerKeyHash(byte[] issuerColdVkey) {
    return HexFormat.of().formatHex(Blake2b.hash224(issuerColdVkey));
  }
}
