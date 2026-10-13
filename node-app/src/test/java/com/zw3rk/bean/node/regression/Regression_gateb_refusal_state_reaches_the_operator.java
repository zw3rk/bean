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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import com.zw3rk.bean.node.leios.LeiosClosureDivergence;
import com.zw3rk.bean.node.leios.LeiosEbValidatingGate;
import com.zw3rk.bean.node.localclient.LedgerHandleTxApplier;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.NavigableMap;
import java.util.Optional;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>A Gate-B refusal must say WHICH kind of missing input it found.</b>
 *
 * <h2>The defect</h2>
 *
 * {@code LeiosEbValidatingGate} computes {@link
 * com.zw3rk.bean.node.leios.MissingInputStates} on every phase-1 refusal and hands it back as
 * {@code Verdict.detail} — the 3-state classification the two-state Conway rule cannot keep. The
 * fold path then <b>dropped it</b>: {@code EbFoldingBlockSink#foldOnCertificate} recorded and
 * logged {@code Verdict.reason} alone, so every operator-visible surface (the throttled banner AND
 * the periodic {@code eb-closure:} status line) showed only
 *
 * <pre>{@code input not found in UTxO: <txid>#0}</pre>
 *
 * <p>That sentence reads like "bean already spent it" and is equally consistent with "bean never
 * had it", and the two have <b>opposite</b> causes:
 *
 * <ul>
 *   <li><b>spent</b> (Tombstone) — a double-apply; the CIP-0164 work-reuse set ({@code
 *       LeiosEbReuseSet}, pinned by {@code Regression_gateb_reref_across_ebs}) is what prevents it;
 *   <li><b>never</b> (Absent) — a certified closure whose outputs never entered bean's UTxO; the
 *       work-reuse set is irrelevant and de-duplicating there would <em>lose</em> transactions.
 * </ul>
 *
 * <p>On magic-164 the observed refusals are the SECOND kind, and the missing word sent an RCA after
 * the first. This pins the word into the report.
 */
final class Regression_gateb_refusal_state_reaches_the_operator {

  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] GENESIS_TXID = filled(32, 0xAB);
  /** A txid no transaction on this chain ever produced — its output can only read ABSENT. */
  private static final byte[] PHANTOM_TXID = filled(32, 0xCD);

  private static final long START = 1_170_000;
  private static final long FEE = 170_000;

  private static final long EB_K_ANNOUNCE = 100;
  private static final long EB_K_CERT = 111;
  private static final long EB_K1_ANNOUNCE = 130;
  private static final long EB_K1_CERT = 141;

  private static final byte[] EB_K_HASH = filled(32, 0x0E);
  private static final byte[] EB_K1_HASH = filled(32, 0x1E);

  @Test
  void anInputBeanNeverHadIsReportedAsNEVER(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      LiveFold fold = new LiveFold(LedgerHandle.base(store));
      LeiosClosureDivergence divergence = new LeiosClosureDivergence();
      // EB k is clean; EB k+1 references a transaction spending an output that was never created
      // on this chain — the shape of the magic-164 refusal (a certified closure whose predecessor's
      // outputs never entered bean's UTxO).
      byte[] t1 = spend(GENESIS_TXID, 0, START, FEE);
      byte[] orphan = spend(PHANTOM_TXID, 0, START, FEE);
      EbFoldingBlockSink sink = sink(fold, divergence, List.of(t1), List.of(orphan));

      applyEb(sink, EB_K_ANNOUNCE, EB_K_CERT, EB_K_HASH, 1);
      applyEb(sink, EB_K1_ANNOUNCE, EB_K1_CERT, EB_K1_HASH, 3);

      assertEquals(
          1,
          divergence.count(LeiosClosureDivergence.Kind.DISAGREEMENT),
          "the orphan reference is one recorded disagreement");
      String reported =
          divergence.first(LeiosClosureDivergence.Kind.DISAGREEMENT).orElseThrow().reason();
      assertTrue(
          reported.contains("input not found in UTxO"),
          "the human-readable reason is still there: " + reported);
      assertTrue(
          reported.contains("never=1"),
          "the refusal must say the input was NEVER on bean's chain: " + reported);
      assertTrue(
          reported.contains("spent=0"),
          "…and must say it was not a double-apply: " + reported);
      assertTrue(reported.contains("entry=0/1"), "…and name the failing entry: " + reported);
      assertTrue(
          divergence.statusLine().contains("never=1"),
          "the periodic status line carries it too: " + divergence.statusLine());
    }
  }

  @Test
  void anInputBeanAlreadySpentIsReportedAsSPENT(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      LiveFold fold = new LiveFold(LedgerHandle.base(store));
      LeiosClosureDivergence divergence = new LeiosClosureDivergence();
      // EB k spends G#0. EB k+1 carries a DIFFERENT transaction spending G#0 again — a genuine
      // double-apply, which the work-reuse set cannot collapse (it is not the same transaction).
      byte[] t1 = spend(GENESIS_TXID, 0, START, FEE);
      byte[] rival = spend(GENESIS_TXID, 0, START, FEE + 1);
      EbFoldingBlockSink sink = sink(fold, divergence, List.of(t1), List.of(rival));

      applyEb(sink, EB_K_ANNOUNCE, EB_K_CERT, EB_K_HASH, 1);
      applyEb(sink, EB_K1_ANNOUNCE, EB_K1_CERT, EB_K1_HASH, 3);

      String reported =
          divergence.first(LeiosClosureDivergence.Kind.DISAGREEMENT).orElseThrow().reason();
      assertTrue(
          reported.contains("spent=1"),
          "the refusal must say bean had already spent the input: " + reported);
      assertTrue(reported.contains("never=0"), "…and that it is not a hole: " + reported);
    }
  }

  @Test
  void theWorkReuseSetIsCountedNotOnlyLogged(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      LiveFold fold = new LiveFold(LedgerHandle.base(store));
      LeiosClosureDivergence divergence = new LeiosClosureDivergence();
      byte[] t1 = spend(GENESIS_TXID, 0, START, FEE);
      byte[] t2 = spend(txId(t1), 0, START - FEE, FEE);
      byte[] t3 = spend(txId(t2), 0, START - 2 * FEE, FEE);
      EbFoldingBlockSink sink = sink(fold, divergence, List.of(t1, t2), List.of(t2, t3));

      // Zero is PRINTED, not omitted: "the mitigation has never fired" must be a measurement, not
      // an absence anyone has to grep a multi-gigabyte log for.
      assertTrue(
          divergence.statusLine().contains("reuse-reduced=0 reuse-skipped-refs=0"),
          "an unfired reuse set still reports itself: " + divergence.statusLine());

      applyEb(sink, EB_K_ANNOUNCE, EB_K_CERT, EB_K_HASH, 1);
      applyEb(sink, EB_K1_ANNOUNCE, EB_K1_CERT, EB_K1_HASH, 3);

      assertEquals(1, fold.folds.get(1).size(), "EB k+1 reused T2 (the mechanism still works)");
      assertEquals(1, divergence.reuseReducedClosures(), "one closure was reduced");
      assertEquals(1, divergence.reuseSkippedReferences(), "…by exactly one reference");
      assertTrue(
          divergence.statusLine().contains("reuse-reduced=1 reuse-skipped-refs=1"),
          "and the operator can read it off the status line: " + divergence.statusLine());
    }
  }

  // ---- scaffolding (mirrored from Regression_gateb_reref_across_ebs) ----------

  /** The live UTxO sink's behaviour: the 3-arg fold applies the closure it is handed. */
  private static final class LiveFold implements BlockSink {
    private LedgerHandle live;
    private final NavigableMap<Long, LedgerHandle> beforeBlock = new TreeMap<>();
    final List<List<byte[]>> folds = new ArrayList<>();

    LiveFold(LedgerHandle base) {
      this.live = base;
    }

    LedgerHandle live() {
      return live;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      beforeBlock.put(point.slot(), live);
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      beforeBlock.put(point.slot(), live);
      folds.add(endorserBlockTxBodies);
      LedgerHandleTxApplier applier = new LedgerHandleTxApplier(point.slot());
      LedgerHandle work = live;
      for (byte[] tx : endorserBlockTxBodies) {
        try {
          work = applier.apply(work, tx);
        } catch (RuntimeException refused) {
          // The certificate wins: the fold applies what it can, exactly as production does.
        }
      }
      live = work;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      var above = beforeBlock.tailMap(point.slot(), false);
      if (!above.isEmpty()) {
        live = above.firstEntry().getValue();
        above.clear();
      }
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.empty();
    }
  }

  private static EbFoldingBlockSink sink(
      LiveFold fold, LeiosClosureDivergence divergence, List<byte[]> ebK, List<byte[]> ebK1) {
    EbFoldingBlockSink.ClosureResolver resolver =
        (slot, ebHash) -> {
          if (slot == EB_K_ANNOUNCE) {
            return Optional.of(ebK);
          }
          if (slot == EB_K1_ANNOUNCE) {
            return Optional.of(ebK1);
          }
          return Optional.empty();
        };
    LeiosEbValidatingGate gate =
        new LeiosEbValidatingGate(fold::live, LeiosEbValidatingGate.Mode.MONITOR);
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            fold, resolver, null, 0, EbFoldingBlockSink.ClosureFetcher.NONE, gate);
    sink.setClosureDivergence(divergence);
    return sink;
  }

  private static void applyEb(
      EbFoldingBlockSink sink, long announceSlot, long certSlot, byte[] ebHash, long blockNo) {
    var announcer =
        SyntheticLeiosBlocks.v2Block(
            blockNo,
            announceSlot,
            filled(32, (int) blockNo),
            SyntheticLeiosBlocks.announcement(ebHash, 1082),
            false,
            null,
            List.of());
    sink.applyBlock(new LedgerPoint(announceSlot, announcer.headerHash()), announcer.block());
    var certRb =
        SyntheticLeiosBlocks.v2Block(
            blockNo + 1,
            certSlot,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    sink.applyBlock(new LedgerPoint(certSlot, certRb.headerHash()), certRb.block());
  }

  private static byte[] txId(byte[] standaloneTx) {
    return Blake2b.hash256(
        com.zw3rk.bean.ledger.dijkstra.DijkstraTx.decodeTransaction(standaloneTx).rawBody());
  }

  private static byte[] spend(byte[] inTxId, long ix, long inCoin, long fee) {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    byte[] rawBody = conwayShapedBody(inTxId, ix, addr, inCoin - fee, fee);
    return standaloneTx(rawBody, vkeyWitnessSet(vkey, Blake2b.hash256(rawBody)));
  }

  private static LsmUtxoStore seededBase(Path dir) throws IOException {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    LsmUtxoStore s = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY);
    s.put(GENESIS_TXID, 0, txOut(addr, START), 5);
    s.flush(5);
    return s;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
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

  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }
}
