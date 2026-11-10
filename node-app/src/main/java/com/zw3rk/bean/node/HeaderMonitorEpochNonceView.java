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

import java.util.function.LongSupplier;

/**
 * The {@link EpochNonceView} for the <b>single-peer follow with a snapshot</b> producer path: it
 * reads the network-matching epoch nonce η off the live {@link HeaderMonitor}, which maintains it
 * across epoch boundaries by folding every followed header's VRF output ({@code
 * HeaderMonitor.liveEpochNonce()} — G1a-verified byte-identical to a stock node's protocol-state).
 * So the leadership-schedule emitter computes leader slots with the <em>same</em> η the producer
 * forges with on this path. The chain-tip slot (for the next-epoch randomness-window gate) comes
 * from a supplier over the local chain. Stateless adapter; the monitor itself is thread-safe.
 */
public final class HeaderMonitorEpochNonceView implements EpochNonceView {

  private final HeaderMonitor monitor;
  private final LongSupplier tipSlot; // the chain tip's absolute slot (< 0 ⇒ origin / no block yet)

  public HeaderMonitorEpochNonceView(HeaderMonitor monitor, LongSupplier tipSlot) {
    this.monitor = monitor;
    this.tipSlot = tipSlot;
  }

  @Override
  public long currentEpoch() {
    return monitor.currentEpoch();
  }

  @Override
  public byte[] forEpoch(long epoch) {
    // Mirror LiveEpochNonce/the producer: yield η only when the monitor has reached this epoch (it
    // lags the tip by seconds at a boundary), else null ⇒ the emitter waits. The immediate next
    // epoch is served once its η is frozen (ZD56 sibling, mirroring LiveEpochNonce.forEpoch /
    // FOLLOW-6): otherwise the first slots of E+1 are forfeited until a block of E+1 is followed.
    long current = monitor.currentEpoch();
    if (current == epoch) {
      return monitor.liveEpochNonce();
    }
    return epoch == current + 1 && monitor.nextEpochNonceFrozen() ? monitor.nextEpochNonce() : null;
  }

  @Override
  public byte[] nextEpochNonce() {
    return monitor.nextEpochNonce();
  }

  @Override
  public long networkTipSlot() {
    long slot = tipSlot.getAsLong();
    return slot < 0 ? Long.MIN_VALUE : slot;
  }
}
