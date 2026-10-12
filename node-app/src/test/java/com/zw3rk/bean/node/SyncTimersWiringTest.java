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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.sync.SyncTimers;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The sync timers in the composed core sink (fast-sync plan W0, {@code
 * -Dcardano.bean.sync.timers}): with the flag unset the composition is the one it always was, and
 * with it set the same blocks leave the same UTxO, governance and σ state.
 */
final class SyncTimersWiringTest {

  private static final int NET = 0;

  @Test
  void withTimersOffTheCompositionAddsNothing(@TempDir Path dir) throws Exception {
    LedgerPoint snapshot = point(100);
    try (Utxo utxo = Utxo.open(dir, snapshot)) {
      // A one-sink composition is returned as that sink: no wrapper stands in front of it.
      BlockSink only =
          NodeBootstrap.composeFollowSink(
              utxo.lsm, null, null, null, null, null, null, null, null, null, null, SyncTimers.OFF);
      assertSame(utxo.lsm, only);
      assertSame(only, SyncTimers.OFF.timedApply(only));

      GovernanceTracker governance = new GovernanceTracker();
      NodeBootstrap.composeFollowSink(
          utxo.lsm,
          null,
          governance,
          null,
          null,
          new LedgerStateTracker(),
          null,
          null,
          null,
          null,
          null,
          SyncTimers.OFF);
      assertFalse(governance.foldTimed(), "off: the governance fold gets no receiver");

      // The overload without timers is the one every earlier caller uses: it is the off case.
      GovernanceTracker untouched = new GovernanceTracker();
      NodeBootstrap.composeFollowSink(
          utxo.lsm, null, untouched, null, null, null, null, null, null, null, null);
      assertFalse(untouched.foldTimed());
    }
  }

  @Test
  void withTimersOnTheSameBlocksLeaveTheSameState(@TempDir Path dir) throws Exception {
    String previous = System.getProperty(SyncTimers.PROPERTY);
    System.setProperty(SyncTimers.PROPERTY, "true");
    SyncTimers on;
    try {
      on = SyncTimers.fromSystemProperty();
    } finally {
      if (previous == null) {
        System.clearProperty(SyncTimers.PROPERTY);
      } else {
        System.setProperty(SyncTimers.PROPERTY, previous);
      }
    }
    assertTrue(on.enabled());

    LedgerPoint snapshot = point(100);
    Transaction.Input funding = new Transaction.Input(fill(32, 0xAA), 0);
    byte[] spendA = txBody(List.of(funding), List.of(txOut(enterpriseAddress(9), 1_000_000)), null);
    Transaction.Input a0 = new Transaction.Input(ConwayTx.txId(spendA), 0);
    byte[] spendB = txBody(List.of(a0), List.of(txOut(enterpriseAddress(10), 400_000)), null);
    Transaction.Input b0 = new Transaction.Input(ConwayTx.txId(spendB), 0);
    List<byte[]> chain =
        List.of(
            conwayBlock(certificateBody(registerDRep(0x21)), certificateBody(registerDRep(0x22))),
            conwayBlock(spendA, certificateBody(voteDelegation(0x11, 0x21))),
            conwayBlock(),
            conwayBlock(spendB, certificateBody(voteDelegation(0x11, 0x22))),
            conwayBlock(certificateBody(unregisterDRep(0x21))));

    List<Transaction.Input> probes = List.of(funding, a0, b0);

    try (Utxo plainUtxo = Utxo.open(dir.resolve("plain"), snapshot);
        Utxo timedUtxo = Utxo.open(dir.resolve("timed"), snapshot)) {
      GovernanceTracker plainGov = new GovernanceTracker();
      LedgerStateTracker plainSigma = new LedgerStateTracker();
      BlockSink plain =
          NodeBootstrap.composeFollowSink(
              plainUtxo.lsm,
              null,
              plainGov,
              null,
              null,
              plainSigma,
              null,
              null,
              null,
              null,
              null,
              SyncTimers.OFF);

      GovernanceTracker timedGov = new GovernanceTracker();
      LedgerStateTracker timedSigma = new LedgerStateTracker();
      BlockSink composed =
          NodeBootstrap.composeFollowSink(
              timedUtxo.lsm,
              null,
              timedGov,
              null,
              null,
              timedSigma,
              null,
              null,
              null,
              null,
              null,
              on);
      BlockSink timed = on.timedApply(composed);
      assertNotSame(composed, timed);
      assertTrue(timedGov.foldTimed(), "on: the governance fold reports its parts");

      for (int i = 0; i < chain.size(); i++) {
        plain.applyBlock(point(101 + i), chain.get(i));
        timed.applyBlock(point(101 + i), chain.get(i));
      }
      assertSameState(plainUtxo, plainGov, plainSigma, timedUtxo, timedGov, timedSigma, probes);
      assertEquals(point(105), timed.appliedPoint().orElseThrow());
      // Not vacuous: the chain moved every one of the three states.
      assertFalse(timedUtxo.lsm.liveView().containsKey(funding), "funding spent");
      assertTrue(timedUtxo.lsm.liveView().containsKey(b0), "B0 live");
      assertTrue(timedGov.delegationState().isRegistered(Credential.keyHash(fill(28, 0x22))));
      assertFalse(timedGov.delegationState().isRegistered(Credential.keyHash(fill(28, 0x21))));

      // A rollback goes through the timed wrappers to every sink, as through the plain ones.
      plain.rollbackTo(point(102));
      timed.rollbackTo(point(102));
      assertSameState(plainUtxo, plainGov, plainSigma, timedUtxo, timedGov, timedSigma, probes);
      assertEquals(point(102), timed.appliedPoint().orElseThrow());
      assertTrue(timedUtxo.lsm.liveView().containsKey(a0), "A0 live again");
      assertTrue(timedGov.delegationState().isRegistered(Credential.keyHash(fill(28, 0x21))));
    }
  }

  private static void assertSameState(
      Utxo plainUtxo,
      GovernanceTracker plainGov,
      LedgerStateTracker plainSigma,
      Utxo timedUtxo,
      GovernanceTracker timedGov,
      LedgerStateTracker timedSigma,
      List<Transaction.Input> probes) {
    assertEquals(plainUtxo.lsm.currentPoint(), timedUtxo.lsm.currentPoint(), "UTxO point");
    for (Transaction.Input in : probes) {
      assertEquals(
          plainUtxo.lsm.liveView().containsKey(in),
          timedUtxo.lsm.liveView().containsKey(in),
          "liveness of " + in);
    }
    assertArrayEquals(
        GovStateCheckpointCodec.encode(plainGov.govState(), plainGov.delegationState()),
        GovStateCheckpointCodec.encode(timedGov.govState(), timedGov.delegationState()),
        "governance checkpoint bytes");
    assertArrayEquals(
        LedgerStateCheckpointCodec.encode(plainSigma.ledgerState().snapshot()),
        LedgerStateCheckpointCodec.encode(timedSigma.ledgerState().snapshot()),
        "ledger-state checkpoint bytes");
  }

  // ── fixtures ────────────────────────────────────────────────────────────────────────────────

  /** A real off-heap UTxO with one funding output, at {@code snapshot}. */
  private record Utxo(SnapshotUtxoLsm lsm, LsmUtxoStore overlay, RawUtxoStore base)
      implements AutoCloseable {
    static Utxo open(Path dir, LedgerPoint snapshot) throws Exception {
      RawUtxoStore base =
          RawUtxoStore.build(
              dir.resolve("base"),
              List.of(
                      new RawUtxoStore.Entry(
                          fill(32, 0xAA), 0, txOut(enterpriseAddress(1), 9_000_000_000L)))
                  .iterator());
      LsmUtxoStore overlay =
          LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY);
      return new Utxo(
          new SnapshotUtxoLsm(null, NET, base, overlay, snapshot, 16, 8, null), overlay, base);
    }

    @Override
    public void close() throws Exception {
      overlay.close();
      base.close();
    }
  }

  private static LedgerPoint point(long slot) {
    byte[] hash = new byte[32];
    for (int i = 0; i < 8; i++) {
      hash[i] = (byte) (slot >>> (8 * i));
    }
    return new LedgerPoint(slot, hash);
  }

  private static byte[] fill(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] enterpriseAddress(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** transaction_body { 0: inputs, 1: outputs, 2: fee [, 4: [certificate]] }. */
  private static byte[] txBody(List<Transaction.Input> spends, List<byte[]> outs, byte[] cert) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(cert == null ? 3 : 4)
            .writeUInt(0)
            .writeArrayHeader(spends.size());
    for (Transaction.Input s : spends) {
      w.writeArrayHeader(2).writeBytes(s.txId()).writeUInt(s.index());
    }
    w.writeUInt(1).writeArrayHeader(outs.size());
    for (byte[] o : outs) {
      w.writeEncoded(o);
    }
    w.writeUInt(2).writeUInt(0);
    if (cert != null) {
      w.writeUInt(4).writeArrayHeader(1).writeEncoded(cert);
    }
    return w.toByteArray();
  }

  private static byte[] certificateBody(byte[] certificate) {
    return txBody(List.of(), List.of(), certificate);
  }

  /** reg_drep_cert = (16, drep_credential, coin, anchor / nil). */
  private static byte[] registerDRep(int drep) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(16)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(fill(28, drep))
        .writeUInt(1)
        .writeNull()
        .toByteArray();
  }

  /** unreg_drep_cert = (17, drep_credential, coin). */
  private static byte[] unregisterDRep(int drep) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(17)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(fill(28, drep))
        .writeUInt(1)
        .toByteArray();
  }

  /** vote_deleg_cert = (9, stake_credential, drep). */
  private static byte[] voteDelegation(int staker, int drep) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeUInt(9)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(fill(28, staker))
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(fill(28, drep))
        .toByteArray();
  }

  /** A Conway block: [7, [header, bodies, witness sets, auxiliary data, invalid]]. */
  private static byte[] conwayBlock(byte[]... txBodies) {
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header())
            .writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      b.writeEncoded(body);
    }
    b.writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      b.writeMapHeader(0);
    }
    return b.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  private static byte[] header() {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(1)
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeBytes(new byte[32])
        .writeArrayHeader(2)
        .writeBytes(new byte[64])
        .writeBytes(new byte[80])
        .writeUInt(1)
        .writeBytes(new byte[32])
        .writeArrayHeader(4)
        .writeBytes(new byte[32])
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(new byte[64])
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(new byte[448])
        .toByteArray();
  }
}
