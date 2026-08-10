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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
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
import java.nio.file.Files;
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
 * Regression for the σ-7 trigger (#156, task&nbsp;#33 §8 row&nbsp;1) in {@link
 * SnapshotUtxoLsm#forEachLiveOutput}, the bootstrap iteration that drives {@code
 * LedgerState::seedUtxo}.
 *
 * <p><b>Original root cause.</b> The method used independent base and overlay passes. A base output
 * was suppressed only by an overlay or volatile {@code Tombstone}; an overlay {@code Present} did
 * not suppress it. The later overlay pass then emitted that same outRef again. An outRef live in
 * both layers was therefore emitted twice.
 *
 * <p>The duplicate emission inflated startup-seeded incremental stake and {@code
 * ssTotalActiveStake}: {@code byCredential.merge} added twice while {@code index.put} overwrote, so
 * a later spend could subtract only one value. The affected credential kept a permanent {@code
 * +coin} residue. This was incident 156's σ-7 failure mechanism; {@code
 * Regression_156_sigma7_produce_not_idempotent} pins the non-idempotent consumer half.
 *
 * <p><b>Why the trigger was reachable.</b> The overlay accumulated {@code Present} entries for
 * outputs created after snapshot A. Snapshot B, taken later, already contained the same outputs in
 * its tables. The old resume path could retain that stale overlay. {@link
 * #restartOntoANewerSnapshotMergesEverySharedOutputOnce} preserves the incident sequence.
 *
 * <p><b>Corrected precedence.</b> Enumeration now uses one logical merge with {@code net > overlay
 * > base}. A {@code Present} or {@code Tombstone} in a newer layer suppresses every older layer;
 * only a newest {@code Present} is emitted. These tests keep the incident history and pin all
 * three production merge passes, including tombstone non-resurrection.
 */
final class Regression_156_sigma7_seed_double_visits_overlay_over_base {

  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final int TESTNET = 0;

  /** The staking credential every doubled output in these tests pays to. */
  private static final byte[] STAKE_HASH = hash28((byte) 0xBE);

  private static final long COIN = 4_618_524_812_947L;
  private static final byte[] MEMPACK_BASE =
      java.util.HexFormat.of()
          .parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");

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
  @DisplayName("(+) an outRef live in BOTH base and overlay is visited once")
  void anOutputLiveInBothBaseAndOverlayIsVisitedOnce(@TempDir Path dir) throws Exception {
    OverlapResult result = overlapResult(dir);

    assertEquals(1, result.visits(), "overlay precedence emits the shared outRef exactly once");
  }

  @Test
  @DisplayName("(+) an outRef live in BOTH base and overlay seeds its exact coin")
  void anOutputLiveInBothBaseAndOverlaySeedsItsExactCoin(@TempDir Path dir) throws Exception {
    OverlapResult result = overlapResult(dir);

    assertEquals(COIN, result.seededStake(), "the seeded incremental stake counts the output once");
  }

  @Test
  @DisplayName("(+) spending a once-seeded overlap leaves zero stake residue")
  void spendingAnOutputLiveInBothBaseAndOverlayLeavesZeroResidue(@TempDir Path dir)
      throws Exception {
    OverlapResult result = overlapResult(dir);

    assertEquals(
        0L,
        result.residue(),
        "the later spend removes the single seeded value and derived stake returns to zero");
    assertNotEquals(COIN, result.residue(), "no permanent +coin residue remains");
  }

  private static OverlapResult overlapResult(Path dir) throws Exception {
    byte[] shared = txId(0xC3);
    byte[] value = txOut(stakeAddress(0x33), COIN);
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"), List.of(new RawUtxoStore.Entry(shared, 0, value)).iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      // The same outRef is Present in the overlay and must suppress the older base value.
      overlay.put(shared, 0, value, 100L);

      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, TESTNET, base, overlay, new LedgerPoint(0, new byte[32]), 2160, null);
      Map<Transaction.Input, Integer> visits = visitCounts(utxo);
      LedgerState ls = new LedgerState();
      utxo.forEachLiveOutput(ls::seedUtxo);
      Credential c = cred(STAKE_HASH);
      long seededStake = ls.utxoStakeOf(c);
      ls.applyTransaction(
          new Transaction(txId(0xD4), List.of(new Transaction.Input(shared, 0)), List.of(), 0L));
      return new OverlapResult(
          visits.get(new Transaction.Input(shared, 0)), seededStake, ls.utxoStakeOf(c));
    }
  }

  private record OverlapResult(int visits, long seededStake, long residue) {}

  @Test
  @DisplayName("(+) restarting onto a NEWER snapshot merges the stale overlay once")
  void restartOntoANewerSnapshotMergesEverySharedOutputOnce(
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
                List.of(
                        new RawUtxoStore.Entry(createdTxId, 0, createdValue),
                        new RawUtxoStore.Entry(
                            txId(0xF6), 0, txOut(stakeAddress(0x45), COIN)))
                    .iterator());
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
          1,
          visits.get(new Transaction.Input(createdTxId, 0)),
          "the newer snapshot and stale overlay merge with overlay precedence");

      LedgerState ls = new LedgerState();
      run2.forEachLiveOutput(ls::seedUtxo); // SnapshotLedgerStateFactory.build's seed line
      assertEquals(
          2 * COIN,
          ls.utxoStakeOf(cred(STAKE_HASH)),
          "the shared output plus one disjoint control output seed exactly once each");
    }
  }

  @Test
  void snapshotPresentAndOverlayTombstoneEmitsNothing(@TempDir Path dir) throws Exception {
    byte[] shared = txId(0x71);
    Path tables = writeTable(dir.resolve("tables"), shared, 0, MEMPACK_BASE);
    try (RawUtxoStore base =
            RawUtxoStore.build(dir.resolve("base"), List.<RawUtxoStore.Entry>of().iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      overlay.delete(shared, 0, 100L);
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              tables, TESTNET, base, overlay, new LedgerPoint(0, new byte[32]), 2160, null);

      assertEquals(0, visitCounts(utxo).size(), "an overlay tombstone suppresses snapshot state");
    }
  }

  @Test
  void basePresentAndOverlayTombstoneEmitsNothing(@TempDir Path dir) throws Exception {
    byte[] shared = txId(0x72);
    try (RawUtxoStore base =
            RawUtxoStore.build(
                dir.resolve("base"),
                List.of(
                        new RawUtxoStore.Entry(
                            shared, 0, txOut(stakeAddress(0x72), COIN)))
                    .iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      overlay.delete(shared, 0, 100L);
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              null, TESTNET, base, overlay, new LedgerPoint(0, new byte[32]), 2160, null);

      assertEquals(0, visitCounts(utxo).size(), "an overlay tombstone suppresses raw base state");
    }
  }

  @Test
  void netTombstoneSuppressesSnapshotAndOverlayPresent(@TempDir Path dir) throws Exception {
    byte[] shared = txId(0x73);
    Path tables = writeTable(dir.resolve("tables"), shared, 0, MEMPACK_BASE);
    try (RawUtxoStore base =
            RawUtxoStore.build(dir.resolve("base"), List.<RawUtxoStore.Entry>of().iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      overlay.put(shared, 0, txOut(stakeAddress(0x73), COIN), 100L);
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              tables, TESTNET, base, overlay, new LedgerPoint(0, new byte[32]), 2160, null);
      utxo.apply(new LedgerPoint(101, txId(0x74)), spendOnly(shared));

      assertEquals(0, visitCounts(utxo).size(), "a net tombstone suppresses all older presents");
    }
  }

  @Test
  void netPresentWinsSnapshotAndOverlayWithItsExactAddressAndCoin(@TempDir Path dir)
      throws Exception {
    byte[] netAddress = stakeAddress(0x77);
    long netCoin = COIN + 99;
    byte[] netValue = txOut(netAddress, netCoin);
    ConwayBlockBody block = spendAndCreate(txId(0x75), netValue);
    byte[] shared = ConwayTx.txId(block.transactions().get(0).bodyBytes());
    Path tables = writeTable(dir.resolve("tables"), shared, 0, MEMPACK_BASE);
    try (RawUtxoStore base =
            RawUtxoStore.build(dir.resolve("base"), List.<RawUtxoStore.Entry>of().iterator());
        LsmUtxoStore overlay = LsmUtxoStore.create(dir.resolve("overlay"), BPK)) {
      overlay.put(shared, 0, txOut(stakeAddress(0x76), COIN + 7), 100L);
      SnapshotUtxoLsm utxo =
          new SnapshotUtxoLsm(
              tables, TESTNET, base, overlay, new LedgerPoint(0, new byte[32]), 2160, null);
      utxo.apply(new LedgerPoint(101, txId(0x76)), block);

      List<Emitted> emitted = new ArrayList<>();
      utxo.forEachLiveOutput(
          (input, address, coin) -> emitted.add(new Emitted(input, address, coin)));
      assertEquals(1, emitted.size(), "net > overlay > snapshot emits the outRef exactly once");
      assertEquals(new Transaction.Input(shared, 0), emitted.get(0).input());
      assertArrayEquals(netAddress, emitted.get(0).address(), "the emitted address comes from net");
      assertEquals(netCoin, emitted.get(0).coin(), "the emitted coin comes from net");
    }
  }

  private record Emitted(Transaction.Input input, byte[] address, long coin) {
    private Emitted {
      address = address.clone();
    }

    @Override
    public byte[] address() {
      return address.clone();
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

  private static Path writeTable(Path file, byte[] txId, int ix, byte[] value) throws Exception {
    byte[] key = new byte[34];
    System.arraycopy(txId, 0, key, 0, 32);
    key[32] = (byte) (ix >>> 8);
    key[33] = (byte) ix;
    byte[] table =
        new CborWriter()
            .writeArrayHeader(1)
            .writeMapHeader(1)
            .writeBytes(key)
            .writeBytes(value)
            .toByteArray();
    Files.write(file, table);
    return file;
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

  private static ConwayBlockBody spendOnly(byte[] spendTxId) {
    byte[] body =
        new CborWriter()
            .writeMapHeader(2)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(spendTxId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(0)
            .toByteArray();
    Transaction tx =
        new Transaction(new byte[0], List.of(new Transaction.Input(spendTxId, 0)), List.of(), 0);
    return new ConwayBlockBody(
        List.of(new ConwayBlockBody.BlockTransaction(tx, body, null, null, null, true)));
  }
}
