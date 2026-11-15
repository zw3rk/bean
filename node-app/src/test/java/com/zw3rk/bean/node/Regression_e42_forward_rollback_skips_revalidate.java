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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.CompositeBlockSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.MempoolTestSeam;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * E42 Fix 2 (2026-11-01). After Fix 1 the live forward adoption bracket on a 10,000-tx producer was
 * p50 620 ms against a 600 ms readiness budget, and its largest phase was the rollback's {@link
 * Mempool#revalidate()} (p50 291 ms). A forward adoption rolls the sinks back to exactly the point
 * the held set is already reconciled with, so that pass re-checks an unchanged set against an
 * unchanged base, and the batch flush re-checks it again against the new tip before readiness is
 * published. The sink now leaves the pass to the flush when the adoption is forward-only and the
 * re-admit returned nothing, behind {@code -Dcardano.bean.mempool.forwardRollbackSkipRevalidate}
 * (default on).
 *
 * <p>The oracle is differential: the same forward adoption through the real coordinator, with the
 * skip on and with the kill switch off, must leave every observable result identical: the held set
 * and its order, the byte total, the readiness point, the in-flight flag transitions, the verdicts
 * of later admissions, and what a later deeper rollback re-admits.
 */
final class Regression_e42_forward_rollback_skips_revalidate {

  private static final HexFormat HEX = HexFormat.of();
  private static final long COIN = 2_000_000L;
  private static final byte[] SEED = filled(32, 0x11);

  // ── fixture ───────────────────────────────────────────────────────────────────────────────────

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static Transaction.Input input(int b) {
    return new Transaction.Input(filled(32, b), 0);
  }

  private static byte[] id(int n) {
    return Blake2b.hash256(new byte[] {(byte) n});
  }

  /**
   * HC29: a held tx's id is the hash of its body, so the fixture's names ({@link #B}, {@link #C},
   * ...) are labels: each maps to the real id of the transaction last built under it. ({@link #A}
   * is already a real id: the hash of {@link #CONFIRMED_BODY}, which its typed tx encodes to.)
   */
  private static final Map<String, byte[]> REAL = new java.util.concurrent.ConcurrentHashMap<>();

  /** The real id of the tx built under {@code label} (the label itself when none was built). */
  private static byte[] real(byte[] label) {
    byte[] id = REAL.get(HEX.formatHex(label));
    return id == null ? label : id;
  }

  /** The size of the tx last built under a label: the mempool's byte accounting is real now. */
  private static final Map<String, Integer> SIZE = new java.util.concurrent.ConcurrentHashMap<>();

  private static long sizeOf(byte[]... labels) {
    long sum = 0;
    for (byte[] l : labels) {
      sum += SIZE.get(HEX.formatHex(l));
    }
    return sum;
  }

  private static Mempool.Tx labelled(byte[] label, Mempool.Tx held) {
    REAL.put(HEX.formatHex(label), held.transaction().txId());
    SIZE.put(HEX.formatHex(label), held.size());
    return held;
  }

  private static Transaction.Input outputOf(byte[] txId) {
    return new Transaction.Input(real(txId), 0);
  }

  /** An enterprise key-hash address owned by {@link #SEED}, so a child's spend can be witnessed. */
  private static byte[] ownedAddress() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, addr, 1, 28);
    return addr;
  }

  private static WitnessSet witnessed(byte[] txId) {
    return new WitnessSet(
        List.of(
            new WitnessSet.VkeyWitness(Ed25519.derivePublicKey(SEED), Ed25519.sign(SEED, txId))));
  }

  private static Mempool.Tx tx(byte[] txId, List<Transaction.Input> inputs) {
    return tx(txId, inputs, Transaction.ValidityInterval.ALWAYS);
  }

  private static Mempool.Tx tx(
      byte[] txId, List<Transaction.Input> inputs, Transaction.ValidityInterval validity) {
    Transaction t =
        new Transaction(
            txId,
            inputs,
            List.of(new Transaction.Output(ownedAddress(), Transaction.Value.ada(COIN))),
            0L,
            0L,
            0L,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            validity,
            MultiAsset.EMPTY);
    return labelled(
        txId, MempoolTxs.signed(t, Regression_e42_forward_rollback_skips_revalidate::witnessed));
  }

  /**
   * The reward account the withdrawal drains, the test-ring key 0xAA (so the withdrawal carries
   * its real witness), seeded with exactly 5,000.
   */
  private static final byte[] ACCOUNT = account();

  private static byte[] account() {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE0;
    System.arraycopy(MempoolTxs.keyHash(0xAA), 0, a, 1, 28);
    return a;
  }

  private static LedgerState rewards() {
    LedgerState ls = new LedgerState();
    Credential cred = Credential.keyHash(MempoolTxs.keyHash(0xAA));
    ls.seedDelegations(Map.of(cred, new byte[28]));
    ls.seedRewards(Map.of(cred, 5_000L));
    return ls;
  }

  private static Mempool.Tx withdrawal(byte[] txId, Transaction.Input in) {
    Transaction t =
        new Transaction(
            txId,
            List.of(in),
            List.of(new Transaction.Output(filled(29, 0x60), Transaction.Value.ada(COIN + 5_000L))),
            0L,
            5_000L,
            0L,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            List.of(),
            Transaction.ValidityInterval.ALWAYS,
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1, // current_treasury_value: none (0 would declare one, G3)
            List.of(),
            List.of(new Transaction.Withdrawal(ACCOUNT, 5_000L)));
    return labelled(txId, MempoolTxs.signedOf(t));
  }

  /** The Conway body the new block carries: spends input 0x0A into one owned output. */
  private static final byte[] CONFIRMED_BODY =
      new CborWriter()
          .writeMapHeader(3)
          .writeUInt(0)
          .writeArrayHeader(1)
          .writeArrayHeader(2)
          .writeBytes(filled(32, 0x0A))
          .writeUInt(0)
          .writeUInt(1)
          .writeArrayHeader(1)
          .writeMapHeader(2)
          .writeUInt(0)
          .writeBytes(ownedAddress())
          .writeUInt(1)
          .writeUInt(COIN)
          .writeUInt(2)
          .writeUInt(0)
          .toByteArray();

  /** Its transaction id, the key the held copy is stored under and the block drains. */
  private static final byte[] A = Blake2b.hash256(CONFIRMED_BODY);

  private static final byte[] B = id(2);
  private static final byte[] C = id(3);
  private static final byte[] D = id(4);
  private static final byte[] W = id(5);
  private static final byte[] E = id(6);

  private static final long P_SLOT = 300;
  private static final long T_SLOT = 310;

  /** A real Conway block at {@link #T_SLOT} carrying {@link #CONFIRMED_BODY}. */
  private static byte[] confirmingBlock() throws IOException {
    byte[] header = BlockView.decode(fixture("/block/preview-conway-block-txs.cbor")).headerCbor();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeArrayHeader(1)
        .writeEncoded(CONFIRMED_BODY)
        .writeArrayHeader(1)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeArrayHeader(0)
        .toByteArray();
  }

  private static byte[] fixture(String path) throws IOException {
    try (InputStream in =
        Regression_e42_forward_rollback_skips_revalidate.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("missing fixture: " + path);
      }
      return in.readAllBytes();
    }
  }

  private static byte[] hash(long slot, int variant) {
    byte[] h = new byte[32];
    h[28] = (byte) (slot >> 8);
    h[29] = (byte) slot;
    h[30] = (byte) variant;
    h[31] = (byte) 0xE4;
    return h;
  }

  private static ChainDb.Block blk(long blockNo, long slot, byte[] prev) {
    return new ChainDb.Block(
        blockNo, slot, hash(slot, 0), prev, new byte[] {(byte) blockNo}, new byte[] {0});
  }

  private static LedgerPoint pointOf(ChainDb.Block b) {
    return new LedgerPoint(b.slotNo(), b.hash());
  }

  private static final ChainDb.Block P = blk(0, P_SLOT, new byte[0]);
  private static final ChainDb.Block T = blk(1, T_SLOT, P.hash());

  private static Map<Transaction.Input, UtxoEntry> base() {
    Map<Transaction.Input, UtxoEntry> base = new HashMap<>();
    for (int b = 0x0A; b <= 0x0F; b++) {
      base.put(input(b), UtxoEntry.ofCoin(COIN));
    }
    return base;
  }

  /**
   * The held set, in arrival order: A (the block confirms it), B and its chained child C, D
   * (invalid_hereafter = the new block's slot, so it expires there), W (a withdrawal), E.
   */
  private static Mempool heldMempool(Map<Transaction.Input, UtxoEntry> base) {
    Mempool mempool = new Mempool(base, new ProtocolParams(0, 0), 0, 1 << 20);
    mempool.setRewardAccounts(rewards());
    mempool.setCurrentSlot(P_SLOT);
    assertTrue(mempool.add(tx(A, List.of(input(0x0A)))), "A");
    assertTrue(mempool.add(tx(B, List.of(input(0x0B)))), "B");
    assertTrue(mempool.add(tx(C, List.of(outputOf(B)))), "C chained on held B");
    Transaction.ValidityInterval untilT =
        new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.of(T_SLOT));
    assertTrue(mempool.add(tx(D, List.of(input(0x0C)), untilT)), "D, expiring at T");
    assertTrue(mempool.add(withdrawal(W, input(0x0D))), "W drains its account exactly");
    assertTrue(mempool.add(tx(E, List.of(input(0x0E)))), "E");
    mempool.publishRevalidatedAt(pointOf(P)); // reconciled at P, as after P's own flush
    return mempool;
  }

  private static List<String> ids(Mempool mempool) {
    List<String> out = new ArrayList<>();
    for (Mempool.Tx t : mempool.snapshot()) {
      out.add(HEX.formatHex(t.transaction().txId()));
    }
    return out;
  }

  private static List<String> ids(byte[]... txIds) {
    List<String> out = new ArrayList<>();
    for (byte[] t : txIds) {
      out.add(HEX.formatHex(real(t)));
    }
    return out;
  }

  /** Ahead of the prune sink: folds the block's spend and output into the live base. */
  private static final class UtxoFold implements BlockSink {
    final Map<Transaction.Input, UtxoEntry> base;

    UtxoFold(Map<Transaction.Input, UtxoEntry> base) {
      this.base = base;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      if (point.slot() == T_SLOT) {
        base.remove(input(0x0A));
        base.put(outputOf(A), UtxoEntry.ofCoin(COIN));
      }
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      if (point.slot() < T_SLOT && base.remove(outputOf(A)) != null) {
        base.put(input(0x0A), UtxoEntry.ofCoin(COIN));
      }
    }
  }

  /** After the prune sink: what the forge gate could see at each step of the bracket. */
  private static final class FlagProbe implements BlockSink {
    final Mempool mempool;
    final List<String> seen = new ArrayList<>();

    FlagProbe(Mempool mempool) {
      this.mempool = mempool;
    }

    private void record(String what) {
      seen.add(
          what
              + " reorg="
              + mempool.reorgInFlight()
              + " forward="
              + mempool.forwardAdoptionInFlight()
              + " at="
              + mempool.revalidatedAt()
              + " held="
              + mempool.size());
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      record("apply@" + point.slot());
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      record("rollback@" + point.slot());
    }
  }

  /** Everything a caller can observe of one adoption and what follows it. */
  private record Observed(
      List<String> heldAfterFlush,
      long bytesAfterFlush,
      LedgerPoint readiness,
      List<String> transitions,
      boolean reorgAfter,
      boolean forwardAfter,
      List<Boolean> laterAdmissions,
      List<String> heldAfterLater,
      List<String> heldAfterDeepRollback,
      LedgerPoint readinessAfterDeepRollback) {}

  /** One forward adoption P → T through the real coordinator; {@code passes[0]} = its passes. */
  private static Observed forwardAdoption(Path dir, boolean skip, long[] passes)
      throws IOException {
    Map<Transaction.Input, UtxoEntry> base = base();
    Mempool mempool = heldMempool(base);
    MempoolPruneBlockSink prune = new MempoolPruneBlockSink(mempool);
    prune.setForwardRollbackSkipRevalidate(skip);
    FlagProbe probe = new FlagProbe(mempool);
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      assertTrue(db.addBlock(P), "fixture: P");
      ReorgCoordinator coordinator =
          new ReorgCoordinator(
              db,
              new AdoptionSinkCoordinator(
                  new CompositeBlockSink(List.of(new UtxoFold(base), prune, probe))));
      long passes0 = mempool.revalidationPasses();
      ReorgCoordinator.GuardedSwitch g =
          coordinator.reorgReportingGuarded(
              P.hash(),
              pointOf(P),
              List.of(new ReorgCoordinator.ForkBlock(T, pointOf(T), confirmingBlock())),
              false,
              () -> true,
              List::of);
      assertTrue(g.result().switched(), "fixture: the adoption switched");
      passes[0] = mempool.revalidationPasses() - passes0;

      List<String> heldAfterFlush = ids(mempool);
      long bytesAfterFlush = mempool.byteSize();
      LedgerPoint readiness = mempool.revalidatedAt();
      boolean reorgAfter = mempool.reorgInFlight();
      boolean forwardAfter = mempool.forwardAdoptionInFlight();

      byte[] f1 = id(11);
      byte[] f2 = id(12);
      byte[] f3 = id(13);
      byte[] f4 = id(14);
      byte[] f5 = id(15);
      List<Boolean> later = new ArrayList<>();
      later.add(mempool.add(tx(f1, List.of(input(0x0A))))); // spent on-chain by A
      later.add(mempool.add(tx(f2, List.of(outputOf(A))))); // A's on-chain output
      later.add(mempool.add(tx(f3, List.of(input(0x0C))))); // freed by D's expiry
      later.add(mempool.add(tx(f4, List.of(input(0x0B))))); // double-spends held B
      later.add(mempool.add(tx(f5, List.of(outputOf(C))))); // chained on held C
      List<String> heldAfterLater = ids(mempool);

      // T is then abandoned outside any adoption: the UTxO fold restores 0x0A first (it precedes
      // the prune sink), then the prune sink re-admits what T confirmed. This reads the drain
      // record the flush left behind, which the held set alone does not show.
      UtxoFold fold = new UtxoFold(base);
      fold.rollbackTo(pointOf(P));
      prune.rollbackTo(pointOf(P));
      return new Observed(
          heldAfterFlush,
          bytesAfterFlush,
          readiness,
          List.copyOf(probe.seen),
          reorgAfter,
          forwardAfter,
          later,
          heldAfterLater,
          ids(mempool),
          mempool.revalidatedAt());
    }
  }

  // ── (1) differential ──────────────────────────────────────────────────────────────────────────

  @Test
  @DisplayName("(1) forward adoption: the skip leaves exactly the state the kill switch does")
  void forwardAdoptionMatchesTheRollbackRevalidate(@TempDir Path dir) throws IOException {
    long[] skipped = new long[1];
    long[] full = new long[1];
    Observed fast = forwardAdoption(dir.resolve("skip"), true, skipped);
    Observed slow = forwardAdoption(dir.resolve("full"), false, full);

    assertEquals(slow, fast, "the skip must be unobservable");

    // Pin the shared outcome too, so a change that breaks both paths alike still fails here.
    assertEquals(ids(B, C, W, E), fast.heldAfterFlush(), "A drained, D expired at T, order kept");
    assertEquals(sizeOf(B, C, W, E), fast.bytesAfterFlush());
    assertEquals(pointOf(T), fast.readiness(), "re-armed at the new tip");
    assertFalse(fast.reorgAfter());
    assertFalse(fast.forwardAfter());
    assertEquals(
        List.of(
            "rollback@300 reorg=true forward=true at=" + pointOf(P) + " held=6",
            "apply@310 reorg=true forward=true at=null held=6"),
        fast.transitions(),
        "rollback: forward-only and reconciled at P; apply: readiness withdrawn, flush pending");
    assertEquals(List.of(false, true, true, false, true), fast.laterAdmissions());
    assertTrue(
        fast.heldAfterDeepRollback().contains(HEX.formatHex(A)),
        "the flush recorded A's drain, so abandoning T returns it: " + fast);

    // The cost: one pass (the flush) instead of two.
    assertEquals(1, skipped[0], "the rollback's revalidate is left to the flush");
    assertEquals(2, full[0], "the kill switch runs both — the oracle compared real work");
  }

  // ── (2)-(4) the cases that keep the rollback-time revalidate ───────────────────────────────────

  private static long passesAtRollback(MempoolPruneBlockSink sink, Mempool m, LedgerPoint to) {
    long before = m.revalidationPasses();
    sink.rollbackTo(to);
    return m.revalidationPasses() - before;
  }

  @Test
  @DisplayName("(2) a real reorg (forward=false) still revalidates at the rollback")
  void aRealReorgStillRevalidates() {
    Mempool mempool = heldMempool(base());
    mempool.publishRevalidatedAt(pointOf(T)); // reconciled above the ancestor: T is rolled back
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    try (BlockSink.AdoptionScope scope = sink.adoptionScope()) {
      assertEquals(1, passesAtRollback(sink, mempool, pointOf(P)));
      assertFalse(mempool.forwardAdoptionInFlight());
      assertEquals(pointOf(P), mempool.revalidatedAt(), "readiness at the ancestor, as before");
    }
  }

  @Test
  @DisplayName("(3) a forward rollback that re-admits something still revalidates")
  void aForwardRollbackThatReAdmitsStillRevalidates() {
    Mempool mempool = heldMempool(base());
    mempool.remove(List.of(real(E)), T_SLOT + 10); // drained by a block above the rollback point
    mempool.publishRevalidatedAt(pointOf(P));
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    try (BlockSink.AdoptionScope scope = sink.adoptionScope()) {
      assertEquals(1, passesAtRollback(sink, mempool, pointOf(P)), "readmitted=1: pass kept");
      assertTrue(mempool.forwardAdoptionInFlight(), "still a forward adoption");
      assertEquals(6, mempool.size(), "E is back");
    }
  }

  @Test
  @DisplayName("(4) the kill switch off restores the rollback-time revalidate")
  void theKillSwitchRestoresTheOldPath() {
    Mempool on = heldMempool(base());
    MempoolPruneBlockSink skipping = new MempoolPruneBlockSink(on);
    try (BlockSink.AdoptionScope scope = skipping.adoptionScope()) {
      assertEquals(0, passesAtRollback(skipping, on, pointOf(P)), "default: skipped");
      assertEquals(pointOf(P), on.revalidatedAt(), "readiness published at P as before");
    }

    Mempool off = heldMempool(base());
    MempoolPruneBlockSink killed = new MempoolPruneBlockSink(off);
    killed.setForwardRollbackSkipRevalidate(false);
    try (BlockSink.AdoptionScope scope = killed.adoptionScope()) {
      assertEquals(1, passesAtRollback(killed, off, pointOf(P)), "kill switch: the pass runs");
      assertEquals(pointOf(P), off.revalidatedAt());
    }
  }

  @Test
  @DisplayName("(+) R1 or R7 armed: the rollback-time revalidate is kept")
  void r1OrR7ArmedKeepsTheRollbackRevalidate() {
    for (int arm = 0; arm < 2; arm++) {
      Mempool mempool = heldMempool(base());
      if (arm == 0) {
        mempool.setRevalNoopDetector(true);
      } else {
        mempool.setReconcileConfirmedSet(true);
      }
      MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
      try (BlockSink.AdoptionScope scope = sink.adoptionScope()) {
        assertEquals(
            1,
            passesAtRollback(sink, mempool, pointOf(P)),
            (arm == 0 ? "R1" : "R7") + " could short-circuit the flush: keep the pass");
      }
    }
  }

  @Test
  @DisplayName("(+) the per-block failure rollback inside the batch still revalidates")
  void anInBatchRollbackStillRevalidates() {
    Mempool mempool = heldMempool(base());
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    try (BlockSink.AdoptionScope scope = sink.adoptionScope()) {
      assertEquals(0, passesAtRollback(sink, mempool, pointOf(P)), "forward: skipped");
      sink.beginReorgBatch();
      assertEquals(1, passesAtRollback(sink, mempool, pointOf(P)), "in-batch: never skipped");
      long before = mempool.revalidationPasses();
      sink.endReorgBatch();
      assertEquals(before, mempool.revalidationPasses(), "the owed pass was paid by the rollback");
      assertEquals(pointOf(P), mempool.revalidatedAt());
    }
  }

  // ── the owed pass when no block is applied ─────────────────────────────────────────────────────

  @Test
  @DisplayName("(+) an empty bracket runs the owed pass at the flush: a wall-clock TTL drops now")
  void anEmptyBracketPaysTheOwedPassAtTheFlush() {
    Mempool mempool = heldMempool(base());
    long[] clock = {P_SLOT + 5};
    mempool.setWallClockSlot(() -> clock[0]);
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    try (BlockSink.AdoptionScope scope = sink.adoptionScope()) {
      assertEquals(0, passesAtRollback(sink, mempool, pointOf(P)), "forward: skipped");
      sink.beginReorgBatch();
      assertNull(mempool.revalidatedAt(), "withdrawn for the bracket");
      clock[0] = T_SLOT + 1; // D's invalid_hereafter passes by the wall clock alone
      long before = mempool.revalidationPasses();
      sink.endReorgBatch(); // no block applied
      assertEquals(before + 1, mempool.revalidationPasses(), "the owed pass ran at the flush");
      assertFalse(ids(mempool).contains(HEX.formatHex(real(D))), "D expired, as the old path would");
      assertEquals(pointOf(P), mempool.revalidatedAt(), "re-armed at the same point");
    }
  }

  @Test
  @DisplayName("(+) a forward rollback with no batch after it pays the owed pass at scope close")
  void noBatchPaysTheOwedPassAtScopeClose() {
    Mempool mempool = heldMempool(base());
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    long before;
    try (BlockSink.AdoptionScope scope = sink.adoptionScope()) {
      assertEquals(0, passesAtRollback(sink, mempool, pointOf(P)));
      before = mempool.revalidationPasses();
    }
    assertEquals(before + 1, mempool.revalidationPasses(), "paid at close");
    assertEquals(pointOf(P), mempool.revalidatedAt());
    assertFalse(mempool.reorgInFlight());
    assertFalse(mempool.forwardAdoptionInFlight());
  }

  @Test
  @DisplayName("(+) a rollback outside an adoption scope never skips")
  void aRollbackOutsideAScopeNeverSkips() {
    Mempool mempool = heldMempool(base());
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    assertEquals(1, passesAtRollback(sink, mempool, pointOf(P)));
  }

  // ── N1: the pparams and major-drift conjuncts of rollbackRevalidateDeferrable() ────────────────

  @Test
  @DisplayName("(N1) clean: deferrable, and the forward rollback skips its revalidate")
  void cleanMempoolIsDeferrableAndSkips() {
    Mempool mempool = heldMempool(base());
    assertTrue(mempool.rollbackRevalidateDeferrable(), "no pparams change, no drift, R1/R7 off");
    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    try (BlockSink.AdoptionScope scope = sink.adoptionScope()) {
      assertEquals(0, passesAtRollback(sink, mempool, pointOf(P)), "skipped");
    }
  }

  @Test
  @DisplayName("(N1) a pparams change no rebuild has cleared keeps the rollback-time revalidate")
  void anUnclearedPparamsChangeKeepsTheRollbackRevalidate() {
    Mempool mempool = heldMempool(base());
    List<String> before = ids(mempool);
    // setProtocolParams arms the full-rebuild flag; the failing rebuild leaves it armed.
    MempoolTestSeam.failNextRebuild(mempool, new IllegalStateException("injected"));
    try {
      mempool.setProtocolParams(new ProtocolParams(0, 0));
    } catch (IllegalStateException expected) {
      // the injected rebuild failure; the pparams change stays owed
    }
    assertFalse(mempool.rollbackRevalidateDeferrable(), "pparams changed since the last rebuild");

    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    long atClose;
    try (BlockSink.AdoptionScope scope = sink.adoptionScope()) {
      assertEquals(1, passesAtRollback(sink, mempool, pointOf(P)), "full revalidate runs");
      assertTrue(mempool.rollbackRevalidateDeferrable(), "the full rebuild cleared the change");
      assertEquals(pointOf(P), mempool.revalidatedAt());
      atClose = mempool.revalidationPasses();
    }
    assertEquals(atClose, mempool.revalidationPasses(), "nothing owed: no extra pass at close");
    assertEquals(before, ids(mempool), "the rebuild kept the (still valid) held set");
  }

  @Test
  @DisplayName("(N1) a major-protocol drift since the held set was judged keeps the revalidate")
  void aMajorDriftKeepsTheRollbackRevalidate() {
    Mempool mempool = heldMempool(base());
    boolean[] dijkstra = {false};
    mempool.setDijkstraTip(() -> dijkstra[0]); // unchanged effective major: no rebuild
    mempool.revalidate(); // judged (and published) under the Conway major
    assertTrue(mempool.rollbackRevalidateDeferrable(), "judged under the current major");

    dijkstra[0] = true; // the followed tip crosses the fork; nothing calls the mempool
    assertFalse(mempool.rollbackRevalidateDeferrable(), "major drifted since last judged");

    MempoolPruneBlockSink sink = new MempoolPruneBlockSink(mempool);
    try (BlockSink.AdoptionScope scope = sink.adoptionScope()) {
      assertEquals(1, passesAtRollback(sink, mempool, pointOf(P)), "full revalidate runs");
      assertEquals(pointOf(P), mempool.revalidatedAt());
      assertTrue(mempool.rollbackRevalidateDeferrable(), "re-judged under the new major");
    }
  }

  // ── N3: expiry plus a bracket conflict, skip on versus kill switch ─────────────────────────────

  /** Admits {@code txs} on every step, after the prune sink, and records each verdict. */
  private static final class BracketAdmitter implements BlockSink {
    final Mempool mempool;
    final Map<String, List<Mempool.Tx>> at;
    final List<String> verdicts = new ArrayList<>();

    BracketAdmitter(Mempool mempool, Map<String, List<Mempool.Tx>> at) {
      this.mempool = mempool;
      this.at = at;
    }

    private void admit(String step) {
      for (Mempool.Tx t : at.getOrDefault(step, List.of())) {
        verdicts.add(
            step
                + ":"
                + HEX.formatHex(t.transaction().txId()).substring(0, 8)
                + "="
                + mempool.add(t));
      }
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      admit("apply");
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      admit("rollback");
    }
  }

  private record Bracketed(
      List<String> verdicts,
      List<String> heldAfterFlush,
      long bytesAfterFlush,
      LedgerPoint readiness,
      long passes) {}

  /**
   * One forward adoption P to T where the wall clock is already past D's {@code invalid_hereafter}
   * when the rollback runs, and {@code conflicts} are admitted inside the bracket (after the
   * rollback, after the apply).
   */
  private static Bracketed bracketedAdoption(
      Path dir, boolean skip, Map<String, List<Mempool.Tx>> conflicts) throws IOException {
    return bracketedAdoption(dir, skip, conflicts, true);
  }

  /** As above, with the prompt expiry eviction ({@code evictExpiredPromptly}) on or off. */
  private static Bracketed bracketedAdoption(
      Path dir, boolean skip, Map<String, List<Mempool.Tx>> conflicts, boolean evictPromptly)
      throws IOException {
    Map<Transaction.Input, UtxoEntry> base = base();
    Mempool mempool = heldMempool(base);
    MempoolTestSeam.setEvictExpiredPromptly(mempool, evictPromptly);
    mempool.setWallClockSlot(() -> T_SLOT + 5); // D has expired by the wall clock alone
    MempoolPruneBlockSink prune = new MempoolPruneBlockSink(mempool);
    prune.setForwardRollbackSkipRevalidate(skip);
    BracketAdmitter admitter = new BracketAdmitter(mempool, conflicts);
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 100)) {
      assertTrue(db.addBlock(P), "fixture: P");
      ReorgCoordinator coordinator =
          new ReorgCoordinator(
              db,
              new AdoptionSinkCoordinator(
                  new CompositeBlockSink(List.of(new UtxoFold(base), prune, admitter))));
      long passes0 = mempool.revalidationPasses();
      ReorgCoordinator.GuardedSwitch g =
          coordinator.reorgReportingGuarded(
              P.hash(),
              pointOf(P),
              List.of(new ReorgCoordinator.ForkBlock(T, pointOf(T), confirmingBlock())),
              false,
              () -> true,
              List::of);
      assertTrue(g.result().switched(), "fixture: the adoption switched");
      return new Bracketed(
          List.copyOf(admitter.verdicts),
          ids(mempool),
          mempool.byteSize(),
          mempool.revalidatedAt(),
          mempool.revalidationPasses() - passes0);
    }
  }

  private static void assertBracketDifferential(Path dir, Map<String, List<Mempool.Tx>> conflicts)
      throws IOException {
    Bracketed fast = bracketedAdoption(dir.resolve("skip"), true, conflicts);
    Bracketed slow = bracketedAdoption(dir.resolve("full"), false, conflicts);
    assertEquals(slow.verdicts(), fast.verdicts(), "same in-bracket admission verdicts");
    assertEquals(slow.heldAfterFlush(), fast.heldAfterFlush(), "same txs, same order");
    assertEquals(slow.bytesAfterFlush(), fast.bytesAfterFlush());
    assertEquals(slow.readiness(), fast.readiness());
    assertEquals(1, fast.passes(), "the skip engaged: only the flush revalidates");
    assertEquals(2, slow.passes(), "the kill switch runs both passes");
    assertEquals(pointOf(T), fast.readiness());
    assertFalse(
        fast.heldAfterFlush().contains(HEX.formatHex(D)), "D expired by the wall clock, flushed");
    assertFalse(fast.heldAfterFlush().contains(HEX.formatHex(A)), "A drained by the block");
  }

  @Test
  @DisplayName("(N3) expired D plus a double-spend of resident B inside the bracket: skip == full")
  void expiryAndLiveConflictInTheBracketMatchTheKillSwitch(@TempDir Path dir) throws IOException {
    Map<String, List<Mempool.Tx>> conflicts =
        Map.of(
            "rollback", List.of(tx(id(21), List.of(input(0x0B)))), // double-spends held B
            "apply", List.of(tx(id(22), List.of(input(0x0B))))); // and again after the apply
    assertBracketDifferential(dir, conflicts);
  }

  @Test
  @DisplayName("(N3) a spend of the expired D's input inside the bracket: skip == full")
  void expiredResidentInputSpentInTheBracketMatchesTheKillSwitch(@TempDir Path dir)
      throws IOException {
    // D is still resident at the rollback on the skip path, already dropped on the full path.
    Map<String, List<Mempool.Tx>> conflicts =
        Map.of(
            "rollback", List.of(tx(id(23), List.of(input(0x0C)))),
            "apply", List.of(tx(id(24), List.of(input(0x0C)))));
    assertBracketDifferential(dir, conflicts);
  }

  @Test
  @DisplayName("(N3b, kill switch) prompt expiry eviction off: the skip refuses what full admits")
  void withoutPromptEvictionTheExpiredInputAsymmetryReturns(@TempDir Path dir) throws IOException {
    // The gap N3b exposed, with the 2026-11-02 fix switched off: on the skip path D is still
    // resident at the rollback and owns input 0x0C; on the full path the rollback revalidate
    // already dropped it.
    Map<String, List<Mempool.Tx>> conflicts =
        Map.of("rollback", List.of(tx(id(23), List.of(input(0x0C)))));
    String spend = "rollback:" + HEX.formatHex(real(id(23))).substring(0, 8) + "=";
    Bracketed fast = bracketedAdoption(dir.resolve("skip"), true, conflicts, false);
    Bracketed slow = bracketedAdoption(dir.resolve("full"), false, conflicts, false);
    assertEquals(List.of(spend + "false"), fast.verdicts(), "skip: D still spends 0x0C");
    assertEquals(List.of(spend + "true"), slow.verdicts(), "full: the rollback dropped D");
    // With it on (N3b), both paths admit the spend.
    Bracketed fixed = bracketedAdoption(dir.resolve("on"), true, conflicts, true);
    assertEquals(List.of(spend + "true"), fixed.verdicts(), "skip + prompt eviction: admitted");
  }
}
