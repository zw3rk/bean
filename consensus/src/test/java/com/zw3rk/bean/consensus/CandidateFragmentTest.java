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
import java.util.Arrays;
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
}
