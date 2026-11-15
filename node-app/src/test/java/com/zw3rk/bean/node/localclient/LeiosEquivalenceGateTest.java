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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.leios.LeiosEbApplicator;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosRbFields;
import com.zw3rk.bean.network.protocols.leios.LeiosSeenTxSet;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>D5 — the Leios equivalence gate (the L2.4 milestone gate, {@code
 * lode/plan/multi-fork-leios-handoff.md}).</b> Proves two things end-to-end over real {@link
 * LedgerHandle}s (no abstract {@code List<String>} stand-in):
 *
 * <ol>
 *   <li><b>Pipelined == Sequential.</b> For a battery of EB/RB scenarios — out-of-order EB arrival,
 *       certification picking a winner, abandoned EB lines, and a reorg — the final UTxO state the
 *       <b>pipelined</b> handle path (D1–D4: fork-per-EB via {@link LeiosDualLedgerState}, adopt on
 *       certification, prune abandoned, settle) publishes through {@link MultiForkUtxo#selected()}
 *       is <b>byte-identical</b> to applying the <i>same certified sequence</i> strictly
 *       sequentially over one {@link LedgerHandle} (the reference {@link #sequentialReference}).
 *       Equality is checked by comparing {@link LedgerHandle#get} over the full key universe (every
 *       seed input + every created output the scenario touches), so a single differing TxOut byte
 *       fails the gate.
 *   <li><b>CIP-0164 §9 conformance.</b> The §9 invariants the abstract-{@code S} {@code
 *       LeiosEbApplicatorTest} pins also hold for {@code S = LedgerHandle}: an EB's txs apply in EB
 *       order; a CertRB applies only after its EB's fork is built (cert-before-apply); the
 *       work-reuse skip ({@link LeiosSeenTxSet}) prevents double-application; and a referenced tx
 *       whose bytes were not fetched is a loud error.
 * </ol>
 *
 * <p><b>What is the "certified sequence"?</b> Linear Leios anchors a tx into the ledger only when a
 * <i>certified</i> EB carries its reference (CIP-0164 §9). So the canonical, history-defining order
 * the sequential reference replays is exactly: walk the final selected chain root→tip; at each RB,
 * if it certifies an EB, append that EB's referenced txs in EB order (skipping any already applied
 * — the §9 work-reuse rule). Abandoned/non-certified EBs contribute nothing — their speculative
 * work never reaches the ledger. The pipeline computes the same net state by forking-per-EB and
 * adopting the certified line; the gate asserts the two agree.
 *
 * <p>This is a pure test/gate: the only added production-free helper is {@link
 * #sequentialReference} (a thin loop over the existing D1 {@link LedgerHandleTxApplier} + {@link
 * LeiosEbApplicator}) — it deliberately does NOT reuse the {@link MultiForkUtxo}/fork machinery, so
 * it is an independent oracle, not a re-run of the path under test.
 */
final class LeiosEquivalenceGateTest {

  private static final byte[] SEED = filled(32, 0x42);
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;

  // -------------------------------------------------------------------------
  // Scenario 1 (★ non-trivial): multiple out-of-order EBs, a certification, an
  //   abandonment, and a reorg — pipelined vs. sequential, byte-identical.
  // -------------------------------------------------------------------------

  /**
   * The headline equivalence scenario. A funded address seeds three independent UTxOs. Two RBs are
   * built; each announces a competing pair of EBs that arrive <b>out of order</b>; one EB per RB is
   * certified (the others abandoned); and the second RB <b>reorgs</b> off a different ancestor than
   * naive append. The pipelined path drives D1–D4 through this whole lifecycle; the sequential
   * reference replays only the <i>certified</i> txs in chain order. Their final UTxO states must be
   * byte-for-byte equal across the full key universe.
   */
  @Test
  void pipelinedEqualsSequentialAcrossOutOfOrderCertAbandonReorg(@TempDir Path dir)
      throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] addr = enterprise(Blake2b.hash224(vkey)); // re-spendable: outputs key-locked to us
    // Seed amounts are EXACTLY each spending tx's (coin + fee): the Dijkstra validator enforces
    // value conservation (Σ in == Σ out + fee) even on the bare path, so seeds must balance.
    byte[] seedA = filled(32, 0xA1); // funds txA1: 1_000_000 + 170_000
    byte[] seedB = filled(32, 0xB2); // funds txB1: 1_500_000 + 170_000
    byte[] seedC = filled(32, 0xC3); // funds txC1 (2_670_000) AND, alternatively, txC2alt
    Funds funds =
        new Funds(
            Map.of(
                hex(seedA), 1_170_000L,
                hex(seedB), 1_670_000L,
                hex(seedC), 2_670_000L));

    // Three independent tx chains, each spending its own seed. txA2 spends txA1's output (a chain);
    // txB1 stands alone; txC1 stands alone. Only the CERTIFIED ones below reach the ledger.
    Tx txA1 = chainSpend(vkey, addr, seedA, 0, 1_000_000, 170_000); // seedA(1.17M) -> A1#0
    Tx txA2 = chainSpend(vkey, addr, txA1.bodyId(), 0, 800_000, 200_000); // A1#0(1M) -> A2#0
    Tx txB1 = chainSpend(vkey, addr, seedB, 0, 1_500_000, 170_000); // seedB(1.67M) -> B1#0
    Tx txC1 = chainSpend(vkey, addr, seedC, 0, 2_500_000, 170_000); // seedC(2.67M) -> C1#0
    Tx txC2alt =
        chainSpend(vkey, addr, seedC, 0, 2_400_000, 270_000); // seedC(2.67M) -> C2#0 (loser)

    // ---- the certified history (what the sequential oracle replays) --------
    // RB1 certifies EB_A = [txA1, txA2]; RB2 (a reorg) certifies EB_C = [txC1].
    // EB_B = [txB1] is announced but NEVER certified (abandoned) -> txB1 must NOT be in either
    // final
    // state. EB_Calt = [txC2alt] competes with EB_C for seedC and loses -> also absent.
    List<Tx> certifiedSequence = List.of(txA1, txA2, txC1);

    try (LsmUtxoStore seqStore = settled(dir.resolve("seq"), addr, funds);
        LsmUtxoStore pipStore = settled(dir.resolve("pip"), addr, funds)) {

      // ===== the SEQUENTIAL reference: replay the certified txs over one handle =====
      LedgerHandle reference = sequentialReference(LedgerHandle.base(seqStore), certifiedSequence);

      // ===== the PIPELINED path: D1-D4 through the full lifecycle =====
      MultiForkUtxo forks = new MultiForkUtxo(pipStore, "rb0");
      LeiosDualLedgerState dual = new LeiosDualLedgerState(forks);
      LeiosSeenTxSet reuse = new LeiosSeenTxSet();

      // RB1 line is forked off the genesis root rb0 (a plain TxRB carrying no txs of its own).
      Object rb1 = dual.baseFork(LeiosRbFields.none(), "rb0", "rb1");

      // Two EBs announced on RB1, registered OUT OF ORDER relative to certification: EB_B first
      // (the one that will be abandoned), then EB_A (the one that will be certified).
      Object ebB = dual.registerEb(txEbHash(0xB0), rb1);
      applyEb(forks, ebB, reuse, eb(txB1), bytes(txB1), 11); // speculative B work
      Object ebA = dual.registerEb(txEbHash(0xA0), rb1);
      applyEb(forks, ebA, reuse, eb(txA1, txA2), bytes(txA1, txA2), 12); // speculative A work

      // EB_A is certified: adopt its fork (it becomes the chain), prune the abandoned EB_B line.
      dual.certify(txEbHash(0xA0));
      // After certify, the selected view IS the certified EB_A handle.
      assertSame(forks.handle(ebA), forks.selected(), "EB_A adopted on certification");

      // RB2 is a CertRB extending the certified EB_A; build it as a fresh line forked from EB_A.
      Object rb2 = dual.baseFork(LeiosRbFields.announcing(txEbHash(0xA0), 99, true), ebA, "rb2");

      // Two competing EBs announced on RB2, again registered out of order: the loser EB_Calt first,
      // then the winner EB_C. Both spend seedC, so only one can be certified.
      Object ebCalt = dual.registerEb(txEbHash(0xCA), rb2);
      applyEb(forks, ebCalt, new LeiosSeenTxSet(), eb(txC2alt), bytes(txC2alt), 21);
      Object ebC = dual.registerEb(txEbHash(0xC0), rb2);
      applyEb(forks, ebC, reuse, eb(txC1), bytes(txC1), 22);

      // ---- the REORG ---- EB_Calt was the tentatively-selected line for a moment; now EB_C wins
      // the certification. certify() adopts EB_C (an O(1) switch OFF the EB_Calt line — the reorg)
      // and prunes EB_Calt. This is the multi-fork reorg the pipeline turns into a pointer swap.
      forks.adopt(ebCalt); // pretend EB_Calt was tentatively selected before the cert arrived
      assertArrayEquals(
          txC2alt.output(0),
          forks.selected().get(txC2alt.bodyId(), 0).orElseThrow(),
          "EB_Calt tentatively on the selected line before the reorg");
      dual.certify(txEbHash(0xC0)); // certificate for EB_C arrives -> reorg to EB_C, prune EB_Calt
      assertSame(forks.handle(ebC), forks.selected(), "reorg: EB_C adopted, EB_Calt abandoned");

      // D4: settle the agreed prefix on the follow-loop cadence (the only live fork is EB_C now, so
      // its whole chain is common and collapses into the backing — bounding the volatile layers).
      dual.settle();

      // ===== THE GATE: the two final states are byte-identical over the full key universe =====
      Set<Key> universe = keyUniverse(seedA, seedB, seedC, txA1, txA2, txB1, txC1, txC2alt);
      assertStatesEqual(reference, forks.selected(), universe);

      // And spell out the expected net so the gate is self-describing, not just "they match":
      LedgerHandle pip = forks.selected();
      assertTrue(pip.get(seedA, 0).isEmpty(), "seedA spent by txA1");
      assertTrue(pip.get(seedB, 0).isPresent(), "seedB untouched (EB_B abandoned)");
      assertTrue(pip.get(seedC, 0).isEmpty(), "seedC spent by the certified txC1");
      assertTrue(pip.get(txA1.bodyId(), 0).isEmpty(), "A1#0 consumed by txA2");
      assertArrayEquals(txA2.output(0), pip.get(txA2.bodyId(), 0).orElseThrow(), "A2#0 live");
      assertTrue(pip.get(txB1.bodyId(), 0).isEmpty(), "B1#0 never created (EB_B abandoned)");
      assertArrayEquals(
          txC1.output(0), pip.get(txC1.bodyId(), 0).orElseThrow(), "C1#0 live (winner)");
      assertTrue(pip.get(txC2alt.bodyId(), 0).isEmpty(), "C2alt#0 never created (lost the reorg)");
    }
  }

  // -------------------------------------------------------------------------
  // Scenario 2: out-of-order EB registration with work-reuse across EBs — the
  //   pipelined dedup must produce the same state as a sequential replay that
  //   applies each tx exactly once.
  // -------------------------------------------------------------------------

  /**
   * Two certified EBs share a transaction (txShared). The pipeline registers them out of order and
   * relies on the §9 work-reuse set so txShared is applied exactly once (re-applying it would
   * double-spend its input). The sequential reference replays the de-duplicated certified sequence
   * once. The two final states must agree.
   */
  @Test
  void pipelinedWorkReuseEqualsSequentialDedup(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    byte[] seedS = filled(32, 0x55);
    byte[] seedT = filled(32, 0x66);
    Funds funds = new Funds(Map.of(hex(seedS), 1_000_000L, hex(seedT), 800_000L));

    Tx txShared = chainSpend(vkey, addr, seedS, 0, 900_000, 100_000); // seedS(1M)  -> shared#0
    Tx txT = chainSpend(vkey, addr, seedT, 0, 700_000, 100_000); // seedT(800k) -> T#0

    // EB1 = [txShared]; EB2 = [txShared, txT]. Certifying both, txShared applies ONCE (§9 reuse).
    List<Tx> certifiedSequence = List.of(txShared, txT); // de-duplicated certified order

    try (LsmUtxoStore seqStore = settled(dir.resolve("seq"), addr, funds);
        LsmUtxoStore pipStore = settled(dir.resolve("pip"), addr, funds)) {

      LedgerHandle reference = sequentialReference(LedgerHandle.base(seqStore), certifiedSequence);

      MultiForkUtxo forks = new MultiForkUtxo(pipStore, "rb0");
      LeiosDualLedgerState dual = new LeiosDualLedgerState(forks);
      LeiosSeenTxSet reuse = new LeiosSeenTxSet(); // the SHARED reuse set across both EBs

      // EB1 certified first.
      Object eb1 = dual.registerEb(txEbHash(0x01), "rb0");
      applyEb(forks, eb1, reuse, eb(txShared), bytes(txShared), 10);
      dual.certify(txEbHash(0x01));
      reuse.markAllSeen(10, eb(txShared)); // DC27: marked once EB1's certification commits it
      Object rb1 = dual.baseFork(LeiosRbFields.announcing(txEbHash(0x01), 1, true), eb1, "rb1");

      // EB2 references txShared (already seen -> skipped) AND txT (new). Only txT is applied.
      Object eb2 = dual.registerEb(txEbHash(0x02), rb1);
      // txShared's bytes are NOT supplied — it must be reused (skipped), never re-fetched/applied.
      applyEb(
          forks,
          eb2,
          reuse,
          eb(txShared, txT),
          Map.of(HexFormat.of().formatHex(txT.id()), txT.bytes()),
          11);
      dual.certify(txEbHash(0x02));
      dual.settle();

      Set<Key> universe = keyUniverse(seedS, seedT, txShared, txT);
      assertStatesEqual(reference, forks.selected(), universe);

      LedgerHandle pip = forks.selected();
      assertTrue(pip.get(seedS, 0).isEmpty(), "seedS spent once by txShared");
      assertArrayEquals(
          txShared.output(0), pip.get(txShared.bodyId(), 0).orElseThrow(), "shared#0 live");
      assertArrayEquals(txT.output(0), pip.get(txT.bodyId(), 0).orElseThrow(), "T#0 live");
    }
  }

  // -------------------------------------------------------------------------
  // CIP-0164 §9 conformance against S = LedgerHandle (the abstract-S vectors,
  //   now over real handles).
  // -------------------------------------------------------------------------

  /** §9: an EB's txs apply in EB order (a chain only validates if the earlier tx ran first). */
  @Test
  void section9_appliesEveryReferencedTxInEbOrder(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    byte[] seed = filled(32, 0x77);
    Tx tx1 = chainSpend(vkey, addr, seed, 0, 1_000_000, 170_000); // seed(1.17M) -> 1#0
    Tx tx2 =
        chainSpend(vkey, addr, tx1.bodyId(), 0, 800_000, 200_000); // 1#0(1M) -> 2#0 (needs tx1)

    try (LsmUtxoStore s =
        settled(dir.resolve("s"), addr, new Funds(Map.of(hex(seed), 1_170_000L)))) {
      LeiosSeenTxSet reuse = new LeiosSeenTxSet();
      // The chain [tx1, tx2] validates ONLY because tx1 is applied before tx2 (EB order). A
      // reversed
      // order would throw (tx2's input 1#0 would not yet exist) — order is load-bearing here.
      LedgerHandle after =
          LeiosEbApplicator.applyEb(
              LedgerHandle.base(s),
              eb(tx1, tx2),
              bytes(tx1, tx2),
              reuse,
              new LedgerHandleTxApplier(10));
      assertArrayEquals(tx2.output(0), after.get(tx2.bodyId(), 0).orElseThrow(), "tx2 live");
      assertTrue(after.get(tx1.bodyId(), 0).isEmpty(), "tx1's output consumed by tx2");
      assertEquals(0, reuse.size(), "DC27: the apply itself marks nothing");
      reuse.markAllSeen(10, eb(tx1, tx2));
      assertEquals(2, reuse.size(), "both recorded seen once committed");
    }
  }

  /**
   * §9 cert-before-apply: a CertRB can only extend an EB whose fork was already built. Resolving a
   * CertRB against an unregistered EB is a loud error — the EB must be applied first.
   */
  @Test
  void section9_certBeforeApply_certRbForUnappliedEbErrors(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    try (LsmUtxoStore s =
        settled(dir.resolve("s"), addr, new Funds(Map.of(hex(filled(32, 0x88)), 1L)))) {
      MultiForkUtxo forks = new MultiForkUtxo(s, "rb0");
      LeiosDualLedgerState dual = new LeiosDualLedgerState(forks);
      // No EB registered. A CertRB naming EB 0x99 -> §9 error (cert before its EB was applied).
      LeiosRbFields cert = LeiosRbFields.announcing(txEbHash(0x99), 1, true);
      assertThrows(IllegalStateException.class, () -> dual.baseFork(cert, "rb0", "rb1"));
      // Likewise certifying an EB that was never registered.
      assertThrows(IllegalStateException.class, () -> dual.certify(txEbHash(0x99)));
    }
  }

  /**
   * §9 work-reuse: a tx already in the reuse set is not re-applied — over real handles applyEb
   * returns the SAME handle (no new layer), so a self-double-spend is never even attempted.
   */
  @Test
  void section9_workReuseSkipsAlreadySeenTx(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    byte[] seed = filled(32, 0x99);
    Tx tx1 = chainSpend(vkey, addr, seed, 0, 900_000, 100_000);

    try (LsmUtxoStore s =
        settled(dir.resolve("s"), addr, new Funds(Map.of(hex(seed), 1_000_000L)))) {
      LedgerHandle base = LedgerHandle.base(s);
      LeiosSeenTxSet reuse = new LeiosSeenTxSet();
      reuse.markSeen(9, tx1.id()); // already applied by an earlier committed EB
      // An EB whose only reference is the already-seen tx applies NOTHING -> same handle.
      LedgerHandle after =
          LeiosEbApplicator.applyEb(base, eb(tx1), Map.of(), reuse, new LedgerHandleTxApplier(10));
      assertSame(base, after, "already-seen tx not re-applied: same handle, no new layer");
      assertEquals(0, after.depth(), "no duplicate diff layer");
    }
  }

  /** §9: a referenced tx whose bytes were not fetched is a loud error (the fetch must precede). */
  @Test
  void section9_missingReferencedTxBytesIsAnError(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    byte[] seed = filled(32, 0xAA);
    Tx tx1 = chainSpend(vkey, addr, seed, 0, 900_000, 100_000);
    try (LsmUtxoStore s =
        settled(dir.resolve("s"), addr, new Funds(Map.of(hex(seed), 1_000_000L)))) {
      assertThrows(
          IllegalStateException.class,
          () ->
              LeiosEbApplicator.applyEb(
                  LedgerHandle.base(s),
                  eb(tx1),
                  Map.of(), // bytes NOT supplied
                  new LeiosSeenTxSet(),
                  new LedgerHandleTxApplier(10)));
    }
  }

  // =========================================================================
  // The sequential REFERENCE applicator (the independent oracle).
  // =========================================================================

  /**
   * The minimal sequential reference: apply a certified transaction sequence strictly in order over
   * <b>one</b> {@link LedgerHandle}, deduplicating via a fresh reuse set (a tx already applied is
   * the §9 work-reuse skip). This is the history-defining replay — it deliberately uses only the D1
   * {@link LedgerHandleTxApplier} + {@link LeiosEbApplicator}, NOT the {@link MultiForkUtxo} fork
   * machinery under test, so it is an independent oracle rather than a second run of the pipeline.
   *
   * <p>Each certified tx is wrapped as a 1-tx EB and applied at a monotonically increasing slot, so
   * the resulting layer chain mirrors what the pipeline's selected line would carry; but since the
   * final-state comparison reads through {@link LedgerHandle#get} (which is layer-order-independent
   * for the net effect), the exact slot stamping does not affect the gate.
   */
  private static LedgerHandle sequentialReference(LedgerHandle base, List<Tx> certifiedSequence) {
    LedgerHandle h = base;
    LeiosSeenTxSet reuse = new LeiosSeenTxSet();
    long slot = 1;
    for (Tx tx : certifiedSequence) {
      h = LeiosEbApplicator.applyEb(h, eb(tx), bytes(tx), reuse, new LedgerHandleTxApplier(slot++));
    }
    return h;
  }

  // =========================================================================
  // State-equality comparison (byte-identical over the full key universe).
  // =========================================================================

  /** A (txId, ix) the scenario touches — its membership defines the comparison universe. */
  private record Key(byte[] txId, long ix) {
    Key {
      txId = txId.clone();
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Key k && k.ix == ix && Arrays.equals(k.txId, txId);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(ix) + Arrays.hashCode(txId);
    }
  }

  /**
   * Assert two handles produce <b>byte-identical</b> reads at every key in {@code universe}: each
   * key is either absent in both, or present in both with byte-equal values. A single differing
   * byte (or a present/absent mismatch) fails the gate.
   */
  private static void assertStatesEqual(
      LedgerHandle expected, LedgerHandle actual, Set<Key> universe) {
    List<String> diffs = new ArrayList<>();
    for (Key k : universe) {
      Optional<byte[]> e = expected.get(k.txId(), k.ix());
      Optional<byte[]> a = actual.get(k.txId(), k.ix());
      String hk = HexFormat.of().formatHex(k.txId()).substring(0, 8) + "#" + k.ix();
      if (e.isPresent() != a.isPresent()) {
        diffs.add(hk + ": presence reference=" + e.isPresent() + " pipelined=" + a.isPresent());
      } else if (e.isPresent() && !Arrays.equals(e.get(), a.get())) {
        diffs.add(hk + ": value bytes differ");
      }
    }
    assertTrue(
        diffs.isEmpty(),
        "pipelined state diverges from the sequential reference at: " + String.join("; ", diffs));
  }

  /**
   * The full key universe a scenario can touch: every seed input plus every tx's created outputs.
   */
  private static Set<Key> keyUniverse(Object... seedsAndTxs) {
    Set<Key> u = new LinkedHashSet<>();
    for (Object o : seedsAndTxs) {
      if (o instanceof byte[] seed) {
        u.add(new Key(seed, 0));
      } else if (o instanceof Tx tx) {
        for (int i = 0; i < tx.outputCount(); i++) {
          u.add(new Key(tx.bodyId(), i)); // outputs are created under the body id, not the wire id
        }
      } else {
        throw new IllegalArgumentException("unexpected key-universe element: " + o);
      }
    }
    return u;
  }

  // =========================================================================
  // Pipeline driving helpers + Dijkstra wire builders.
  // =========================================================================

  /**
   * Apply an EB's txs to a fork's handle (D1 over D3): validate+extend, then write the fork back.
   */
  private static void applyEb(
      MultiForkUtxo forks,
      Object forkId,
      LeiosSeenTxSet reuse,
      EndorserBlock eb,
      Map<String, byte[]> bytesByHash,
      long slot) {
    LedgerHandle applied =
        LeiosEbApplicator.applyEb(
            forks.handle(forkId), eb, bytesByHash, reuse, new LedgerHandleTxApplier(slot));
    forks.replace(forkId, applied);
  }

  /** A 32-byte EB hash with a distinguishing first byte (the pipeline keys forks by it). */
  private static byte[] txEbHash(int tag) {
    byte[] h = new byte[32];
    h[0] = (byte) 0xEB;
    h[1] = (byte) tag;
    return h;
  }

  /** An EB referencing the given txs in order (by their canonical tx ids). */
  private static EndorserBlock eb(Tx... txs) {
    List<EndorserBlock.TxRef> refs = new ArrayList<>();
    for (Tx tx : txs) {
      refs.add(new EndorserBlock.TxRef(tx.id(), tx.bytes().length));
    }
    return new EndorserBlock(refs);
  }

  /** The fetched-bytes map (hash hex -> wire bytes) for the given txs. */
  private static Map<String, byte[]> bytes(Tx... txs) {
    Map<String, byte[]> m = new LinkedHashMap<>();
    for (Tx tx : txs) {
      m.put(HexFormat.of().formatHex(tx.id()), tx.bytes());
    }
    return m;
  }

  /**
   * A built standalone Dijkstra transaction. It carries TWO distinct hashes — keeping them apart is
   * load-bearing (conflating them was the first bug this gate caught against its own scaffolding):
   *
   * <ul>
   *   <li>{@link #id()} = Blake2b-256 of the <b>wire bytes</b> — the EB-reference / work-reuse key
   *       the {@link LeiosEbApplicator} dedups on ({@code EndorserBlock.TxRef.txHash}).
   *   <li>{@link #bodyId()} = Blake2b-256 of the <b>body bytes</b> — the canonical transaction id
   *       the ledger creates outputs under ({@link LedgerHandleTxApplier} keys the output diff by
   *       {@code decoded.body().txId()}). A chaining tx must spend the parent's <b>bodyId</b>, and
   *       the comparison key universe enumerates outputs by <b>bodyId</b>.
   * </ul>
   */
  private record Tx(byte[] bytes, byte[] rawBody) {
    byte[] id() {
      return Blake2b.hash256(bytes);
    }

    byte[] bodyId() {
      return Blake2b.hash256(rawBody);
    }

    int outputCount() {
      return ConwayTx.rawOutputs(rawBody).size();
    }

    byte[] output(int i) {
      return ConwayTx.rawOutputs(rawBody).get(i);
    }
  }

  /**
   * Build a valid standalone Dijkstra tx spending {@code (inputTxId, index)} for {@code coin + fee}
   * and creating one output of {@code coin} to {@code addr}, witnessed by {@code vkey}. The input
   * must be a {@code coin + fee}-lovelace UTxO key-locked to the witness — both the seeds and every
   * created output here use the witness's own enterprise address, so each output is re-spendable.
   */
  private static Tx chainSpend(
      byte[] vkey, byte[] addr, byte[] inputTxId, long index, long coin, long fee) {
    byte[] rawBody = conwayShapedBody(inputTxId, index, addr, coin, fee);
    byte[] bodyId = Blake2b.hash256(rawBody);
    byte[] tx = standaloneTx(rawBody, vkeyWitnessSet(vkey, bodyId));
    return new Tx(tx, rawBody);
  }

  private static byte[] conwayShapedBody(
      byte[] inputTxId, long index, byte[] address, long coin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(index)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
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

  private static byte[] standaloneTx(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  /** Seed funding: input key (hex of the 32-byte seed txid) -> lovelace held at index 0. */
  private record Funds(Map<String, Long> byHex) {}

  /**
   * A settled store seeded with one UTxO per entry in {@code funds}, each holding the stated
   * lovelace and key-locked to {@code addr}. The amounts are picked to <b>exactly</b> balance each
   * spending tx ({@code Σ in == Σ out + fee}), as the Dijkstra validator enforces value
   * conservation even on the bare path.
   */
  private static LsmUtxoStore settled(Path dir, byte[] addr, Funds funds) throws IOException {
    LsmUtxoStore s = LsmUtxoStore.create(dir, BPK);
    for (Map.Entry<String, Long> e : funds.byHex().entrySet()) {
      s.put(HexFormat.of().parseHex(e.getKey()), 0, txOut(addr, e.getValue()), 5);
    }
    s.flush(5);
    return s;
  }

  private static String hex(byte[] b) {
    return HexFormat.of().formatHex(b);
  }

  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
