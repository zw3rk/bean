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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolDistributionSource;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The fail-safe configuration guards of {@link MithrilSignerService#startIfEnabled}. Every
 * misconfiguration must return empty (the node runs normally) rather than throw or start a signer —
 * the signer never destabilises the node. The happy path (a real forge key dir → a running loop) is
 * exercised end-to-end by {@link MithrilSignerLiveWiringTest}; here we pin that each guard bows out.
 */
final class MithrilSignerServiceTest {

  @TempDir Path tempDir;

  // A minimal σ source (the abstract method only) — never consulted on the bow-out paths.
  private static final PoolDistributionSource STAKE =
      new PoolDistributionSource() {
        @Override
        public Optional<PoolDistribution> poolDistributionForEpoch(long epoch) {
          return Optional.empty();
        }
      };

  private static final String VALID_PARTY_ID =
      PoolIdBech32.toBech32(HexFormat.of().formatHex(new byte[28]));

  private Optional<MithrilSignerLoop> start(
      boolean enabled, String aggregator, String partyId, PoolDistributionSource stake,
      List<Path> poolKeysDirs) {
    try (ImmutableDb db = new ImmutableDb(tempDir.resolve("imm-" + System.nanoTime()))) {
      return MithrilSignerService.startIfEnabled(
          enabled,
          aggregator,
          partyId,
          stake,
          db,
          764_824_073L,
          poolKeysDirs,
          () -> 0L,
          tempDir);
    }
  }

  @Test
  void disabledStartsNothing() {
    assertTrue(start(false, "http://x", VALID_PARTY_ID, STAKE, List.of(tempDir)).isEmpty());
  }

  @Test
  void blankAggregatorOrPartyIdBowsOut() {
    assertTrue(start(true, "  ", VALID_PARTY_ID, STAKE, List.of(tempDir)).isEmpty());
    assertTrue(start(true, "http://x", null, STAKE, List.of(tempDir)).isEmpty());
  }

  @Test
  void missingStakeSourceBowsOut() {
    assertTrue(start(true, "http://x", VALID_PARTY_ID, null, List.of(tempDir)).isEmpty());
  }

  @Test
  void missingPoolKeysBowsOut() {
    assertTrue(start(true, "http://x", VALID_PARTY_ID, STAKE, List.of()).isEmpty());
  }

  @Test
  void invalidPartyIdBowsOut() {
    assertTrue(start(true, "http://x", "not-a-pool-id", STAKE, List.of(tempDir)).isEmpty());
  }

  @Test
  void poolKeysThatDoNotLoadBowOut() {
    // A dir with no key files → PoolKeys.loadFrom throws → the service refuses (no mismatched id).
    assertTrue(
        start(true, "http://x", VALID_PARTY_ID, STAKE, List.of(tempDir.resolve("no-keys")))
            .isEmpty());
  }
}
