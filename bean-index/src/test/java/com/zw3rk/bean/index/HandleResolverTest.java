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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.cnt.AdaHandle;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Resolve ADA Handles against the index — forward, reverse, transfer (real policy + names) (rules
 * 4/8).
 */
final class HandleResolverTest {

  private final byte[] policy = AdaHandle.mainnetPolicy();

  /** An index where {@code handleNft} sits unspent at {@code holder}. */
  private InMemoryIndex ingestHolding(AssetId handleNft, byte[] holder, int txFill) {
    InMemoryIndex idx = new InMemoryIndex();
    idx.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(
                        txFill,
                        List.of(),
                        List.of(
                            Fixtures.assetOut(
                                holder, 2_000_000L, Fixtures.oneAsset(handleNft, 1))))))));
    return idx;
  }

  @Test
  void resolvesClassicHandleToHolder() {
    byte[] holder = Fixtures.baseAddress(0xAA, 0xBB);
    AssetId cardano = new AssetId(policy, AdaHandle.classicAssetName("cardano"));
    HandleResolver r = new HandleResolver(ingestHolding(cardano, holder, 0x10));
    assertArrayEquals(holder, r.resolve("$cardano").orElseThrow(), "classic $handle → holder");
  }

  @Test
  void resolvesCip68HandleToHolder() {
    byte[] holder = Fixtures.baseAddress(0xCC, 0xDD);
    AssetId terafab = new AssetId(policy, AdaHandle.cip68UserAssetName("terafab"));
    HandleResolver r = new HandleResolver(ingestHolding(terafab, holder, 0x11));
    assertArrayEquals(holder, r.resolve("terafab").orElseThrow(), "CIP-68 222 user token → holder");
  }

  @Test
  void reverseListsHandlesAtAddress() {
    byte[] holder = Fixtures.baseAddress(0xAA, 0xBB);
    AssetId cardano = new AssetId(policy, AdaHandle.classicAssetName("cardano"));
    HandleResolver r = new HandleResolver(ingestHolding(cardano, holder, 0x10));
    assertEquals(List.of("cardano"), r.handlesOf(holder));
  }

  @Test
  void unregisteredHandleResolvesEmpty() {
    assertTrue(new HandleResolver(new InMemoryIndex()).resolve("$nobody").isEmpty());
  }

  @Test
  void resolutionFollowsTheNftAfterTransfer() {
    byte[] a = Fixtures.baseAddress(0xAA, 0xBB);
    byte[] b = Fixtures.baseAddress(0xCC, 0xDD);
    AssetId cardano = new AssetId(policy, AdaHandle.classicAssetName("cardano"));

    InMemoryIndex idx = new InMemoryIndex();
    // Block 1: A holds the handle (tx 0x10 #0).
    idx.apply(
        new IngestBlock(
            Fixtures.point(100, 0xA1),
            1,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(
                        0x10,
                        List.of(),
                        List.of(
                            Fixtures.assetOut(a, 2_000_000L, Fixtures.oneAsset(cardano, 1))))))));
    // Block 2: transfer the handle to B (spend 0x10#0 → new output at B).
    idx.apply(
        new IngestBlock(
            Fixtures.point(200, 0xB2),
            2,
            List.of(
                Fixtures.btx(
                    Fixtures.tx(
                        0x11,
                        List.of(new Transaction.Input(Fixtures.txId(0x10), 0)),
                        List.of(
                            Fixtures.assetOut(b, 2_000_000L, Fixtures.oneAsset(cardano, 1))))))));

    HandleResolver r = new HandleResolver(idx);
    assertArrayEquals(
        b, r.resolve("cardano").orElseThrow(), "resolution tracks the live NFT holder");
    assertEquals(List.of(), r.handlesOf(a), "old holder no longer lists it");
  }
}
