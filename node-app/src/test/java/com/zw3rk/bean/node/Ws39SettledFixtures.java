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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.praos.PraosNonceCheckpoint;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LedgerStateCheckpointCodec;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.governance.GovStateCheckpointCodec;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Map;
import java.util.function.Consumer;

/**
 * WS39 fixtures: a k=1 chain store of Conway blocks, the η checkpoint the settled writer needs, and
 * byte-exact encodes of a tracker pair. Block {@code i} is at slot {@code slots[i]}, block number
 * {@code i}; with k=1 every block but the tip is settled.
 */
final class Ws39SettledFixtures {

  private Ws39SettledFixtures() {}

  static final LedgerPoint SEED = new LedgerPoint(100, hashFor(0));

  /** A σ tracker in epoch 0 of preview's schedule, journaling like the live one. */
  static LedgerStateTracker sigma() {
    LedgerState ls = new LedgerState();
    StakeSnapshot empty = new StakeSnapshot(Map.of(), Map.of());
    ls.seedSnapshots(empty, empty, empty, 0L);
    return new LedgerStateTracker(ls, EpochSchedule.forNetwork("preview"));
  }

  /** The store: block i carries {@code bodies[i]} at slot {@code slots[i]}. */
  static ChainDb chain(Path dir, long[] slots, byte[][][] bodies) {
    ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 1);
    for (int i = 0; i < slots.length; i++) {
      db.addBlock(
          new ChainDb.Block(
              i, slots[i], hashFor(i + 1), hashFor(i), bareHeader(), block(bodies[i])));
    }
    db.awaitSettled();
    return db;
  }

  static LedgerPoint point(ChainDb db, int blockNo) {
    ImmutableDb.StoredBlock b = db.next(null).orElseThrow();
    for (int i = 0; i < blockNo; i++) {
      b = db.next(b.hash()).orElseThrow();
    }
    return new LedgerPoint(b.slotNo(), b.hash());
  }

  /**
   * Apply every stored block to {@code live}, and hand {@code atSettled} the moment the settled tip
   * has been applied (before the volatile tip), so a test can take the live encode there.
   */
  static void follow(ChainDb db, BlockSink live, Consumer<LedgerPoint> atSettled) {
    long settledNo = db.settledTip().orElseThrow().blockNo();
    for (var cur = db.next(null); cur.isPresent(); cur = db.next(cur.get().hash())) {
      ImmutableDb.StoredBlock b = cur.get();
      LedgerPoint p = new LedgerPoint(b.slotNo(), b.hash());
      live.applyBlock(p, b.body());
      if (b.blockNo() == settledNo) {
        atSettled.accept(p);
      }
    }
  }

  static byte[] sigmaBytes(LedgerStateTracker t) {
    return LedgerStateCheckpointCodec.encode(t.ledgerState().snapshot());
  }

  static byte[] govBytes(GovernanceTracker g) {
    return GovStateCheckpointCodec.encode(g.govState(), g.delegationState());
  }

  static void writeEtaCheckpoint(Path dir, LedgerPoint at) {
    Nonce n = Nonce.NEUTRAL;
    new PraosNonceCheckpoint(at.slot(), at.hash(), 0L, new PraosNonces(n, n, n, n, n), Map.of())
        .writeTo(PraosNonceCheckpoint.defaultPath(dir));
  }

  // ---- transaction bodies ----------------------------------------------------------------------

  /** {@code { 0: [], 1: [], 2: 0, 4: [certs] }}. */
  static byte[] certsTx(CborWriter... certs) {
    CborWriter w = new CborWriter().writeMapHeader(4);
    w.writeUInt(0).writeArrayHeader(0).writeUInt(1).writeArrayHeader(0).writeUInt(2).writeUInt(0);
    w.writeUInt(4).writeArrayHeader(certs.length);
    for (CborWriter c : certs) {
      w.writeEncoded(c.toByteArray());
    }
    return w.toByteArray();
  }

  /** {@code vote_deleg_cert = (9, stake_credential, drep)}. */
  static CborWriter voteDeleg(byte[] staker, byte[] drep) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeUInt(9);
    credential(w, staker);
    return credential(w, drep);
  }

  /** {@code unreg_drep_cert = (17, drep_credential, coin)}. */
  static CborWriter unregDRep(byte[] drep) {
    CborWriter w = new CborWriter().writeArrayHeader(3).writeUInt(17);
    credential(w, drep);
    return w.writeUInt(2_000_000L);
  }

  static CborWriter credential(CborWriter w, byte[] keyHash) {
    return w.writeArrayHeader(2).writeUInt(0).writeBytes(keyHash);
  }

  static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  static byte[] hashFor(long n) {
    byte[] h = new byte[32];
    for (int i = 0; i < 8; i++) {
      h[i] = (byte) (n >>> (8 * i));
    }
    return h;
  }

  // ---- blocks (as SettledLedgerCheckpointerTest builds them) ----------------------------------

  private static byte[] block(byte[][] txBodies) {
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(bareHeader())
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

  private static byte[] bareHeader() {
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
