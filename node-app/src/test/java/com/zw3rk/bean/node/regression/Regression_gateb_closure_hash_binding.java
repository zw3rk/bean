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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import com.zw3rk.bean.storage.EbTxStore;
import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>P1 — closure identity</b> ({@code lode/plan/leios-fork-recovery.md}, evidence {@code
 * lode/research/leios/eb-park-cascade.md} §"Three further confirmed holes", hole 2).
 *
 * <p>A certified EB's transaction closure was resolved by <b>announce slot alone</b> — {@code
 * EbFoldingBlockSink.obtainClosure} → {@code LeiosRelayStore.txsForSlot} returned the <em>first</em>
 * entry stored at that slot, and the durable sidecar {@code EbTxStore} was slot-keyed too
 * (last-write-wins). The certified EB's <em>hash</em> only parameterised the WP9 targeted fetch and
 * was never checked at the fold point. Two EBs announced at the same slot (a slot battle, an
 * equivocating announcer, or simply two announcing RBs on competing branches) therefore make Gate B
 * validate — and the fold apply — <b>the wrong EB's transactions</b>: a divergent UTxO/σ state, or a
 * phase-1 false-reject that PARKs a perfectly good CertRB (the fork factory of the RCA).
 *
 * <p>Both halves are asserted against the real production types the live node wires:
 *
 * <ul>
 *   <li>the live in-memory source ({@link LeiosRelayStore}, the {@code --leios-wire demo} follow
 *       store), and
 *   <li>the durable from-genesis boot source ({@link EbTxStore}, whose closure the boot re-fold
 *       replays through the very same {@link EbFoldingBlockSink}).
 * </ul>
 */
final class Regression_gateb_closure_hash_binding {

  /** Records the closure the decorator actually folded through the 3-arg apply. */
  private static final class Recording implements BlockSink {
    List<byte[]> folded;
    int bodyOnly;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      bodyOnly++;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      folded = endorserBlockTxBodies;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.empty();
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  /** An EB body over {@code bodies} in reference order (its hash is the testnet EB hash). */
  private static DemoLeiosFetch.Block eb(List<byte[]> bodies) {
    return new DemoLeiosFetch.Block(
        bodies.stream().map(b -> new DemoLeiosFetch.TxRef(Blake2b.hash256(b), b.length)).toList());
  }

  private static final long ANNOUNCE_SLOT = 100;

  // Two DISTINCT closures announced at the SAME slot. FIRST is stored first, so a slot-only
  // resolver serves it for both EBs (live store: first-match; durable store: last-write-wins).
  private static final List<byte[]> FIRST = List.of(new byte[] {0x0A, 0x0A}, new byte[] {0x0B});
  private static final List<byte[]> SECOND = List.of(new byte[] {0x0C, 0x0C, 0x0C});

  /**
   * Drive an announcing RB (announcing {@code ebHash}) and its certifying child through {@code
   * sink}, and return the closure the sink folded.
   */
  private static List<byte[]> foldThrough(EbFoldingBlockSink sink, Recording rec, byte[] ebHash) {
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            ANNOUNCE_SLOT,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(ebHash, 128),
            false,
            null,
            List.of());
    sink.applyBlock(new LedgerPoint(ANNOUNCE_SLOT, announcer.headerHash()), announcer.block());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            ANNOUNCE_SLOT + 11,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    sink.applyBlock(new LedgerPoint(ANNOUNCE_SLOT + 11, certRb.headerHash()), certRb.block());
    return rec.folded;
  }

  private static void assertFolded(List<byte[]> expected, List<byte[]> folded, String what) {
    assertNotNull(folded, "the certified EB's closure must be folded");
    assertEquals(expected.size(), folded.size(), what);
    for (int i = 0; i < expected.size(); i++) {
      assertArrayEquals(expected.get(i), folded.get(i), what + " (entry " + i + ")");
    }
  }

  @Test
  void liveStoreServesTheCertifiedEbsClosureNotTheFirstAtThatSlot() {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosFetch.Block ebFirst = eb(FIRST);
    DemoLeiosFetch.Block ebSecond = eb(SECOND);
    DemoPoint pFirst = new DemoPoint(ANNOUNCE_SLOT, ebFirst.computeEbHash());
    DemoPoint pSecond = new DemoPoint(ANNOUNCE_SLOT, ebSecond.computeEbHash());
    store.putEb(pFirst, ebFirst);
    store.putTxs(pFirst, FIRST);
    store.putEb(pSecond, ebSecond);
    store.putTxs(pSecond, SECOND);

    // The SECOND EB is the one the CertRB certifies — its closure must be the one folded.
    Recording rec = new Recording();
    assertFolded(
        SECOND,
        foldThrough(new EbFoldingBlockSink(rec, store::txsFor), rec, pSecond.ebHash()),
        "the CERTIFIED EB's closure must fold — not the first one stored at that slot");

    // …and symmetrically, certifying the FIRST EB must fold the first closure.
    Recording rec2 = new Recording();
    assertFolded(
        FIRST,
        foldThrough(new EbFoldingBlockSink(rec2, store::txsFor), rec2, pFirst.ebHash()),
        "the closure of whichever EB the CertRB certifies must fold");
  }

  @Test
  void liveStoreDoesNotServeAnUnknownEbHashFromTheSameSlot() {
    LeiosRelayStore store = new LeiosRelayStore();
    DemoLeiosFetch.Block ebFirst = eb(FIRST);
    DemoPoint pFirst = new DemoPoint(ANNOUNCE_SLOT, ebFirst.computeEbHash());
    store.putEb(pFirst, ebFirst);
    store.putTxs(pFirst, FIRST);

    // A CertRB certifying an EB we hold NO closure for is HELD (CN26, OWNER 2026-12-06) — never
    // resolved to some other EB's transactions that happen to share the announce slot.
    Recording rec = new Recording();
    org.junit.jupiter.api.Assertions.assertThrows(
        com.zw3rk.bean.node.leios.LeiosClosureNotHeldException.class,
        () -> foldThrough(new EbFoldingBlockSink(rec, store::txsFor), rec, filled(32, 0x5E)));
    org.junit.jupiter.api.Assertions.assertNull(
        rec.folded, "an unheld EB hash must not resolve to another EB's closure at the same slot");
    assertEquals(1, rec.bodyOnly, "only the announcer applied; the CertRB is held");
  }

  @Test
  void durableStoreServesTheCertifiedEbsClosureNotTheLastWriteAtThatSlot(@TempDir Path dir) {
    byte[] hashFirst = eb(FIRST).computeEbHash();
    byte[] hashSecond = eb(SECOND).computeEbHash();
    try (EbTxStore store = new EbTxStore(dir.resolve("eb-txs"))) {
      store.put(ANNOUNCE_SLOT, hashFirst, FIRST);
      store.put(ANNOUNCE_SLOT, hashSecond, SECOND);

      // The from-genesis boot re-fold resolver (FromGenesisCertStateReplay ← EbTxStore).
      Recording rec = new Recording();
      assertFolded(
          FIRST,
          foldThrough(new EbFoldingBlockSink(rec, store::get), rec, hashFirst),
          "the durable sidecar must serve the CERTIFIED EB's closure, not the last write");
      Recording rec2 = new Recording();
      assertFolded(
          SECOND,
          foldThrough(new EbFoldingBlockSink(rec2, store::get), rec2, hashSecond),
          "both EBs announced at one slot stay independently resolvable");
    }
  }

  @Test
  void durableStoreKeepsBothClosuresAcrossAReopen(@TempDir Path dir) {
    byte[] hashFirst = eb(FIRST).computeEbHash();
    byte[] hashSecond = eb(SECOND).computeEbHash();
    Path storeDir = dir.resolve("eb-txs");
    try (EbTxStore store = new EbTxStore(storeDir)) {
      store.put(ANNOUNCE_SLOT, hashFirst, FIRST);
      store.put(ANNOUNCE_SLOT, hashSecond, SECOND);
    }
    try (EbTxStore reopened = new EbTxStore(storeDir)) {
      assertEquals(2, reopened.size(), "both (slot, ebHash) records survive the reopen scan");
      Recording rec = new Recording();
      assertFolded(
          FIRST,
          foldThrough(new EbFoldingBlockSink(rec, reopened::get), rec, hashFirst),
          "the reopened sidecar still binds each closure to its own EB hash");
      org.junit.jupiter.api.Assertions.assertTrue(
          reopened.get(ANNOUNCE_SLOT, filled(32, 0x5E)).isEmpty(),
          "an EB hash never stored at that slot must NOT resolve to another EB's closure");
    }
  }
}
