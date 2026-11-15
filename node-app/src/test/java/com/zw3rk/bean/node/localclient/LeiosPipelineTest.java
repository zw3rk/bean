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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosEbApplicator;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosSeenTxSet;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The Linear Leios <b>D3</b> task ({@code lode/plan/multi-fork-leios-handoff.md}): pipelined IB/EB
 * application over speculative forks. Each in-flight Endorser Block gets its own independent {@link
 * MultiForkUtxo} fork; on certification the Ranking Block <b>adopts</b> the certified fork (O(1)
 * switch); the abandoned EBs' forks are <b>pruned</b> (reclaiming their speculative lines); and the
 * work-reuse set maps onto handle-extension — a transaction already applied in a parent fork's
 * layers is visible to a child fork through copy-on-write inheritance and is never re-applied.
 *
 * <p>(Linear Leios on {@code leios-m8} has only EBs — no separate Input Block type — so "one fork
 * per in-flight IB/EB" is realised EB-only here; an IB would register identically were the model to
 * add one.)
 *
 * <ul>
 *   <li>(+) N in-flight EBs each get an independent fork (CoW: divergence does not leak);
 *   <li>(+) certifying one adopts it ({@code selected() ==} that fork) and pruning the others
 *       reclaims them (the fork count is bounded by the survivors);
 *   <li>(+) a tx already in a parent layer is not re-applied (work-reuse → the same handle, no
 *       duplicate diff);
 *   <li>(-) certifying / abandoning an unknown EB errors.
 * </ul>
 */
final class LeiosPipelineTest {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final long SLOT = 100;

  private static byte[] txId(int n) {
    byte[] t = new byte[32];
    t[0] = (byte) n;
    t[1] = (byte) (n >>> 8);
    return t;
  }

  private static byte[] val(int n) {
    return new byte[] {(byte) n, (byte) (n >>> 8), (byte) (n >>> 16), (byte) (n >>> 24)};
  }

  private static byte[] ebHash(int n) {
    byte[] h = new byte[32];
    h[0] = (byte) 0xEB;
    h[1] = (byte) n;
    return h;
  }

  private static UtxoKey key(int id, int ix) {
    return new UtxoKey(txId(id), ix);
  }

  /** A settled store holding {@code (1,0)->100} and {@code (2,0)->200}, flushed into a run. */
  private static LsmUtxoStore settledWith12(Path dir) throws IOException {
    LsmUtxoStore s = LsmUtxoStore.create(dir, BPK);
    s.put(txId(1), 0, val(100), 5);
    s.put(txId(2), 0, val(200), 5);
    s.flush(5);
    return s;
  }

  // ---- (+) N in-flight EBs each get an independent fork ----------------------

  @Test
  void nInFlightEbsEachGetAnIndependentFork(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      MultiForkUtxo forks = new MultiForkUtxo(s, "rb");
      LeiosDualLedgerState dual = new LeiosDualLedgerState(forks);
      forks.apply("rb", Map.of(key(3, 0), new UtxoLookup.Present(val(300))), 10); // common prefix

      // Three EBs in flight off the same RB predecessor, each carrying its own create.
      int n = 3;
      Object[] ebForks = new Object[n];
      for (int i = 0; i < n; i++) {
        ebForks[i] = dual.registerEb(ebHash(i), "rb");
        forks.apply(ebForks[i], Map.of(key(10 + i, 0), new UtxoLookup.Present(val(100 + i))), 11);
      }

      // The pipeline tracks all three as in-flight, each a distinct fork.
      assertEquals(n, dual.inFlightCount(), "every in-flight EB has its own fork");
      for (int i = 0; i < n; i++) {
        for (int j = i + 1; j < n; j++) {
          assertNotEquals(ebForks[i], ebForks[j], "distinct fork ids");
        }
      }

      // CoW independence: each EB sees the shared prefix (3,0) + only its own create.
      for (int i = 0; i < n; i++) {
        LedgerHandle h = forks.handle(ebForks[i]);
        assertArrayEquals(val(300), h.get(txId(3), 0).orElseThrow(), "EB " + i + " shared prefix");
        assertArrayEquals(
            val(100 + i), h.get(txId(10 + i), 0).orElseThrow(), "EB " + i + " own create");
        for (int j = 0; j < n; j++) {
          if (j != i) {
            assertTrue(
                h.get(txId(10 + j), 0).isEmpty(), "EB " + j + " create did not leak into EB " + i);
          }
        }
      }
    }
  }

  // ---- (+) certifying one EB adopts its fork; the others are pruned ----------

  @Test
  void certifyingOneEbAdoptsItAndPrunesTheAbandonedForks(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      MultiForkUtxo forks = new MultiForkUtxo(s, "rb");
      LeiosDualLedgerState dual = new LeiosDualLedgerState(forks);

      int n = 4;
      Object[] ebForks = new Object[n];
      for (int i = 0; i < n; i++) {
        ebForks[i] = dual.registerEb(ebHash(i), "rb");
        forks.apply(ebForks[i], Map.of(key(20 + i, 0), new UtxoLookup.Present(val(200 + i))), 11);
      }
      // rb + n speculative EB forks are all resident.
      assertEquals(1 + n, forks.forkCount(), "rb + all in-flight EB forks");

      // EB #2 is certified: the RB adopts its fork, and every other in-flight EB is pruned.
      int winner = 2;
      dual.certify(ebHash(winner));

      // adopt-on-cert: O(1) switch — the selected view IS the certified EB's line.
      assertSame(forks.handle(ebForks[winner]), forks.selected(), "selected == certified EB fork");
      assertEquals(ebForks[winner], forks.selectedId(), "selected id is the certified fork");
      assertArrayEquals(
          val(200 + winner),
          forks.selected().get(txId(20 + winner), 0).orElseThrow(),
          "certified EB's create is on the selected line");

      // prune-abandoned: the losing speculative lines are reclaimed; only rb + the winner remain.
      assertEquals(2, forks.forkCount(), "abandoned EB forks pruned (rb + winner remain)");
      for (int i = 0; i < n; i++) {
        if (i != winner) {
          assertTrue(forks.handle(ebForks[i]) == null, "abandoned EB " + i + " fork removed");
        }
      }
      assertEquals(0, dual.inFlightCount(), "no EBs remain in flight after certification");
      // The certified EB's hash is no longer registered as a pending fork.
      assertTrue(forks.handle(ebForks[winner]) != null, "the certified fork survives");
    }
  }

  // ---- (+) work-reuse maps to handle-extension: a parent-layer tx is not re-applied ----

  @Test
  void parentLayerTxIsNotReAppliedOnTheChildFork(@TempDir Path dir) throws Exception {
    // A tx applied on a parent EB fork lives in that fork's layers. A child EB forked off it
    // INHERITS that layer via CoW, so the tx is visible without re-application. The reuse set
    // records it as seen, so folding the child EB SKIPS it — re-applying would be a double-spend /
    // no-op. We assert: the child fork's handle is returned unchanged (same reference, no extra
    // layer) for the already-seen tx, yet the tx's effect is visible through inheritance.
    byte[] vkey = com.zw3rk.bean.crypto.Ed25519.derivePublicKey(SEED);
    byte[] keyHash = com.zw3rk.bean.crypto.Blake2b.hash224(vkey);
    byte[] addr = enterprise(keyHash);
    byte[] seedInput = filled(32, 0xAB);

    byte[] body1 = conwayShapedBody(seedInput, 0, addr, 1_000_000, 170_000);
    byte[] body1Id = com.zw3rk.bean.crypto.Blake2b.hash256(body1);
    byte[] tx1 = standaloneTx(body1, vkeyWitnessSet(vkey, body1Id));
    byte[] tx1Hash = com.zw3rk.bean.crypto.Blake2b.hash256(tx1);

    try (LsmUtxoStore s = settledWith(dir, seedInput, addr, 1_170_000)) {
      MultiForkUtxo forks = new MultiForkUtxo(s, "rb");
      LeiosDualLedgerState dual = new LeiosDualLedgerState(forks);

      // Parent EB applies tx1 (spends the seed input, creates body1#0).
      Object parentEb = dual.registerEb(ebHash(1), "rb");
      LeiosSeenTxSet reuse = new LeiosSeenTxSet();
      EndorserBlock ebParent =
          new EndorserBlock(List.of(new EndorserBlock.TxRef(tx1Hash, tx1.length)));
      Map<String, byte[]> bytes = Map.of(HexFormat.of().formatHex(tx1Hash), tx1);
      LedgerHandle parentApplied =
          LeiosEbApplicator.applyEb(
              forks.handle(parentEb), ebParent, bytes, reuse, new LedgerHandleTxApplier(SLOT));
      forks.replace(parentEb, parentApplied);
      reuse.markAllSeen(SLOT, ebParent); // DC27: marked once the parent's apply is committed
      assertEquals(1, parentApplied.depth(), "parent fork has tx1's layer");
      assertEquals(1, reuse.size(), "tx1 recorded as seen");

      // A child EB forked off the parent INHERITS tx1's layer via CoW (work-reuse on the handle).
      Object childEb = dual.registerEb(ebHash(2), parentEb);
      LedgerHandle childBase = forks.handle(childEb);
      // The child sees tx1's effect WITHOUT re-applying it (CoW inheritance).
      assertArrayEquals(
          com.zw3rk.bean.ledger.conway.ConwayTx.rawOutputs(body1).get(0),
          childBase.get(body1Id, 0).orElseThrow(),
          "child inherits tx1's create");
      assertTrue(childBase.get(seedInput, 0).isEmpty(), "child inherits tx1's spend");

      // Now the child EB also references tx1 (already seen). Folding it must SKIP tx1 — returning
      // the same handle, no new layer (re-applying would double-spend the already-consumed input).
      EndorserBlock ebChild =
          new EndorserBlock(List.of(new EndorserBlock.TxRef(tx1Hash, tx1.length)));
      LedgerHandle childAfter =
          LeiosEbApplicator.applyEb(
              childBase, ebChild, Map.of(), reuse, new LedgerHandleTxApplier(SLOT));

      assertSame(
          childBase, childAfter, "already-seen tx not re-applied: same handle, no new layer");
      assertEquals(childBase.depth(), childAfter.depth(), "no duplicate diff layer added");
    }
  }

  // ---- (-) certifying / abandoning an unknown EB errors ----------------------

  @Test
  void certifyingAnUnknownEbErrors(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      MultiForkUtxo forks = new MultiForkUtxo(s, "rb");
      LeiosDualLedgerState dual = new LeiosDualLedgerState(forks);
      dual.registerEb(ebHash(1), "rb");
      // EB #9 was never registered -> §9 error.
      assertThrows(IllegalStateException.class, () -> dual.certify(ebHash(9)));
    }
  }

  @Test
  void abandoningAnUnknownEbErrors(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      MultiForkUtxo forks = new MultiForkUtxo(s, "rb");
      LeiosDualLedgerState dual = new LeiosDualLedgerState(forks);
      dual.registerEb(ebHash(1), "rb");
      assertThrows(IllegalStateException.class, () -> dual.abandon(ebHash(7)));
    }
  }

  // ---- (+) abandoning a single EB prunes only that fork (no certification) ---

  @Test
  void abandoningOneEbPrunesOnlyThatForkAndDeregistersIt(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      MultiForkUtxo forks = new MultiForkUtxo(s, "rb");
      LeiosDualLedgerState dual = new LeiosDualLedgerState(forks);
      Object eb1 = dual.registerEb(ebHash(1), "rb");
      Object eb2 = dual.registerEb(ebHash(2), "rb");
      assertEquals(2, dual.inFlightCount());

      dual.abandon(ebHash(1)); // EB #1 lost the certification race (e.g. an equivocation)

      assertTrue(forks.handle(eb1) == null, "abandoned EB #1 fork pruned");
      assertTrue(forks.handle(eb2) != null, "EB #2 still in flight");
      assertEquals(1, dual.inFlightCount(), "only EB #1 deregistered");
      // Abandoning the same EB again errors (it is no longer in flight).
      assertThrows(IllegalStateException.class, () -> dual.abandon(ebHash(1)));
    }
  }

  // ---- D4: bound the speculative-handle memory -------------------------------

  /**
   * D4 — abandoned-line reclamation is complete. Repeatedly register a burst of EBs off the RB
   * line, certify one (which adopts it and prunes the rest), advance the RB, abandon a stray, and
   * settle the agreed prefix on a cadence. The {@link MultiForkUtxo} fork count and the selected
   * line's volatile depth must both stay bounded by the small live window — never growing with the
   * total number of EBs streamed — proving D3's prune + D4's settle reclaim the underlying handle
   * layers, not just the registry entries.
   */
  @Test
  void manyEbBurstsThenCertifyAndSettleKeepForksAndLayersBounded(@TempDir Path dir)
      throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      MultiForkUtxo forks = new MultiForkUtxo(s, "rb-0");
      LeiosDualLedgerState dual = new LeiosDualLedgerState(forks);

      int rounds = 40;
      int ebsPerRound = 8; // 40 * 8 = 320 EB forks streamed
      int layersPerEb = 4; // each EB applies its own speculative layers
      long slot = 10;
      int totalApplies = 0;
      int maxForkCount = 0;
      int maxDepth = 0;
      Object rb = "rb-0"; // the current RB (predecessor) line; each round's winner becomes the next

      for (int r = 0; r < rounds; r++) {
        // Advance the RB line by a common block (every EB shares it once forked off rb).
        forks.apply(rb, Map.of(key(1, r % 50), new UtxoLookup.Present(val((int) slot))), slot);
        slot++;
        totalApplies++;

        // A burst of in-flight EBs off the RB, each applying its own layers (speculative work).
        for (int e = 0; e < ebsPerRound; e++) {
          Object ebFork = dual.registerEb(ebHash(r * 100 + e), rb);
          for (int i = 0; i < layersPerEb; i++) {
            forks.apply(ebFork, Map.of(key(2, i), new UtxoLookup.Present(val((int) slot))), slot);
            slot++;
            totalApplies++;
          }
        }
        assertEquals(ebsPerRound, dual.inFlightCount(), "all EBs in flight this round");
        maxForkCount = Math.max(maxForkCount, forks.forkCount());

        // Certify one EB: adopt it (it becomes the next RB base), prune the abandoned siblings.
        int winner = r % ebsPerRound;
        Object winnerFork = dual.certify(ebHash(r * 100 + winner));
        assertEquals(0, dual.inFlightCount(), "no EBs in flight after certification");
        // Resident now: the old rb predecessor + the certified winner (selected). Drop the old rb.
        if (!rb.equals(winnerFork)) {
          forks.prune(rb); // reclaim the superseded predecessor line (not selected -> allowed)
        }
        rb = winnerFork; // the certified line is the predecessor for the next round
        assertEquals(1, forks.forkCount(), "only the certified line survives the round");

        // The PEAK volatile depth this round (before settling) — must stay bounded by one round's
        // divergence (the common block + one EB's layers), not accumulate across rounds.
        maxDepth = Math.max(maxDepth, forks.selected().depth());

        // Settle the agreed prefix: the winner is the only live fork, so its whole chain is common
        // -> the volatile window collapses into the backing (D4's foldThrough drops the layers).
        long anchor = forks.minCommonSettledSlot();
        long settled = dual.settleThrough(anchor);
        assertTrue(settled <= anchor, "settle never exceeds the safe anchor");
        assertEquals(
            0, forks.selected().depth(), "the whole common chain settled -> 0 volatile layers");
      }

      assertTrue(totalApplies >= 1000, "drove >=1000 tx-applies across EB forks: " + totalApplies);
      // The bound: despite 320 EB forks and >1000 applies, the resident fork set never grew past
      // the small live window, and the selected volatile depth stayed bounded — abandoned lines and
      // settled prefixes are reclaimed, not leaked.
      assertEquals(1, forks.forkCount(), "resident forks back to baseline after each round");
      assertTrue(
          maxForkCount <= 1 + ebsPerRound, "peak forks = rb + one EB burst: " + maxForkCount);
      assertTrue(
          maxDepth <= 1 + layersPerEb,
          "peak selected depth bounded by one round's divergence, not throughput: " + maxDepth);
    }
  }

  /**
   * D4 (-) — {@link LeiosDualLedgerState#settleThrough} clamps to the safe anchor: a request to
   * settle a slot a still-in-flight EB has diverged at is clamped down to the deepest slot every
   * live fork still shares, so the in-flight fork's divergent layers are never cut.
   */
  @Test
  void settleThroughClampsToTheSafeAnchorOfInFlightEbs(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore s = settledWith12(dir)) {
      MultiForkUtxo forks = new MultiForkUtxo(s, "rb");
      LeiosDualLedgerState dual = new LeiosDualLedgerState(forks);

      forks.apply("rb", Map.of(key(3, 0), new UtxoLookup.Present(val(300))), 10);
      forks.apply("rb", Map.of(key(4, 0), new UtxoLookup.Present(val(400))), 11);
      // An in-flight EB diverges at slot 12 — its line must not be settled away.
      Object eb = dual.registerEb(ebHash(1), "rb");
      forks.apply(eb, Map.of(key(5, 0), new UtxoLookup.Present(val(500))), 12);
      forks.adopt("rb"); // rb is the selected line; the EB is in flight

      // Ask to settle through slot 12, which the EB has diverged at -> clamp to the shared anchor
      // 11.
      long settled = dual.settleThrough(12);
      assertEquals(11, settled, "clamped to the deepest slot the in-flight EB still shares");

      // The in-flight EB's divergent slot-12 layer is intact; reads on both lines are preserved.
      assertArrayEquals(val(500), forks.handle(eb).get(txId(5), 0).orElseThrow(), "EB's slot 12");
      assertArrayEquals(val(300), forks.handle(eb).get(txId(3), 0).orElseThrow(), "EB's prefix");
      assertArrayEquals(val(400), forks.selected().get(txId(4), 0).orElseThrow(), "rb's prefix");
      assertEquals(0, forks.selected().depth(), "rb's <=11 prefix all settled");
      assertEquals(1, forks.handle(eb).depth(), "EB keeps only its divergent slot-12 layer");
    }
  }

  // ---- wire builders (mirrored from LedgerHandleTxApplierTest) ----------------

  private static final byte[] SEED = filled(32, 0x42);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] conwayShapedBody(
      byte[] inputTxId, long index, byte[] address, long coin, long fee) {
    return new com.zw3rk.bean.cbor.CborWriter()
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
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static byte[] standaloneTx(byte[] rawBody, byte[] rawWits) {
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(com.zw3rk.bean.crypto.Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  private static LsmUtxoStore settledWith(Path dir, byte[] inputTxId, byte[] address, long coin)
      throws IOException {
    LsmUtxoStore s = LsmUtxoStore.create(dir, BPK);
    s.put(inputTxId, 0, txOut(address, coin), 5);
    s.flush(5);
    return s;
  }

  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }
}
