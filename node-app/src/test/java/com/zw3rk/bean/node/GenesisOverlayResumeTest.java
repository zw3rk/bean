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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.node.GenesisOverlayResume.Action;
import java.util.Optional;
import java.util.function.Predicate;
import org.junit.jupiter.api.Test;

/**
 * The pure snapshot-less resume decision (#74/#75/#84 follow-up): whether a reopened from-genesis
 * UTxO overlay's durable runs can be re-followed over as-is, must be realigned down to the
 * chain-store tip first, or must be reset to genesis and rebuilt. All four outcomes are exercised —
 * the reconcilable cases ({@code RESUME}), the benign ahead-on-the-same-chain case ({@code
 * REALIGN_TO_TIP}), and the genuine divergences ({@code RESET_TO_GENESIS}) — so neither the
 * magic-164 stale-resume bug nor the ahead-checkpoint genesis-rebuild bug can regress.
 */
final class GenesisOverlayResumeTest {

  private static LedgerPoint at(long slot, int hashFill) {
    byte[] hash = new byte[32];
    java.util.Arrays.fill(hash, (byte) hashFill);
    return new LedgerPoint(slot, hash);
  }

  // ----------------------------------------------------------- must NOT reset

  @Test
  void noOverlayPointNeverResets() {
    assertFalse(
        GenesisOverlayResume.mustResetToGenesis(Optional.empty(), Optional.empty()),
        "a fresh/empty overlay has no point to be stale");
  }

  @Test
  void genesisCheckpointNeverResets() {
    // A slot-0 (genesis/origin) checkpoint has no durable runs to be stale — reconcilable
    // regardless
    // of the chain store.
    assertFalse(
        GenesisOverlayResume.mustResetToGenesis(
            Optional.of(at(0, 0)), Optional.of(at(1_000, 0xAB))),
        "a genesis checkpoint is always reconcilable");
  }

  @Test
  void overlayExactlyAtTheChainStoreTipDoesNotReset() {
    // The clean resume: the reopened runs end exactly at the chain store's tip (slot + hash) — the
    // next follow picks up cleanly over them.
    assertFalse(
        GenesisOverlayResume.mustResetToGenesis(
            Optional.of(at(2_341_791L, 0xCD)), Optional.of(at(2_341_791L, 0xCD))),
        "overlay point == chain-store tip → reconcilable, no reset");
  }

  // ------------------------------------------------------- REALIGN to the tip

  @Test
  void overlayAheadOfTheChainStoreTipRealignsToTip() {
    // #84: the benign volatile-lost restart — #83's periodic persist checkpointed the overlay at
    // its live tip, then a non-clean restart dropped the chain store's <k blocks so its durable tip
    // now lags the checkpoint, but both are on the SAME chain. The fix realigns the overlay DOWN to
    // the tip and re-follows the gap forward — it must NOT reset to genesis (which forced a full
    // ~17-minute from-genesis rebuild on every restart; live: checkpoint 2391390 vs tip 2343292).
    assertEquals(
        Action.REALIGN_TO_TIP,
        GenesisOverlayResume.decide(
            Optional.of(at(2_391_390L, 0xCD)),
            Optional.of(at(2_343_292L, 0x12)),
            p -> false,
            false,
            true), // AD15: the caller proved the descent from the tip
        "overlay ahead of a non-empty chain-store tip, descent proven → realign to the tip");
  }

  // AD15 (+): a proven-ahead checkpoint still realigns; (-) an unproven one — which a fork that
  // diverged below the tip also is — resets instead of preserving fork-built runs; (regression) the
  // boolean projection and the three-argument form carry no proof, so they reset.
  @Test
  void ad15_aheadCheckpointWithoutProofOfDescentResets() {
    Optional<LedgerPoint> overlay = Optional.of(at(2_391_390L, 0xCD));
    Optional<LedgerPoint> tip = Optional.of(at(2_343_292L, 0x12));
    assertEquals(
        Action.RESET_TO_GENESIS,
        GenesisOverlayResume.decide(overlay, tip, p -> false),
        "ahead of the tip with no proof the checkpoint extends it → reset, never a realign");
    assertEquals(
        Action.RESET_TO_GENESIS,
        GenesisOverlayResume.decide(overlay, tip, p -> false, false, false),
        "the explicit no-proof form resets");
    assertTrue(GenesisOverlayResume.mustResetToGenesis(overlay, tip));
    assertEquals(
        Action.REALIGN_TO_TIP,
        GenesisOverlayResume.decide(overlay, tip, p -> false, false, true),
        "(+) the proven ahead checkpoint still realigns");
    assertEquals(
        Action.RESUME,
        GenesisOverlayResume.decide(overlay, tip, p -> true, false, false),
        "(+) an on-chain checkpoint still resumes without any proof");
  }

  // --------------------------------------------------------------- MUST reset

  @Test
  void overlayAheadOfAnEmptyChainStoreResets() {
    // The live magic-164 "resume @0" case: durable runs frozen ahead while the chain store is
    // empty/wiped — there is no tip to realign onto, so the overlay resets to genesis rather than
    // re-following from slot 0 on top of the stale runs.
    assertEquals(
        Action.RESET_TO_GENESIS,
        GenesisOverlayResume.decide(
            Optional.of(at(2_341_791L, 0xCD)), Optional.empty(), p -> false),
        "a non-genesis overlay over an empty chain store has no tip to realign → reset to genesis");
    assertTrue(
        GenesisOverlayResume.mustResetToGenesis(
            Optional.of(at(2_341_791L, 0xCD)), Optional.empty()),
        "and the boolean projection agrees");
  }

  @Test
  void sameSlotDifferentHashResets() {
    // A divergent restart: same slot but a different block hash — the runs are on a different
    // chain. This is NOT "ahead" (equal slots), so it is a genuine fork: reset. The store holds a
    // (different) block at that slot, so onChain(overlay) is false.
    Predicate<LedgerPoint> onChain = p -> p.equals(at(1_000L, 0xBB));
    assertEquals(
        Action.RESET_TO_GENESIS,
        GenesisOverlayResume.decide(
            Optional.of(at(1_000L, 0xAA)), Optional.of(at(1_000L, 0xBB)), onChain),
        "same slot, different hash → a genuine fork → reset");
    assertTrue(
        GenesisOverlayResume.mustResetToGenesis(
            Optional.of(at(1_000L, 0xAA)), Optional.of(at(1_000L, 0xBB)), onChain),
        "and the boolean projection agrees a fork resets");
  }

  @Test
  void overlayBehindTipButOffChainResets() {
    // The checkpoint slot is BELOW the tip but the store does NOT hold the checkpoint's block (an
    // abandoned fork the local chain replaced) — off-chain, not a benign lag → reset.
    Predicate<LedgerPoint> onChain = p -> p.equals(at(2_000L, 0x22)); // only the tip is on-chain
    assertEquals(
        Action.RESET_TO_GENESIS,
        GenesisOverlayResume.decide(
            Optional.of(at(1_000L, 0xAA)), Optional.of(at(2_000L, 0x22)), onChain),
        "a checkpoint below the tip but off the store's chain → reset");
  }
}
