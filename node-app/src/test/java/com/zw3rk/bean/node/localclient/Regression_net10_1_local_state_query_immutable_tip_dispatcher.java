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

import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler.AcquireOutcome;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression test for {@code NET10-1} (dispatcher half): {@link LocalStateQueryDispatcher} keeps
 * only the current tip's state, so an immutable-tip acquire succeeds at origin (where the tip
 * <em>is</em> the immutable tip) and is too old once the chain has advanced.
 */
final class Regression_net10_1_local_state_query_immutable_tip_dispatcher {

  private static LocalStateQueryDispatcher atTip() {
    NodeQueryState s =
        new NodeQueryState() {
          @Override
          public Optional<Tip> tip() {
            return Optional.of(new Tip(Point.at(100, new byte[32]), 7));
          }
        };
    return new LocalStateQueryDispatcher(2, s);
  }

  @Test
  void immutableTipIsAcquiredOnlyAtOrigin() {
    // (-) pre-fix there was no immutable-tip entry point at all, so a v16+ cardano-cli acquire
    // could never succeed; (+) origin acquires, an advanced tip reports point-too-old.
    assertEquals(AcquireOutcome.ACQUIRED, new LocalStateQueryDispatcher(2).acquireImmutableTip());
    assertEquals(AcquireOutcome.POINT_TOO_OLD, atTip().acquireImmutableTip());
  }
}
