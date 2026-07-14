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
package com.zw3rk.bean.index.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Maps the live Leios demo wire into the normalized {@link LeiosIndex} through {@link
 * DemoLeiosIndexBridge}, asserting the stored EB / tx-refs / vote rows are exactly what the demo EB
 * and vote carry (forward-graft #164).
 */
final class DemoLeiosIndexBridgeTest {

  /** A distinct 32-byte hash for {@code seed}. */
  private static byte[] hash32(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 7 + i);
    }
    return b;
  }

  @Test
  void indexesDemoEbAndVoteIntoNormalizedRows() {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();

    byte[] txHash0 = hash32(1);
    byte[] txHash1 = hash32(2);
    DemoLeiosFetch.Block eb =
        new DemoLeiosFetch.Block(
            List.of(
                new DemoLeiosFetch.TxRef(txHash0, 100), new DemoLeiosFetch.TxRef(txHash1, 250)));
    // Address the EB by the hash the testnet does: Blake2b256 over the verbatim eb-map bytes.
    DemoPoint point = new DemoPoint(4242L, eb.computeEbHash());

    DemoLeiosIndexBridge.index(index, point, eb);

    // The vote references the same EB at the same slot; voterId 7 → opaque 8-byte voter key.
    DemoLeiosNotify.Vote vote =
        new DemoLeiosNotify.Vote(point.ebHash(), 7, new byte[] {9, 8, 7});
    DemoLeiosIndexBridge.indexVotes(index, List.of(vote));

    // ebByHash: slot, txRefCount=2, totalTxBytes = 100 + 250.
    LeiosEb stored = index.ebByHash(point.ebHash()).orElseThrow();
    assertEquals(4242L, stored.slot());
    assertEquals(4242L, stored.firstSeenSlot());
    assertEquals(2, stored.txRefCount());
    assertEquals(350L, stored.totalTxBytes());
    assertArrayEquals(point.ebHash(), stored.ebHash());
    assertArrayEquals(eb.ebBytes(), stored.rawBytes());

    // ebTxRefs: the referenced tx hashes, in EB reference order.
    LeiosEbTxRefs refs = index.ebTxRefs(point.ebHash()).orElseThrow();
    assertEquals(2, refs.size());
    assertArrayEquals(txHash0, refs.txHashes().get(0));
    assertArrayEquals(txHash1, refs.txHashes().get(1));

    // votesByEb: the vote, keyed to the EB, at slot 4242, with the derived voter key + raw bytes.
    List<LeiosVote> votes = index.votesByEb(point.ebHash());
    assertEquals(1, votes.size());
    LeiosVote storedVote = votes.get(0);
    assertEquals(0L, storedVote.slot()); // respin: the wire vote carries no slot
    assertArrayEquals(point.ebHash(), storedVote.ebHash());
    assertArrayEquals(LeiosWireAdapter.voterKey(7), storedVote.voter());
    assertArrayEquals(vote.encode(), storedVote.rawBytes());
  }

  @Test
  void emptyEbYieldsZeroCountsAndZeroBytes() {
    InMemoryLeiosIndex index = new InMemoryLeiosIndex();
    DemoLeiosFetch.Block eb = new DemoLeiosFetch.Block(List.of());
    DemoPoint point = new DemoPoint(7L, eb.computeEbHash());

    DemoLeiosIndexBridge.index(index, point, eb);

    LeiosEb stored = index.ebByHash(point.ebHash()).orElseThrow();
    assertEquals(0, stored.txRefCount());
    assertEquals(0L, stored.totalTxBytes());
    assertTrue(index.ebTxRefs(point.ebHash()).orElseThrow().txHashes().isEmpty());
  }

  @Test
  void malformedEbHashInPointIsRejected() {
    // A demo point whose hash is not 32 bytes cannot become a LeiosEb (the index key is a 32-byte
    // hash) — the normalized record fails closed rather than store a truncated key.
    DemoLeiosFetch.Block eb = new DemoLeiosFetch.Block(List.of());
    DemoPoint badPoint = new DemoPoint(5L, new byte[8]);
    assertThrows(IllegalArgumentException.class, () -> DemoLeiosIndexBridge.toEb(badPoint, eb));
    assertThrows(IllegalArgumentException.class, () -> DemoLeiosIndexBridge.toTxRefs(badPoint, eb));
  }

  @Test
  void malformedVoteEbHashIsRejected() {
    // A vote whose ebHash is not 32 bytes cannot become a LeiosVote — malformed input fails closed.
    DemoLeiosNotify.Vote badVote =
        new DemoLeiosNotify.Vote(new byte[16], 3, new byte[] {1, 2, 3});
    assertThrows(IllegalArgumentException.class, () -> DemoLeiosIndexBridge.toVote(badVote));
  }
}
