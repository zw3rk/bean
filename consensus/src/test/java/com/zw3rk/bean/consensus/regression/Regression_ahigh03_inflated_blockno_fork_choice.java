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
import com.zw3rk.bean.consensus.ChainOrder;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainExtension;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;

/**
 * A-HIGH-03 (2026-08-17 pre-publication review) — <b>an inflated {@code block_number} header must
 * not reach fork choice.</b>
 *
 * <p>{@code block_number} is the first clause of the Praos order ({@link
 * ChainOrder#preferCandidate}) but no cryptographic check covers it: {@code HeaderValidator}
 * decodes field 0 and discards it, and {@link SelectView#from} copies it verbatim. Before this fix
 * the only succession check ({@code ChainExtension.isExtension}) ran solely under the owner-gated
 * {@code enforceExactChainExtensions} flag, which is <b>default OFF</b> — so a pool with one elected
 * slot could forge a KES/VRF-valid header linking to the honest tip but stamped {@code block_number
 * = tip + 10^6}, win clause 1, and pin bean on a one-block fork it could never leave (every honest
 * successor at {@code tip+1, tip+2, …} loses clause 1 forever).
 *
 * <p>The fix enforces {@code parent.blockNo + 1} at candidate admission on the DEFAULT path, keyed
 * off whether the parent's position is authoritative rather than off the owner gate — so the
 * hash-only anchor callers ({@code ChainExtension.Parent.hashOnly}, {@code positioned=false}) keep
 * working.
 */
final class Regression_ahigh03_inflated_blockno_fork_choice {

  private static final byte[] ANCHOR = filled(32, 0x00);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A Conway header linking to {@code prevHash}, distinct raw bytes via {@code seed}. */
  private static BlockHeader header(long blockNo, long slot, byte[] prevHash, int seed) {
    byte[] raw =
        new byte[] {
          (byte) seed, (byte) (seed >> 8), (byte) blockNo, (byte) slot, (byte) (slot >> 8)
        };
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
   * (−) The attack: bean's chain is at block 40 (the fragment's authoritative anchor); the
   * adversary is crypto-valid and correctly linked but claims {@code 40 + 10^6}. It must be refused
   * at admission — with the owner gate OFF, which is the deployed default — so it never becomes a
   * candidate tip fork choice can prefer.
   */
  @Test
  void anInflatedBlockNumberIsRefusedOnTheDefaultPath() {
    AtomicInteger cryptoCalls = new AtomicInteger();
    CandidateFragment frag =
        new CandidateFragment(
            new ChainExtension.Parent(40, 400, ANCHOR),
            h -> {
              cryptoCalls.incrementAndGet();
              return true; // a genuinely KES/VRF-valid, correctly linked signed header
            },
            100,
            null,
            /* enforceExactChainExtensions= */ false); // the DEPLOYED default posture

    BlockHeader inflated = header(40 + 1_000_000, 401, ANCHOR, 7);
    assertFalse(frag.extend(inflated), "an inflated block_number must not be admitted");
    assertTrue(frag.tip().isEmpty(), "nothing is published to fork choice");
    assertEquals(0, cryptoCalls.get(), "context rejects before the rollback-able crypto state");

    // Proof that admission is the only defence: had it been admitted, clause 1 would have preferred
    // it over our tip, and no honest successor could ever beat it.
    SelectView ours = new SelectView(40, 400, filled(28, 0x11), 0L, filled(64, 0x22));
    ChainOrder order = ChainOrder.conway();
    assertTrue(
        order.preferCandidate(ours, SelectView.from(inflated)),
        "sanity: clause 1 would have preferred the inflated tip");
    SelectView honestSuccessor = SelectView.from(header(41, 401, ANCHOR, 8));
    assertFalse(
        order.preferCandidate(SelectView.from(inflated), honestSuccessor),
        "sanity: an honest successor could never win it back");
  }

  /** (−) The same refusal one header deep, where the parent is an in-fragment tip. */
  @Test
  void anInflatedBlockNumberIsRefusedAgainstAnInFragmentTip() {
    CandidateFragment frag = new CandidateFragment(ANCHOR, h -> true, 100);
    BlockHeader h1 = header(1, 10, ANCHOR, 1);
    assertTrue(frag.extend(h1), "the honest first header is admitted");
    assertFalse(
        frag.extend(header(1 + 1_000_000, 11, hashOf(h1), 2)),
        "an inflated successor to the fragment tip is refused");
    assertEquals(1, frag.tip().orElseThrow().blockNo(), "the fragment tip is unchanged");
  }

  /** (+) The honest successor is admitted, and the chain keeps extending one block at a time. */
  @Test
  void theCorrectSuccessorIsAdmitted() {
    CandidateFragment frag =
        new CandidateFragment(
            new ChainExtension.Parent(40, 400, ANCHOR),
            h -> true,
            100,
            null,
            /* enforceExactChainExtensions= */ false);
    BlockHeader h41 = header(41, 401, ANCHOR, 41);
    BlockHeader h42 = header(42, 402, hashOf(h41), 42);
    assertTrue(frag.extend(h41), "N+1 off a positioned anchor is admitted");
    assertTrue(frag.extend(h42), "and the next successor too");
    assertEquals(42, frag.tip().orElseThrow().blockNo());
    assertEquals(2, frag.size());
  }

  /**
   * (+) The hash-only anchor path still works. {@code ChainExtension.Parent.hashOnly} exists for
   * callers that do NOT know the anchor's position (a snapshot/fallback start point): a positioned
   * rule over it would refuse every header and strand the peer. Such a fragment must still admit
   * its first header on hash linkage alone — and must then hold the rest of the suffix to exact
   * succession, since the fragment tip is authoritative from then on.
   */
  @Test
  void theHashOnlyAnchorPathStillAdmitsItsFirstHeaderThenEnforcesSuccession() {
    CandidateFragment frag = new CandidateFragment(ANCHOR, h -> true, 100); // hashOnly anchor
    BlockHeader first = header(9_000_000, 10, ANCHOR, 1);
    assertTrue(
        frag.extend(first),
        "an unpositioned anchor has no block number to succeed — hash linkage admits it");
    assertEquals(9_000_000, frag.tip().orElseThrow().blockNo());
    assertFalse(
        frag.extend(header(9_000_000 + 1_000_000, 11, hashOf(first), 2)),
        "but from the second header on the tip IS authoritative, so an inflation is refused");
    BlockHeader second = header(9_000_001, 11, hashOf(first), 3);
    assertTrue(frag.extend(second), "and the exact successor is admitted");
    assertEquals(2, frag.size());
  }
}
