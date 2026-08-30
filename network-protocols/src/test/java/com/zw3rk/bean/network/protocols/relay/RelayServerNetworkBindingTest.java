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
package com.zw3rk.bean.network.protocols.relay;

import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import com.zw3rk.bean.network.protocols.Tip;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Plan B step B2: introducing {@link NetworkBinding} must not freeze the primary network's
 * mutable {@code violations} / {@code leiosStore} / {@code peerSource} fields into an immutable
 * snapshot — {@link RelayServer#effectiveBinding} must keep overlaying the CURRENT volatile value
 * on every call, so a live {@code violationLog(...)} swap (RelayServer's existing public setter)
 * is visible to the very next connection, exactly as it was before this refactor.
 */
final class RelayServerNetworkBindingTest {

  private static ChainReader emptyReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  @Test
  void effectiveBindingReflectsALaterViolationLogSwap() throws Exception {
    long magic = 2L;
    try (RelayServer relay = new RelayServer(0, magic, emptyReader())) {
      NetworkBinding before = relay.effectiveBinding(magic);

      ProtocolViolationLog swapped = ProtocolViolationLog.counting(v -> {});
      relay.violationLog(swapped);

      NetworkBinding after = relay.effectiveBinding(magic);
      assertSame(
          swapped,
          after.violations(),
          "effectiveBinding must overlay the CURRENT violations volatile, not a stale snapshot");
      assertNotSame(
          before.violations(),
          after.violations(),
          "a later violationLog(...) swap must be visible to a fresh effectiveBinding call");
    }
  }
}
