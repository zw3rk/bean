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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * Test fixture: an accounting fold from genesis driven one hand-built pre-Babbage block at a time.
 *
 * <p>The shared genesis of {@link LedgerAccountingGenesisSeedCodecTest} (no Byron prefix, epochs of
 * 86 400 slots, {@code activeSlotsCoeff} 0.05, {@code d = 1}, {@code rho} 0.003, {@code tau} 0.2)
 * with four changes: {@code securityParam} 10, so the reward pulser of each epoch starts after its
 * slot {@code ceiling (4 * 10 / 0.05) = 800} (upstream's {@code randomnessStabilisationWindow}),
 * the protocol version the chain is folded at, {@code d = 4/5} ({@link #DECENTRALISATION}), and a
 * Byron genesis whose redeem (AVVM) entry holds nothing. Every block names that protocol version,
 * and its transactions are Shelley bodies: legacy outputs and a certificate list.
 */
final class PreBabbageRewardChain {

  static final long EPOCH_SLOTS = 86_400L;

  /** The last slot of an epoch before its reward pulser starts: {@code ceiling (4k / f)}. */
  static final long PULSER_WAITS_THROUGH = 800L;

  static final long FEE = 200_000L;

  /**
   * The fixture's {@code decentralisationParam}, 4/5. A block in an overlay slot is not a block
   * made ({@code incrBlocks}, cardano-ledger {@code a8202cd7f3} {@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/BlockBody/Internal.hs:303-312}), and at {@code d =
   * 1} every slot is one ({@code isOverlaySlot}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Slot.hs:125-130}), so no pool block counts and no
   * pool is rewarded ({@code mkPoolRewardInfo}, {@code Shelley/Rewards.hs:355}). At {@code d >=
   * 0.8} the update's efficiency {@code eta} is 1 ({@code
   * Shelley/LedgerState/PulsingReward.hs:126-138}) and every pool's apparent performance is 1
   * ({@code mkApparentPerformance}, {@code Shelley/Rewards.hs:92-95}): the amounts are those {@code
   * d = 1} would give if its blocks counted. Under 4/5, slot {@code s} of an epoch is not an
   * overlay slot exactly when {@code s} is 4 modulo 5 ({@link #isOverlaySlot}); a pool's block is
   * folded only there.
   */
  static final String DECENTRALISATION = "0.8";

  private final LedgerAccountingProvider.ChainIdentity identity;
  private final int major;
  private LedgerAccountingProvider provider;
  private LedgerAccountingProvider.Point tip;
  private long nextBlockNo;
  private int nextTx = 1;

  PreBabbageRewardChain(int major) {
    LedgerAccountingProvider.GenesisInputs shared =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(
            new LedgerAccountingProvider.EpochSchedule(0L, 0L, EPOCH_SLOTS, EPOCH_SLOTS));
    String shelley =
        replaceOnce(shared.shelleyJson(), "\"securityParam\": 432", "\"securityParam\": 10");
    shelley =
        replaceOnce(
            shelley,
            "\"protocolVersion\": { \"major\": 2, \"minor\": 0 }",
            "\"protocolVersion\": { \"major\": " + major + ", \"minor\": 0 }");
    shelley =
        replaceOnce(
            shelley,
            "\"decentralisationParam\": 1,",
            "\"decentralisationParam\": " + DECENTRALISATION + ",");
    // No redeem (AVVM) coin: a fold whose genesis is Allegra or later returns the Byron redeem
    // outputs to the reserves at its Shelley-to-Allegra translation (returnRedeemAddrsToReserves,
    // cardano-ledger a8202cd7f3 Shelley/LedgerState/NewEpochState.hs:126-145), so with the shared
    // 500-lovelace entry the folds at major 2 and 3 would start from different reserves.
    String byron =
        replaceOnce(
            shared.byronJson(),
            "\"-0BJDi-gauylk4LptQTgjMeo7kY9lTCbZv12vwOSTZk=\": \"500\"",
            "\"-0BJDi-gauylk4LptQTgjMeo7kY9lTCbZv12vwOSTZk=\": \"0\"");
    LedgerAccountingProvider.GenesisInputs inputs =
        new LedgerAccountingProvider.GenesisInputs(
            byron, shelley, shared.alonzoJson(), shared.conwayJson(), shared.epochSchedule());
    this.identity = LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
    this.major = major;
    this.provider =
        LedgerAccountingProvider.fromGenesis(
            identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(8), inputs);
  }

  LedgerAccountingProvider provider() {
    return provider;
  }

  /** Continue from a checkpoint of the fold, as a restarted indexer would. */
  void restartFromCheckpoint() {
    provider = LedgerAccountingProvider.restore(identity, provider.checkpoint());
  }

  /** The frontier of the fold's tip, for a rollback. */
  LedgerAccountingProvider.Frontier frontier() {
    return provider.state().frontier();
  }

  /** Roll back to {@code target} and continue from there. */
  void rollbackTo(LedgerAccountingProvider.Frontier target) {
    provider.rollbackTo(target);
    tip = target.point().orElse(null);
    nextBlockNo = target.blockNo().orElse(-1L) + 1L;
  }

  /**
   * Fold one block at {@code slotInEpoch} of {@code epoch}, made by {@code issuer} (a pool id, or
   * {@code null}), holding one valid transaction per body.
   */
  LedgerAccountingProvider.ApplyResult block(
      long epoch, long slotInEpoch, byte[] issuer, byte[]... bodies) {
    return blockAt(major, epoch, slotInEpoch, issuer, bodies);
  }

  /**
   * As {@link #block}, for a block of protocol major {@code protocolMajor}: a chain whose blocks
   * step through the eras from a genesis of a later major, as a fold from genesis crosses them.
   */
  LedgerAccountingProvider.ApplyResult blockAt(
      int protocolMajor, long epoch, long slotInEpoch, byte[] issuer, byte[]... bodies) {
    if (issuer != null && isOverlaySlot(slotInEpoch)) {
      throw new IllegalArgumentException(
          "slot "
              + slotInEpoch
              + " is an overlay slot under d = 4/5: a pool block there counts for"
              + " nothing; fold it at a slot that is 4 modulo 5");
    }
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) 0x40);
    hash[0] = (byte) (nextBlockNo >>> 8);
    hash[1] = (byte) nextBlockNo;
    LedgerAccountingProvider.Point point =
        new LedgerAccountingProvider.Point(epoch * EPOCH_SLOTS + slotInEpoch, hash);
    List<LedgerAccountingProvider.BlockTransaction> transactions = new ArrayList<>();
    for (byte[] body : bodies) {
      transactions.add(
          new LedgerAccountingProvider.BodyTransaction(
              body, true, LedgerStateEventProjection.BodyFormat.PRE_CONWAY));
    }
    LedgerAccountingProvider.ApplyResult applied =
        provider.apply(
            new LedgerAccountingProvider.Block(
                identity,
                nextBlockNo,
                Optional.ofNullable(tip),
                point,
                epoch,
                protocolMajor,
                0,
                issuer,
                transactions));
    nextBlockNo++;
    tip = point;
    return applied;
  }

  /**
   * {@code isOverlaySlot} under {@code d = 4/5}: {@code ceiling (s * 4/5) < ceiling ((s + 1) *
   * 4/5)}, true unless {@code s} is 4 modulo 5.
   */
  static boolean isOverlaySlot(long slotInEpoch) {
    return Math.ceilDiv(slotInEpoch * 4L, 5L) < Math.ceilDiv((slotInEpoch + 1L) * 4L, 5L);
  }

  /** The account of {@code credential} in the fold. */
  LedgerAccountingProvider.AccountView account(Credential credential) {
    return provider.account(neutral(credential));
  }

  /**
   * A Shelley transaction body: one input of its own, an output of {@code stake} lovelace to a base
   * address whose staking credential is {@code staker} (none when {@code staker} is {@code null}),
   * the fee {@link #FEE}, and {@code certificates}.
   */
  byte[] tx(Credential staker, long stake, byte[]... certificates) {
    byte[] inputTxId = bytes(32, 0xD0);
    inputTxId[0] = (byte) nextTx++;
    CborWriter body = new CborWriter().writeMapHeader(certificates.length == 0 ? 3 : 4);
    body.writeUInt(0).writeArrayHeader(1).writeArrayHeader(2).writeBytes(inputTxId).writeUInt(0);
    if (staker == null) {
      body.writeUInt(1).writeArrayHeader(0);
    } else {
      byte[] address = new byte[57];
      Arrays.fill(address, 1, 29, (byte) 0x60);
      System.arraycopy(staker.hash(), 0, address, 29, 28);
      body.writeUInt(1)
          .writeArrayHeader(1)
          .writeArrayHeader(2)
          .writeBytes(address)
          .writeUInt(stake);
    }
    body.writeUInt(2).writeUInt(FEE);
    if (certificates.length > 0) {
      body.writeUInt(4).writeArrayHeader(certificates.length);
      for (byte[] certificate : certificates) {
        body.writeEncoded(certificate);
      }
    }
    return body.toByteArray();
  }

  /** {@code [0, stake_credential]}: a Shelley stake registration. */
  static byte[] registration(Credential credential) {
    CborWriter writer = new CborWriter().writeArrayHeader(2).writeUInt(0);
    return credential(writer, credential).toByteArray();
  }

  /** {@code [1, stake_credential]}: a Shelley stake deregistration. */
  static byte[] deregistration(Credential credential) {
    CborWriter writer = new CborWriter().writeArrayHeader(2).writeUInt(1);
    return credential(writer, credential).toByteArray();
  }

  /** {@code [2, stake_credential, pool_keyhash]}: a delegation. */
  static byte[] delegation(Credential credential, byte[] pool) {
    CborWriter writer = new CborWriter().writeArrayHeader(3).writeUInt(2);
    return credential(writer, credential).writeBytes(pool).toByteArray();
  }

  /**
   * {@code [3, operator, vrf, pledge, cost, margin, reward_account, owners, relays, metadata]}: a
   * pool with no pledge, the minimum cost of the genesis (340 ADA), no margin, one owner and no
   * relay.
   */
  static byte[] poolRegistration(byte[] pool, Credential rewardAccount, Credential owner) {
    return poolRegistration(pool, rewardAccount, owner, 340_000_000L);
  }

  /** {@link #poolRegistration(byte[], Credential, Credential)} with a cost of its own. */
  static byte[] poolRegistration(
      byte[] pool, Credential rewardAccount, Credential owner, long cost) {
    byte[] reward = new byte[29];
    reward[0] = (byte) 0xE0;
    System.arraycopy(rewardAccount.hash(), 0, reward, 1, 28);
    return new CborWriter()
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(pool)
        .writeBytes(bytes(32, pool[0] ^ 0x5A))
        .writeUInt(0)
        .writeUInt(cost)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1)
        .writeBytes(reward)
        .writeArrayHeader(1)
        .writeBytes(owner.hash())
        .writeArrayHeader(0)
        .writeNull()
        .toByteArray();
  }

  static Credential key(int fill) {
    return Credential.keyHash(bytes(28, fill));
  }

  static LedgerStateEventProjection.Credential neutral(Credential credential) {
    return new LedgerStateEventProjection.Credential(credential.isScript(), credential.hash());
  }

  /** The amount a boundary paid {@code credential}, or empty when it paid it nothing. */
  static Optional<Long> rewardOf(
      LedgerAccountingProvider.BoundaryResult boundary, Credential credential) {
    LedgerStateEventProjection.Credential wanted = neutral(credential);
    return boundary.rewardDeltas().stream()
        .filter(delta -> delta.credential().equals(wanted))
        .map(LedgerAccountingProvider.RewardDelta::amount)
        .findFirst();
  }

  static byte[] bytes(int count, int fill) {
    byte[] value = new byte[count];
    Arrays.fill(value, (byte) fill);
    return value;
  }

  private static CborWriter credential(CborWriter writer, Credential credential) {
    return writer
        .writeArrayHeader(2)
        .writeUInt(credential.isScript() ? 1 : 0)
        .writeBytes(credential.hash());
  }

  private static String replaceOnce(String text, String from, String to) {
    int at = text.indexOf(from);
    if (at < 0 || text.indexOf(from, at + 1) >= 0) {
      throw new IllegalStateException("the shared genesis no longer holds exactly one " + from);
    }
    return text.substring(0, at) + to + text.substring(at + from.length());
  }
}
