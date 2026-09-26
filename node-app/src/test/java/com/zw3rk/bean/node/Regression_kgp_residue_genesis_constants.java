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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>KGP-RESIDUE</b> (2026-09-24 remediation checklist): consensus constants that
 * C-KESGEN / K-FPARAM ({@code c3818e9ce}) left compiled in after they introduced the genesis-read
 * {@link PraosParams}. Each of these is exact on the public networks and wrong on magic-164 (k =
 * 108) or any devnet with another f:
 *
 * <ul>
 *   <li>the multi-peer {@link PeerHeaderValidator} undo journal was 2160 headers deep (mainnet's k)
 *       on every network;
 *   <li>the snapshot path's reward {@code 1/f} was a compiled 20, a third copy of f.
 * </ul>
 *
 * <p>(The {@code ForgeServeMain} and turbo-residue arms are pinned by {@code
 * forge.Regression_kgp_residue_forge_serve_reads_its_genesis} and by {@link PraosParamsTest}; the
 * boot-level wiring by {@code Regression_k_fparam_kgp_residue_boot_wiring}.)
 */
final class Regression_kgp_residue_genesis_constants {

  private static String genesisJson(String resource) throws Exception {
    try (InputStream in =
        Regression_kgp_residue_genesis_constants.class.getResourceAsStream(resource)) {
      assertNotNull(in, resource);
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static ShelleyGenesis magic164(String from, String to) throws Exception {
    String json = genesisJson("/genesis/leios-164-shelley-genesis.json");
    int at = json.indexOf(from);
    if (at < 0 || json.indexOf(from, at + 1) >= 0) {
      throw new IllegalStateException("fixture must contain exactly one " + from);
    }
    return ShelleyGenesis.parse(json.replace(from, to));
  }

  private static PraosNonces nonces() {
    return new PraosNonces(
        new Nonce(new byte[32]), Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL, Nonce.NEUTRAL);
  }

  /**
   * (−) The production multi-peer validator keeps a journal of exactly k headers — magic-164's 108,
   * not mainnet's 2160 — and takes f and ⌈4k/f⌉ from the same genesis. Red before the fix: the only
   * production caller passed a literal 2160 ({@code expected: <108> but was: <2160>}).
   */
  @Test
  void theMultiPeerValidatorJournalIsTheGenesisK() throws Exception {
    PraosParams praos =
        PraosParams.resolve(
            164L,
            Optional.of(
                ShelleyGenesis.parse(genesisJson("/genesis/leios-164-shelley-genesis.json"))));
    PeerHeaderValidator v =
        PeerHeaderValidator.forSnapshot(
            nonces(),
            0L,
            Map.of(),
            0L,
            new PoolDistribution(List.of(), 0L),
            EpochSchedule.fromGenesis(21_600L),
            praos);
    assertEquals(108, v.maxHistory(), "the per-peer undo journal is k deep");
  }

  /**
   * (−) The snapshot reward calculation takes 1/f from the genesis: 10 at f = 0.1. Red before the
   * fix: {@code expected: <10> but was: <20>} (the boot-level arm reads it off the live tracker).
   */
  @Test
  void theSnapshotRewardCalculationUsesTheGenesisF() throws Exception {
    ShelleyGenesis f10 = magic164("\"activeSlotsCoeff\": 0.050", "\"activeSlotsCoeff\": 0.1");
    assertEquals(
        10L, FullNodeMain.snapshotRewardSlotCoeffInverse(new byte[] {0}, Optional.of(f10)));
    ShelleyGenesis f20 =
        ShelleyGenesis.parse(genesisJson("/genesis/leios-164-shelley-genesis.json"));
    assertEquals(
        20L,
        FullNodeMain.snapshotRewardSlotCoeffInverse(new byte[] {0}, Optional.of(f20)),
        "(+) the published f = 0.05 still gives 20: the public networks are unchanged");
  }

  /**
   * (−) K-KPARAM: a snapshot boot without a genesis has no f to reward with, so it fails closed.
   */
  @Test
  void aSnapshotRewardCalculationWithoutAGenesisFailsClosed() {
    assertThrows(
        IllegalStateException.class,
        () -> FullNodeMain.snapshotRewardSlotCoeffInverse(new byte[] {0}, Optional.empty()));
    assertEquals(
        0L,
        FullNodeMain.snapshotRewardSlotCoeffInverse(null, Optional.empty()),
        "no snapshot: the genesis bootstrap supplies its own 1/f and this value is unused");
  }

  /**
   * (−) The reward engine takes 1/f as an integer, so an f that is not 1/n refuses rather than
   * truncating (1/0.3 would silently become 3, and every pool's expected blocks would be wrong).
   */
  @Test
  void aNonReciprocalFRefusesRatherThanTruncating() {
    assertEquals(20L, PraosParams.rewardSlotCoeffInverse(Ratio.of(1, 20)));
    assertEquals(20L, PraosParams.rewardSlotCoeffInverse(Ratio.of(5, 100)), "0.05 reduces to 1/20");
    assertThrows(
        IllegalStateException.class, () -> PraosParams.rewardSlotCoeffInverse(Ratio.of(3, 10)));
  }
}
