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
package com.zw3rk.bean.ledger.conway.api;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * What the accounting fold's next reward update reads beside the ledger: the protocol major of the
 * epoch it rewards and, below major 7, the stake credentials registered when its reward pulser
 * started (T3). Immutable; the provider replaces it and its rollback journal keeps the one before.
 *
 * <p><b>The protocol major.</b> The update applied at the boundary out of epoch {@code E} is
 * computed during {@code E} from {@code prevPParams}, the parameters in force during {@code E - 1}
 * ({@code pr = es ^. prevPParamsEpochStateL}, cardano-ledger {@code a8202cd7f3}, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/LedgerState/PulsingReward.hs:120}); EPOCH moves the
 * current parameters into {@code prevPParams} at each boundary ({@code Shelley/Rules/Epoch.hs:
 * 182-183}), and the translation from Byron starts both as the genesis parameters ({@code
 * Shelley/API/ByronTranslation.hs:153-154}).
 *
 * <p><b>The pulser start.</b> RUPD waits through the first {@code randomnessStabilisationWindow}
 * slots of the epoch ({@code RewardsTooEarly -> pure SNothing}) and starts the pulser at the first
 * tick after them ({@code Shelley/Rules/Rupd.hs:115, :121-130, :143}), from the state before that
 * tick's block ({@code RupdEnv bprev es} of the state the tick began with, {@code
 * Shelley/Rules/Tick.hs:260, :275}). The pulser reads the registered accounts then ({@code
 * PulsingReward.hs:118, :181, :201}). The window is {@code ceiling (4k / f)} ({@code
 * Shelley/StabilityWindow.hs:28-35}). {@code cardano-ledger-conway-1.22.1.0} has the same rules
 * ({@code Rupd.hs:126, :132-141, :154}; {@code Tick.hs:261, :276}; {@code Epoch.hs:183-184}; the
 * other lines as above).
 *
 * <p>An epoch in which no block came after the window has no pulser upstream and so no reward
 * update at all (HC18): {@link #pulsed} tells the fold so from the epoch's last block, and the fold
 * then applies none ({@link RewardsCalculator#rewardPulserStarted}). An epoch that did pulse below
 * major 7 always holds its registration set, because the block that passed the window started it.
 */
final class LedgerAccountingRewardPulser {

  private static final String MAGIC = "bean-accounting-reward-pulser";
  private static final long FORMAT_VERSION = 1L;
  private static final int TOP_ARITY = 6;

  private final int rewardedMajor;
  private final long randomnessWindow;
  private final LedgerAccountingProvider.EpochSchedule schedule;

  /** Registered when this epoch's pulser started; {@code null} before that or when not read. */
  private final Set<Credential> registeredAtStart;

  private LedgerAccountingRewardPulser(
      int rewardedMajor,
      long randomnessWindow,
      LedgerAccountingProvider.EpochSchedule schedule,
      Set<Credential> registeredAtStart) {
    if (rewardedMajor < 0) {
      throw new IllegalArgumentException("rewarded protocol major must be non-negative");
    }
    if (randomnessWindow <= 0) {
      throw new IllegalArgumentException("randomness stabilisation window must be positive");
    }
    if (registeredAtStart != null && rewardedMajor >= RewardsCalculator.FORGO_PREFILTER_MAJOR) {
      throw new IllegalArgumentException(
          "a pulser registration set is read only below protocol major "
              + RewardsCalculator.FORGO_PREFILTER_MAJOR);
    }
    this.rewardedMajor = rewardedMajor;
    this.randomnessWindow = randomnessWindow;
    this.schedule = Objects.requireNonNull(schedule, "schedule");
    this.registeredAtStart = registeredAtStart == null ? null : Set.copyOf(registeredAtStart);
  }

  /**
   * The state of the first epoch of a fold from genesis: the update rewards under the genesis
   * protocol version, and the window comes from the Shelley genesis {@code securityParam} and
   * {@code activeSlotsCoeff}.
   */
  static LedgerAccountingRewardPulser fromGenesis(
      String shelleyJson, LedgerAccountingProvider.EpochSchedule schedule, int genesisMajor) {
    LedgerAccountingGenesisSeed.PreConwayConfig config =
        LedgerAccountingGenesisSeed.parsePreConwayConfig(shelleyJson);
    return new LedgerAccountingRewardPulser(
        genesisMajor,
        randomnessStabilisationWindow(config.securityParam(), config.activeSlotCoeff()),
        schedule,
        null);
  }

  /** {@code ceiling (4k / f)}, exact ({@code Shelley/StabilityWindow.hs:32-35}). */
  static long randomnessStabilisationWindow(long securityParam, Ratio activeSlotCoeff) {
    return RewardsCalculator.randomnessStabilisationWindow(securityParam, activeSlotCoeff);
  }

  /** The protocol major in force during the epoch the next reward update rewards. */
  int rewardedMajor() {
    return rewardedMajor;
  }

  /**
   * The credentials registered when this epoch's pulser started, or {@code null} when the fold has
   * not seen it start, or when the rewarded major does not read them.
   */
  Set<Credential> registeredAtStart() {
    return registeredAtStart;
  }

  /**
   * Whether a block at {@code slot} of the fold's {@code epoch} is the first one after this epoch's
   * pulser start whose registrations the next update reads: the window has passed, nothing is held
   * yet, and the rewarded major is below 7.
   */
  boolean startsBefore(long epoch, long slot) {
    return registeredAtStart == null
        && rewardedMajor < RewardsCalculator.FORGO_PREFILTER_MAJOR
        && epoch >= 0
        && slot > Math.addExact(schedule.firstSlotOf(epoch), randomnessWindow);
  }

  /**
   * HC18: whether {@code epoch}, whose last block lies at {@code lastBlockSlot} ({@code
   * Long.MIN_VALUE} when it has none), started a reward pulser at all, and so has a reward update.
   */
  boolean pulsed(long epoch, long lastBlockSlot) {
    return epoch >= 0
        && RewardsCalculator.rewardPulserStarted(
            lastBlockSlot, schedule.firstSlotOf(epoch), randomnessWindow);
  }

  /** This epoch's pulser, started with {@code registered}. */
  LedgerAccountingRewardPulser started(Set<Credential> registered) {
    return new LedgerAccountingRewardPulser(
        rewardedMajor, randomnessWindow, schedule, Objects.requireNonNull(registered));
  }

  /**
   * The next epoch's state, entered from an epoch whose protocol major was {@code completedMajor}:
   * the next update rewards that epoch, and its pulser has not started.
   */
  LedgerAccountingRewardPulser nextEpoch(int completedMajor) {
    return new LedgerAccountingRewardPulser(completedMajor, randomnessWindow, schedule, null);
  }

  /**
   * Canonical CBOR: {@code [magic, version, rewardedMajor, window, [transitionEpoch,
   * transitionSlot, beforeEpochSlots, afterEpochSlots], [] / [[credential]]]}, each credential
   * {@code [isScript, hash]} in the provider's credential order.
   */
  byte[] encode() {
    CborWriter writer = new CborWriter();
    writer
        .writeArrayHeader(TOP_ARITY)
        .writeText(MAGIC)
        .writeUInt(FORMAT_VERSION)
        .writeUInt(rewardedMajor)
        .writeUInt(randomnessWindow);
    writer
        .writeArrayHeader(4)
        .writeUInt(schedule.transitionEpoch())
        .writeUInt(schedule.transitionSlot())
        .writeUInt(schedule.beforeEpochSlots())
        .writeUInt(schedule.afterEpochSlots());
    if (registeredAtStart == null) {
      writer.writeArrayHeader(0);
    } else {
      List<Credential> ordered =
          registeredAtStart.stream().sorted(LedgerAccountingProvider.CREDENTIAL_ORDER).toList();
      writer.writeArrayHeader(1).writeArrayHeader(ordered.size());
      for (Credential credential : ordered) {
        writer.writeArrayHeader(2).writeBool(credential.isScript()).writeBytes(credential.hash());
      }
    }
    return writer.toByteArray();
  }

  /** Decode {@link #encode()}, refusing anything it would not write. */
  static LedgerAccountingRewardPulser decode(byte[] bytes) {
    Objects.requireNonNull(bytes, "bytes");
    CborReader reader = new CborReader(MemorySegment.ofArray(bytes));
    LedgerAccountingRewardPulser decoded;
    try {
      LedgerAccountingProvider.requireArray(reader, TOP_ARITY, "accounting reward pulser");
      String magic = reader.readTextString();
      if (!MAGIC.equals(magic)) {
        throw new IllegalStateException("unsupported accounting reward pulser magic: " + magic);
      }
      long version = reader.readUInt();
      if (version != FORMAT_VERSION) {
        throw new IllegalStateException("unsupported accounting reward pulser version: " + version);
      }
      int rewardedMajor = Math.toIntExact(reader.readUInt());
      long window = reader.readUInt();
      LedgerAccountingProvider.requireArray(reader, 4, "accounting reward pulser schedule");
      LedgerAccountingProvider.EpochSchedule schedule =
          new LedgerAccountingProvider.EpochSchedule(
              reader.readUInt(), reader.readUInt(), reader.readUInt(), reader.readUInt());
      long present = reader.readArrayHeader();
      Set<Credential> registered = null;
      if (present == 1) {
        long count = reader.readArrayHeader();
        if (count < 0) {
          throw new IllegalStateException("accounting reward pulser registrations are indefinite");
        }
        List<Credential> credentials = new ArrayList<>();
        for (long index = 0; index < count; index++) {
          LedgerAccountingProvider.requireArray(reader, 2, "credential");
          credentials.add(
              new Credential(reader.readBool(), CborSegments.bytes(reader.readByteString())));
        }
        registered = Set.copyOf(credentials);
        if (registered.size() != credentials.size()) {
          throw new IllegalStateException("accounting reward pulser repeats a credential");
        }
      } else if (present != 0) {
        throw new IllegalStateException(
            "accounting reward pulser registrations expected 0 or 1 values, got " + present);
      }
      if (reader.hasRemaining()) {
        throw new IllegalStateException("accounting reward pulser has trailing data");
      }
      decoded = new LedgerAccountingRewardPulser(rewardedMajor, window, schedule, registered);
    } catch (IllegalArgumentException | ArithmeticException malformed) {
      throw new IllegalStateException("malformed accounting reward pulser", malformed);
    }
    if (!Arrays.equals(bytes, decoded.encode())) {
      throw new IllegalStateException("non-canonical accounting reward pulser CBOR");
    }
    return decoded;
  }
}
