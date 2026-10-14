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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler.AcquireOutcome;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * C32: the dispatcher serves the tip state only, so it accepts an Acquire of the tip point and
 * refuses any other. Rule: ouroboros-consensus {@code LocalStateQuery/Server.hs} (acquire fails
 * with {@code AcquireFailurePointTooOld} / {@code AcquireFailurePointNotOnChain}); not in the
 * cardano-ledger pins.
 */
final class LocalStateQueryDispatcherAcquireTest {

  private static final byte[] HASH = new byte[32];

  private static byte[] point(long slot, byte[] hash) {
    return new CborWriter().writeArrayHeader(2).writeUInt(slot).writeBytes(hash).toByteArray();
  }

  private static LocalStateQueryDispatcher atTip() {
    NodeQueryState s =
        new NodeQueryState() {
          @Override
          public Optional<Tip> tip() {
            return Optional.of(new Tip(Point.at(100, HASH), 7));
          }
        };
    return new LocalStateQueryDispatcher(2, s);
  }

  @Test
  void theTipPointIsAcquired() {
    assertEquals(AcquireOutcome.ACQUIRED, atTip().acquire(point(100, HASH)));
  }

  @Test
  void anOlderPointIsTooOldAndAnUnknownOneIsNotOnChain() {
    assertEquals(AcquireOutcome.POINT_TOO_OLD, atTip().acquire(point(99, HASH)));
    assertEquals(AcquireOutcome.POINT_NOT_ON_CHAIN, atTip().acquire(point(101, HASH)));
    byte[] other = new byte[32];
    other[0] = 1;
    assertEquals(AcquireOutcome.POINT_NOT_ON_CHAIN, atTip().acquire(point(100, other)));
  }

  @Test
  void theOriginPointIsAcquiredOnlyAtOrigin() {
    byte[] origin = new CborWriter().writeArrayHeader(0).toByteArray();
    assertEquals(AcquireOutcome.ACQUIRED, new LocalStateQueryDispatcher(2).acquire(origin));
    assertEquals(AcquireOutcome.POINT_TOO_OLD, atTip().acquire(origin));
  }
}
