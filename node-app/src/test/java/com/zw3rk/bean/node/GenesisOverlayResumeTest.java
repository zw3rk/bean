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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The pure snapshot-less resume decision (#74/#75 follow-up): whether a reopened from-genesis UTxO
 * overlay's durable runs can be re-followed over, or must be reset to genesis and rebuilt. Both
 * polarities are exercised — the reconcilable cases (must NOT reset) and the stale/inconsistent
 * cases (MUST reset) — so the magic-164 stale-resume bug cannot regress.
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

  // --------------------------------------------------------------- MUST reset

  @Test
  void overlayAheadOfAnEmptyChainStoreResets() {
    // The live magic-164 "resume @0" case: durable runs frozen ahead while the chain store is
    // empty/wiped — the node would otherwise re-follow from genesis on top of the stale runs.
    assertTrue(
        GenesisOverlayResume.mustResetToGenesis(
            Optional.of(at(2_341_791L, 0xCD)), Optional.empty()),
        "a non-genesis overlay over an empty chain store is stale → reset to genesis");
  }

  @Test
  void overlayAheadOfTheChainStoreTipResets() {
    assertTrue(
        GenesisOverlayResume.mustResetToGenesis(
            Optional.of(at(2_341_791L, 0xCD)), Optional.of(at(2_296_694L, 0x12))),
        "overlay ahead of the chain-store tip is unreconcilable → reset");
  }

  @Test
  void sameSlotDifferentHashResets() {
    // A divergent restart: same slot but a different block hash — the runs are on a different
    // chain.
    assertTrue(
        GenesisOverlayResume.mustResetToGenesis(
            Optional.of(at(1_000L, 0xAA)), Optional.of(at(1_000L, 0xBB))),
        "same slot, different hash → unreconcilable → reset");
  }
}
