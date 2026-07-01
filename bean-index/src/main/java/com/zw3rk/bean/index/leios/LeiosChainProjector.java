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

import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.ingest.ChainEvent;
import com.zw3rk.bean.index.ingest.ChainEventBus;
import java.util.Objects;

/** Projects canonical ranking-block Leios certificate footprints into a {@link LeiosIndex}. */
public final class LeiosChainProjector {

  private LeiosChainProjector() {}

  public static AutoCloseable subscribe(ChainEventBus bus, LeiosIndex index) {
    Objects.requireNonNull(bus, "bus");
    Objects.requireNonNull(index, "index");
    return bus.subscribe(event -> apply(index, event));
  }

  public static void apply(LeiosIndex index, ChainEvent event) {
    Objects.requireNonNull(index, "index");
    Objects.requireNonNull(event, "event");
    switch (event) {
      case ChainEvent.RollForward f -> applyRollForward(index, f.block());
      case ChainEvent.RollBackward b -> index.rollbackTo(b.target());
      case ChainEvent.RollBackwardToOrigin ignored -> index.rollbackToOrigin();
    }
  }

  private static void applyRollForward(LeiosIndex index, IngestBlock block) {
    block
        .rbLeios()
        .ifPresent(
            rb ->
                index.putRbCert(
                    new LeiosRbCert(
                        block.point(), block.blockNo(), rb.leiosCertRaw(), rb.perasCertRaw())));
  }
}
