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
package com.zw3rk.bean.consensus.runtime;

/**
 * Converts an absolute slot to its epoch number — the per-network era schedule used to detect epoch
 * boundaries in the follow path (so the governance enactor can run RATIFY/ENACT once per boundary).
 * This same schedule now also anchors bean's N2C {@code GetEraHistory} (via {@link #forMagic} in
 * {@code LocalStateQueryDispatcher.interpreter}); the old "hard-coded to Preview ({@code epochSize
 * 86400})" limitation was retired when the era history became per-network. (Note for wire encoders:
 * an era's {@code Bound.time} is a {@code RelativeTime} — CBOR-encoded in PICOSECONDS, not the
 * seconds this class works in; see {@code n2c-syncprogress-rca.md}.)
 *
 * <p>Cardano slots are absolute seconds since the system start. Byron epochs are {@code 21600}
 * slots of 20 s; the Shelley era onward uses {@code 432000}-slot epochs of 1 s (both 5 days). For a
 * slot in the Shelley+ era the epoch is {@code shelleyFirstEpoch + (slot - shelleyFirstSlot) /
 * shelleyEpochLength}; a slot in the Byron prefix is {@code slot / byronSlotsPerEpoch}. Preview has
 * no Byron era (it starts in a Praos era), so its schedule is simply {@code slot / 86400}.
 *
 * <p>The per-network anchors below are network constants (like the network magic). They are
 * <b>self-checked</b> against the bootstrap snapshot: {@link #agreesWith} confirms {@code
 * epochOf(snapshotSlot) == nesEL}, and the enactment trigger only engages when it holds — so a
 * wrong anchor degrades to "no governance enactment" (the protocol version is still kept current by
 * the header-driven protocol-version enactor), never to a wrong epoch.
 */
public record EpochSchedule(
    long byronSlotsPerEpoch, long shelleyFirstSlot, long shelleyFirstEpoch, long shelleyEpochLength)
    implements com.zw3rk.bean.consensus.EpochBoundaries {

  /**
   * The epoch schedule for a named network. PreProd: 4 Byron epochs (slots 0..86399), Shelley from
   * slot 86400 = epoch 4, 432000-slot epochs — verified: this reproduces {@code nesEL = 293} at the
   * e293 snapshot's slot 125082980. Mainnet: 208 Byron epochs, Shelley from slot 4492800 = epoch
   * 208. Preview: no Byron, 86400-slot epochs from genesis. Leios (magic-164, the current Musashi
   * respin of 2026-10-18, and of the abandoned 2026-09-07 chain): no Byron, 21600-slot epochs from
   * genesis — byte-identical to {@link #fromGenesis}(21600). That length is the respun shelley
   * genesis and {@code ForecastHorizon.EraParams.LEIOS}. {@code systemStart} moved to 2026-10-18
   * and is not an epoch-schedule field. This case is the named fallback. A boot that loaded a
   * genesis must use {@link #fromGenesis}, so a proto-devnet whose {@code epochLength} is not 21600
   * does not inherit this table.
   */
  public static EpochSchedule forNetwork(String network) {
    return switch (network) {
      case "preprod" -> new EpochSchedule(21_600, 86_400, 4, 432_000);
      case "mainnet" -> new EpochSchedule(21_600, 4_492_800, 208, 432_000);
      case "preview" -> new EpochSchedule(86_400, 0, 0, 86_400);
      // 2026-10-18 Musashi shelley genesis: no Byron prefix, epochLength 21600. The abandoned
      // 2026-09-07 chain used the same length. 86400 was the pre-2026-09-07 length and disagrees
      // with both files and with EraParams.LEIOS (slot 21600 is epoch 1, not epoch 0). The case
      // stays so a genesis-absent forNetwork("leios") does not throw. A boot that loaded a
      // genesis must not use it: followEpochSchedule returns fromGenesis(epochLength).
      case "leios" -> new EpochSchedule(21_600, 0, 0, 21_600);
      default -> throw new IllegalArgumentException("unknown network: " + network);
    };
  }

  /**
   * CON28-1: backward-compatible constructor for a Byron→Shelley transition where the first Shelley
   * epoch is the Byron epoch containing the first Shelley slot ({@code shelleyFirstSlot /
   * byronSlotsPerEpoch}). Prefer {@link #fromTransition} with an explicit first Shelley epoch
   * whenever the transition does not fall exactly on a Byron boundary.
   */
  public EpochSchedule(long byronSlotsPerEpoch, long shelleyFirstSlot, long shelleyEpochLength) {
    this(
        byronSlotsPerEpoch,
        shelleyFirstSlot,
        shelleyFirstSlot / byronSlotsPerEpoch,
        shelleyEpochLength);
  }

  /**
   * CON28-1: the schedule for an explicit Byron→Shelley transition. The first Shelley epoch is a
   * separate anchor from the first Shelley slot: on any chain where {@code shelleyFirstEpoch *
   * byronSlotsPerEpoch != shelleyFirstSlot}, deriving the epoch from the slot alone maps every
   * Shelley+ slot to the wrong epoch and wrong epoch-start slot.
   */
  public static EpochSchedule fromTransition(
      long byronSlotsPerEpoch,
      long shelleyFirstSlot,
      long shelleyFirstEpoch,
      long shelleyEpochLength) {
    return new EpochSchedule(
        byronSlotsPerEpoch, shelleyFirstSlot, shelleyFirstEpoch, shelleyEpochLength);
  }

  /**
   * The schedule for a {@code create-testnet-data} devnet seeded purely from {@code
   * shelley-genesis.json} (T1.5 #51 — the snapshot-less magic-164 Leios proto-devnet). Such a net
   * has <b>no Byron prefix</b> (it starts in a Praos era at slot 0, like Preview) and runs 1-second
   * slots, so the epoch of an absolute slot is simply {@code slot / epochLength} — derived from the
   * genesis {@code epochLength} rather than the hard-coded per-magic table. The first Shelley
   * slot/epoch are 0, matching the {@code preview} anchor shape.
   */
  public static EpochSchedule fromGenesis(long epochLength) {
    // C-MED-02: epochLength comes from shelley-genesis.json — untrusted config. A zero (or
    // negative) length must fail fast here, at construction, not as an ArithmeticException
    // (divide by zero) on the follow/forge thread the first time epochOf is called.
    if (epochLength <= 0) {
      throw new IllegalArgumentException("epochLength must be > 0, got " + epochLength);
    }
    return new EpochSchedule(epochLength, 0, 0, epochLength);
  }

  /** The schedule for a network magic (Preprod=1, Mainnet=764824073, else Preview). */
  public static EpochSchedule forMagic(long networkMagic) {
    return forNetwork(networkName(networkMagic));
  }

  /**
   * The canonical network name for a network magic (Preprod=1, Mainnet=764824073, else Preview) —
   * the single mapping {@link #forMagic} uses, also reused by the Mithril chain-observer beacon and
   * by the N2C {@code GetSystemStart} reply (via {@link
   * com.zw3rk.bean.ledger.conway.SlotTime#forNetwork}), so a magic always resolves to the same
   * per-network epoch/time anchors and no call site hand-rolls a second, drifting magic switch (the
   * drift class that put the wrong Byron genesis date in {@code
   * LocalStateQueryDispatcher#systemStart}). Does not distinguish leios (magic 164) from preview —
   * matching {@link #forMagic}'s existing fallback.
   */
  public static String networkName(long networkMagic) {
    return networkMagic == 1 ? "preprod" : networkMagic == 764824073L ? "mainnet" : "preview";
  }

  /**
   * Whether this network has a Byron prefix (Preview started in a Praos era; testnets/mainnet did
   * not).
   */
  public boolean hasByronPrefix() {
    return shelleyFirstSlot > 0;
  }

  /** The epoch the given absolute slot falls in. */
  public long epochOf(long slot) {
    if (slot < shelleyFirstSlot) {
      return slot / byronSlotsPerEpoch;
    }
    return shelleyFirstEpoch + (slot - shelleyFirstSlot) / shelleyEpochLength;
  }

  /**
   * The first (absolute) slot of {@code epoch} — the inverse of {@link #epochOf} at a boundary,
   * used to find the next epoch's start when freezing the Praos candidate nonce. A Shelley-onward
   * epoch (all this node follows is Conway) maps linearly; a Byron-prefix epoch uses the Byron
   * slots-per-epoch.
   */
  public long firstSlotOf(long epoch) {
    if (epoch < shelleyFirstEpoch) {
      return epoch * byronSlotsPerEpoch;
    }
    return shelleyFirstSlot + (epoch - shelleyFirstEpoch) * shelleyEpochLength;
  }

  /**
   * Whether this schedule agrees with the bootstrap snapshot — {@code epochOf(snapshotSlot)} equals
   * the snapshot's stored epoch ({@code nesEL}). The trigger engages only when this holds.
   */
  public boolean agreesWith(long snapshotSlot, long nesEL) {
    return epochOf(snapshotSlot) == nesEL;
  }
}
