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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Regression (defence-in-depth, #78 family): {@link PeerHeaderValidator} must be <b>idempotent per
 * slot</b> when folding η, mirroring the guard {@link HeaderMonitor} already carries. The
 * multi-peer follow loop can re-deliver a block already folded (catch-up→live overlap, batch
 * re-fetch, a roll-forward over already-seen headers). Without a guard the validator re-folds the
 * duplicate's VRF contribution into the evolving/candidate nonce, <b>double-counting</b> it —
 * corrupting the next self-evolved epoch nonce η exactly as the live G1 keystone bug did on the
 * {@code HeaderMonitor} path (2026-06-17 Preview, ~82% of an epoch's headers VRF-false-rejected).
 *
 * <p>The guard must also survive a rollback: after {@link PeerHeaderValidator#rollbackTo} rewinds
 * over folded headers, the same headers on the adopted fork must fold again (the guard is reset to
 * the rollback point), else a reorg would silently drop their η contribution.
 */
final class Regression_peer_validator_duplicate_block_double_fold {

  private static final byte[] ISSUER = filled(28, 0xA1);
  // Epoch length 10, stability window 2 ⇒ boundary at slot 10, candidate freezes at slot ≥ 8.
  private static final EpochSchedule TEN_SLOT_EPOCHS = new EpochSchedule(10, 0, 0, 10);
  private static final long STABILITY_WINDOW = 2L;

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static PraosNonces seed() {
    return new PraosNonces(
        new Nonce(filled(32, 0x01)),
        new Nonce(filled(32, 0x02)),
        new Nonce(filled(32, 0x03)),
        new Nonce(filled(32, 0x04)),
        new Nonce(filled(32, 0x05)));
  }

  private static PeerHeaderValidator validator() {
    return new PeerHeaderValidator(
        seed(),
        0L,
        new HashMap<>(),
        -1L, // snapshotEpoch: no static-stake leadership gate
        Map.<String, PoolDistribution.PoolStake>of(),
        TEN_SLOT_EPOCHS,
        STABILITY_WINDOW,
        (rawHeader, epochNonce, sigma, checkLeadership, registeredVrfKeyHash) -> true, // accept-all: exercise the fold
        2160);
  }

  private static BlockHeader headerWithPrev(long slot, int vrfFill, byte[] prevHash) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA,
        slot, // blockNo (irrelevant to the fold)
        slot,
        prevHash,
        ISSUER,
        filled(64, vrfFill), // per-block-distinct VRF output
        1L,
        filled(32, 0x44),
        0L, // opcert counter
        9L,
        0L,
        new byte[] {(byte) vrfFill, (byte) slot}); // opaque rawHeader
  }

  /**
   * A linked chain across the 0→1 boundary: each block's prev-hash is the previous block's hash.
   * The epoch-0 blocks (slots 5/6/7) are all before the candidate freeze (slot 8 = boundary 10 −
   * window 2), so each folds into the candidate and so affects the next epoch nonce η(1).
   */
  private static List<BlockHeader> linkedChain() {
    int[][] plan = {{5, 0x20}, {6, 0x21}, {7, 0x22}, {15, 0x23}};
    List<BlockHeader> chain = new ArrayList<>();
    byte[] prev = filled(32, 0x66);
    for (int[] p : plan) {
      BlockHeader h = headerWithPrev(p[0], p[1], prev);
      chain.add(h);
      prev = h.headerHash();
    }
    return chain;
  }

  @Test
  void regression_aDuplicateFoldedHeaderDoesNotCorruptTheEpochNonce() {
    List<BlockHeader> chain = linkedChain();

    // Clean fold across the boundary → the correct self-evolved η(1).
    PeerHeaderValidator clean = validator();
    clean.fastForwardThrough(chain);
    byte[] cleanEta = clean.epochNonce();

    // Same span, but the epoch-0 block at slot 7 is re-delivered (the live re-delivery the guard
    // must absorb). Re-folding double-counts its VRF contribution → a different, wrong η.
    PeerHeaderValidator dup = validator();
    dup.fastForwardThrough(
        List.of(chain.get(0), chain.get(1), chain.get(1), chain.get(2), chain.get(3)));

    assertArrayEquals(
        cleanEta,
        dup.epochNonce(),
        "a re-delivered header must not change the next epoch nonce η (no double-fold)");
  }

  @Test
  void positive_distinctHeadersEachAdvanceTheEpochNonce() {
    List<BlockHeader> chain = linkedChain();

    PeerHeaderValidator two = validator();
    two.fastForwardThrough(List.of(chain.get(0), chain.get(1), chain.get(3)));

    PeerHeaderValidator three = validator();
    three.fastForwardThrough(chain); // the DISTINCT extra block at slot 7

    assertFalse(
        Arrays.equals(two.epochNonce(), three.epochNonce()),
        "a distinct extra header must fold and change η (the guard skips duplicates, not new"
            + " blocks)");
  }

  @Test
  void rollbackResetsTheGuardSoTheReorgTailFoldsAgain() {
    List<BlockHeader> chain = linkedChain();

    // The η a contiguous fold of the whole chain arrives at.
    PeerHeaderValidator reference = validator();
    reference.fastForwardThrough(chain);
    byte[] contiguousEta = reference.epochNonce();

    // Verify the chain, roll back over the last (boundary) block, then re-verify it — as a reorg
    // that re-adopts the same tail would. The guard must have been reset by the rollback, so the
    // tail folds again and η matches the contiguous fold (else its contribution is silently lost).
    PeerHeaderValidator v = validator();
    for (BlockHeader h : chain) {
      assertTrue(v.verify(h), "header admitted by accept-all crypto");
    }
    v.rollbackTo(chain.get(2).slot()); // undo the slot-15 (epoch-1) block
    assertTrue(v.verify(chain.get(3)), "the rolled-back tail block re-verifies");
    assertArrayEquals(
        contiguousEta,
        v.epochNonce(),
        "after a rollback the re-applied tail folds again (guard reset to the rollback point)");
  }

  @Test
  void lastFoldedSlotTracksTheHighestFoldedHeaderAndRewindsOnRollback() {
    List<BlockHeader> chain = linkedChain();
    PeerHeaderValidator v = validator();
    assertEquals(Long.MIN_VALUE, v.lastFoldedSlot(), "a fresh validator has folded nothing");
    v.fastForwardThrough(chain);
    assertEquals(15L, v.lastFoldedSlot(), "the guard tracks the highest folded slot (the tip's)");
    v.rollbackTo(chain.get(2).slot()); // roll back to slot 7
    assertEquals(7L, v.lastFoldedSlot(), "rollback rewinds the guard to the rollback point");
  }
}
