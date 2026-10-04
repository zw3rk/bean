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
 * <p><b>Beacon derivation (upstream {@code signed_entity_config.rs:93-95}, pinned Mithril commit
 * {@code 3f6cb73f}):</b>
 *
 * <pre>
 *   SignedEntityTypeDiscriminants::CardanoDatabase =&gt; SignedEntityType::CardanoDatabase(
 *       CardanoDbBeacon::new(*time_point.epoch, time_point.immutable_file_number),
 *   ),
 * </pre>
 *
 * Upstream's beacon is <b>exactly</b> {@code (time_point.epoch, time_point.immutable_file_number)}
 * — never a value derived from how much a signer happens to have cached. {@link #beaconFor}
 * therefore returns that beacon only when the cache can actually prove a root for it ({@link
 * ImmutableDigestCache#contiguousFrom0()} {@code > timePoint.immutableFileNumber()}); when the
 * cache lags (mid catch-up on its own incremental digesting, or still waiting on an off-box
 * backfill — M6), it returns {@link Optional#empty()} rather than a different, earlier beacon
 * nobody asked for. No aggregator ever opens a beacon the chain observer itself does not consider
 * sealed, so signing a message for one would be signing for nothing: no 201/202 is possible, and
 * the per-beacon ledger (plan §4 I1) would record an attempt for a beacon key the aggregator can
 * never match against a real one. (A prior version of this method returned {@code
 * min(cache.contiguousFrom0() - 1, timePoint.immutableFileNumber())} — a cache-authoritative but
 * non-upstream beacon; corrected 2026-10-04 per supervisor review, citing this file:line.)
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
    // Upstream's beacon is exactly (epoch, immutableFileNumber) — signed_entity_config.rs:93-95,
    // see class javadoc. Only ever return it when the cache can actually prove a root for it;
    // otherwise there is no beacon to offer yet (never substitute an earlier, cache-bound one).
    if (cache.contiguousFrom0() <= timePoint.immutableFileNumber()) {
      return Optional.empty();
    }
    return Optional.of(
        new Beacon.CardanoDatabase(timePoint.epoch(), timePoint.immutableFileNumber()));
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
   * per-attempt cost timer (plan §5 MW5 gate). {@code -1} before the first call. The cost is
   * <b>not</b> independent of history: {@link ImmutableDigestCache#merkleRoot} reads every cached
   * trio in {@code [0, upTo]} and hashes 3 x (upTo + 1) leaves on each call (about 28 000 leaves on
   * mainnet today). What it never does is touch immutable files or the chain store: it reads 96
   * bytes per file number from the cache, where an uncached digest would re-hash 232.8 GB (H2).
   */
  public long lastAttemptNanos() {
    return lastAttemptNanos;
  }
}
