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
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ConsensusConstants;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.LiveUtxo;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * A pool already scheduled to retire in the bootstrap snapshot must have its deposit refunded at
 * the retirement boundary.
 *
 * <p>Mainnet epoch 652 snapshot (slot 196578852) carries {@code PState.psRetiring} entry
 * {@code f340eef5… → 653}. That pool's reward account
 * ({@code stake1uxuupwmxqp4ju8mcpnd8rufdqg33pk9snddhruepjaxl53gchknpe}) is credited
 * {@code poolDeposit} (500 ADA) by POOLREAP when epoch 653 begins, and tx
 * {@code b285b777b620cb358ffcf678a66fd7044ddf42731a25b58da2cb7e7785925755} withdraws it. The
 * snapshot seed walked {@code psStakePools} and dropped {@code psRetiring}, so the account stayed
 * at 0 and the withdrawal failed {@code IncompleteWithdrawals}.
 */
final class Regression_snapshot_psretiring_refunds_pool_deposit {

  /** Mainnet poolDeposit, and the Koios refund on this account. */
  private static final long POOL_DEPOSIT = 500_000_000L;

  /** Snapshot epoch. The pool retires as epoch 653 begins. */
  private static final long EPOCH = 652L;

  private static final long RETIRES_AT = 653L;

  /** {@code pool17dqwaa26crnkecs7lydfr8826k3evkv5ypdf7wx8fu5mzexxa2x}. */
  private static final byte[] POOL =
      HexFormat.of().parseHex("f340eef55ac0e76ce21ef91a919cead5a3965994205a9f38c74f29b1");

  /** Reward-account credential of that pool. Snapshot balance is 0. */
  private static final byte[] REWARD =
      HexFormat.of().parseHex("b9c0bb66006b2e1f780cda71f12d022310d8b09b5b71f321974dfa45");

  private static final String POOL_HEX = HexFormat.of().formatHex(POOL);

  private static final Credential REWARD_CREDENTIAL = Credential.keyHash(REWARD);

  @Test
  void snapshotRetiringPoolRefundsItsDepositAtTheBoundary() {
    LedgerStateTracker tracker =
        SnapshotLedgerStateFactory.build(
            snapshotState(),
            new EmptyUtxo(),
            "mainnet",
            true,
            Optional.empty(),
            Optional.empty(),
            20L,
            45_000_000_000_000_000L,
            ConsensusConstants.MAINNET_SECURITY_PARAM_K);
    assertNotNull(tracker, "synthetic snapshot must seed a tracker");
    LedgerState ledger = tracker.ledgerState();
    assertEquals(EPOCH, ledger.currentEpoch());
    assertEquals(0L, ledger.rewardBalanceOf(REWARD_CREDENTIAL), "snapshot reward balance is 0");
    assertEquals(
        RETIRES_AT,
        ledger.pendingRetirements().get(POOL_HEX),
        "psRetiring must be seeded or POOLREAP cannot refund this pool");

    ledger.tickEpoch(); // 652 → 653, Conway order: SNAP then POOLREAP

    assertEquals(
        POOL_DEPOSIT,
        ledger.rewardBalanceOf(REWARD_CREDENTIAL),
        "POOLREAP refunds poolDeposit to the still-registered reward account");
    assertNull(ledger.pendingRetirements().get(POOL_HEX), "the pool is reaped at epoch 653");
    assertEquals(0L, ledger.pots().orElseThrow().treasury(), "a registered account is not unclaimed");
  }

  /**
   * UTxO-HD {@code state} whose {@code PState} is {@code [vrf, stakePools, futureParams,
   * retiring]}. The retiring map is the one the production seed was dropping. Shape follows
   * {@code SnapshotBootFixture} for every field the factory reads, with this pool filled in.
   */
  private static byte[] snapshotState() {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2).writeUInt(1).writeArrayHeader(2);
    w.writeArrayHeader(1) // one-arm telescope, Conway current
        .writeArrayHeader(2)
        .writeArrayHeader(3)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0) // bound, skipped
        .writeArrayHeader(2)
        .writeUInt(2) // versioned = [2, shelleyLedgerState]
        .writeArrayHeader(2)
        .writeUInt(0); // shelley tip, skipped
    writeNewEpochState(w);
    w.writeUInt(0); // headerState is not read by the ledger seed
    return w.toByteArray();
  }

  /** {@code [nesEL, nesBprev, nesBcur, EpochState, nesRu, nesPd]}. */
  private static void writeNewEpochState(CborWriter w) {
    w.writeArrayHeader(6)
        .writeUInt(EPOCH)
        .writeMapHeader(0)
        .writeMapHeader(0);
    writeEpochState(w);
    w.writeArrayHeader(1).writeUInt(0); // nesRu placeholder
    w.writeArrayHeader(2).writeMapHeader(0).writeUInt(0); // nesPd = [{}, 0]
  }

  /** {@code [AccountState, LedgerState, Snapshots]}. */
  private static void writeEpochState(CborWriter w) {
    w.writeArrayHeader(3).writeArrayHeader(2).writeUInt(0).writeUInt(0);
    writeLedgerState(w);
    w.writeArrayHeader(4);
    for (int i = 0; i < 3; i++) {
      writeStakeSnapshot(w);
    }
    w.writeUInt(0); // ssFee
  }

  /** {@code [CertState, UTxOState]}. */
  private static void writeLedgerState(CborWriter w) {
    w.writeArrayHeader(2);
    w.writeArrayHeader(3);
    w.writeArrayHeader(3).writeMapHeader(0).writeMapHeader(0).writeUInt(0); // VState
    writePState(w);
    writeDState(w);
    w.writeArrayHeader(4).writeMapHeader(0).writeUInt(0).writeUInt(0);
    w.writeArrayHeader(4).writeUInt(0).writeUInt(0).writeUInt(0);
    writePParams(w);
  }

  /**
   * {@code [psVRFKeyHashes, psStakePools, psFutureStakePoolParams, psRetiring]}. The fourth field
   * is the production hole: one pool retiring at epoch 653, reward account still registered.
   */
  private static void writePState(CborWriter w) {
    w.writeArrayHeader(4)
        .writeMapHeader(0)
        .writeMapHeader(1)
        .writeBytes(POOL);
    writeStakePoolState(w);
    w.writeMapHeader(0); // no future params for this pool
    w.writeMapHeader(1).writeBytes(POOL).writeUInt(RETIRES_AT);
  }

  /** Eight-field {@code StakePoolState}. Field 4 is the reward-account credential. */
  private static void writeStakePoolState(CborWriter w) {
    w.writeArrayHeader(8)
        .writeBytes(new byte[32]) // spsVrf
        .writeUInt(100_000_000L) // pledge
        .writeUInt(340_000_000L) // cost
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(100); // margin
    writeCredential(w, REWARD);
    w.writeArrayHeader(0) // owners
        .writeArrayHeader(0) // relays
        .writeNull(); // metadata
  }

  /** Accounts map: the reward credential is registered, balance 0, deposit 2 ADA. */
  private static void writeDState(CborWriter w) {
    w.writeArrayHeader(1).writeMapHeader(1);
    writeCredential(w, REWARD);
    w.writeArrayHeader(4)
        .writeUInt(0) // rewards
        .writeUInt(2_000_000L) // key deposit
        .writeBytes(POOL)
        .writeNull(); // no DRep delegation
  }

  /** Go/mark/set row the reward calc reads. Ten fields; index 9 is the reward account. */
  private static void writeStakeSnapshot(CborWriter w) {
    w.writeArrayHeader(2).writeMapHeader(0).writeMapHeader(1).writeBytes(POOL);
    w.writeArrayHeader(10)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(0) // owners
        .writeUInt(0)
        .writeBytes(new byte[32]); // vrf
    w.writeUInt(100_000_000L)
        .writeUInt(340_000_000L)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeUInt(100)
        .writeUInt(0);
    writeCredential(w, REWARD);
  }

  private static void writeCredential(CborWriter w, byte[] hash) {
    w.writeArrayHeader(2).writeUInt(0).writeBytes(hash);
  }

  /** Conway pparams. Index 6 is {@code poolDeposit}. Rationals at 9–11 keep reward-param load. */
  private static void writePParams(CborWriter w) {
    w.writeArrayHeader(31);
    w.writeUInt(44);
    w.writeUInt(155_381);
    w.writeUInt(90_112);
    w.writeUInt(16_384);
    w.writeUInt(1_100);
    w.writeUInt(2_000_000L); // keyDeposit
    w.writeUInt(POOL_DEPOSIT); // poolDeposit
    w.writeUInt(18); // eMax
    w.writeUInt(500); // nOpt
    writeRational(w, 3, 10);
    writeRational(w, 3, 1000);
    writeRational(w, 2, 10);
    w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
    w.writeUInt(170);
    w.writeUInt(4_310);
    w.writeMapHeader(0); // cost models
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
