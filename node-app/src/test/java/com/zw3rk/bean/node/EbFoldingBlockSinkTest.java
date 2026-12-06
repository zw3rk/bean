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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.leios.LeiosClosureNotHeldException;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * WP7 — the <b>certification-gated EB fold</b> ({@code Forker.hs:707-718} / Dijkstra {@code
 * Leios.hs:84-168} at the pins): an announced Endorser Block's transactions reach the ledger ONLY
 * when the direct-child CertRB is applied (closure THEN the empty cert block); an
 * announced-but-never-certified EB never touches the state (its 436-tx spam closures must NOT be
 * folded — the pre-WP7 fold-at-announce rule silently diverged bean's UTxO/CertState from
 * canonical); a cert block whose closure is missing PARKS (never applies-as-empty, upstream bug
 * #2114) and applies once the closure arrives.
 */
final class EbFoldingBlockSinkTest {

  /** Records which {@link BlockSink} overload the decorator invoked, and with what. */
  private static final class Recording implements BlockSink {
    int calls2;
    int calls3;
    int rollbacks;
    List<byte[]> ebSeen;

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      calls2++;
    }

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock, List<byte[]> endorserBlockTxBodies) {
      calls3++;
      ebSeen = endorserBlockTxBodies;
    }

    @Override
    public void rollbackTo(LedgerPoint point) {
      rollbacks++;
    }

    @Override
    public Optional<LedgerPoint> appliedPoint() {
      return Optional.of(new LedgerPoint(42, new byte[32]));
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static LedgerPoint at(long slot, byte[] hash) {
    return new LedgerPoint(slot, hash);
  }

  @Test
  void announcedButNeverCertifiedEbNeverTouchesTheState() {
    Recording rec = new Recording();
    List<byte[]> closure = List.of(new byte[] {1, 2}, new byte[] {3});
    // The closure IS held for the announce slot — the pre-WP7 bug folded it right here.
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec, (slot, ebHash) -> slot == 100 ? Optional.of(closure) : Optional.empty());

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(filled(32, 0x0E), 1082),
            false,
            null,
            List.of());
    sink.applyBlock(at(100, announcer.headerHash()), announcer.block());

    // A plain (non-certifying) successor at a later slot — still nothing folds.
    SyntheticLeiosBlocks.Built plain =
        SyntheticLeiosBlocks.v2Block(2, 120, announcer.headerHash(), null, false, null, List.of());
    sink.applyBlock(at(120, plain.headerHash()), plain.block());

    assertEquals(2, rec.calls2, "both blocks applied BODY-ONLY");
    assertEquals(0, rec.calls3, "an uncertified EB's closure must NEVER be folded");
  }

  @Test
  void certifiedEbFoldsExactlyOnceAtTheCertRb() {
    Recording rec = new Recording();
    List<byte[]> closure = List.of(new byte[] {1, 2}, new byte[] {3});
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec, (slot, ebHash) -> slot == 100 ? Optional.of(closure) : Optional.empty());

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(filled(32, 0x0E), 1082),
            false,
            null,
            List.of());
    sink.applyBlock(at(100, announcer.headerHash()), announcer.block());
    assertEquals(1, rec.calls2, "the announcing RB itself applies body-only");
    assertEquals(0, rec.calls3);

    // The direct child certifies (header flag; empty body) — the closure folds HERE, once,
    // through the 3-arg apply (closure THEN the cert block, one undo frame).
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            111,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    sink.applyBlock(at(111, certRb.headerHash()), certRb.block());
    assertEquals(1, rec.calls3, "the closure folds exactly once, at the CertRB");
    assertSame(closure, rec.ebSeen, "the exact held closure is folded through");
    assertEquals(1, rec.calls2, "no extra body-only apply for the cert block");
  }

  @Test
  void missingClosureTriggersTheTargetedFetchAndApplies() {
    // WP9: a cert block whose closure isn't held triggers the targeted on-demand fetch with the
    // parent's EXACT announcement (announce slot + announced EB hash from header field 11); the
    // fetch deposits at the populate point and the closure folds at the cert block.
    Recording rec = new Recording();
    byte[] announcedEb = filled(32, 0x0E);
    List<byte[]> closure = List.of(new byte[] {9});
    AtomicReference<List<byte[]>> held = new AtomicReference<>(null);
    List<long[]> fetchSlots = new java.util.ArrayList<>();
    List<byte[]> fetchHashes = new java.util.ArrayList<>();
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec,
            (slot, ebHash) -> Optional.ofNullable(held.get()),
            null,
            0,
            (announceSlot, ebHash) -> {
              fetchSlots.add(new long[] {announceSlot});
              fetchHashes.add(ebHash);
              held.set(closure); // the fetch deposits — the resolver now sees it
              return true;
            });

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(announcedEb, 1082),
            false,
            null,
            List.of());
    sink.applyBlock(at(100, announcer.headerHash()), announcer.block());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            111,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    sink.applyBlock(at(111, certRb.headerHash()), certRb.block());

    assertEquals(1, fetchSlots.size(), "exactly one targeted fetch");
    assertEquals(100L, fetchSlots.get(0)[0], "fetched at the parent's announce slot");
    org.junit.jupiter.api.Assertions.assertArrayEquals(
        announcedEb, fetchHashes.get(0), "fetched the parent's ANNOUNCED EB hash (field 11)");
    assertEquals(1, rec.calls3, "the fetched closure folds at the cert block");
    assertSame(closure, rec.ebSeen);
  }

  @Test
  void fetchFailureHoldsTheCertBlockAndNothingIsApplied() {
    // CN26 / CN55 (OWNER 2026-12-06, supersedes the WP9 body-only fallback): the closure
    // genuinely cannot be obtained — the cert block is HELD (LeiosClosureNotHeldException, nothing
    // applied for it), as upstream never applies a certifying block without its closure
    // (Forker.hs:507-555). Liveness trade: WP9's park-by-throw looped at a historical CertRB.
    Recording rec = new Recording();
    java.util.concurrent.atomic.AtomicInteger fetches =
        new java.util.concurrent.atomic.AtomicInteger();
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec,
            (slot, ebHash) -> Optional.empty(),
            null,
            0,
            (announceSlot, ebHash) -> {
              fetches.incrementAndGet();
              return false; // the EB is not served anywhere any more
            });

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(filled(32, 0x0E), 1082),
            false,
            null,
            List.of());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            111,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());

    sink.applyBlock(at(100, announcer.headerHash()), announcer.block());
    assertThrows(
        LeiosClosureNotHeldException.class,
        () -> sink.applyBlock(at(111, certRb.headerHash()), certRb.block()),
        "an unobtainable closure holds the certifying block");

    assertTrue(fetches.get() >= 1 && fetches.get() <= 3, "bounded fetch attempts: " + fetches);
    assertEquals(0, rec.calls3, "nothing folded for the unobtainable closure");
    assertEquals(1, rec.calls2, "only the announcer applied: the cert block is NOT applied body-only");
  }

  @Test
  void concessionBannerCarriesThePerAttemptSummaryWhenWired() {
    // 2026-08-30T00:28Z: the bare count ("after 3 targeted fetch attempts") could not separate
    // transient connectivity, a timing squeeze, and a fetch-path defect. With an attempt summary
    // wired (the live LeiosClosureFetchJournal), the concession must carry the campaign's
    // per-source outcomes instead of the count.
    Recording rec = new Recording();
    byte[] announcedEb = filled(32, 0x0E);
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec, (slot, ebHash) -> Optional.empty(), null, 0, (announceSlot, ebHash) -> false);
    sink.setClosureAttemptSummary(
        (announceSlot, ebHash) ->
            announceSlot == 100 && java.util.Arrays.equals(ebHash, announcedEb)
                ? "6 dial(s) across 2 source(s), 30066 ms in-dial:"
                    + " a.example:3001:164 → NO_EB_REPLY ×3 (last 10002 ms);"
                    + " b.example:3001:164 → CONNECT_FAILED ×3 (last 22 ms)"
                : "");

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(announcedEb, 1082),
            false,
            null,
            List.of());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            111,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    sink.applyBlock(at(100, announcer.headerHash()), announcer.block());
    // CN26 (OWNER 2026-12-06): the unobtainable closure HOLDS the cert block; it is not applied.
    assertThrows(
        LeiosClosureNotHeldException.class,
        () -> sink.applyBlock(at(111, certRb.headerHash()), certRb.block()));

    String reason =
        sink.closureDivergence()
            .first(com.zw3rk.bean.node.leios.LeiosClosureDivergence.Kind.UNOBTAINABLE)
            .orElseThrow()
            .reason();
    assertTrue(
        reason.contains("a.example:3001:164 → NO_EB_REPLY ×3"),
        "the concession names each source's outcome: " + reason);
    assertTrue(
        reason.contains("b.example:3001:164 → CONNECT_FAILED ×3"),
        "…for every source dialled: " + reason);
    assertTrue(reason.contains("6 dial(s)"), "…and the campaign size: " + reason);
    assertFalse(
        reason.contains("targeted fetch attempts"),
        "the bare count is REPLACED by the summary, not appended to: " + reason);
  }

  @Test
  void concessionBannerKeepsTheBareCountWithoutASummary() {
    // Back-compat pin: every composition without a journal (tests, boot replay) keeps the
    // historical bare-count wording.
    Recording rec = new Recording();
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec, (slot, ebHash) -> Optional.empty(), null, 0, (announceSlot, ebHash) -> false);

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(filled(32, 0x0E), 1082),
            false,
            null,
            List.of());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            111,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    sink.applyBlock(at(100, announcer.headerHash()), announcer.block());
    // CN26 (OWNER 2026-12-06): the unobtainable closure HOLDS the cert block; it is not applied.
    assertThrows(
        LeiosClosureNotHeldException.class,
        () -> sink.applyBlock(at(111, certRb.headerHash()), certRb.block()));

    String reason =
        sink.closureDivergence()
            .first(com.zw3rk.bean.node.leios.LeiosClosureDivergence.Kind.UNOBTAINABLE)
            .orElseThrow()
            .reason();
    assertTrue(
        reason.contains(
            "after " + EbFoldingBlockSink.CLOSURE_FETCH_ATTEMPTS + " targeted fetch attempts"),
        reason);
  }

  @Test
  void aThrowingSummaryNeverCostsTheFold() {
    // The summary is diagnostics on the FOLD PATH: a bug in it must degrade to the bare count,
    // never throw out of applyBlock (the wedge this whole class exists to prevent).
    Recording rec = new Recording();
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec, (slot, ebHash) -> Optional.empty(), null, 0, (announceSlot, ebHash) -> false);
    sink.setClosureAttemptSummary(
        (announceSlot, ebHash) -> {
          throw new IllegalStateException("journal bug");
        });

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(filled(32, 0x0E), 1082),
            false,
            null,
            List.of());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            111,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    sink.applyBlock(at(100, announcer.headerHash()), announcer.block());
    // CN26: a diagnostics bug must not change the verdict: still the hold, never another throw.
    assertThrows(
        LeiosClosureNotHeldException.class,
        () -> sink.applyBlock(at(111, certRb.headerHash()), certRb.block()));

    String reason =
        sink.closureDivergence()
            .first(com.zw3rk.bean.node.leios.LeiosClosureDivergence.Kind.UNOBTAINABLE)
            .orElseThrow()
            .reason();
    assertTrue(reason.contains("targeted fetch attempts"), "degraded to the bare count: " + reason);
    assertEquals(1, rec.calls2, "only the announcer applied; the cert block is held (CN26)");
  }

  @Test
  void parentResolvesThroughTheFallbackWhenTheRegistryMisses() {
    // A resume right AT a cert block: the announcer was adopted before this process started, so
    // the in-memory registry misses — the ChainDb-header fallback resolves the announcement.
    Recording rec = new Recording();
    List<byte[]> closure = List.of(new byte[] {5});
    byte[] announcerHash = filled(32, 0x0A);
    ConcurrentHashMap<String, EbFoldingBlockSink.Announced> chainDbAnnouncers =
        new ConcurrentHashMap<>();
    chainDbAnnouncers.put(
        java.util.HexFormat.of().formatHex(announcerHash),
        new EbFoldingBlockSink.Announced(100L, filled(32, 0x0E)));
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec,
            (slot, ebHash) -> slot == 100 ? Optional.of(closure) : Optional.empty(),
            hash ->
                Optional.ofNullable(
                    chainDbAnnouncers.get(java.util.HexFormat.of().formatHex(hash))),
            0,
            EbFoldingBlockSink.ClosureFetcher.NONE);

    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            111,
            announcerHash,
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    sink.applyBlock(at(111, certRb.headerHash()), certRb.block());
    assertEquals(1, rec.calls3, "the fallback-resolved closure folds at the cert block");
  }

  @Test
  void nonDijkstraAndUndecodableBlocksApplyBodyOnly() {
    Recording rec = new Recording();
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(rec, (slot, ebHash) -> Optional.of(List.of(new byte[] {1})));
    sink.applyBlock(at(100, filled(32, 2)), new byte[] {9}); // undecodable
    assertEquals(1, rec.calls2, "undecodable ⇒ plain body-only apply, never a fold");
    assertEquals(0, rec.calls3);
  }

  @Test
  void rollbackAndAppliedPointPassThroughToTheDelegate() {
    Recording rec = new Recording();
    EbFoldingBlockSink sink = new EbFoldingBlockSink(rec, (slot, ebHash) -> Optional.empty());

    sink.rollbackTo(at(5, new byte[32]));
    assertEquals(1, rec.rollbacks, "rollback forwards to the delegate");
    assertEquals(
        42, sink.appliedPoint().orElseThrow().slot(), "appliedPoint forwards the resume point");
    assertTrue(sink.appliedPoint().isPresent());
  }

  /**
   * CN26 regression (OWNER 2026-12-06): a certifying RB whose closure is not available is HELD
   * (nothing applied, the repair queue told), and the SAME block folds with its closure once that
   * has landed (re-tryable, as upstream applies a certifying block only with its closure). (-) the
   * hold applies nothing; (+) the retry folds closure then block.
   */
  @Test
  void cn26HeldCertRbFoldsOnceItsClosureHasLanded() {
    Recording rec = new Recording();
    List<byte[]> closure = List.of(new byte[] {7});
    AtomicReference<List<byte[]>> held = new AtomicReference<>(null);
    List<Long> queued = new java.util.ArrayList<>();
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec,
            (slot, ebHash) -> Optional.ofNullable(held.get()),
            null,
            0,
            (announceSlot, ebHash) -> false);
    sink.setClosureRepairQueue((announceSlot, ebHash, point) -> queued.add(announceSlot));

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1,
            100,
            filled(32, 1),
            SyntheticLeiosBlocks.announcement(filled(32, 0x0E), 1082),
            false,
            null,
            List.of());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2,
            111,
            announcer.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    sink.applyBlock(at(100, announcer.headerHash()), announcer.block());

    // (-) the closure is not available: held, nothing applied, repair queue told.
    assertThrows(
        LeiosClosureNotHeldException.class,
        () -> sink.applyBlock(at(111, certRb.headerHash()), certRb.block()));
    assertEquals(1, rec.calls2, "only the announcer: the cert block is not applied body-only");
    assertEquals(0, rec.calls3, "and nothing folded");
    assertEquals(List.of(100L), queued, "the closure stays on the repair queue");

    // (+) the closure lands (the repair queue / fetch obtained it): the same block now folds.
    held.set(closure);
    sink.applyBlock(at(111, certRb.headerHash()), certRb.block());
    assertEquals(1, rec.calls3, "closure THEN the cert block, through the 3-arg apply");
    assertSame(closure, rec.ebSeen);
    assertEquals(1, rec.calls2, "no body-only apply for the cert block");
  }
}
