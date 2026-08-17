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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.CandidateFragment;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainExtension;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * BEAN-AR-20260818-01 (2026-08-18 full-codebase adversarial review) — <b>a header carrying an
 * implausibly-far-future slot must be refused before the verifier is entered.</b>
 *
 * <p>The {@code HeaderVerifier} wired into a live fragment ({@code PeerHeaderValidator}) evolves its
 * epoch nonce up to the header's epoch as its FIRST act — {@code tickTo(epochs.epochOf(slot))}, one
 * Blake2b {@code PraosNonces.tickEpoch} per epoch crossed — and only then checks the operational
 * cert, KES signature and VRF proof. The slot is a bare CBOR {@code uint} that {@code
 * CborReader.readUInt} accepts up to 2^63, so one 9-byte field in one unauthenticated RollForward
 * bought {@code epochOf(2^62)} ≈ 10¹³ hash+allocate iterations: days of a carrier thread at 100%
 * CPU, per adversarial follow peer, <em>and</em> held under this fragment's monitor (extend()
 * verifies inside it), so the fragment's rollback/snapshot/teardown blocked with it. No cryptography
 * and no quota was needed to trigger it.
 *
 * <p>These tests assert the BOUND, not a duration: the verifier — the sole entry to that loop — is
 * never invoked for an out-of-range slot, and the honest slot ranges a conforming peer produces are
 * still admitted.
 */
final class Regression_ar20260818_01_far_future_header_slot {

  private static final byte[] ANCHOR = filled(32, 0x00);

  /**
   * The mainnet slot an adversary would have to beat to be refused for the wrong reason: bean's live
   * networks sit near here (mainnet, 2026), far below the {@code 2^31} ceiling.
   */
  private static final long LIVE_MAINNET_SLOT = 165_000_000L;

  /** The report's exemplar: {@code epochOf(2^62)} ≈ 1.07e13 epoch ticks on mainnet's schedule. */
  private static final long ADVERSARIAL_SLOT = 1L << 62;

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

  private static byte[] hashOf(BlockHeader h) {
    return Blake2b.hash256(h.rawHeader());
  }

  /**
   * The live shape: the anchor is our own committed tip, so its slot is authoritative. A 2^62 slot
   * must not reach the verifier at all — that is the entry to the pre-crypto epoch-tick loop.
   */
  @Test
  void aFarFutureSlotNeverReachesTheVerifier() {
    AtomicInteger verifierCalls = new AtomicInteger();
    CandidateFragment frag =
        new CandidateFragment(
            new ChainExtension.Parent(40, LIVE_MAINNET_SLOT, ANCHOR),
            h -> {
              verifierCalls.incrementAndGet();
              return true; // models a peer whose header would pass every crypto check
            },
            100,
            null,
            /* enforceExactChainExtensions= */ false);

    assertFalse(
        frag.extend(header(41, ADVERSARIAL_SLOT, ANCHOR, 1)),
        "a 2^62 slot must be refused at admission");
    assertEquals(
        0,
        verifierCalls.get(),
        "the verifier — and with it the unbounded pre-crypto epoch-tick loop — must never be"
            + " entered for an out-of-range slot");
    assertTrue(frag.isEmpty(), "nothing was admitted");
  }

  /**
   * The bootstrap shape: an unpositioned ({@code hashOnly}) anchor carries no slot to measure an
   * advance against, and a peer learns that anchor hash from our own findIntersect — so the absolute
   * ceiling has to hold on its own, and it has to hold repeatedly (a RollBackward to the anchor
   * empties the fragment and lets the peer retry).
   */
  @Test
  void anUnpositionedAnchorStillRefusesAnImplausibleAbsoluteSlot() {
    AtomicInteger verifierCalls = new AtomicInteger();
    CandidateFragment frag =
        new CandidateFragment(ANCHOR, h -> verifierCalls.incrementAndGet() > 0, 100);

    for (int attempt = 0; attempt < 3; attempt++) {
      assertFalse(
          frag.extend(header(1, ADVERSARIAL_SLOT, ANCHOR, attempt)),
          "attempt " + attempt + ": a 2^62 slot must be refused off a hash-only anchor too");
    }
    assertEquals(0, verifierCalls.get(), "no attempt may enter the verifier");

    // The same anchor still admits a header dated where the live networks actually are.
    assertTrue(
        frag.extend(header(1, LIVE_MAINNET_SLOT, ANCHOR, 9)),
        "a header at the live mainnet slot is conforming and must still be admitted");
    assertEquals(1, verifierCalls.get());
  }

  /**
   * The bound must not narrow what a conforming peer can send. The fragment walks a chain header by
   * header, so what it bounds is the gap between CONSECUTIVE blocks: 50 days of empty slots is far
   * beyond anything Praos produces on mainnet ({@code 0.95^4.32e6}) and covers a devnet stopped for
   * weeks and then resumed on the same chain.
   */
  @Test
  void aFiftyDayInterBlockGapIsStillAdmittedAndOneSlotMoreIsNot() {
    AtomicInteger verifierCalls = new AtomicInteger();
    CandidateFragment frag =
        new CandidateFragment(
            new ChainExtension.Parent(40, LIVE_MAINNET_SLOT, ANCHOR),
            h -> verifierCalls.incrementAndGet() > 0,
            100,
            null,
            /* enforceExactChainExtensions= */ false);

    // One slot past the bound is refused without entering the verifier …
    assertFalse(
        frag.extend(header(41, LIVE_MAINNET_SLOT + 4_320_001L, ANCHOR, 1)),
        "50 days + 1 slot over the parent is refused");
    assertEquals(0, verifierCalls.get());

    // … and exactly at the bound is admitted.
    BlockHeader atBound = header(41, LIVE_MAINNET_SLOT + 4_320_000L, ANCHOR, 2);
    assertTrue(frag.extend(atBound), "a 50-day inter-block gap is still conforming");
    assertEquals(1, verifierCalls.get());

    // The bound then measures from the new tip, not from the anchor — a normal 20-second gap on top
    // of an already-large one is unaffected.
    assertTrue(
        frag.extend(header(42, LIVE_MAINNET_SLOT + 4_320_020L, hashOf(atBound), 3)),
        "the next header is measured against the new tip");
    assertEquals(2, verifierCalls.get());
  }
}
