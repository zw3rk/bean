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
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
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
        new EbFoldingBlockSink(rec, slot -> slot == 100 ? Optional.of(closure) : Optional.empty());

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1, 100, filled(32, 1), SyntheticLeiosBlocks.announcement(filled(32, 0x0E), 1082),
            false, null, List.of());
    sink.applyBlock(at(100, announcer.headerHash()), announcer.block());

    // A plain (non-certifying) successor at a later slot — still nothing folds.
    SyntheticLeiosBlocks.Built plain =
        SyntheticLeiosBlocks.v2Block(
            2, 120, announcer.headerHash(), null, false, null, List.of());
    sink.applyBlock(at(120, plain.headerHash()), plain.block());

    assertEquals(2, rec.calls2, "both blocks applied BODY-ONLY");
    assertEquals(0, rec.calls3, "an uncertified EB's closure must NEVER be folded");
  }

  @Test
  void certifiedEbFoldsExactlyOnceAtTheCertRb() {
    Recording rec = new Recording();
    List<byte[]> closure = List.of(new byte[] {1, 2}, new byte[] {3});
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(rec, slot -> slot == 100 ? Optional.of(closure) : Optional.empty());

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1, 100, filled(32, 1), SyntheticLeiosBlocks.announcement(filled(32, 0x0E), 1082),
            false, null, List.of());
    sink.applyBlock(at(100, announcer.headerHash()), announcer.block());
    assertEquals(1, rec.calls2, "the announcing RB itself applies body-only");
    assertEquals(0, rec.calls3);

    // The direct child certifies (header flag; empty body) — the closure folds HERE, once,
    // through the 3-arg apply (closure THEN the cert block, one undo frame).
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2, 111, announcer.headerHash(), null, true, filled(50, 0x77), List.of());
    sink.applyBlock(at(111, certRb.headerHash()), certRb.block());
    assertEquals(1, rec.calls3, "the closure folds exactly once, at the CertRB");
    assertSame(closure, rec.ebSeen, "the exact held closure is folded through");
    assertEquals(1, rec.calls2, "no extra body-only apply for the cert block");
  }

  @Test
  void certBlockWithMissingClosureParksThenAppliesWhenItArrives() {
    Recording rec = new Recording();
    AtomicReference<List<byte[]>> held = new AtomicReference<>(null);
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(rec, slot -> Optional.ofNullable(held.get()));

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1, 100, filled(32, 1), SyntheticLeiosBlocks.announcement(filled(32, 0x0E), 1082),
            false, null, List.of());
    sink.applyBlock(at(100, announcer.headerHash()), announcer.block());

    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2, 111, announcer.headerHash(), null, true, filled(50, 0x77), List.of());
    // Closure missing ⇒ PARK (throw) — never apply-as-empty (upstream bug #2114).
    assertThrows(
        IllegalStateException.class,
        () -> sink.applyBlock(at(111, certRb.headerHash()), certRb.block()),
        "a cert block without its closure parks");
    assertEquals(1, rec.calls2, "only the announcer was applied");
    assertEquals(0, rec.calls3, "nothing was folded for the parked cert block");

    // The WP4 pull lands the closure — the retried adoption now applies closure + cert block.
    List<byte[]> closure = List.of(new byte[] {9});
    held.set(closure);
    sink.applyBlock(at(111, certRb.headerHash()), certRb.block());
    assertEquals(1, rec.calls3, "the retried cert block folds the arrived closure");
    assertSame(closure, rec.ebSeen);
  }

  @Test
  void parentResolvesThroughTheFallbackWhenTheRegistryMisses() {
    // A resume right AT a cert block: the announcer was adopted before this process started, so
    // the in-memory registry misses — the ChainDb-header fallback resolves the announce slot.
    Recording rec = new Recording();
    List<byte[]> closure = List.of(new byte[] {5});
    byte[] announcerHash = filled(32, 0x0A);
    ConcurrentHashMap<String, Long> chainDbAnnouncers = new ConcurrentHashMap<>();
    chainDbAnnouncers.put(java.util.HexFormat.of().formatHex(announcerHash), 100L);
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec,
            slot -> slot == 100 ? Optional.of(closure) : Optional.empty(),
            hash ->
                Optional.ofNullable(
                    chainDbAnnouncers.get(java.util.HexFormat.of().formatHex(hash))),
            0,
            EbFoldingBlockSink.MissingClosurePolicy.PARK_THROW);

    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(2, 111, announcerHash, null, true, filled(50, 0x77),
            List.of());
    sink.applyBlock(at(111, certRb.headerHash()), certRb.block());
    assertEquals(1, rec.calls3, "the fallback-resolved closure folds at the cert block");
  }

  @Test
  void loudSkipPolicyAppliesBodyOnlyOnTheReplayPath() {
    // The boot replay cannot park (no peer to pull from mid-replay): LOUD_SKIP banners the
    // divergence and applies body-only — never silently, never as a resolved-empty closure.
    Recording rec = new Recording();
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(
            rec,
            slot -> Optional.empty(),
            null,
            0,
            EbFoldingBlockSink.MissingClosurePolicy.LOUD_SKIP);

    SyntheticLeiosBlocks.Built announcer =
        SyntheticLeiosBlocks.v2Block(
            1, 100, filled(32, 1), SyntheticLeiosBlocks.announcement(filled(32, 0x0E), 1082),
            false, null, List.of());
    SyntheticLeiosBlocks.Built certRb =
        SyntheticLeiosBlocks.v2Block(
            2, 111, announcer.headerHash(), null, true, filled(50, 0x77), List.of());
    sink.applyBlock(at(100, announcer.headerHash()), announcer.block());
    sink.applyBlock(at(111, certRb.headerHash()), certRb.block());
    assertEquals(2, rec.calls2, "replay: announcer + cert block applied body-only (bannered)");
    assertEquals(0, rec.calls3);
  }

  @Test
  void nonDijkstraAndUndecodableBlocksApplyBodyOnly() {
    Recording rec = new Recording();
    EbFoldingBlockSink sink =
        new EbFoldingBlockSink(rec, slot -> Optional.of(List.of(new byte[] {1})));
    sink.applyBlock(at(100, filled(32, 2)), new byte[] {9}); // undecodable
    assertEquals(1, rec.calls2, "undecodable ⇒ plain body-only apply, never a fold");
    assertEquals(0, rec.calls3);
  }

  @Test
  void rollbackAndAppliedPointPassThroughToTheDelegate() {
    Recording rec = new Recording();
    EbFoldingBlockSink sink = new EbFoldingBlockSink(rec, slot -> Optional.empty());

    sink.rollbackTo(at(5, new byte[32]));
    assertEquals(1, rec.rollbacks, "rollback forwards to the delegate");
    assertEquals(
        42, sink.appliedPoint().orElseThrow().slot(), "appliedPoint forwards the resume point");
    assertTrue(sink.appliedPoint().isPresent());
  }
}
