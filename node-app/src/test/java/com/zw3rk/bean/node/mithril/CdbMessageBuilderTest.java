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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import java.io.IOException;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link CdbMessageBuilder} — the {@code CardanoDatabase} {@link EntityMessageBuilder} (plan §5 S1
 * MW5). Exercised against a real {@link FileImmutableDigestCache} (not a hand-rolled test double)
 * so the upstream beacon derivation ({@code signed_entity_config.rs:93-95}, exactly {@code (epoch,
 * immutableFileNumber)}, gated — never substituted — by what the cache can actually prove) and
 * "never re-hashes, cache-only" behaviours are proven against the same code path production wiring
 * would use.
 */
final class CdbMessageBuilderTest {

  private static ImmutableDigestCache.Trio trio(int seed) {
    byte[] c = new byte[32];
    byte[] p = new byte[32];
    byte[] s = new byte[32];
    java.util.Arrays.fill(c, (byte) seed);
    java.util.Arrays.fill(p, (byte) (seed + 1));
    java.util.Arrays.fill(s, (byte) (seed + 2));
    return new ImmutableDigestCache.Trio(c, p, s);
  }

  private static FileImmutableDigestCache cacheWith(Path dir, int uptoExclusive)
      throws IOException {
    FileImmutableDigestCache cache = FileImmutableDigestCache.open(dir, 1);
    for (int i = 0; i < uptoExclusive; i++) {
      cache.append(i, trio(i));
    }
    return cache;
  }

  @Test
  void constructorRejectsNullCache() {
    assertThrows(IllegalArgumentException.class, () -> new CdbMessageBuilder(null));
  }

  @Test
  void kindIsCardanoDatabase(@TempDir Path dir) throws IOException {
    try (FileImmutableDigestCache cache = cacheWith(dir, 0)) {
      assertEquals(SignedEntityKind.CARDANO_DATABASE, new CdbMessageBuilder(cache).kind());
    }
  }

  @Test
  void beaconForRejectsNullTimePoint(@TempDir Path dir) throws IOException {
    try (FileImmutableDigestCache cache = cacheWith(dir, 0)) {
      CdbMessageBuilder builder = new CdbMessageBuilder(cache);
      assertThrows(IllegalArgumentException.class, () -> builder.beaconFor(null));
    }
  }

  @Test
  void beaconForIsEmptyWhenNothingIsCachedYet(@TempDir Path dir) throws IOException {
    try (FileImmutableDigestCache cache = cacheWith(dir, 0)) {
      CdbMessageBuilder builder = new CdbMessageBuilder(cache);
      assertEquals(Optional.empty(), builder.beaconFor(TimePoint.withoutTip(659, 9233)));
    }
  }

  @Test
  void beaconForIsEmptyWhenTheCacheLagsTheTimePoint(@TempDir Path dir) throws IOException {
    // Cache only holds files [0,4] (contiguousFrom0 = 5) but the chain observer already considers
    // file 9233 sealed. Upstream's beacon is exactly (epoch, immutableFileNumber) —
    // signed_entity_config.rs:93-95 (class javadoc) — never a different, cache-bound value, so a
    // lagging cache must answer "no beacon yet", not a phantom (659, 4) no aggregator ever opened.
    try (FileImmutableDigestCache cache = cacheWith(dir, 5)) {
      CdbMessageBuilder builder = new CdbMessageBuilder(cache);
      Optional<Beacon> beacon = builder.beaconFor(TimePoint.withoutTip(659, 9233));
      assertEquals(Optional.empty(), beacon);
    }
  }

  @Test
  void beaconForNeverClaimsAheadOfTheTimePointEvenIfTheCacheIsFurtherAlong(@TempDir Path dir)
      throws IOException {
    // Defensive direction: the cache holds through file 9 but the TimePoint only considers file 3
    // sealed — beaconFor must not get ahead of the chain observer's own notion of sealed-ness.
    try (FileImmutableDigestCache cache = cacheWith(dir, 10)) {
      CdbMessageBuilder builder = new CdbMessageBuilder(cache);
      Optional<Beacon> beacon = builder.beaconFor(TimePoint.withoutTip(659, 3));
      assertEquals(Optional.of(new Beacon.CardanoDatabase(659, 3)), beacon);
    }
  }

  @Test
  void entityPartsRejectsNullBeacon(@TempDir Path dir) throws IOException {
    try (FileImmutableDigestCache cache = cacheWith(dir, 1)) {
      CdbMessageBuilder builder = new CdbMessageBuilder(cache);
      assertThrows(IllegalArgumentException.class, () -> builder.entityParts(null));
    }
  }

  @Test
  void entityPartsRejectsABeaconOfTheWrongKind(@TempDir Path dir) throws IOException {
    try (FileImmutableDigestCache cache = cacheWith(dir, 1)) {
      CdbMessageBuilder builder = new CdbMessageBuilder(cache);
      assertThrows(
          IllegalArgumentException.class,
          () -> builder.entityParts(new Beacon.MithrilStakeDistribution(659)));
    }
  }

  @Test
  void entityPartsCarriesOnlyTheMerkleRootPart(@TempDir Path dir) throws IOException {
    try (FileImmutableDigestCache cache = cacheWith(dir, 3)) {
      CdbMessageBuilder builder = new CdbMessageBuilder(cache);
      ProtocolMessage msg = builder.entityParts(new Beacon.CardanoDatabase(659, 2));

      String expectedRoot = HexFormat.of().formatHex(cache.merkleRoot(2));
      assertEquals(
          Optional.of(expectedRoot),
          msg.part(ProtocolMessage.PartKey.CARDANO_DATABASE_MERKLE_ROOT));
      // No seed parts — the loop merges those in separately (EntityMessageBuilder contract).
      assertTrue(msg.part(ProtocolMessage.PartKey.NEXT_AGGREGATE_VERIFICATION_KEY).isEmpty());
      assertTrue(msg.part(ProtocolMessage.PartKey.CURRENT_EPOCH).isEmpty());
    }
  }

  @Test
  void entityPartsPropagatesAClearFailureForABeaconBeyondWhatIsCached(@TempDir Path dir)
      throws IOException {
    try (FileImmutableDigestCache cache = cacheWith(dir, 2)) {
      CdbMessageBuilder builder = new CdbMessageBuilder(cache);
      // file 5 was never appended (contiguousFrom0 = 2) — must fail loudly, never silently sign a
      // wrong/stale root.
      assertThrows(
          IllegalArgumentException.class,
          () -> builder.entityParts(new Beacon.CardanoDatabase(659, 5)));
    }
  }

  @Test
  void lastAttemptNanosIsUnsetBeforeTheFirstCallAndNonNegativeAfter(@TempDir Path dir)
      throws IOException {
    try (FileImmutableDigestCache cache = cacheWith(dir, 1)) {
      CdbMessageBuilder builder = new CdbMessageBuilder(cache);
      assertEquals(-1L, builder.lastAttemptNanos());
      builder.entityParts(new Beacon.CardanoDatabase(659, 0));
      assertTrue(builder.lastAttemptNanos() >= 0, "expected a non-negative elapsed time");
    }
  }

  /** Delegates to a real cache and counts the calls entityParts makes. */
  private static final class CountingCache implements ImmutableDigestCache {
    final ImmutableDigestCache delegate;
    int merkleRoots;
    int digests;
    int appends;

    CountingCache(ImmutableDigestCache delegate) {
      this.delegate = delegate;
    }

    @Override
    public Optional<byte[]> digest(long fileNo, DigestKind kind) {
      digests++;
      return delegate.digest(fileNo, kind);
    }

    @Override
    public void append(long chunkNo, Trio trio) throws IOException {
      appends++;
      delegate.append(chunkNo, trio);
    }

    @Override
    public long contiguousFrom0() {
      return delegate.contiguousFrom0();
    }

    @Override
    public byte[] merkleRoot(long upTo) {
      merkleRoots++;
      return delegate.merkleRoot(upTo);
    }
  }

  @Test
  void entityPartsIsOneCacheRootReadAndNeverAppendsOrHashesAtAnyHistorySize(@TempDir Path dir)
      throws IOException {
    // H2 as a structural fact, not a timing: the builder holds only the cache, so its whole cost
    // is one merkleRoot read of cached digests, whatever the history length. No wall-clock bound
    // (those flake on the shared machine and say nothing about structure).
    for (int n : new int[] {5, 500}) {
      try (FileImmutableDigestCache real = cacheWith(dir.resolve("n" + n), n)) {
        CountingCache cache = new CountingCache(real);
        new CdbMessageBuilder(cache).entityParts(new Beacon.CardanoDatabase(659, n - 1));
        assertEquals(1, cache.merkleRoots, "exactly one root read for " + n + " files");
        assertEquals(0, cache.appends, "entityParts must never write the cache");
        assertEquals(0, cache.digests, "entityParts must not read per-file digests itself");
      }
    }
  }

  @Test
  void beaconForRejectsNullSafelyForBothArguments(@TempDir Path dir) throws IOException {
    // Belt-and-braces: a null cache must already have been rejected at construction (tested above),
    // so this only re-confirms the builder never NPEs on a null TimePoint instead of throwing the
    // documented IllegalArgumentException.
    try (FileImmutableDigestCache cache = cacheWith(dir, 1)) {
      CdbMessageBuilder builder = new CdbMessageBuilder(cache);
      IllegalArgumentException ex =
          assertThrows(IllegalArgumentException.class, () -> builder.beaconFor(null));
      assertTrue(ex.getMessage().contains("timePoint"), ex.getMessage());
    }
  }
}
