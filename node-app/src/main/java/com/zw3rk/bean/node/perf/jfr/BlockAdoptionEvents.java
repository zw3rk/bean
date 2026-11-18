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
package com.zw3rk.bean.node.perf.jfr;

import com.zw3rk.bean.storage.ChainDb;
import java.util.HexFormat;

/**
 * The single producer of {@code bean.block.Adopted}: a {@link ChainDb.AdoptionObserver} the node
 * installs on its chain store, so every adoption path (single-peer and multi-peer follow, the
 * settled catch-up stage, fork switches, the forge) emits it exactly once per adopted block. The
 * live {@code /metrics} series {@code bean_blocks_adopted_total}, {@code bean_last_adopted_slot}
 * and the {@code *_to_adopted_ms} latencies are aggregated from this event ({@code LiveMetrics}).
 *
 * <p>It used to be emitted by the single-peer follower only, so a {@code --peers} relay reported
 * {@code -1}/{@code 0} forever while it followed the chain.
 */
public final class BlockAdoptionEvents {

  private BlockAdoptionEvents() {}

  /** An observer that emits {@code bean.block.Adopted} tagged with {@code networkMagic}. */
  public static ChainDb.AdoptionObserver observer(long networkMagic) {
    return (blockNo, slotNo, hash) -> emit(networkMagic, blockNo, slotNo, hash);
  }

  /**
   * Emit one event. Guarded by {@code shouldCommit()}, a cheap volatile read with no field writes
   * or allocation when no recording enables the event (the observer runs under the chain store's
   * monitor).
   */
  static void emit(long networkMagic, long blockNo, long slotNo, byte[] hash) {
    BlockEvents.Adopted ev = new BlockEvents.Adopted();
    if (ev.shouldCommit()) {
      ev.blockHash = HexFormat.of().formatHex(hash);
      ev.slot = slotNo;
      ev.blockNo = blockNo;
      ev.networkMagic = networkMagic;
      ev.commit();
    }
  }
}
