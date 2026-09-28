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
package com.zw3rk.bean.diagnostics.snapshot;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ConsensusConstants;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.RewardsCalculator;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * A re-registration already in the bootstrap snapshot must change the reward that pool produces
 * once the epoch boundary has activated it.
 *
 * <p>Mainnet epoch 652's {@code PState.psFutureStakePoolParams} holds 7 pools. Upstream
 * (cardano-ledger {@code a8202cd7f3}, {@code PoolReap.hs} {@code poolReapTransition}) copies each
 * one onto the live pool at POOLREAP, which Conway's EPOCH runs after SNAP
 * ({@code Conway/Rules/Epoch.hs} {@code epochTransition}). The reward update pays the {@code go}
 * snapshot, so the new margin is in force only after that activated state has been frozen and
 * rotated into {@code go}. Dropping field 2 leaves every later reward on the pre-snapshot margin.
 */
final class Regression_snapshot_future_pool_params_change_the_reward {

  /** Snapshot epoch. The future margin activates at the boundary into the next epoch. */
  private static final long EPOCH = 652L;

  /**
   * SNAP then three rotations. POOLREAP (where the future margin becomes current) runs after the
   * freeze, so the activated parameters are first frozen one boundary later and reach {@code go}
   * two boundaries after that.
   */
  private static final int BOUNDARIES_UNTIL_GO = 4;

  /** One delegator's reward balance. Large enough that the pool pot is not zero. */
  private static final long MEMBER_STAKE = 1_000_000_000_000_000L;

  private static final long RESERVES = 10_000_000_000_000_000L;

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  private static final long BLOCKS = 100L;

  private static final byte[] POOL = filled(28, 0x41);

  private static final byte[] OPERATOR = filled(28, 0x42);

  private static final byte[] MEMBER = filled(28, 0x43);

  private static final byte[] VRF = filled(32, 0x44);

  private static final String POOL_HEX = java.util.HexFormat.of().formatHex(POOL);

  private static final Credential OPERATOR_CREDENTIAL = Credential.keyHash(OPERATOR);

  private static final Credential MEMBER_CREDENTIAL = Credential.keyHash(MEMBER);

  @Test
  void futureMarginReplacesTheMemberRewardOnceItReachesGo() {
    LedgerStateTracker tracker =
        SnapshotLedgerStateFactory.build(
            snapshotState(),
            new EmptyUtxo(),
            "mainnet",
            true,
            Optional.empty(),
            Optional.empty(),
            20L,
            MAX_SUPPLY,
            ConsensusConstants.MAINNET_SECURITY_PARAM_K);
    assertNotNull(tracker, "synthetic snapshot must seed a tracker");
    LedgerState ledger = tracker.ledgerState();
    assertEquals(EPOCH, ledger.currentEpoch());

    for (int i = 0; i < BOUNDARIES_UNTIL_GO; i++) {
      ledger.seedBlocksThisEpoch(Map.of(POOL_HEX, BLOCKS));
      ledger.tickEpoch();
    }

    RewardsCalculator.Result update =
        ledger
            .computeRewardUpdate(20L, 432_000L, MAX_SUPPLY)
            .orElseThrow(() -> new AssertionError("reward update was not seeded"));
    long member = update.rewards().getOrDefault(MEMBER_CREDENTIAL, 0L);
    long leader = update.rewards().getOrDefault(OPERATOR_CREDENTIAL, 0L);
    assertEquals(
        0L,
        member,
        "psFutureStakePoolParams margin 1 pays the member nothing; stale margin 0 still pays them");
    assertTrue(leader > 0L, "the operator receives the pot; a zero pot would not show the margin");
  }

  /** UTxO-HD state. Current margin is 0. Field 2 of {@code PState} sets it to 1. */
  private static byte[] snapshotState() {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(1).writeArrayHeader(2);
    w.writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeArrayHeader(3)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(0);
    writeNewEpochState(w);
    w.writeUInt(0);
    return w.toByteArray();
  }

  private static void writeNewEpochState(CborWriter w) {
    w.writeArrayHeader(6).writeUInt(EPOCH).writeMapHeader(0).writeMapHeader(0);
    writeEpochState(w);
    w.writeArrayHeader(1).writeUInt(0);
    w.writeArrayHeader(2).writeMapHeader(0).writeUInt(0);
  }

  private static void writeEpochState(CborWriter w) {
    w.writeArrayHeader(3).writeArrayHeader(2).writeUInt(0).writeUInt(RESERVES);
    writeLedgerState(w);
    w.writeArrayHeader(4);
    for (int i = 0; i < 3; i++) {
      writeStakeSnapshot(w);
    }
    w.writeUInt(0);
  }

  private static void writeLedgerState(CborWriter w) {
    w.writeArrayHeader(2);
    w.writeArrayHeader(3);
    w.writeArrayHeader(3).writeMapHeader(0).writeMapHeader(0).writeUInt(0);
    writePState(w);
    writeDState(w);
    w.writeArrayHeader(4).writeMapHeader(0).writeUInt(0).writeUInt(0);
    w.writeArrayHeader(4).writeUInt(0).writeUInt(0).writeUInt(0);
    writePParams(w);
  }

  /**
   * {@code [vrfHashes, psStakePools, psFutureStakePoolParams, psRetiring]}. The live pool still
   * has margin 0. Field 2 is the re-registration that sets margin to 1.
   */
  private static void writePState(CborWriter w) {
    w.writeArrayHeader(4).writeMapHeader(0).writeMapHeader(1).writeBytes(POOL);
    writeStakePoolState(w, 0L, 1L);
    w.writeMapHeader(1).writeBytes(POOL);
    writeFutureParams(w);
    w.writeMapHeader(0);
  }

  /** Ten-field {@code StakePoolState}, the mainnet e652 shape. Margin is {@code num/den}. */
  private static void writeStakePoolState(CborWriter w, long marginNum, long marginDen) {
    w.writeArrayHeader(10)
        .writeBytes(VRF)
        .writeUInt(0)
        .writeUInt(0);
    writeRational(w, marginNum, marginDen);
    writeCredential(w, OPERATOR);
    w.writeTag(258).writeArrayHeader(1).writeBytes(OPERATOR);
    w.writeArrayHeader(0).writeNull();
    w.writeUInt(500_000_000L); // spsDeposit, not read by the reward
    w.writeTag(258).writeArrayHeader(0); // spsDelegators
  }

  /**
   * Nine-field {@code StakePoolParams} with no BLS slot, as the e652 snapshot encodes it. The
   * reward account is a 29-byte stake address, not a credential pair.
   */
  private static void writeFutureParams(CborWriter w) {
    byte[] reward = new byte[29];
    reward[0] = (byte) 0xE1;
    System.arraycopy(OPERATOR, 0, reward, 1, 28);
    w.writeArrayHeader(9)
        .writeBytes(POOL)
        .writeBytes(VRF)
        .writeUInt(0)
        .writeUInt(0);
    writeRational(w, 1L, 1L);
    w.writeBytes(reward);
    w.writeTag(258).writeArrayHeader(1).writeBytes(OPERATOR);
    w.writeArrayHeader(0).writeNull();
  }

  /** Member delegated, with stake. Operator registered and not delegated, so not a member. */
  private static void writeDState(CborWriter w) {
    w.writeArrayHeader(1).writeMapHeader(2);
    writeCredential(w, MEMBER);
    w.writeArrayHeader(4).writeUInt(MEMBER_STAKE).writeUInt(2_000_000L).writeBytes(POOL).writeNull();
    writeCredential(w, OPERATOR);
    w.writeArrayHeader(4).writeUInt(0).writeUInt(2_000_000L).writeNull().writeNull();
  }

  /** Stake row plus the frozen pool row at the pre-activation margin. */
  private static void writeStakeSnapshot(CborWriter w) {
    w.writeArrayHeader(2).writeMapHeader(1);
    writeCredential(w, MEMBER);
    w.writeArrayHeader(2).writeUInt(MEMBER_STAKE).writeBytes(POOL);
    w.writeMapHeader(1).writeBytes(POOL);
    w.writeArrayHeader(10)
        .writeUInt(0)
        .writeUInt(0);
    w.writeTag(258).writeArrayHeader(1).writeBytes(OPERATOR);
    w.writeUInt(0).writeBytes(VRF).writeUInt(0).writeUInt(0);
    writeRational(w, 0L, 1L);
    w.writeUInt(0);
    writeCredential(w, OPERATOR);
  }

  private static void writeCredential(CborWriter w, byte[] hash) {
    w.writeArrayHeader(2).writeUInt(0).writeBytes(hash);
  }

  private static void writePParams(CborWriter w) {
    w.writeArrayHeader(31);
    w.writeUInt(44);
    w.writeUInt(155_381);
    w.writeUInt(90_112);
    w.writeUInt(16_384);
    w.writeUInt(1_100);
    w.writeUInt(2_000_000L);
    w.writeUInt(500_000_000L);
    w.writeUInt(18);
    w.writeUInt(500);
    writeRational(w, 3, 10);
    writeRational(w, 3, 1000);
    writeRational(w, 2, 10);
    w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
    w.writeUInt(170);
    w.writeUInt(4_310);
    w.writeMapHeader(0);
    w.writeArrayHeader(2);
    writeRational(w, 577, 10_000);
    writeRational(w, 721, 10_000_000);
    w.writeArrayHeader(2).writeUInt(14_000_000).writeUInt(10_000_000_000L);
    w.writeArrayHeader(2).writeUInt(62_000_000).writeUInt(20_000_000_000L);
    w.writeUInt(5_000);
    w.writeUInt(150);
    w.writeUInt(3);
    for (int i = 22; i <= 26; i++) {
      w.writeUInt(0);
    }
    w.writeUInt(100_000_000_000L);
    w.writeUInt(500_000_000L);
    w.writeUInt(20);
    writeRational(w, 15, 1);
  }

  private static void writeRational(CborWriter w, long num, long den) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

  /** The seed calls {@code forEachLiveOutput} and nothing else on the UTxO. */
  private static final class EmptyUtxo implements LiveUtxo {
    @Override
    public Map<Transaction.Input, UtxoEntry> liveView() {
      throw unused("liveView");
    }

    @Override
    public void forEachLiveOutput(LiveOutputVisitor visitor) {}

    @Override
    public LedgerPoint currentPoint() {
      return null;
    }

    @Override
    public void attachBaseStore(RawUtxoStore base) {
      throw unused("attachBaseStore");
    }

    @Override
    public void persist() {
      throw unused("persist");
    }

    @Override
    public void reset(LedgerPoint base) {
      throw unused("reset");
    }

    @Override
    public byte[] byTxIn(byte[] txInSetCbor) {
      throw unused("byTxIn");
    }

    @Override
    public byte[] byAddress(byte[] addressSetCbor) {
      throw unused("byAddress");
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      throw unused("applyBlock");
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      throw unused("rollbackTo");
    }

    private static UnsupportedOperationException unused(String what) {
      return new UnsupportedOperationException(what);
    }
  }
}
