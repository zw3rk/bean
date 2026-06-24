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
package com.zw3rk.bean.storage;

import java.io.IOException;
import java.util.Objects;
import java.util.Optional;

/**
 * The real two-layer settled UTxO (ADR-0023, L2.3): an immutable snapshot {@link RawUtxoStore base}
 * underneath the {@link LsmUtxoStore overlay}'s settled runs. A {@link LedgerHandle} falling
 * through its volatile layers reads this as a single {@link SettledStore}.
 *
 * <p><b>Read order — overlay over base.</b> {@link #lookup} consults the overlay first; the base is
 * only reached when the overlay is {@link UtxoLookup.Absent} ("not here, look older"). The base is
 * an immutable snapshot with <b>no tombstones</b>, so a spend that lands in the overlay must hide a
 * value still physically present in the base: an overlay {@link UtxoLookup.Tombstone} is returned
 * <i>as-is</i> and the base is never consulted, exactly as a tombstone in a newer LSM run shadows
 * an older one. This is the same newest-wins, 3-state merge {@link LsmUtxoStore#lookup} runs
 * internally — here the base is simply the oldest "run".
 *
 * <p><b>Writes go to the overlay.</b> The base is immutable, so {@link #put}/{@link #delete}/{@link
 * #flush} — the writes {@link LedgerHandle#foldThrough} settles a folded layer with — all delegate
 * to the overlay's settled runs. {@link #highestFlushedSlot} likewise reflects the overlay, since
 * the base's slot is fixed at the snapshot point and the chain only advances through the overlay.
 */
public final class CompositeSettled implements SettledStore {

  private final RawUtxoStore base; // immutable snapshot — no tombstones
  private final LsmUtxoStore overlay; // the settled runs layered above the base

  public CompositeSettled(RawUtxoStore base, LsmUtxoStore overlay) {
    this.base = Objects.requireNonNull(base, "base");
    this.overlay = Objects.requireNonNull(overlay, "overlay");
    // Keep tombstones that shadow a base value during oldest-level compaction (the base is the true
    // bottom beneath the overlay) — else a spent base UTxO would be resurrected. See BaseFloor.
    overlay.setBaseFloor((txId, ix) -> base.get(txId, ix).isPresent());
  }

  @Override
  public UtxoLookup lookup(byte[] txId, long ix) {
    UtxoLookup over = overlay.lookup(txId, ix);
    // A Present or a Tombstone in the overlay is authoritative: the overlay is newer than the
    // snapshot, so a spend there (a Tombstone) MUST hide a value still present in the
    // tombstone-free base. Only "not here" (Absent) falls through to the base.
    if (!(over instanceof UtxoLookup.Absent)) {
      return over;
    }
    Optional<byte[]> hit = base.get(txId, ix);
    return hit.<UtxoLookup>map(UtxoLookup.Present::new).orElse(UtxoLookup.ABSENT);
  }

  @Override
  public void put(byte[] txId, long ix, byte[] value, long slot) {
    overlay.put(txId, ix, value, slot); // the base is immutable — settle into the overlay runs
  }

  @Override
  public void delete(byte[] txId, long ix, long slot) {
    overlay.delete(txId, ix, slot); // a tombstone in the overlay shadows the base value
  }

  @Override
  public UtxoRun flush(long slot) throws IOException {
    return overlay.flush(slot);
  }

  @Override
  public long highestFlushedSlot() {
    return overlay.highestFlushedSlot();
  }
}
