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
package com.zw3rk.bean.node.mithril;

import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.Optional;

/**
 * The {@code CardanoDatabase} {@link EntityMessageBuilder} (plan §5 S1 MW5). Deliberately holds
 * <b>only</b> an {@link ImmutableDigestCache} — no {@link com.zw3rk.bean.storage.ImmutableDb},
 * no block store of any kind — so it is structurally incapable of re-hashing history (H2: "the
 * per-beacon ledger must also record lottery-lost and terminal outcomes so nothing is recomputed
 * per tick" presumes the message builder itself never does that recompute either). Keeping the
 * cache current as bean's settled tip advances is {@link IncrementalTrioDigester}'s job, run
 * separately (and, for pre-retention history, the off-box backfill's, plan §5 MW4); this class only
 * ever reads what is already there.
 *
 * <p>{@link #beaconFor} answers "beacon = last sealed file below the settled tip" (plan §5 MW5)
 * directly from the cache's own {@link ImmutableDigestCache#contiguousFrom0()} — not from {@link
 * TimePoint#immutableFileNumber()} alone — because the cache, not the chain observer, is the
 * authority on what this node can actually prove a root for right now (M6: a node mid-catch-up on
 * its own incremental digesting, or still waiting on an off-box backfill, may lag behind what the
 * chain observer already considers sealed). The lower of the two is used defensively, so this
 * builder never claims a beacon beyond what {@link TimePoint} itself considers signable either.
 */
public final class CdbMessageBuilder implements EntityMessageBuilder {

  private final ImmutableDigestCache cache;
  private volatile long lastAttemptNanos = -1;

  public CdbMessageBuilder(ImmutableDigestCache cache) {
    if (cache == null) {
      throw new IllegalArgumentException("cache must not be null");
    }
    this.cache = cache;
  }

  @Override
  public SignedEntityKind kind() {
    return SignedEntityKind.CARDANO_DATABASE;
  }

  @Override
  public Optional<Beacon> beaconFor(TimePoint timePoint) {
    if (timePoint == null) {
      throw new IllegalArgumentException("timePoint must not be null");
    }
    long cachedCount = cache.contiguousFrom0();
    if (cachedCount <= 0) {
      return Optional.empty(); // nothing sealed and cached yet (fresh node, or backfill pending)
    }
    long lastCachedFile = cachedCount - 1;
    long fileNo = Math.min(lastCachedFile, timePoint.immutableFileNumber());
    if (fileNo < 0) {
      return Optional.empty();
    }
    return Optional.of(new Beacon.CardanoDatabase(timePoint.epoch(), fileNo));
  }

  @Override
  public ProtocolMessage entityParts(Beacon beacon) {
    if (beacon == null) {
      throw new IllegalArgumentException("beacon must not be null");
    }
    if (beacon.kind() != kind()) {
      throw new IllegalArgumentException(
          "CdbMessageBuilder only builds CardanoDatabase beacons, got " + beacon.kind());
    }
    Beacon.CardanoDatabase cdb = (Beacon.CardanoDatabase) beacon;
    long start = System.nanoTime();
    try {
      byte[] root = cache.merkleRoot(cdb.immutableFileNumber()); // cache-only read — see class doc
      EnumMap<ProtocolMessage.PartKey, String> parts = new EnumMap<>(ProtocolMessage.PartKey.class);
      parts.put(
          ProtocolMessage.PartKey.CARDANO_DATABASE_MERKLE_ROOT, HexFormat.of().formatHex(root));
      return new ProtocolMessage(parts);
    } finally {
      lastAttemptNanos = System.nanoTime() - start;
    }
  }

  /**
   * The wall-clock cost, in nanoseconds, of the most recent {@link #entityParts} call — the
   * per-attempt cost timer (plan §5 MW5 gate). {@code -1} before the first call. Because {@link
   * #entityParts} only reads already-cached digests (never re-hashes history, H2), this stays a
   * cache lookup's cost regardless of how much history the beacon covers — the opposite of what an
   * uncached from-scratch digest over the whole database would cost (H2's "232.8 GB... per
   * attempt").
   */
  public long lastAttemptNanos() {
    return lastAttemptNanos;
  }
}
