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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainExtension;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * Stage C1: {@link CandidateFragment} — a per-peer anchored, bounded sequence of validated headers
 * with its tip {@link SelectView}, maintained from a peer's ChainSync stream (extend on
 * RollForward, truncate on RollBackward). The Praos validation itself is injected (a {@code
 * HeaderVerifier}); here we pin the fragment bookkeeping: linkage, the bounded sliding window,
 * truncation, and rejection of an invalid header. See lode/plan/chain-selection-multi-peer.md §C1.
 */
final class CandidateFragmentTest {

  private static final byte[] ANCHOR = filled(32, 0x00);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A Conway header linking to {@code prevHash}, with a distinct raw body via {@code seed}. */
  private static BlockHeader header(long blockNo, long slot, byte[] prevHash, int seed) {
    byte[] raw = new byte[] {(byte) seed, (byte) (seed >> 8), (byte) blockNo, (byte) slot};
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        blockNo,
        slot,
        prevHash,
        filled(28, 0x11), // issuer
        filled(64, 0x33), // vrf output
        1L, // bodySize
        filled(32, 0x44), // bodyHash
        0L, // opcert counter
        9L,
        0L,
        raw);
  }

  /** The hash a header links by (its identity) — Blake2b-256 of the raw header, as on the wire. */
  private static byte[] hashOf(BlockHeader h) {
    return Blake2b.hash256(h.rawHeader());
  }

  /** Accept-everything verifier. */
  private static CandidateFragment acceptAll() {
    return new CandidateFragment(ANCHOR, h -> true, 100);
  }

  @Test
  void extendsWithLinkingHeaders() {
    CandidateFragment frag = acceptAll();
    BlockHeader h1 = header(1, 10, ANCHOR, 1);
    BlockHeader h2 = header(2, 11, hashOf(h1), 2);

    assertTrue(frag.extend(h1));
    assertTrue(frag.extend(h2));
    assertEquals(2, frag.size());
    assertEquals(2, frag.tip().orElseThrow().blockNo());
    assertArrayEquals(hashOf(h2), frag.tipHash().orElseThrow());
  }

  @Test
  void rejectsANonLinkingHeader() {
    CandidateFragment frag = acceptAll();
    BlockHeader h1 = header(1, 10, ANCHOR, 1);
    frag.extend(h1);
    // h2's prevHash is wrong — it does not extend the fragment tip.
    BlockHeader h2 = header(2, 11, filled(32, 0x99), 2);
    assertFalse(frag.extend(h2));
    assertEquals(1, frag.size(), "the fragment is unchanged");
  }

  @Test
  void rejectsAnInvalidHeaderFromTheVerifier() {
    // A header that links but fails Praos validation must NOT be admitted.
    CandidateFragment frag = new CandidateFragment(ANCHOR, h -> h.blockNo() != 2, 100);
    BlockHeader h1 = header(1, 10, ANCHOR, 1);
    BlockHeader h2 = header(2, 11, hashOf(h1), 2); // links, but the verifier rejects blockNo 2
    assertTrue(frag.extend(h1));
    assertFalse(frag.extend(h2), "an invalid header is rejected");
    assertEquals(1, frag.size());
  }

  @Test
  void exactContextRejectsHeightGapsBeforeCryptoStateAndKeepsNPlusOneLive() {
    AtomicInteger cryptoCalls = new AtomicInteger();
    CandidateFragment frag =
        new CandidateFragment(
            new ChainExtension.Parent(40, 400, ANCHOR),
            header -> {
              cryptoCalls.incrementAndGet();
              return true; // models a crypto-valid, correctly-linked signed header
            },
            100,
            null,
            /* enforceExactChainExtensions= */ true);

    assertFalse(frag.extend(header(42, 401, ANCHOR, 42)), "N+2 is rejected");
    assertFalse(frag.extend(header(40, 401, ANCHOR, 40)), "repeated N is rejected");
    assertFalse(
        frag.extend(header(Long.MAX_VALUE, 401, ANCHOR, 99)), "inflated height is rejected");
    assertEquals(0, cryptoCalls.get(), "context rejects before the rollback-able crypto state");
    assertTrue(frag.isEmpty(), "no invalid candidate is published to fork choice");

    BlockHeader exact = header(41, 401, ANCHOR, 41);
    assertTrue(frag.extend(exact), "N+1 remains live");
    assertEquals(1, cryptoCalls.get());
    assertFalse(
        frag.extend(header(43, 402, hashOf(exact), 43)), "an internal branch gap is rejected");
    assertEquals(1, cryptoCalls.get(), "the rejected internal gap does not advance crypto state");
    assertEquals(41, frag.tip().orElseThrow().blockNo());
  }

  @Test
  void emptyFragmentHasNoTip() {
    CandidateFragment frag = acceptAll();
    assertTrue(frag.tip().isEmpty());
    assertArrayEquals(ANCHOR, frag.anchorHash());
  }

  @Test
  void truncatesOnRollbackToAHeaderInTheFragment() {
    CandidateFragment frag = acceptAll();
    BlockHeader h1 = header(1, 10, ANCHOR, 1);
    BlockHeader h2 = header(2, 11, hashOf(h1), 2);
    BlockHeader h3 = header(3, 12, hashOf(h2), 3);
    frag.extend(h1);
    frag.extend(h2);
    frag.extend(h3);

    assertTrue(frag.rollback(hashOf(h1)));
    assertEquals(1, frag.size());
    assertEquals(1, frag.tip().orElseThrow().blockNo());

    // Then it can extend again from the new tip with a fresh branch.
    BlockHeader h2b = header(2, 11, hashOf(h1), 99);
    assertTrue(frag.extend(h2b));
    assertArrayEquals(hashOf(h2b), frag.tipHash().orElseThrow());
  }

  @Test
  void rollbackToTheAnchorEmptiesTheFragment() {
    CandidateFragment frag = acceptAll();
    BlockHeader h1 = header(1, 10, ANCHOR, 1);
    frag.extend(h1);
    assertTrue(frag.rollback(ANCHOR));
    assertTrue(frag.tip().isEmpty());
  }

  @Test
  void rollbackBelowTheAnchorIsRefused() {
    // A RollBackward to a point not in the fragment (below the anchor) means a deeper reorg — the
    // caller must re-intersect; the fragment reports it cannot honour the rollback.
    CandidateFragment frag = acceptAll();
    frag.extend(header(1, 10, ANCHOR, 1));
    assertFalse(frag.rollback(filled(32, 0x77)));
  }

  @Test
  void slidesTheBoundedWindowAdvancingTheAnchor() {
    // A fragment bounded to 3 headers: a 4th extension drops the oldest and advances the anchor to
    // it, so the fragment is a sliding window of the most recent headers (a reorg is bounded by k).
    CandidateFragment frag = new CandidateFragment(ANCHOR, h -> true, 3);
    BlockHeader h1 = header(1, 10, ANCHOR, 1);
    BlockHeader h2 = header(2, 11, hashOf(h1), 2);
    BlockHeader h3 = header(3, 12, hashOf(h2), 3);
    BlockHeader h4 = header(4, 13, hashOf(h3), 4);
    frag.extend(h1);
    frag.extend(h2);
    frag.extend(h3);
    frag.extend(h4);

    assertEquals(3, frag.size(), "bounded to 3 headers");
    assertEquals(4, frag.tip().orElseThrow().blockNo());
    assertArrayEquals(hashOf(h1), frag.anchorHash(), "the anchor advanced to the dropped header");
  }

  // #184: with a CommittedChain oracle the window HOLDS its anchor at our committed tip during a
  // forward catch-up — it must NOT slide the anchor above a header we have not committed. Otherwise
  // a
  // chain merely >k AHEAD of us races the anchor past our tip and the reorg executor loses its
  // stored
  // common ancestor, misreading the catch-up as an unrecoverable ">k fork" (the live leios wedge).
  @Test
  void holdsAnchorAtTheCommittedTipDuringAForwardCatchUp() {
    // The anchor (our committed tip) is on our chain; the streamed suffix is NOT yet committed.
    CandidateFragment frag =
        new CandidateFragment(
            ANCHOR, h -> true, /* maxLength= */ 3, hash -> Arrays.equals(hash, ANCHOR));
    BlockHeader h1 = header(1, 10, ANCHOR, 1);
    BlockHeader h2 = header(2, 11, hashOf(h1), 2);
    BlockHeader h3 = header(3, 12, hashOf(h2), 3);
    BlockHeader h4 = header(4, 13, hashOf(h3), 4); // the 4th would slide a pure k=3 window
    BlockHeader h5 = header(5, 14, hashOf(h4), 5);
    assertTrue(frag.extend(h1));
    assertTrue(frag.extend(h2));
    assertTrue(frag.extend(h3));
    assertTrue(frag.extend(h4));
    assertTrue(frag.extend(h5));

    // The window exceeds maxLength (5 > 3) BUT the anchor is held at our committed tip, so the
    // reorg
    // executor still sees a stored common ancestor (ANCHOR) and every uncommitted header is
    // retained.
    assertEquals(5, frag.size(), "un-committed suffix is held, not dropped");
    assertArrayEquals(ANCHOR, frag.anchorHash(), "the anchor stays at our committed tip");
    assertEquals(5, frag.tip().orElseThrow().blockNo());
  }

  // #184: the held anchor slides forward again the moment we ADOPT — a header that becomes
  // committed
  // is safe to drop, so the window shrinks back toward maxLength as catch-up progresses.
  @Test
  void anchorSlidesForwardAsHeadersAreCommitted() {
    BlockHeader h1 = header(1, 10, ANCHOR, 1);
    BlockHeader h2 = header(2, 11, hashOf(h1), 2);
    BlockHeader h3 = header(3, 12, hashOf(h2), 3);
    BlockHeader h4 = header(4, 13, hashOf(h3), 4);
    // A mutable "committed set": ANCHOR, then we adopt h1 and h2.
    java.util.Set<String> committedHex = new java.util.HashSet<>();
    committedHex.add(hex(ANCHOR));
    CandidateFragment frag =
        new CandidateFragment(
            ANCHOR, h -> true, /* maxLength= */ 2, hash -> committedHex.contains(hex(hash)));
    frag.extend(h1);
    frag.extend(h2);
    frag.extend(h3); // size 3 > 2, but h1 not committed yet → held, anchor stays ANCHOR
    assertArrayEquals(ANCHOR, frag.anchorHash(), "held while the oldest is un-committed");
    assertEquals(3, frag.size());

    // Adopt h1 and h2 (they land on our committed chain); the next extension may now slide off
    // them.
    committedHex.add(hex(hashOf(h1)));
    committedHex.add(hex(hashOf(h2)));
    frag.extend(h4); // drops h1 then h2 (both committed), holds at h3 (un-committed)
    assertArrayEquals(
        hashOf(h2), frag.anchorHash(), "anchor advanced to the last committed header");
    assertEquals(2, frag.size(), "the committed prefix slid off, back to the window bound");
  }

  private static String hex(byte[] b) {
    return java.util.HexFormat.of().formatHex(b);
  }
}
