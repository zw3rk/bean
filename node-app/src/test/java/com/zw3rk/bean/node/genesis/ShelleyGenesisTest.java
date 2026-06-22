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
package com.zw3rk.bean.node.genesis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardParams;
import com.zw3rk.bean.network.protocols.era.Era;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Parse the real Preview {@code shelley-genesis.json} (committed verbatim as a fixture) and assert
 * its values. The scalars cross-check against bean's known network constants (magic 2, epochLength
 * 86400, slotLength 1 — see {@code EpochSchedule}), grounding the parser against reality rather
 * than a self-made document.
 */
final class ShelleyGenesisTest {

  private static String previewGenesisJson() throws IOException {
    try (InputStream in =
        ShelleyGenesisTest.class.getResourceAsStream("/genesis/preview-shelley-genesis.json")) {
      if (in == null) {
        throw new IllegalStateException("fixture /genesis/preview-shelley-genesis.json not found");
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  @Test
  void parsesPreviewShelleyGenesisScalars() throws IOException {
    ShelleyGenesis g = ShelleyGenesis.parse(previewGenesisJson());
    assertEquals(2, g.networkMagic(), "Preview network magic");
    assertEquals("Testnet", g.networkId());
    assertEquals(86_400, g.epochLength(), "Preview epoch length (matches EpochSchedule)");
    assertEquals(1, g.slotLengthSeconds(), "1-second slots");
    assertEquals(0.05, g.activeSlotsCoeff(), 0.0);
    assertEquals(432, g.securityParam(), "k");
    assertEquals(129_600, g.slotsPerKesPeriod());
    assertEquals(62, g.maxKesEvolutions());
    assertEquals(5, g.updateQuorum());
    assertEquals(45_000_000_000_000_000L, g.maxLovelaceSupply());
    assertEquals("2022-10-25T00:00:00Z", g.systemStart());
    assertEquals(7, g.genDelegsCount(), "Preview has 7 federated genesis delegates");
  }

  @Test
  void protocolVersionAndDecentralisation() throws IOException {
    ShelleyGenesis g = ShelleyGenesis.parse(previewGenesisJson());
    assertEquals(6, g.protocolMajor(), "Preview begins at protocol major 6");
    assertEquals(0, g.protocolMinor());
    // d = 1 at genesis: fully federated (overlay) — the TPraos d-schedule starts here.
    assertEquals(1.0, g.decentralisationParam(), 0.0);
  }

  @Test
  void protocolVersionEraIsAlonzoForPreview() throws IOException {
    // major 6 → Alonzo via the Era registry (M8.0a): Preview's Shelley ledger initialises at
    // Alonzo.
    // This is the shelley-genesis protocol-version's era, NOT a claim about a Byron prefix —
    // mainnet
    // declares major 2 (Shelley) yet its chain genesis is Byron.
    ShelleyGenesis g = ShelleyGenesis.parse(previewGenesisJson());
    assertEquals(Optional.of(Era.ALONZO), g.protocolVersionEra());
  }

  @Test
  void rewardParamsAndSlotCoeffInverse() throws IOException {
    // The reward-bearing tick's seed (#42/#45): the Shelley-genesis monetary constants as the
    // ledger's EXACT rationals (the JSON decimals 0.003/0.20/0.3 → 3/1000, 1/5, 3/10).
    ShelleyGenesis g = ShelleyGenesis.parse(previewGenesisJson());
    assertEquals(20L, g.slotCoeffInverse(), "1/f for activeSlotsCoeff 0.05");
    RewardParams rp = g.rewardParams();
    assertEquals(Ratio.of(3, 1000), rp.rho(), "rho 0.003 → 3/1000 exact");
    assertEquals(Ratio.of(1, 5), rp.tau(), "tau 0.20 → 1/5");
    assertEquals(Ratio.of(3, 10), rp.a0(), "a0 0.3 → 3/10");
    assertEquals(150L, rp.nOpt());
    assertEquals(Ratio.of(1, 1), rp.d(), "d = 1 at genesis (fully federated)");
  }

  @Test
  void rejectsNonObjectJson() {
    assertThrows(IllegalArgumentException.class, () -> ShelleyGenesis.parse("[]"));
  }
}
