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
package com.zw3rk.bean.consensus.utxo.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * σ-7 <b>trigger</b> (#156, task&nbsp;#33 §8 row&nbsp;1): {@link SnapshotUtxoLsm#forEachLiveOutput}
 * — the bootstrap iteration the ledger seed drives {@code LedgerState::seedUtxo} from — <b>visits
 * an output twice</b> when that output is live in <em>both</em> the snapshot base and the overlay.
 *
 * <p><b>The two independent passes, with no dedup between them</b> ({@code SnapshotUtxoLsm.java},
 * {@code forEachLiveOutput}):
 *
 * <ol>
 *   <li>the snapshot pass ({@code scanTable} over {@code tables}, or {@code base.forEach} on the
 *       snapshot-less net) visits every base entry, skipping it <b>only</b> when the overlay or the
 *       volatile net holds a {@code Tombstone} for it — an overlay {@code Present} does not
 *       suppress it;
 *   <li>{@code overlay.scanLive} then visits every live overlay entry <b>unconditionally</b>, with
 *       no check against what pass&nbsp;1 already emitted.
 * </ol>
 *
 * An outRef that is {@code Present} in both is therefore emitted twice, and {@code seedUtxo} →
 * {@code IncrementalStake.produce} makes that <b>permanent</b>: {@code byCredential.merge} adds
 * twice while {@code index.put} overwrites, so the matching {@code consume} — driven by {@code
 * index.remove} — can only ever subtract once ({@code Regression_156_sigma7_produce_not_idempotent}
 * pins that half). The credential keeps {@code +coin} in {@code ssTotalActiveStake} for the rest of
 * the run and in every mark frozen from it.
 *
 * <p><b>Why this is the live trigger and not a theoretical one.</b> The state in which an outRef is
 * live in both is a <em>restart onto a newer snapshot</em>: the overlay accumulated {@code Present}
 * entries for outputs created after snapshot A, and snapshot B (taken later) already contains those
 * same outputs in its own tables. {@code OverlayResumePolicy.decide} returns {@code
 * FRESH_FOLD_FROM_SNAPSHOT} whenever the overlay is <b>not ahead</b> of the base, and {@code
 * FullNodeMain}'s handler for that case resets the overlay only when {@code resume.slot() >
 * basePoint.slot()} — so an overlay <em>behind</em> a newer snapshot is neither reset nor deduped.
 * {@link #restartOntoANewerSnapshotDoubleCountsEveryOverlayOutputTheNewTablesAlsoHold} reproduces
 * exactly that sequence.
 *
 * <p><b>What this explains, and what it does not.</b> It reproduces σ-7's whole signature: the
 * error is present at the very first self-frozen mark, it is permanent, it is constant across later
 * marks while the pools' own totals move, and it is <em>partial per credential</em> (only the
 * outputs the overlay happened to hold are doubled) — the 1.935–1.969 ratio band {@code
 * lode/research/consensus/sigma7-certified-measurement.md} §4 measured, which a wholesale
 * double-seed could not produce. It is also invisible to §5's seed measurement and to §12's fold
 * replay, <b>both of which seed over a freshly created, empty overlay</b>. It does not by itself
 * establish the lovelace magnitude on node-1: that needs node-1's own overlay bytes, which the
 * evidence set does not carry.
 *
 * <p><b>Scope — this asserts today's behaviour.</b> The fix (dedup the overlay pass against the
 * base pass, and/or make {@code produce} idempotent by ref, and/or reset an overlay that is behind
 * the base) is consensus-critical and owner-gated, so these tests pin the defect and must be
 * inverted by whoever lands it.
 */
final class Regression_156_sigma7_seed_double_visits_overlay_over_base {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final int TESTNET = 0;

  /** The staking credential every doubled output in these tests pays to. */
  private static final byte[] STAKE_HASH = hash28((byte) 0xBE);

  private static final long COIN = 4_618_524_812_947L;

  // ---------------------------------------------------------------------------------------------

  @Test
  @DisplayName("(+) control: an overlay disjoint from the base seeds each output exactly once")
  void anOverlayDisjointFromTheBaseSeedsEachOutputExactlyOnce(@TempDir Path dir) throws Exception {
    byte[] baseTxId = txId(0xA1);
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(new RawUtxoStore.Entry(baseTxId, 0, txOut(stakeAddress(0x11), COIN)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      // An overlay output the base does NOT hold — the ordinary "overlay is ahead" state.
      byte[] overlayTxId = txId(0xB2);
      overlay.put(overlayTxId, 0, txOut(stakeAddress(0x22), 7L), 100L);

      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, TESTNET, base, overlay, new LedgerPoint(0, new byte[32]), 2160, null);
      Map<Transaction.Input, Integer> visits = visitCounts(utxo);

      assertEquals(2, visits.size(), "both outputs enumerated");
      assertEquals(1, visits.get(new Transaction.Input(baseTxId, 0)), "base output visited once");
      assertEquals(
          1, visits.get(new Transaction.Input(overlayTxId, 0)), "overlay output visited once");

      LedgerState ls = new LedgerState();
      utxo.forEachLiveOutput(ls::seedUtxo);
      // Both outputs stake for the same credential, so the exact seed is their sum — not double
      // either one. This is the assertion the (−) case below breaks.
      assertEquals(COIN + 7L, ls.utxoStakeOf(cred(STAKE_HASH)), "the seeded stake is exact");
    }
  }

  @Test
  @DisplayName("(−) defect: an outRef live in BOTH base and overlay is seeded twice, permanently")
  void anOutputLiveInBothBaseAndOverlayIsSeededTwice(@TempDir Path dir) throws Exception {
    byte[] shared = txId(0xC3);
    byte[] value = txOut(stakeAddress(0x33), COIN);
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"), List.of(new RawUtxoStore.Entry(shared, 0, value)).iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      // The same outRef, Present in the overlay as well — not a tombstone, so pass 1 keeps it.
      overlay.put(shared, 0, value, 100L);

      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, TESTNET, base, overlay, new LedgerPoint(0, new byte[32]), 2160, null);
      Map<Transaction.Input, Integer> visits = visitCounts(utxo);

      assertEquals(
          2,
          visits.get(new Transaction.Input(shared, 0)),
          "DOUBLE VISIT: the snapshot pass and the overlay pass both emit the same outRef —"
              + " forEachLiveOutput has no dedup between them");

      // Straight into the production seed: the credential now carries twice its true stake.
      LedgerState ls = new LedgerState();
      utxo.forEachLiveOutput(ls::seedUtxo);
      Credential c = cred(STAKE_HASH);
      assertEquals(
          2 * COIN, ls.utxoStakeOf(c), "the seeded incremental stake double-counts the output");

      // …and it is PERMANENT: spending the output subtracts once, because the index holds one
      // entry.
      ls.applyTransaction(
          new Transaction(txId(0xD4), List.of(new Transaction.Input(shared, 0)), List.of(), 0L));
      assertEquals(
          COIN,
          ls.utxoStakeOf(c),
          "PERMANENT RESIDUE: consume can only undo the single index entry, so the credential keeps"
              + " +coin in ssTotalActiveStake for the rest of the run");
      assertNotEquals(0L, ls.utxoStakeOf(c), "the credential never returns to zero");
    }
  }

  @Test
  @DisplayName("(−) reachable: restarting onto a NEWER snapshot double-counts the stale overlay")
  void restartOntoANewerSnapshotDoubleCountsEveryOverlayOutputTheNewTablesAlsoHold(
      @TempDir Path dir) throws Exception {
    Path overlayDir = dir.resolve("overlay");
    Path pointFile = dir.resolve("overlay-point");
    byte[] fundingTxId = txId(0xE5);
    byte[] createdTxId;
    byte[] createdValue = txOut(stakeAddress(0x44), COIN);

    // --- run 1: bootstrapped on snapshot A. A block spends the funding output and creates a
    // stake-bearing one; the overlay records the new output as Present and persists.
    try (RawUtxoStore snapshotA =
            RawUtxoStore.build(
                dir.resolve("baseA"),
                List.of(
                        new RawUtxoStore.Entry(
                            fundingTxId, 0, txOut(enterpriseAddress(0x55), COIN)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(overlayDir, BPK)) {
      ConwayBlockBody block = spendAndCreate(fundingTxId, createdValue);
      createdTxId = ConwayTx.txId(block.transactions().get(0).bodyBytes());
      SnapshotUtxoLsm run1 =
          new SnapshotUtxoLsm(
              null,
              TESTNET,
              snapshotA,
              overlay,
              new LedgerPoint(50, new byte[32]),
              2160,
              pointFile);
      run1.apply(new LedgerPoint(100, txId(7)), block);
      run1.persist();
      assertEquals(
          100, run1.resumePoint().slot(), "the overlay checkpointed at the block it folded");
    }

    // --- run 2: restarted on snapshot B, taken LATER than the block above — so B's own tables
    // already contain the very output the overlay holds. B's point (200) is AHEAD of the overlay's
    // (100), which is precisely the state OverlayResumePolicy calls "not ahead": no reset fires.
    try (RawUtxoStore snapshotB =
            RawUtxoStore.build(
                dir.resolve("baseB"),
                List.of(new RawUtxoStore.Entry(createdTxId, 0, createdValue)).iterator());
        LsmUtxoStore reopened = LsmUtxoStore.open(overlayDir, BPK)) {
      SnapshotUtxoLsm run2 =
          new SnapshotUtxoLsm(
              null,
              TESTNET,
              snapshotB,
              reopened,
              new LedgerPoint(200, new byte[32]),
              2160,
              pointFile);

      Map<Transaction.Input, Integer> visits = visitCounts(run2);
      assertEquals(
          2,
          visits.get(new Transaction.Input(createdTxId, 0)),
          "the output created before snapshot B is emitted once by B's tables and once by the stale"
              + " overlay — the σ-7 trigger");

      LedgerState ls = new LedgerState();
      run2.forEachLiveOutput(ls::seedUtxo); // SnapshotLedgerStateFactory.build's seed line
      assertEquals(
          2 * COIN,
          ls.utxoStakeOf(cred(STAKE_HASH)),
          "the ledger seed — the line §5 measured as bit-exact over a FRESH overlay — double-counts"
              + " every overlay output the newer snapshot also holds");
    }
  }

  // --- helpers ----------------------------------------------------------------------------------

  /** How many times {@code forEachLiveOutput} emits each outRef. */
  private static Map<Transaction.Input, Integer> visitCounts(SnapshotUtxoLsm utxo) {
    Map<Transaction.Input, Integer> visits = new HashMap<>();
    List<Transaction.Input> order = new ArrayList<>();
    utxo.forEachLiveOutput(
        (in, addr, coin) -> {
          order.add(in);
          visits.merge(in, 1, Integer::sum);
        });
    assertEquals(order.size(), visits.values().stream().mapToInt(Integer::intValue).sum());
    return visits;
  }

  private static Credential cred(byte[] hash) {
    return new Credential(false, hash);
  }

  private static byte[] hash28(byte fill) {
    byte[] h = new byte[28];
    Arrays.fill(h, fill);
    return h;
  }

  private static byte[] txId(int seed) {
    byte[] id = new byte[32];
    id[0] = (byte) (seed >>> 8);
    id[31] = (byte) seed;
    return id;
  }

  /** A stake-bearing base address (testnet, key payment + key stake) on {@link #STAKE_HASH}. */
  private static byte[] stakeAddress(int paymentFill) {
    byte[] a = new byte[57];
    a[0] = 0x00; // base address, key payment + key stake, testnet
    System.arraycopy(hash28((byte) paymentFill), 0, a, 1, 28);
    System.arraycopy(STAKE_HASH, 0, a, 29, 28);
    return a;
  }

  /** An enterprise address — carries no staking credential, so it contributes no stake. */
  private static byte[] enterpriseAddress(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  /** A Conway ada-only TxOut {@code {0: address, 1: coin}}. */
  private static byte[] txOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  /** One valid transaction spending {@code (spendTxId, 0)} and creating {@code newTxOut}. */
  private static ConwayBlockBody spendAndCreate(byte[] spendTxId, byte[] newTxOut) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(spendTxId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(newTxOut)
            .toByteArray();
    Transaction tx =
        new Transaction(new byte[0], List.of(new Transaction.Input(spendTxId, 0)), List.of(), 0);
    return new ConwayBlockBody(
        List.of(new ConwayBlockBody.BlockTransaction(tx, body, null, null, null, true)));
  }
}
