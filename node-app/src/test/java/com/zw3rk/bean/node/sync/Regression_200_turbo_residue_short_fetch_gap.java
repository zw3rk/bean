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
package com.zw3rk.bean.node.sync;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.localclient.SnapshotUtxoLsm;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.nio.file.Path;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (#200): the TURBO snapshot-residue catch-up must be <b>watertight against a
 * short-fetch chain gap</b> before folding it into the Praos nonce a producer forges with — a
 * <em>wrong</em> η fold at the handoff = an orphaned epoch (lode/plan/turbo-snapshot-residue.md,
 * Defect 1). The live shadow (2026-07-20, ZW3RK mainnet) reported {@code chainLinkViol=80
 * witnessViol=20} over 2721 blocks: a batch carrying a gap (a peer served a partial range / {@code
 * NoBlocks} — lacks the range or on a fork — so the blocks did not chain-link) was still folded into
 * the live nonce/UTxO instead of halting.
 *
 * <p>The store already halts on a <b>witness</b> violation before touching live state; the
 * <b>chain-link</b> path did not — it counted the violation and folded η/UTxO over the gap anyway
 * (an asymmetry). This pins the symmetric halt: {@link ResidueLedgerStore#applyAndStore} must throw
 * on a broken link <em>before</em> folding the nonce over the non-linking block, so a gap can never
 * corrupt the handoff η. Combined with the shared {@code FromGenesisSync.fetchedAllBlocks} retry
 * guard (a short/partial/NoBlocks fetch is retried on another peer, never deposited), a normal
 * settled catch-up reaches the handoff with {@code chainLinkViol=0} and never mis-folds.
 *
 * <p>Synthetic ground truth (CLAUDE.md): a linked Conway chain with one block omitted is a gap whose
 * corruption is known by construction — no snapshot, no live node.
 */
final class Regression_200_turbo_residue_short_fetch_gap {

  private static LedgerPoint base(Point p) {
    return new LedgerPoint(p.slotNo(), p.hash());
  }

  private static ResidueLedgerStore store(
      ChainDb chainDb, SnapshotUtxoLsm lsm, AtomicInteger noncesFolded, Point snapshotPoint) {
    return new ResidueLedgerStore(
        chainDb,
        lsm,
        blocks -> 0L, // pass-through witness verification (synthetic blocks carry no witnesses)
        raw -> noncesFolded.incrementAndGet(), // count each header folded into the Praos nonce
        snapshotPoint);
  }

  @Test
  void aGappedBatchHaltsBeforeFoldingTheNonceOverTheGap(@TempDir Path dir) throws Exception {
    byte[] issuer = SyntheticConwayChain.filled(32, 0xA0);
    byte[] snapshotHash = SyntheticConwayChain.filled(32, 0xB0);
    // Four linked Conway blocks 0..3 off the snapshot; then feed [b0, b1, b3] — b2 is MISSING (the
    // short-fetch gap). b3.prevHash = hash(b2) != hash(b1), so b3 does not link onto the stored b1.
    byte[] b0 = SyntheticConwayChain.block(0, 500, snapshotHash, 0x30, issuer, 3);
    byte[] b1 = SyntheticConwayChain.block(1, 505, SyntheticConwayChain.hashOf(b0), 0x31, issuer, 3);
    byte[] b2 = SyntheticConwayChain.block(2, 510, SyntheticConwayChain.hashOf(b1), 0x32, issuer, 3);
    byte[] b3 = SyntheticConwayChain.block(3, 515, SyntheticConwayChain.hashOf(b2), 0x33, issuer, 3);
    Point snapshotPoint = Point.at(0, snapshotHash);

    AtomicInteger noncesFolded = new AtomicInteger();
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160);
        RawUtxoStore rawBase =
            RawUtxoStore.build(dir.resolve("base"), Collections.emptyIterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm lsm =
          new SnapshotUtxoLsm(null, 0, rawBase, overlay, base(snapshotPoint), 2160, null);
      ResidueLedgerStore store = store(chainDb, lsm, noncesFolded, snapshotPoint);

      // THE BUG: pre-fix this counted the chain-link violation but STILL folded the nonce over b3
      // (and stored it, and advanced lastHash to b3) — corrupting the handoff η. It must HALT.
      assertThrows(
          RuntimeException.class,
          () -> store.applyAndStore(List.of(b0, b1, b3)),
          "a gapped settled batch must halt before advancing live state (like a witness violation)");

      assertEquals(
          2,
          noncesFolded.get(),
          "η is folded only over the linking prefix b0,b1 — NEVER over the gap block b3");
      assertEquals(2, store.storedBlocks(), "only the linking prefix advanced the store");
      assertArrayEquals(
          SyntheticConwayChain.hashOf(b1),
          chainDb.tip().orElseThrow().hash(),
          "the live ChainDb tip is the last linking block, not the gap block");
    }
  }

  @Test
  void aCleanContiguousBatchFoldsEveryHeaderAndReportsNoViolation(@TempDir Path dir)
      throws Exception {
    // The positive twin: a fully-linked settled batch folds η once per header, stores every block,
    // and reports zero chain-link violations — the state a real settled catch-up reaches.
    byte[] issuer = SyntheticConwayChain.filled(32, 0xA0);
    byte[] snapshotHash = SyntheticConwayChain.filled(32, 0xB0);
    byte[] b0 = SyntheticConwayChain.block(0, 500, snapshotHash, 0x30, issuer, 3);
    byte[] b1 = SyntheticConwayChain.block(1, 505, SyntheticConwayChain.hashOf(b0), 0x31, issuer, 3);
    byte[] b2 = SyntheticConwayChain.block(2, 510, SyntheticConwayChain.hashOf(b1), 0x32, issuer, 3);
    Point snapshotPoint = Point.at(0, snapshotHash);

    AtomicInteger noncesFolded = new AtomicInteger();
    try (ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("chain.db")), 2160);
        RawUtxoStore rawBase =
            RawUtxoStore.build(dir.resolve("base"), Collections.emptyIterator());
        LsmUtxoStore overlay =
            LsmUtxoStore.create(dir.resolve("overlay"), BloomFilter.DEFAULT_BITS_PER_KEY)) {
      SnapshotUtxoLsm lsm =
          new SnapshotUtxoLsm(null, 0, rawBase, overlay, base(snapshotPoint), 2160, null);
      ResidueLedgerStore store = store(chainDb, lsm, noncesFolded, snapshotPoint);

      store.applyAndStore(List.of(b0, b1, b2));

      assertEquals(3, store.storedBlocks(), "every linking block advanced the store");
      assertEquals(0, store.chainLinkViolations(), "a contiguous settled batch links cleanly");
      assertEquals(0, store.witnessViolations(), "no witness violation");
      assertEquals(3, noncesFolded.get(), "η folded once per settled header");
      assertArrayEquals(
          SyntheticConwayChain.hashOf(b2), chainDb.tip().orElseThrow().hash(), "tip is the last");
    }
  }
}
