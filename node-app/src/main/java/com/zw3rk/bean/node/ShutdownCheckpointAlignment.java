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

import com.zw3rk.bean.diagnostics.checkpoint.SettledLedgerCheckpointer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb.StoredBlock;
import java.util.Optional;
import java.util.function.Supplier;

/**
 * H1: the shutdown hook's three checkpoint writes at ONE settled block, so a TRUST restart resumes.
 *
 * <p>{@code LedgerCheckpointResume.validate} requires the UTxO overlay's flushed frontier, the #78
 * η checkpoint and the settled ledger checkpoint to name the same point. They were written on their
 * own cadences (η every 15 s by the nonce thread, the overlay and the ledger checkpoint every 60 s,
 * the ledger write gated on η naming its point), and the shutdown hook persisted the overlay at the
 * durable tip while η still named an older block: the ledger write was skipped and a clean SIGTERM
 * left the overlay one block past the checkpoint (preview, 2026-11-22: frontier 128643825,
 * checkpoint 128643815). On a pruned store that refusal stops the boot.
 *
 * <p>The order is: seal the nonce checkpointer at the settled tip (it writes η there and then
 * nothing more), persist the overlay no further than that block, and fold the ledger checkpoint to
 * exactly that block. Each step stays a separate isolated shutdown step; without a sealed block (no
 * multi-peer follow, or nothing settled) the last two behave as before.
 */
final class ShutdownCheckpointAlignment {

  private ShutdownCheckpointAlignment() {}

  /** Step 1: the block the sealed η checkpoint names, or empty. */
  static Optional<StoredBlock> sealNonceCheckpoint(Supplier<Optional<StoredBlock>> seal) {
    return seal == null ? Optional.empty() : seal.get();
  }

  /** Step 2: the slot the final UTxO-overlay checkpoint may reach. */
  static long overlayBound(long durableSlot, Optional<StoredBlock> sealed) {
    return sealed.map(b -> Math.min(durableSlot, b.slotNo())).orElse(durableSlot);
  }

  /** Step 3: the final settled ledger checkpoint, at the sealed block when there is one. */
  static Optional<Long> finalLedgerCheckpoint(
      SettledLedgerCheckpointer checkpointer, ChainDb chainDb, Optional<StoredBlock> sealed) {
    if (checkpointer == null) {
      return Optional.empty();
    }
    return sealed.isPresent()
        ? checkpointer.advanceAtShutdown(chainDb, sealed.get().blockNo())
        : checkpointer.advanceAtShutdown(chainDb);
  }
}
