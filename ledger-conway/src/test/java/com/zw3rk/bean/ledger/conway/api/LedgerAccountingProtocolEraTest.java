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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.network.protocols.era.Era;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A-ERA: the accounting provider must map a protocol major to its ledger era exactly, and must
 * refuse a major whose era it does not implement. Before the fix, {@code eraForProtocol} ended in
 * {@code default -> "CONWAY"}, so a protocol-major-12 (Dijkstra) block, or any future major, was
 * folded with the Conway rules, silently.
 */
final class LedgerAccountingProtocolEraTest {

  /**
   * − A Dijkstra (major 12) block is not a Conway block: the provider refuses a major-12 block
   * without a stated certified closure, and is left unchanged.
   *
   * <p>The provider is built under the W42 generation, which a Dijkstra fold needs: a provider
   * pinned below W42 refuses every Dijkstra block earlier, with an {@link IllegalStateException}
   * ({@code Regression_indexer_dijkstra_levels.unarmedConstructionRefusesDijkstra}). The
   * generation is process-global, so the test arms it itself instead of depending on what an
   * earlier test class left armed, and restores the prior value.
   */
  @Test
  void protocolMajorTwelveIsNotFoldedAsConway() {
    LeiosPrototype prior = LeiosPrototype.active();
    LeiosPrototype.resetForTesting();
    try {
      LeiosPrototype.arm(LeiosPrototype.W42);
      LedgerAccountingProvider provider = genesisProvider();
      LedgerAccountingProvider.StateView before = provider.state();

      IllegalArgumentException refused =
          assertThrows(IllegalArgumentException.class, () -> provider.apply(block(provider, 12)));

      assertTrue(
          refused.getMessage().contains("protocol major 12"),
          "the refusal names the major: " + refused.getMessage());
      assertEquals(before, provider.state(), "a refused block leaves the provider untouched");
    } finally {
      LeiosPrototype.resetForTesting();
      if (prior != LeiosPrototype.NONE) {
        LeiosPrototype.arm(prior);
      }
    }
  }

  /** − Majors beyond every modelled era fail closed rather than defaulting to Conway. */
  @ParameterizedTest
  @ValueSource(ints = {13, 14, 64, Integer.MAX_VALUE})
  void unknownProtocolMajorsFailClosed(int major) {
    LedgerAccountingProvider provider = genesisProvider();
    LedgerAccountingProvider.StateView before = provider.state();

    assertThrows(IllegalArgumentException.class, () -> provider.apply(block(provider, major)));
    assertEquals(before, provider.state());
  }

  /** + Every Conway major (9..11) still folds, and still lands in the Conway era. */
  @ParameterizedTest
  @ValueSource(ints = {9, 10, 11})
  void conwayMajorsStillFoldAsConway(int major) {
    LedgerAccountingProvider provider = genesisProvider();

    LedgerAccountingProvider.ApplyResult applied =
        assertDoesNotThrow(() -> provider.apply(block(provider, major)));

    assertEquals("CONWAY", applied.state().era());
  }

  /**
   * The provider's table cannot drift from the canonical era registry: for every major, it names
   * the registry's era when that era is one the provider implements (Byron..Dijkstra), and refuses
   * otherwise (no era at all).
   */
  @Test
  void protocolMajorTableMatchesTheCanonicalEraRegistry() {
    for (int major = 0; major <= 64; major++) {
      int m = major;
      Optional<Era> canonical = Era.forProtocolMajor(m);
      boolean implemented =
          canonical.isPresent() && canonical.get().compareTo(Era.DIJKSTRA) <= 0;
      if (implemented) {
        assertEquals(
            canonical.get().name(),
            LedgerAccountingProvider.eraForProtocol(m),
            "protocol major " + m);
      } else {
        assertThrows(
            IllegalArgumentException.class,
            () -> LedgerAccountingProvider.eraForProtocol(m),
            "protocol major " + m + " (" + canonical + ") must fail closed");
      }
    }
    assertEquals(null, LedgerAccountingProvider.eraForProtocol(-1), "-1 stays the unknown major");
  }

  private static LedgerAccountingProvider genesisProvider() {
    LedgerAccountingProvider.EpochSchedule schedule =
        new LedgerAccountingProvider.EpochSchedule(208L, 4_492_800L, 21_600L, 86_400L);
    LedgerAccountingProvider.GenesisInputs inputs =
        LedgerAccountingGenesisSeedCodecTest.providerGenesisInputs(schedule);
    LedgerAccountingProvider.ChainIdentity identity =
        LedgerAccountingProvider.ChainIdentity.fromGenesis("preview", 0, 2L, inputs);
    return LedgerAccountingProvider.fromGenesis(
        identity, LedgerAccountingGenesisSeedCodecTest.providerConfiguration(8), inputs);
  }

  private static LedgerAccountingProvider.Block block(
      LedgerAccountingProvider provider, int major) {
    return new LedgerAccountingProvider.Block(
        provider.state().chain(),
        0L,
        Optional.empty(),
        new LedgerAccountingProvider.Point(100L, new byte[32]),
        0L,
        major,
        0,
        new byte[28],
        List.of());
  }
}
