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
package com.zw3rk.bean.network.protocols.chainsync.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.chainsync.ChainSync;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncRequest;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * Regression: a stock cardano-node, syncing from us as a relay, encodes MsgFindIntersect's points
 * list as an <em>indefinite-length</em> CBOR array ({@code 0x9f … 0xff}), not the definite form we
 * emit. Our {@link ChainSync#decodeRequest} read the points with a definite-length loop over {@code
 * readArrayHeader()} — which returns a negative marker for the indefinite head — so it consumed
 * neither the points nor the break. The leftover bytes then misaligned the <em>next</em> message,
 * surfacing as {@code CborException: expected unsigned integer (major type 0) but found major type
 * 4} and tearing down the ChainSync mini-protocol, which blocked the devnet adoption gate.
 *
 * <p>The fixture is the exact two-message prefix captured on the wire from cardano-node 10.x peering
 * with our forge-serve relay: {@code MsgFindIntersect([origin, origin])} as an indefinite array,
 * immediately followed by {@code MsgDone}. The decisive assertion is that the second message still
 * decodes from the same reader — i.e. the indefinite array and its break were fully consumed.
 */
final class Regression_chainsync_indefinite_find_intersect {

  // 82 04 9f 80 80 ff  = [4, *[ [], [] ]*]  (FindIntersect with an indefinite points array)
  // 81 07              = [7]                 (ClientDone) — the message that used to mis-decode
  private static final byte[] WIRE = HexFormat.of().parseHex("82049f8080ff" + "8107");

  @Test
  void decodesIndefinitePointsArrayWithoutMisalignment() {
    CborReader r = new CborReader(MemorySegment.ofArray(WIRE));

    ChainSyncRequest first = ChainSync.decodeRequest(r);
    ChainSyncRequest.FindIntersect intersect =
        assertInstanceOf(ChainSyncRequest.FindIntersect.class, first);
    assertEquals(2, intersect.points().size(), "both indefinite-array points are read");
    assertTrue(intersect.points().get(0).isOrigin(), "first point is origin ([])");
    assertTrue(intersect.points().get(1).isOrigin(), "second point is origin ([])");

    // The crux: before the fix this threw because the indefinite array + break were left unread,
    // so the cursor pointed mid-message. It must now decode cleanly as the next message.
    ChainSyncRequest second = ChainSync.decodeRequest(r);
    assertInstanceOf(
        ChainSyncRequest.ClientDone.class,
        second,
        "the following message decodes — the indefinite points array was fully consumed");
  }
}
