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
import java.util.Arrays;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * POOLREAP refunds the deposit stored on the pool, not the protocol parameter in force at the
 * boundary.
 *
 * <p>cardano-ledger {@code a8202cd7f3} ({@code PoolReap.hs} {@code poolReapTransition}) refunds
 * {@code spsDeposit}. On the mainnet epoch-652 snapshot that field is a uint after the eight-field
 * prefix (the pool that retires at 653 happens to store 500 ADA, equal to {@code poolDeposit}). A
 * pool whose stored deposit differs, and one whose reward account is no longer registered, are the
 * cases the flat parameter gets wrong. The unregistered refund goes to the treasury.
 */
final class Regression_snapshot_sps_deposit_is_the_refund {

  /** Protocol parameter. The stored deposit is deliberately not this value. */
  private static final long POOL_DEPOSIT = 500_000_000L;

  /** {@code spsDeposit} on the retiring pool. */
  private static final long STORED_DEPOSIT = 123_000_000L;

  private static final long EPOCH = 652L;

  private static final long RETIRES_AT = 653L;

  @Test
  void registeredRewardAccountReceivesTheStoredDeposit() {
    byte[] pool = filled(28, 0x51);
    byte[] reward = filled(28, 0x52);
    LedgerState ledger = boot(pool, reward, true);
    Credential rewardCredential = Credential.keyHash(reward);

    ledger.tickEpoch();

    assertEquals(
        STORED_DEPOSIT,
        ledger.rewardBalanceOf(rewardCredential),
        "POOLREAP refunds spsDeposit to the registered reward account, not today's poolDeposit");
    assertEquals(0L, ledger.pots().orElseThrow().treasury(), "a registered refund is not unclaimed");
    assertNull(ledger.pendingRetirements().get(hex(pool)), "the pool is reaped");
  }

  @Test
  void unregisteredRewardAccountSendsTheStoredDepositToTheTreasury() {
    byte[] pool = filled(28, 0x61);
    byte[] reward = filled(28, 0x62);
    LedgerState ledger = boot(pool, reward, false);
    Credential rewardCredential = Credential.keyHash(reward);

    ledger.tickEpoch();

    assertEquals(
        STORED_DEPOSIT,
        ledger.pots().orElseThrow().treasury(),
        "an unregistered reward account sends spsDeposit to the treasury, not poolDeposit");
    assertEquals(0L, ledger.rewardBalanceOf(rewardCredential), "the missing account is not credited");
    assertNull(ledger.pendingRetirements().get(hex(pool)), "the pool is reaped");
  }

  private static LedgerState boot(byte[] pool, byte[] reward, boolean registered) {
    LedgerStateTracker tracker =
        SnapshotLedgerStateFactory.build(
            snapshotState(pool, reward, registered),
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
    assertEquals(RETIRES_AT, ledger.pendingRetirements().get(hex(pool)));
    return ledger;
  }

  private static byte[] snapshotState(byte[] pool, byte[] reward, boolean registered) {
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
    w.writeArrayHeader(6).writeUInt(EPOCH).writeMapHeader(0).writeMapHeader(0);
    w.writeArrayHeader(3).writeArrayHeader(2).writeUInt(0).writeUInt(0);
    writeLedgerState(w, pool, reward, registered);
    w.writeArrayHeader(4);
    for (int i = 0; i < 3; i++) {
      w.writeArrayHeader(2).writeMapHeader(0).writeMapHeader(0);
    }
    w.writeUInt(0);
    w.writeArrayHeader(1).writeUInt(0);
    w.writeArrayHeader(2).writeMapHeader(0).writeUInt(0);
    w.writeUInt(0);
    return w.toByteArray();
  }

  private static void writeLedgerState(
      CborWriter w, byte[] pool, byte[] reward, boolean registered) {
    w.writeArrayHeader(2);
    w.writeArrayHeader(3);
    w.writeArrayHeader(3).writeMapHeader(0).writeMapHeader(0).writeUInt(0);
    w.writeArrayHeader(4).writeMapHeader(0).writeMapHeader(1).writeBytes(pool);
    writeStakePoolState(w, reward);
    w.writeMapHeader(0);
    w.writeMapHeader(1).writeBytes(pool).writeUInt(RETIRES_AT);
    w.writeArrayHeader(1);
    if (registered) {
      w.writeMapHeader(1);
      w.writeArrayHeader(2).writeUInt(0).writeBytes(reward);
      w.writeArrayHeader(4).writeUInt(0).writeUInt(2_000_000L).writeBytes(pool).writeNull();
    } else {
      w.writeMapHeader(0);
    }
    w.writeArrayHeader(4).writeMapHeader(0).writeUInt(0).writeUInt(0);
    w.writeArrayHeader(4).writeUInt(0).writeUInt(0).writeUInt(0);
    writePParams(w);
  }

  /** Ten-field mainnet {@code StakePoolState}. Index 8 is {@code spsDeposit}. */
  private static void writeStakePoolState(CborWriter w, byte[] reward) {
    w.writeArrayHeader(10)
        .writeBytes(filled(32, 0x44))
        .writeUInt(0)
        .writeUInt(0);
    w.writeTag(30).writeArrayHeader(2).writeUInt(0).writeUInt(1);
    w.writeArrayHeader(2).writeUInt(0).writeBytes(reward);
    w.writeArrayHeader(0).writeArrayHeader(0).writeNull();
    w.writeUInt(STORED_DEPOSIT);
    w.writeTag(258).writeArrayHeader(0);
  }

  /** Index 6 is {@code poolDeposit}, distinct from {@link #STORED_DEPOSIT}. */
  private static void writePParams(CborWriter w) {
    w.writeArrayHeader(31);
    w.writeUInt(44);
    w.writeUInt(155_381);
    w.writeUInt(90_112);
    w.writeUInt(16_384);
    w.writeUInt(1_100);
    w.writeUInt(2_000_000L);
    w.writeUInt(POOL_DEPOSIT);
    w.writeUInt(18);
    w.writeUInt(500);
    w.writeTag(30).writeArrayHeader(2).writeUInt(3).writeUInt(10);
    w.writeTag(30).writeArrayHeader(2).writeUInt(3).writeUInt(1000);
    w.writeTag(30).writeArrayHeader(2).writeUInt(2).writeUInt(10);
    w.writeArrayHeader(2).writeUInt(10).writeUInt(0);
    w.writeUInt(170);
    w.writeUInt(4_310);
    w.writeMapHeader(0);
    w.writeArrayHeader(2);
    w.writeTag(30).writeArrayHeader(2).writeUInt(577).writeUInt(10_000);
    w.writeTag(30).writeArrayHeader(2).writeUInt(721).writeUInt(10_000_000);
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
    w.writeTag(30).writeArrayHeader(2).writeUInt(15).writeUInt(1);
  }

  private static String hex(byte[] bytes) {
    return java.util.HexFormat.of().formatHex(bytes);
  }

  private static byte[] filled(int n, int b) {
    byte[] out = new byte[n];
    Arrays.fill(out, (byte) b);
    return out;
  }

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
