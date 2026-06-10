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
package com.zw3rk.bean.wallet.state;

import java.util.List;

/**
 * A snapshot of the node's mempool, as read over N2C LocalTxMonitor — the pending transactions the
 * node holds (and will diffuse), plus the mempool's used/total byte budget. This mirrors node
 * state, not wallet state, so it lives in its own observable rather than in {@link WalletState}.
 */
public record MempoolView(long capacityBytes, long sizeBytes, List<Entry> entries) {

  public MempoolView {
    entries = List.copyOf(entries); // immutable snapshot
  }

  /** One pending transaction: its id, on-wire size, and total output value (sum of its outputs). */
  public record Entry(String txIdHex, int sizeBytes, long totalOutputLovelace) {}

  /** The empty mempool (nothing pending) — the initial view before the first sync. */
  public static final MempoolView EMPTY = new MempoolView(0, 0, List.of());

  /** The number of pending transactions. */
  public int count() {
    return entries.size();
  }
}
