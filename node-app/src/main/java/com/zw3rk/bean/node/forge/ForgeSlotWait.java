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
package com.zw3rk.bean.node.forge;

import java.util.concurrent.atomic.AtomicReference;

/**
 * The time a forge gate spent waiting in the CURRENT led slot (the pending-block wait, the
 * mempool-reconcile wait), so a later budget measured from the slot start can leave it out: the
 * certifying EB budget counts the forge's own work since the slot start, not the time a gate held
 * the slot back on purpose. Only the latest slot is kept; a reading for any other slot is 0.
 */
public final class ForgeSlotWait {

  private record Cell(long slot, long nanos) {}

  private final AtomicReference<Cell> cell = new AtomicReference<>(new Cell(Long.MIN_VALUE, 0L));

  /** Add {@code nanos} of waiting to {@code slot} (a new slot starts from zero). */
  public void add(long slot, long nanos) {
    long n = Math.max(0L, nanos);
    cell.updateAndGet(c -> c.slot() == slot ? new Cell(slot, c.nanos() + n) : new Cell(slot, n));
  }

  /** The waiting recorded for {@code slot}, or 0. */
  public long nanosFor(long slot) {
    Cell c = cell.get();
    return c.slot() == slot ? c.nanos() : 0L;
  }
}
