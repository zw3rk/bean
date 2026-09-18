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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.leios.LeiosEbValidatingGate;
import com.zw3rk.bean.node.localclient.LedgerHandleTxApplier;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.testkit.DijkstraSubTxWire;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>L-GB</b> — Gate B's speculative apply must fold a Dijkstra {@code sub_transactions} hierarchy
 * <b>level by level</b>, exactly as the live UTxO fold does, because that is what it VALIDATES.
 *
 * <p>{@code LedgerHandleTxApplier} validated through {@code DijkstraLedgerValidator}, which judges
 * the whole hierarchy, and then extended the handle with {@code UtxoBlockDiff.ofValidTx} over the
 * <em>parent body alone</em>. The live fold has always used {@code UtxoBlockDiff.applyLevels},
 * which tombstones every level's inputs and files every level's outputs under <b>that level's</b>
 * own id ({@code Rules/SubUtxo.hs:268} → {@code txouts}). Decide and apply therefore disagreed, and
 * a certified EB closure carrying two Dijkstra transactions made the disagreement observable in
 * both directions:
 *
 * <ul>
 *   <li><b>(−) accept-what-the-network-rejects</b> — tx1's sub level spends {@code A}; the handle
 *       still showed {@code A} unspent, so tx2 re-spending {@code A} at the parent level passed and
 *       Gate B voted/measured FOLD on a double-spend;
 *   <li><b>(−) false-reject</b> — tx1's sub level's outputs were never created, so tx2 spending one
 *       of them was {@code BadInputsUTxO} and Gate B measured a divergence against a valid chain.
 * </ul>
 *
 * <p>Under MONITOR (the shipped default) the certificate folds regardless, so both are wrong
 * <em>measurement</em> and a wrong vote; under the owner-gated ENFORCE flip they are a park bypass
 * and a false park.
 *
 * <p><b>Teeth:</b> put {@code UtxoBlockDiff.ofValidTx(decoded.body().txId(),
 * decoded.body().inputs(), ConwayTx.rawOutputs(decoded.rawBody()))} back into {@code
 * LedgerHandleTxApplier.apply} and {@link #subLevelSpendIsVisibleToTheNextClosureEntry}, {@link
 * #subLevelOutputIsSpendableByTheNextClosureEntry} and {@link #applyTombstonesAndCreatesEveryLevel}
 * all fail.
 */
final class Regression_lgb_gateb_hierarchy_apply_uses_levels {

  private static final byte[] SEED = filled(32, 0x42);
  private static final long EB_SLOT = 81_117;
  private static final byte[] EB_HASH = filled(32, 0x0E);

  /** {@code A} — spent by tx1's SUB level. */
  private static final byte[] INPUT_A = filled(32, 0xAA);

  /** {@code B} — spent by tx1's PARENT level. */
  private static final byte[] INPUT_B = filled(32, 0xBB);

  // ---- (−) a later closure entry must not re-spend an input a SUB level already spent ----

  @Test
  void subLevelSpendIsVisibleToTheNextClosureEntry(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);

      EbFoldingBlockSink.Verdict v =
          gate.validate(EB_SLOT, EB_HASH, List.of(hierarchyTx(), respendOfA()));

      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          v.decision(),
          "a closure entry re-spending an input the previous entry's SUB level spent is a"
              + " double-spend the network rejects; Gate B must not call it FOLD");
    }
  }

  // ---- (+) a later closure entry spending a SUB level's output must be accepted ----

  @Test
  void subLevelOutputIsSpendableByTheNextClosureEntry(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);

      EbFoldingBlockSink.Verdict v =
          gate.validate(EB_SLOT, EB_HASH, List.of(hierarchyTx(), spendOfSubOutput()));

      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.FOLD,
          v.decision(),
          "a sub level's output exists on-chain under the SUB body's own id, so the next closure"
              + " entry may spend it — refusing it is a false-reject of a valid chain");
    }
  }

  // ---- (+) the control: the hierarchy on its own was, and stays, a FOLD ----

  @Test
  void theHierarchyAloneStillFolds(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);

      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.FOLD,
          gate.validate(EB_SLOT, EB_HASH, List.of(hierarchyTx())).decision(),
          "the level-wise apply must not cost a well-formed hierarchy its FOLD");
    }
  }

  // ---- the mechanism, read straight off the handle ----

  @Test
  void applyTombstonesAndCreatesEveryLevel(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = seededBase(dir)) {
      LedgerHandle applied =
          new LedgerHandleTxApplier(EB_SLOT).apply(LedgerHandle.base(store), hierarchyTx());

      assertInstanceOf(
          UtxoLookup.Tombstone.class,
          applied.lookup(INPUT_A, 0),
          "the SUB level's input must be spent on the speculative handle");
      assertInstanceOf(
          UtxoLookup.Tombstone.class,
          applied.lookup(INPUT_B, 0),
          "the PARENT level's input must be spent on the speculative handle");
      assertInstanceOf(
          UtxoLookup.Present.class,
          applied.lookup(subTxId(), 0),
          "the SUB level's output must exist under the SUB body's own id, never the parent's");
      assertInstanceOf(
          UtxoLookup.Present.class,
          applied.lookup(parentTxId(), 0),
          "the PARENT level's output must exist under the parent's id");
    }
  }

  // ---- wire builders (DijkstraSubTxWire shapes + this module's signing) ----

  /**
   * The Dijkstra hierarchy: the parent spends {@code B} and the single sub level spends {@code A}.
   * Aggregate conservation — {@code 2_000_000 + 2_000_000 in == 1_800_000 + 2_000_000 out +
   * 200_000 fee} — holds, and only the parent is fee-bearing.
   */
  private static byte[] hierarchyTx() {
    byte[] rawBody = parentBody();
    return DijkstraSubTxWire.tx3(rawBody, vkeyWitnessSet(Blake2b.hash256(rawBody)));
  }

  private static byte[] parentBody() {
    return DijkstraSubTxWire.bodyWithSubTransactions(
        INPUT_B, 0, address(), 1_800_000, 200_000, List.of(signedSubTransaction()));
  }

  private static byte[] signedSubTransaction() {
    byte[] rawSubBody = subBody();
    return DijkstraSubTxWire.tx3(rawSubBody, vkeyWitnessSet(Blake2b.hash256(rawSubBody)));
  }

  private static byte[] subBody() {
    return DijkstraSubTxWire.subTransactionBody(INPUT_A, 0, address(), 2_000_000);
  }

  private static byte[] subTxId() {
    return Blake2b.hash256(subBody());
  }

  private static byte[] parentTxId() {
    return Blake2b.hash256(parentBody());
  }

  /** A second closure entry spending {@code A} — the input tx1's SUB level already spent. */
  private static byte[] respendOfA() {
    return standaloneSpend(INPUT_A, 0);
  }

  /** A second closure entry spending the output tx1's SUB level created. */
  private static byte[] spendOfSubOutput() {
    return standaloneSpend(subTxId(), 0);
  }

  private static byte[] standaloneSpend(byte[] inputTxId, long index) {
    byte[] rawBody =
        DijkstraSubTxWire.body(
            Map.of(
                0, DijkstraSubTxWire.inputSet(inputTxId, index),
                1, DijkstraSubTxWire.outputs(DijkstraSubTxWire.txOut(address(), 1_900_000)),
                2, new CborWriter().writeUInt(100_000).toByteArray()));
    return DijkstraSubTxWire.tx3(rawBody, vkeyWitnessSet(Blake2b.hash256(rawBody)));
  }

  private static byte[] vkeyWitnessSet(byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(Ed25519.derivePublicKey(SEED))
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  /** A key-locked enterprise address, so every level genuinely needs its own vkey witness. */
  private static byte[] address() {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(Ed25519.derivePublicKey(SEED)), 0, addr, 1, 28);
    return addr;
  }

  /** {@code A} and {@code B}, each 2 ada, settled — the base the EB builds on. */
  private static LsmUtxoStore seededBase(Path dir) throws IOException {
    LsmUtxoStore store = LsmUtxoStore.create(dir, BloomFilter.DEFAULT_BITS_PER_KEY);
    store.put(INPUT_A, 0, DijkstraSubTxWire.txOut(address(), 2_000_000), 5);
    store.put(INPUT_B, 0, DijkstraSubTxWire.txOut(address(), 2_000_000), 5);
    store.flush(5);
    return store;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
