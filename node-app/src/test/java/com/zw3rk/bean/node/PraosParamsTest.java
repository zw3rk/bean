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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Locale;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@link PraosParams} (K-FPARAM, C-KESGEN): the node's one set of per-network Praos constants,
 * resolved from the genesis and failing closed without one, like {@link SecurityParam}.
 */
final class PraosParamsTest {

  private static String genesisJson(String resource) throws Exception {
    try (InputStream in = PraosParamsTest.class.getResourceAsStream(resource)) {
      assertNotNull(in, resource);
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static ShelleyGenesis genesis(String resource, String from, String to) throws Exception {
    String json = genesisJson(resource);
    assertTrue(json.contains(from), "fixture must contain " + from);
    return ShelleyGenesis.parse(json.replace(from, to));
  }

  /** (+) magic-164's genesis: k=108, f exactly 1/20 from the decimal "0.050", 129 600 / 62. */
  @Test
  void magic164ResolvesItsGenesisConstants() throws Exception {
    ShelleyGenesis g = ShelleyGenesis.parse(genesisJson("/genesis/leios-164-shelley-genesis.json"));
    PraosParams p = PraosParams.resolve(164L, Optional.of(g));
    assertEquals(108, p.securityParam());
    assertEquals(Ratio.of(1, 20), p.activeSlotCoeff());
    assertEquals(80L * 108, p.randomnessStabilisationWindow());
    assertEquals(129_600L, p.slotsPerKesPeriod());
    assertEquals(62, p.maxKesEvolutions());
  }

  /**
   * (−) The devnet shape (f = 0.1, maxKESEvolutions 60): the window is ⌈4k/f⌉ = 40·k, not the 80·k
   * the compiled constant gave, and the KES bound is 60, not 62.
   */
  @Test
  void aDevnetGenesisResolvesItsOwnFAndKesBounds() throws Exception {
    ShelleyGenesis g =
        ShelleyGenesis.parse(
            genesisJson("/genesis/leios-164-shelley-genesis.json")
                .replace("\"activeSlotsCoeff\": 0.050", "\"activeSlotsCoeff\": 0.1")
                .replace("\"maxKESEvolutions\": 62", "\"maxKESEvolutions\": 60"));
    PraosParams p = PraosParams.resolve(164L, Optional.of(g));
    assertEquals(Ratio.of(1, 10), p.activeSlotCoeff());
    assertEquals(40L * 108, p.randomnessStabilisationWindow());
    assertEquals(60, p.maxKesEvolutions());
  }

  /** (+) The window rounds UP when 4k/f is not integral: k=10, f=3/10 → ⌈400/3⌉ = 134. */
  @Test
  void theStabilisationWindowIsACeiling() {
    PraosParams p = new PraosParams(10, Ratio.of(3, 10), 129_600L, 62);
    assertEquals(134L, p.randomnessStabilisationWindow());
  }

  /**
   * (−) The exact decimal, not the binary double: {@code Ratio.fromDouble(0.05)} is the IEEE value
   * nearest 0.05, which is not 1/20. That is the value the magic-164 forge elected with while its
   * validators used 1/20, and the wiring assertion must refuse exactly that pairing.
   */
  @Test
  void theWiringAssertionRefusesTheBinaryApproximationOfF() throws Exception {
    ShelleyGenesis g = ShelleyGenesis.parse(genesisJson("/genesis/leios-164-shelley-genesis.json"));
    PraosParams p = PraosParams.resolve(164L, Optional.of(g));
    Ratio binary = Ratio.fromDouble(g.activeSlotsCoeff());
    assertNotEquals(Ratio.of(1, 20), binary, "0.05 has no exact binary representation");
    IllegalStateException refused =
        assertThrows(
            IllegalStateException.class,
            () -> p.requireSameActiveSlotCoeff(binary, "the forge"),
            "two values of f in one process must fail the wiring");
    assertTrue(refused.getMessage().contains("the forge"), refused.getMessage());
    assertDoesNotThrow(() -> p.requireSameActiveSlotCoeff(Ratio.of(1, 20), "the validator"));
  }

  /** (−) No genesis, no constants: the boot fails closed with the K-KPARAM refusal. */
  @Test
  void noGenesisFailsClosed() {
    IllegalStateException refused =
        assertThrows(IllegalStateException.class, () -> PraosParams.resolve(2L, Optional.empty()));
    String message = refused.getMessage().toLowerCase(Locale.ROOT);
    assertTrue(message.contains("--shelley-genesis"), refused.getMessage());
  }

  /**
   * (−) A genesis f outside (0, 1] or a non-positive KES bound is refused, never guessed around.
   */
  @Test
  void outOfRangeConstantsAreRefused() throws Exception {
    // AD137: an f above 1 is now refused already when the genesis parses (PositiveUnitInterval,
    // as upstream), before PraosParams.resolve ever sees it.
    assertThrows(
        IllegalArgumentException.class,
        () ->
            genesis(
                "/genesis/leios-164-shelley-genesis.json",
                "\"activeSlotsCoeff\": 0.050",
                "\"activeSlotsCoeff\": 1.5"));
    assertThrows(
        IllegalStateException.class,
        () ->
            PraosParams.resolve(
                164L,
                Optional.of(
                    genesis(
                        "/genesis/leios-164-shelley-genesis.json",
                        "\"maxKESEvolutions\": 62",
                        "\"maxKESEvolutions\": 0"))));
  }

  @Test
  void theConstructorStillRefusesAnActiveSlotCoeffAboveOne() {
    // AD137 moved the genesis refusal to parse time; the constructor invariant stays as defence in
    // depth for params built without a genesis.
    assertThrows(
        IllegalStateException.class, () -> new PraosParams(10, Ratio.of(3, 2), 129_600L, 62));
  }
}
