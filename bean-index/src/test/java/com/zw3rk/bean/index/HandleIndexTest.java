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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.cnt.AdaHandle;
import com.zw3rk.bean.ledger.conway.AssetId;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * {@link HandleIndex}: block/slot-granular, rollback-aware $handle→address history. A handle minted
 * at A then transferred to B then C resolves correctly at each slot; rollback rewinds the timeline
 * and a reorg re-applies; classic and CIP-68 encodings of the same name are one handle.
 */
final class HandleIndexTest {

  private final byte[] policy = AdaHandle.mainnetPolicy();
  private final AssetId cardano = new AssetId(policy, AdaHandle.classicAssetName("cardano"));
  private final byte[] addrA = Fixtures.baseAddress(0x01, 0x02);
  private final byte[] addrB = Fixtures.baseAddress(0x03, 0x04);
  private final byte[] addrC = Fixtures.baseAddress(0x05, 0x06);

  private static IngestBlock mintBlock(
      long slot, int hashFill, int txid, byte[] addr, AssetId asset) {
    return new IngestBlock(
        Fixtures.point(slot, hashFill),
        slot,
        List.of(
            Fixtures.btx(
                Fixtures.txMint(
                    txid,
                    List.of(),
                    List.of(Fixtures.assetOut(addr, 2_000_000L, Fixtures.oneAsset(asset, 1))),
                    Fixtures.oneAsset(asset, 1)))));
  }

  private static IngestBlock moveBlock(
      long slot, int hashFill, int txid, byte[] addr, AssetId asset) {
    return new IngestBlock(
        Fixtures.point(slot, hashFill),
        slot,
        List.of(
            Fixtures.btx(
                Fixtures.tx(
                    txid,
                    List.of(),
                    List.of(Fixtures.assetOut(addr, 2_000_000L, Fixtures.oneAsset(asset, 1)))))));
  }

  @Test
  void tracksMintAndTransfersOverTime() {
    HandleIndex idx = new HandleIndex(policy);
    idx.apply(mintBlock(100, 0xA1, 0x10, addrA, cardano));
    idx.apply(moveBlock(200, 0xB2, 0x11, addrB, cardano));
    idx.apply(moveBlock(300, 0xC3, 0x12, addrC, cardano));

    assertArrayEquals(addrA, idx.resolveAt("$cardano", 100).orElseThrow(), "leading $ normalised");
    assertArrayEquals(addrA, idx.resolveAt("cardano", 150).orElseThrow());
    assertArrayEquals(addrB, idx.resolveAt("cardano", 200).orElseThrow());
    assertArrayEquals(addrB, idx.resolveAt("cardano", 250).orElseThrow());
    assertArrayEquals(addrC, idx.resolveAt("cardano", 300).orElseThrow());
    assertArrayEquals(addrC, idx.resolveCurrent("cardano").orElseThrow());
    assertTrue(idx.resolveAt("cardano", 99).isEmpty(), "before the mint → unknown");
    assertEquals(3, idx.historyOf("cardano").size(), "three holders over time");
  }

  @Test
  void rollbackRewindsThenReorgs() {
    HandleIndex idx = new HandleIndex(policy);
    idx.apply(mintBlock(100, 0xA1, 0x10, addrA, cardano));
    idx.apply(moveBlock(200, 0xB2, 0x11, addrB, cardano));
    idx.apply(moveBlock(300, 0xC3, 0x12, addrC, cardano));

    idx.rollbackTo(Fixtures.point(200, 0xB2));
    assertArrayEquals(addrB, idx.resolveCurrent("cardano").orElseThrow(), "rolled back to B");
    assertArrayEquals(
        addrB,
        idx.resolveAt("cardano", 300).orElseThrow(),
        "post-rollback, slot 300 = B's last-known");
    assertEquals(2, idx.historyOf("cardano").size(), "C's move undone");

    // Reorg: a competing block re-takes the handle to A.
    idx.apply(moveBlock(250, 0xCC, 0x13, addrA, cardano));
    assertArrayEquals(addrA, idx.resolveCurrent("cardano").orElseThrow(), "after reorg, A again");
    assertEquals(3, idx.historyOf("cardano").size());

    idx.rollbackToOrigin();
    assertTrue(idx.resolveCurrent("cardano").isEmpty(), "origin → no holders");
    assertEquals(0, idx.handleCount());
  }

  @Test
  void seedFromSnapshotResolvesPreSnapshotHandles() {
    AssetId token = Fixtures.asset(0x99, "TOKEN"); // a non-handle policy → must be ignored
    IndexPoint snap = Fixtures.point(5_000, 0xEE);
    Match handleOut =
        Match.created(
            new OutputRef(Fixtures.txId(0xA1), 0),
            0,
            addrA,
            2_000_000L,
            KalxasFixtures.multiAsset(Fixtures.oneAsset(cardano, 1)),
            Match.DatumRef.NONE,
            null,
            snap);
    Match plainOut =
        Match.created(
            new OutputRef(Fixtures.txId(0xB2), 0),
            0,
            addrB,
            1_500L,
            KalxasFixtures.multiAsset(Fixtures.oneAsset(token, 5)),
            Match.DatumRef.NONE,
            null,
            snap);

    HandleIndex idx = new HandleIndex(policy);
    idx.seedFromSnapshot(List.of(handleOut, plainOut), snap);

    assertArrayEquals(addrA, idx.resolveCurrent("cardano").orElseThrow(), "current holder seeded");
    assertArrayEquals(addrA, idx.resolveCurrent("$cardano").orElseThrow(), "leading $ normalised");
    assertArrayEquals(
        addrA, idx.resolveAt("cardano", 5_000).orElseThrow(), "baseline move at the snapshot slot");
    assertEquals(snap, idx.tip().orElseThrow());
    assertEquals(1, idx.handleCount(), "only the handle-policy asset is a handle (TOKEN ignored)");
    assertTrue(idx.resolveAt("cardano", 4_999).isEmpty(), "pre-snapshot moves are unknowable");
  }

  @Test
  void applyAppendsOnTopOfASeededSnapshot() {
    IndexPoint snap = Fixtures.point(5_000, 0xEE);
    Match handleOut =
        Match.created(
            new OutputRef(Fixtures.txId(0xA1), 0),
            0,
            addrA,
            2_000_000L,
            KalxasFixtures.multiAsset(Fixtures.oneAsset(cardano, 1)),
            Match.DatumRef.NONE,
            null,
            snap);

    HandleIndex idx = new HandleIndex(policy);
    idx.seedFromSnapshot(List.of(handleOut), snap);
    idx.apply(moveBlock(6_000, 0xB6, 0x20, addrB, cardano)); // a later block moves $cardano to B

    assertArrayEquals(
        addrB, idx.resolveCurrent("cardano").orElseThrow(), "follow appends on the seed");
    assertArrayEquals(
        addrA, idx.resolveAt("cardano", 5_000).orElseThrow(), "seeded holder at the snapshot slot");
    assertArrayEquals(addrB, idx.resolveAt("cardano", 6_000).orElseThrow());
  }

  @Test
  void snapshotRoundTripsHandleHistoryAndCurrentHolders() {
    HandleIndex idx = new HandleIndex(policy);
    idx.apply(mintBlock(100, 0xA1, 0x10, addrA, cardano));
    idx.apply(moveBlock(200, 0xB2, 0x11, addrB, cardano));

    HandleIndex restored = new HandleIndex(policy);
    restored.restore(idx.snapshot());

    assertEquals(idx.tip(), restored.tip());
    assertEquals(idx.handleCount(), restored.handleCount());
    assertArrayEquals(addrA, restored.resolveAt("cardano", 100).orElseThrow());
    assertArrayEquals(addrB, restored.resolveAt("cardano", 200).orElseThrow());
    assertArrayEquals(addrB, restored.resolveCurrent("cardano").orElseThrow());
    assertEquals(2, restored.historyOf("cardano").size());
  }

  @Test
  void restoredSnapshotStartsWithEmptyRollbackJournal() {
    HandleIndex idx = new HandleIndex(policy);
    idx.apply(mintBlock(100, 0xA1, 0x10, addrA, cardano));
    idx.apply(moveBlock(200, 0xB2, 0x11, addrB, cardano));
    IndexPoint baseline = idx.tip().orElseThrow();

    HandleIndex restored = new HandleIndex(policy);
    restored.restore(idx.snapshot());
    restored.apply(moveBlock(300, 0xC3, 0x12, addrC, cardano));

    restored.rollbackTo(baseline);
    assertArrayEquals(addrB, restored.resolveCurrent("cardano").orElseThrow());
    assertThrows(
        IllegalArgumentException.class, () -> restored.rollbackTo(Fixtures.point(100, 0xA1)));
    assertArrayEquals(addrB, restored.resolveCurrent("cardano").orElseThrow());
  }

  @Test
  void restoreRejectsSnapshotsForDifferentPolicies() {
    HandleIndex idx = new HandleIndex(policy);
    idx.apply(mintBlock(100, 0xA1, 0x10, addrA, cardano));

    HandleIndex restored = new HandleIndex(AdaHandle.demiPolicy());

    assertThrows(IllegalArgumentException.class, () -> restored.restore(idx.snapshot()));
  }

  @Test
  void recognizesHandlesUnderBothPolicies() {
    // The default index recognises both the original and the DeMi policy (both network-agnostic).
    AssetId original = new AssetId(AdaHandle.mainnetPolicy(), AdaHandle.classicAssetName("alice"));
    AssetId demi = new AssetId(AdaHandle.demiPolicy(), AdaHandle.classicAssetName("bob"));
    HandleIndex idx = new HandleIndex(); // all known policies
    idx.apply(mintBlock(100, 0xA1, 0x10, addrA, original));
    idx.apply(mintBlock(200, 0xB2, 0x11, addrB, demi));
    assertArrayEquals(
        addrA, idx.resolveCurrent("alice").orElseThrow(), "original-policy handle tracked");
    assertArrayEquals(addrB, idx.resolveCurrent("bob").orElseThrow(), "DeMi-policy handle tracked");
    assertEquals(2, idx.policies().size(), "two known policies (original + DeMi)");
  }

  @Test
  void singlePolicyIndexIgnoresOtherPolicies() {
    // A single-policy index ignores a handle minted under a different policy.
    AssetId demi = new AssetId(AdaHandle.demiPolicy(), AdaHandle.classicAssetName("bob"));
    HandleIndex idx = new HandleIndex(AdaHandle.mainnetPolicy()); // original only
    idx.apply(mintBlock(100, 0xA1, 0x10, addrB, demi));
    assertTrue(idx.resolveCurrent("bob").isEmpty(), "DeMi handle not under the configured policy");
    assertEquals(0, idx.handleCount());
  }

  @Test
  void classicAndCip68SameNameAreOneHandle() {
    AssetId cip68 = new AssetId(policy, AdaHandle.cip68UserAssetName("cardano"));
    HandleIndex idx = new HandleIndex(policy);
    idx.apply(mintBlock(100, 0xA1, 0x10, addrA, cardano)); // classic at A
    idx.apply(mintBlock(200, 0xB2, 0x11, addrB, cip68)); // CIP-68 222 at B (same handle name)

    assertArrayEquals(addrA, idx.resolveAt("cardano", 100).orElseThrow());
    assertArrayEquals(addrB, idx.resolveAt("cardano", 200).orElseThrow());
    assertEquals(2, idx.historyOf("cardano").size(), "classic + CIP-68 are one handle name");
  }
}
