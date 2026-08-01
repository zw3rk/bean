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
import org.junit.jupiter.api.Test;

/**
 * Regression: the <b>announce-time EB-drain</b> correctness bug. bean's {@link MempoolPruneBlockSink}
 * used to drain, at every adopted RB, the txs of the EB keyed at that RB's OWN slot ({@code
 * ebTxsForSlot(point.slot())} — the pre-respin "MW4" heuristic). On the Linear-Leios (magic-164)
 * wire an EB's closure is keyed by its <em>announce</em> slot, which equals its announcing RB's own
 * slot (Dijkstra {@code Leios.hs} {@code headerLeiosAnnouncement}: {@code pointSlotNo = hbSlotNo}).
 * So MW4 fired exactly at the <em>announcing</em> RB — draining an EB's txs the instant it was
 * <em>announced</em>, before any child <em>certifies</em> it.
 *
 * <p><b>Why that is wrong.</b> Upstream confirms an EB's txs exactly at its direct-child CertRB
 * ({@code applyLeiosClosure}; {@code Forker.hs} {@code resolveLeiosClosure} returns the closure only
 * for a CertRB), never at announcement. An announced-but-uncertified EB is not on chain; its txs
 * must stay in the mempool (they may reappear in a later RB body, or the EB may be certified by a
 * later child). MW4 removed them prematurely — so an EB that is never certified <b>strands</b> its
 * txs: gone from the mempool, never on chain.
 *
 * <p><b>Who it bites.</b> Only txs that are BOTH in bean's mempool AND referenced by an EB whose
 * closure bean holds at the announcing RB's slot — i.e. bean's OWN mempool-overflow txs when it
 * forges a non-empty EB ({@code LeiosProducerService.announceOverflow} keys the forged closure under
 * the announce slot). Latent while bean forges empty EBs (no overflow ⇒ nil announcement ⇒ nothing
 * keyed), real under overflow load. A relaxed (witness-only) leios mempool cannot drop the txs on
 * {@code revalidate}, so once wrongly drained they never come back.
 *
 * <p><b>The fix.</b> Remove MW4's announce-time drain. An announced EB's txs stay in the mempool
 * until the certification event, where MW7 ({@code addCertifiedEbTxIds}, cert-gated at the CertRB)
 * drains only the txs of the EB the CertRB actually certifies — mirroring the certification-gated
 * UTxO fold ({@code EbFoldingBlockSink} WP7). Uncertified EB txs correctly remain, bounded by the
 * mempool's own byte budget / TTL like any other never-confirmed tx.
 */
final class Regression_uncertified_eb_overflow_txs_stay_in_mempool {

  private static byte[] fixture(String path) throws IOException {
    try (InputStream in =
        Regression_uncertified_eb_overflow_txs_stay_in_mempool.class.getResourceAsStream(path)) {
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
  void anAnnouncedButNeverCertifiedEbLeavesItsOverflowTxsInTheMempool() throws IOException {
    // T — a real Conway tx: admitted to the mempool as a standalone tx, and carried by bean's forged
    // EB as its body (an EB references tx bodies; ConwayTx.txId = Blake2b(body) — the same key the
    // mempool + the drain use). This is bean's own mempool-overflow tx.
    ConwayBlockBody ebSource =
        ConwayBlockBody.decode(
            BlockView.decode(fixture("/block/preview-conway-block-txs.cbor"))
                .bodySegments()
                .subList(0, 4));
    ConwayBlockBody.BlockTransaction t = ebSource.transactions().get(0);
    byte[] tBody = t.bodyBytes();

    Mempool mempool = Mempool.witnessesValid(10_000_000);
    mempool.admit(standalone(t));
    assertEquals(1, mempool.snapshot().size(), "T (bean's overflow tx) is in the mempool");

    long announceSlot = 300;
    // Bean forged + announced a non-empty EB, so its closure IS held at the announce slot (unlike the
    // fetched-after-RB race in Regression_certified_eb_mempool_drain_at_certrb). This is precisely
    // the situation MW4 mis-handled: the closure is present exactly when the announcing RB is adopted.
    EbFoldingBlockSink.ClosureResolver ebTxsForSlot =
        (slot, ebHash) -> slot == announceSlot ? Optional.of(List.of(tBody)) : Optional.empty();

    // The announcing RB (announces the EB) and a later NON-certifying child (certified bit false).
    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            announceSlot,
            new byte[32],
            SyntheticLeiosBlocks.announcement(new byte[32], 4096),
            false,
            null,
            List.of());
    SyntheticLeiosBlocks.Built plainChild =
        SyntheticLeiosBlocks.v2Block(
            2, announceSlot + 15, announcer.headerHash(), null, false, null, List.of());

    // Production wiring: the 3-arg sink with the parent-announce resolver (MW7). The resolver would
    // let a CertRB drain the certified EB — but no block here certifies the EB.
    java.util.function.Function<byte[], Optional<EbFoldingBlockSink.Announced>> parentAnnounceSlot =
        prevHash ->
            java.util.Arrays.equals(prevHash, announcer.headerHash())
                ? Optional.of(new EbFoldingBlockSink.Announced(announceSlot, new byte[32]))
                : Optional.empty();
    MempoolPruneBlockSink sink =
        new MempoolPruneBlockSink(mempool, ebTxsForSlot, parentAnnounceSlot);

    // 1) Adopt the announcing RB. Its EB is only ANNOUNCED, not yet certified, so T MUST stay — even
    //    though the closure is held at this exact slot. Pre-fix MW4 drained T here (the bug: the
    //    announce-time drain), stranding it if the EB was never certified.
    sink.applyBlock(new LedgerPoint(announceSlot, announcer.headerHash()), announcer.block());
    assertEquals(
        1,
        mempool.snapshot().size(),
        "an announcing RB must NOT drain its announced (uncertified) EB's txs");

    // 2) Adopt a plain, non-certifying child. The EB is still uncertified, so T MUST still stay.
    sink.applyBlock(
        new LedgerPoint(announceSlot + 15, plainChild.headerHash()), plainChild.block());
    assertEquals(
        1,
        mempool.snapshot().size(),
        "a non-certifying child leaves the still-uncertified EB's txs in the mempool");
  }
}
