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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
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
 * <b>P2a — Leios work reuse across consecutive certified EBs</b> ({@code
 * lode/plan/leios-fork-recovery.md}; evidence {@code lode/research/leios/eb-park-cascade.md}
 * §"Why Gate B rejected").
 *
 * <p>Linear Leios has a ~30-slot announce→certify gap, so consecutive EBs are built from
 * overlapping mempools and a <b>re-reference is the expected case</b> — that is why the protocol
 * carries a reuse set {@code S} ({@code LeiosEbApplicator#applyEb}, {@code LeiosSeenTxSet},
 * CIP-0164 §9). bean's live paths had none:
 *
 * <ul>
 *   <li><b>Gate B</b> ({@code LeiosEbValidatingGate.computeVerdict}) re-applied every closure entry.
 *       When EB k+1 re-references a tx {@code T} that EB k already folded, {@code T}'s input is a
 *       tombstone, so the gate raised {@code input not found in UTxO: <predecessor>#0} — the
 *       observed string, index {@code #0}, 402/402 times — and PARKed a perfectly good CertRB. That
 *       is the fork factory.
 *   <li>the <b>fold</b> ({@code UtxoBlockDiff.applyEndorserTx}) re-applied it too, writing
 *       {@code Present} for {@code T}'s outputs over an older {@code Tombstone} and
 *       <b>resurrecting an already-spent output</b>.
 * </ul>
 *
 * <p>Synthetic ground truth (no oracle): a chain of spends whose expected
 * UTxO is known by construction — settled {@code G#0}; {@code T1: G#0→T1#0}; {@code T2: T1#0→T2#0};
 * {@code T3: T2#0→T3#0} — driven through the <b>production</b> {@link EbFoldingBlockSink} + {@link
 * LeiosEbValidatingGate} over a real {@link LedgerHandle}. No oracle.
 */
final class Regression_gateb_reref_across_ebs {

  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] GENESIS_TXID = filled(32, 0xAB);
  private static final long START = 1_170_000;
  private static final long FEE = 170_000;

  private static final long EB_K_ANNOUNCE = 100;
  private static final long EB_K_CERT = 111;
  private static final long EB_K1_ANNOUNCE = 130;
  private static final long EB_K1_CERT = 141;

  private static final byte[] EB_K_HASH = filled(32, 0x0E);
  private static final byte[] EB_K1_HASH = filled(32, 0x1E);

  /**
   * A delegate that behaves like the live UTxO sink: the 3-arg fold <b>applies</b> the closure it is
   * handed to the live handle (so the gate's next base is the real post-fold state), and a rollback
   * restores the handle captured before the rolled-back block. Records every fold.
   */
  private static final class LiveFold implements BlockSink {
    private LedgerHandle live;
    private final NavigableMap<Long, LedgerHandle> beforeBlock = new TreeMap<>();
    final List<List<byte[]>> folds = new ArrayList<>();
    int bodyOnly;

    LiveFold(LedgerHandle base) {
      this.live = base;
    }

    LedgerHandle live() {
      return live;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      beforeBlock.put(point.slot(), live);
      bodyOnly++;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      beforeBlock.put(point.slot(), live);
      folds.add(endorserBlockTxBodies);
      LedgerHandleTxApplier applier = new LedgerHandleTxApplier(point.slot());
      LedgerHandle work = live;
      for (byte[] tx : endorserBlockTxBodies) {
        work = applier.apply(work, tx);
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

  // ---- the tests -------------------------------------------------------------

  @Test
  void aReReferencedTxIsAppliedOnceAcrossTwoCertifiedEbs(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      byte[] t1 = spend(GENESIS_TXID, 0, START, FEE);
      byte[] t2 = spend(txId(t1), 0, START - FEE, FEE);
      byte[] t3 = spend(txId(t2), 0, START - 2 * FEE, FEE);

      LiveFold fold = new LiveFold(LedgerHandle.base(store));
      EbFoldingBlockSink sink = sink(fold, List.of(t1, t2), List.of(t2, t3));

      applyEbK(sink);
      applyEbK1(sink);

      assertEquals(2, fold.folds.size(), "both certified EBs fold — neither is refused");
      assertEquals(2, fold.folds.get(0).size(), "EB k folds [T1, T2]");
      assertEquals(
          1,
          fold.folds.get(1).size(),
          "EB k+1 folds only [T3] — T2 was already applied by EB k (CIP-0164 reuse)");
      assertTrue(
          Arrays.equals(t3, fold.folds.get(1).get(0)), "the un-reused reference is exactly T3");
      assertEquals(2, fold.bodyOnly, "only the two announcing RBs apply body-only");

      LedgerHandle end = fold.live();
      assertTrue(present(end, txId(t3), 0), "T3#0 is the only live output");
      assertFalse(present(end, GENESIS_TXID, 0), "G#0 spent");
      assertFalse(present(end, txId(t1), 0), "T1#0 spent");
      assertFalse(present(end, txId(t2), 0), "T2#0 spent");
    }
  }

  @Test
  void aReReferencedTxIsNotResurrectedWhenItsOutputWasAlreadySpent(@TempDir Path dir)
      throws Exception {
    // The fold-side twin of the defect: EB k applies T1; a later EB applies T2, spending T1#0;
    // EB k+2 re-references T1 alone. Without reuse the sink hands T1 to the fold again, which
    // writes Present for T1#0 into a newer layer and RESURRECTS an already-spent output.
    try (LsmUtxoStore store = seededBase(dir)) {
      byte[] t1 = spend(GENESIS_TXID, 0, START, FEE);
      byte[] t2 = spend(txId(t1), 0, START - FEE, FEE);

      LiveFold fold = new LiveFold(LedgerHandle.base(store));
      EbFoldingBlockSink sink = sink(fold, List.of(t1), List.of(t2));
      applyEbK(sink);
      applyEbK1(sink);
      assertFalse(present(fold.live(), txId(t1), 0), "T1#0 was spent by T2");

      // A third certified EB re-references T1 alone (still in some producer's mempool view).
      // The same sink instance holds the reuse state, so it must remember that T1 was folded:
      // the CertRB still FOLDS (it is not a divergence — it is a full reuse), with nothing new.
      applyEb(sink, 160, 171, filled(32, 0x2E), 5);

      assertEquals(3, fold.folds.size(), "the re-referencing CertRB still folds — it is not a park");
      assertTrue(
          fold.folds.get(2).isEmpty(),
          "every reference was already applied, so the fold carries no transaction");
      assertEquals(3, fold.bodyOnly, "only the three announcing RBs applied body-only");
      assertFalse(present(fold.live(), txId(t1), 0), "T1#0 must NOT be resurrected");
      assertTrue(present(fold.live(), txId(t2), 0), "T2#0 stays the live output");
    }
  }

  @Test
  void theSeenStateUnwindsWithItsFork(@TempDir Path dir) throws Exception {
    // A global (non-fork-local) set would poison the winning fork: after rolling EB k's CertRB
    // away, EB k+1 must once again apply BOTH T2 and T3 — T2's fold was undone with the fork.
    try (LsmUtxoStore store = seededBase(dir)) {
      byte[] t1 = spend(GENESIS_TXID, 0, START, FEE);
      byte[] t2 = spend(txId(t1), 0, START - FEE, FEE);
      byte[] t3 = spend(txId(t2), 0, START - 2 * FEE, FEE);

      LiveFold fold = new LiveFold(LedgerHandle.base(store));
      EbFoldingBlockSink sink = sink(fold, List.of(t1, t2), List.of(t2, t3));

      applyEbK(sink);
      applyEbK1(sink);
      assertEquals(1, fold.folds.get(1).size(), "EB k+1 reused T2 on the first branch");

      // Roll back to just below EB k+1's CertRB and re-present it: T2 is still folded (EB k
      // survives the rollback), so the reuse still holds.
      sink.rollbackTo(new LedgerPoint(EB_K1_ANNOUNCE, new byte[32]));
      applyCert(sink, EB_K1_ANNOUNCE, EB_K1_CERT, EB_K1_HASH);
      assertEquals(3, fold.folds.size());
      assertEquals(1, fold.folds.get(2).size(), "a re-presented EB k+1 still reuses T2");

      // Now roll back BELOW EB k's CertRB: its fold is undone, so T1 and T2 are no longer applied
      // anywhere. Re-presenting EB k must apply BOTH again — a global seen-set would report them
      // as already applied and fold NOTHING, silently losing them from the winning fork.
      sink.rollbackTo(new LedgerPoint(EB_K_ANNOUNCE, new byte[32]));
      applyCert(sink, EB_K_ANNOUNCE, EB_K_CERT, EB_K_HASH);
      assertEquals(4, fold.folds.size());
      assertEquals(
          2,
          fold.folds.get(3).size(),
          "after the rollback undid EB k, EB k must apply T1 AND T2 again — the seen state is"
              + " fork-local, not global");

      // …and the re-established chain still reuses T2 for EB k+1.
      applyCert(sink, EB_K1_ANNOUNCE, EB_K1_CERT, EB_K1_HASH);
      assertEquals(5, fold.folds.size());
      assertEquals(1, fold.folds.get(4).size(), "EB k+1 reuses T2 again on the re-applied branch");
      assertTrue(present(fold.live(), txId(t3), 0), "the end state is the same T3#0-only UTxO");
      assertFalse(present(fold.live(), txId(t2), 0), "T2#0 spent");
    }
  }

  // ---- scaffolding -----------------------------------------------------------

  /** The production decorator: two EBs announced at their own slots, Gate B in MONITOR. */
  private static EbFoldingBlockSink sink(LiveFold fold, List<byte[]> ebK, List<byte[]> ebK1) {
    EbFoldingBlockSink.ClosureResolver resolver =
        (slot, ebHash) -> {
          if (slot == EB_K_ANNOUNCE) {
            return Optional.of(ebK);
          }
          if (slot == EB_K1_ANNOUNCE) {
            return Optional.of(ebK1);
          }
          if (slot == 160) {
            return Optional.of(ebK); // the re-reference case reuses EB k's closure
          }
          return Optional.empty();
        };
    LeiosEbValidatingGate gate =
        new LeiosEbValidatingGate(fold::live, LeiosEbValidatingGate.Mode.MONITOR);
    return new EbFoldingBlockSink(
        fold, resolver, null, 0, EbFoldingBlockSink.ClosureFetcher.NONE, gate);
  }

  private static void applyEbK(EbFoldingBlockSink sink) {
    applyEb(sink, EB_K_ANNOUNCE, EB_K_CERT, EB_K_HASH, 1);
  }

  private static void applyEbK1(EbFoldingBlockSink sink) {
    applyEb(sink, EB_K1_ANNOUNCE, EB_K1_CERT, EB_K1_HASH, 3);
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

  /** Re-present only the CertRB for an already-registered announcer (a reorg re-delivery). */
  private static void applyCert(
      EbFoldingBlockSink sink, long announceSlot, long certSlot, byte[] ebHash) {
    var announcer =
        SyntheticLeiosBlocks.v2Block(
            announceSlot == EB_K_ANNOUNCE ? 1 : 3,
            announceSlot,
            filled(32, announceSlot == EB_K_ANNOUNCE ? 1 : 3),
            SyntheticLeiosBlocks.announcement(ebHash, 1082),
            false,
            null,
            List.of());
    sink.applyBlock(new LedgerPoint(announceSlot, announcer.headerHash()), announcer.block());
    var certRb =
        SyntheticLeiosBlocks.v2Block(
            (announceSlot == EB_K_ANNOUNCE ? 1 : 3) + 1,
            certSlot,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    sink.applyBlock(new LedgerPoint(certSlot, certRb.headerHash()), certRb.block());
  }

  private static boolean present(LedgerHandle h, byte[] txId, long ix) {
    return h.get(txId, ix).isPresent();
  }

  private static byte[] txId(byte[] standaloneTx) {
    return Blake2b.hash256(rawBodyOf(standaloneTx));
  }

  /** The raw body bytes of a 3-element standalone tx — the txid preimage. */
  private static byte[] rawBodyOf(byte[] standaloneTx) {
    return com.zw3rk.bean.ledger.dijkstra.DijkstraTx.decodeTransaction(standaloneTx).rawBody();
  }

  /** A tx spending {@code (inTxId, ix)} of {@code inCoin} back to SEED's own address, minus fee. */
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

  // ---- wire builders (mirrored from Regression_leios_authoritative_eb_rejects_invalid_tx) ----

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
