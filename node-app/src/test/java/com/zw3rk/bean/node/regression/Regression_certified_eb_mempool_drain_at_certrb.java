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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.MempoolPruneBlockSink;
import com.zw3rk.bean.node.SyntheticLeiosBlocks;
import java.io.IOException;
import java.io.InputStream;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * Regression: the EB-tx-accounting audit (2026-07) confirmed that a <b>certified</b> Endorser
 * Block's transactions were not drained from the mempool at the certification event.
 *
 * <p><b>The bug.</b> On the Linear-Leios (magic-164) wire an EB is <em>announced</em> by a ranking
 * block RB_a (at slot S_a) and <em>certified</em> by its direct child CertRB (at a later slot S_c
 * &gt; S_a). Upstream applies the EB's closure to the ledger exactly at the CertRB (Dijkstra {@code
 * Leios.hs} {@code applyLeiosClosure}, {@code ValidateNone}). bean's {@link MempoolPruneBlockSink}
 * only drained EB txs via {@code ebTxsForSlot(point.slot())} — the adopted block's OWN slot. The
 * EB's closure is keyed by the <em>announce</em> slot S_a, so that lookup matches only at the
 * announcing RB (S_a), and only if the EB was already fetched by then. The EB layer is fetched on a
 * separate connection, so it commonly arrives AFTER RB_a is adopted — and at the CertRB {@code
 * point.slot() == S_c != S_a}, so nothing drained the certified txs.
 *
 * <p><b>The consequence.</b> The from-genesis leios producer runs a <em>relaxed</em> (witness-only)
 * mempool, whose {@code revalidate()} cannot drop inputs-spent txs. With no drain at the cert event
 * the certified txs lingered forever, bloating the mempool to its byte budget (the magic-164 wedge,
 * {@code magic164-bean-mempool-wedge}) and re-diffusing local-origin txs already on chain.
 *
 * <p><b>The fix (MW7).</b> {@link MempoolPruneBlockSink} now also drains, at a Dijkstra CertRB, the
 * txs of the EB its parent announced — resolving the parent's announce slot (the same announcement
 * {@code EbFoldingBlockSink} folds by) and draining {@code ebTxsForSlot(announceSlot)}.
 *
 * <p>This test drives the exact race: the EB is NOT held when the announcing RB is adopted, then
 * arrives before the CertRB. Pre-fix the tx survives the CertRB (the wedge); post-fix it drains.
 */
final class Regression_certified_eb_mempool_drain_at_certrb {

  private static byte[] fixture(String path) throws IOException {
    try (InputStream in =
        Regression_certified_eb_mempool_drain_at_certrb.class.getResourceAsStream(path)) {
      if (in == null) {
        throw new IOException("missing fixture: " + path);
      }
      return in.readAllBytes();
    }
  }

  /** Rebuild a standalone Conway tx CBOR ({@code [body, wits, is_valid, aux/null]}). */
  private static byte[] standalone(ConwayBlockBody.BlockTransaction bt) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(bt.bodyBytes())
            .writeEncoded(bt.witnessBytes())
            .writeBool(bt.valid());
    if (bt.auxBytes() != null) {
      w.writeEncoded(bt.auxBytes());
    } else {
      w.writeNull();
    }
    return w.toByteArray();
  }

  @Test
  void certifiedEbTxsAreDrainedAtTheCertRbEvenWhenTheEbArrivedAfterTheAnnouncingRb()
      throws IOException {
    // A real Conway tx T: admitted to the mempool as a standalone tx, but carried by the EB as its
    // body (an EB references tx bodies; ConwayTx.txId = Blake2b(body) — the same key the mempool
    // and
    // the drain use).
    ConwayBlockBody ebSource =
        ConwayBlockBody.decode(
            BlockView.decode(fixture("/block/preview-conway-block-txs.cbor"))
                .bodySegments()
                .subList(0, 4));
    ConwayBlockBody.BlockTransaction t = ebSource.transactions().get(0);
    byte[] tBody = t.bodyBytes();

    Mempool mempool = Mempool.witnessesValid(10_000_000);
    mempool.admit(standalone(t));
    assertEquals(1, mempool.snapshot().size(), "T is in the mempool");

    long announceSlot = 100;
    long certSlot = 111;

    // The EB closure is keyed by the ANNOUNCE slot, and is NOT held until the EB is fetched.
    AtomicReference<Optional<List<byte[]>>> ebHeld = new AtomicReference<>(Optional.empty());
    EbFoldingBlockSink.ClosureResolver ebTxsForSlot =
        (slot, ebHash) -> slot == announceSlot ? ebHeld.get() : Optional.empty();

    // The announcing RB (announces the EB) and its direct-child CertRB (certifies it).
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            announceSlot,
            new byte[32],
            SyntheticLeiosBlocks.announcement(new byte[32], 4096),
            false,
            null,
            List.of());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            certSlot,
            announcer.headerHash(),
            null,
            true,
            com.zw3rk.bean.node.SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());

    // Parent-announce resolver: the CertRB's parent (the announcer) announced its EB at
    // announceSlot.
    java.util.function.Function<byte[], Optional<EbFoldingBlockSink.Announced>> parentAnnounceSlot =
        prevHash ->
            java.util.Arrays.equals(prevHash, announcer.headerHash())
                ? Optional.of(new EbFoldingBlockSink.Announced(announceSlot, new byte[32]))
                : Optional.empty();

    MempoolPruneBlockSink sink =
        new MempoolPruneBlockSink(mempool, ebTxsForSlot, parentAnnounceSlot);

    // 1) Adopt the announcing RB — the EB has NOT been fetched yet, so nothing drains. T survives
    //    (correct: an announced-but-not-yet-certified EB's txs are not confirmed).
    sink.applyBlock(new LedgerPoint(announceSlot, announcer.headerHash()), announcer.block());
    assertEquals(1, mempool.snapshot().size(), "T still in the mempool after the announcing RB");

    // 2) The EB is fetched now (after RB_a was adopted) — the exact race the bug depends on.
    ebHeld.set(Optional.of(List.of(tBody)));

    // 3) Adopt the CertRB — the EB is now certified, so T must drain. Pre-MW7 the drain keyed on
    //    point.slot() == certSlot (!= announceSlot) and left T in the mempool (the wedge).
    sink.applyBlock(new LedgerPoint(certSlot, certRb.headerHash()), certRb.block());
    assertEquals(
        0, mempool.snapshot().size(), "the certified EB's tx is drained at the CertRB (MW7)");
  }

  @Test
  void aNonCertifyingDijkstraChildDoesNotDrainTheAnnouncedEb() throws IOException {
    // Certification-gated: an announced EB whose direct child does NOT certify it (certified bit
    // false) must leave its txs in the mempool — they are not yet confirmed.
    ConwayBlockBody ebSource =
        ConwayBlockBody.decode(
            BlockView.decode(fixture("/block/preview-conway-block-txs.cbor"))
                .bodySegments()
                .subList(0, 4));
    ConwayBlockBody.BlockTransaction t = ebSource.transactions().get(0);
    byte[] tBody = t.bodyBytes();

    Mempool mempool = Mempool.witnessesValid(10_000_000);
    mempool.admit(standalone(t));

    long announceSlot = 200;
    EbFoldingBlockSink.ClosureResolver ebTxsForSlot =
        (slot, ebHash) -> slot == announceSlot ? Optional.of(List.of(tBody)) : Optional.empty();

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            announceSlot,
            new byte[32],
            SyntheticLeiosBlocks.announcement(new byte[32], 4096),
            false,
            null,
            List.of());
    // A plain (non-certifying) direct child — certified bit false.
    SyntheticLeiosBlocks.Built plainChild =
        SyntheticLeiosBlocks.v2Block(2, 215, announcer.headerHash(), null, false, null, List.of());

    java.util.function.Function<byte[], Optional<EbFoldingBlockSink.Announced>> parentAnnounceSlot =
        prevHash ->
            java.util.Arrays.equals(prevHash, announcer.headerHash())
                ? Optional.of(new EbFoldingBlockSink.Announced(announceSlot, new byte[32]))
                : Optional.empty();

    MempoolPruneBlockSink sink =
        new MempoolPruneBlockSink(mempool, ebTxsForSlot, parentAnnounceSlot);
    sink.applyBlock(new LedgerPoint(215, plainChild.headerHash()), plainChild.block());
    assertEquals(
        1,
        mempool.snapshot().size(),
        "a non-certifying child must not drain the announced (uncertified) EB's txs");
  }
}
