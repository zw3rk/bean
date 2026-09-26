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
package com.zw3rk.bean.node.forge;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.PraosParams;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for the <b>KGP-RESIDUE</b> {@code ForgeServeMain} arm: the devnet forge/serve harness
 * forged with mainnet's k = 2160, {@code slotsPerKESPeriod} 129 600 and {@code maxKESEvolutions} 62
 * and took f from an argument, because it had "no genesis argument". It did have a genesis: it
 * already read the system start from {@code <pool-keys-dir>/../../shelley-genesis.json}. It now
 * reads its Praos constants from that same file, with no fallback (K-KPARAM), and keeps the old
 * {@code [f-den]} argument only as a cross-check.
 */
final class Regression_kgp_residue_forge_serve_reads_its_genesis {

  /** magic-164's genesis with a devnet f and KES bounds, laid out as the harness expects. */
  private static Path devnetLayout(Path root) throws IOException {
    String json;
    try (InputStream in =
        Regression_kgp_residue_forge_serve_reads_its_genesis.class.getResourceAsStream(
            "/genesis/leios-164-shelley-genesis.json")) {
      assertNotNull(in, "magic-164 genesis fixture");
      json = new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
    json =
        replaceOnce(
            replaceOnce(
                replaceOnce(json, "\"activeSlotsCoeff\": 0.050", "\"activeSlotsCoeff\": 0.1"),
                "\"maxKESEvolutions\": 62",
                "\"maxKESEvolutions\": 60"),
            "\"slotsPerKESPeriod\": 129600",
            "\"slotsPerKESPeriod\": 86400");
    Files.writeString(root.resolve("shelley-genesis.json"), json);
    return Files.createDirectories(root.resolve("pools").resolve("pool1"));
  }

  private static String replaceOnce(String s, String from, String to) {
    int at = s.indexOf(from);
    if (at < 0 || s.indexOf(from, at + 1) >= 0) {
      throw new IllegalStateException("fixture must contain exactly one " + from);
    }
    return s.substring(0, at) + to + s.substring(at + from.length());
  }

  /** (−) k, f and both KES bounds come from the devnet genesis, not from mainnet's constants. */
  @Test
  void theHarnessForgesWithItsGenesisConstants(@TempDir Path root) throws IOException {
    Path poolDir = devnetLayout(root);
    PraosParams praos =
        ForgeServeMain.praosFromGenesis(
            ForgeServeMain.siblingGenesis(poolDir), 164L, OptionalLong.empty());
    assertEquals(108, praos.securityParam(), "the store's rollback bound is the genesis k");
    assertEquals(Ratio.of(1, 10), praos.activeSlotCoeff());
    assertEquals(86_400L, praos.slotsPerKesPeriod());
    assertEquals(60, praos.maxKesEvolutions());
  }

  /** (+) An {@code [f-den]} argument that agrees with the genesis is accepted. */
  @Test
  void anAgreeingFDenominatorIsAccepted(@TempDir Path root) throws IOException {
    Path poolDir = devnetLayout(root);
    assertEquals(
        Ratio.of(1, 10),
        ForgeServeMain.praosFromGenesis(
                ForgeServeMain.siblingGenesis(poolDir), 164L, OptionalLong.of(10))
            .activeSlotCoeff());
  }

  /** (−) An {@code [f-den]} argument that contradicts the genesis refuses the start. */
  @Test
  void aContradictingFDenominatorRefuses(@TempDir Path root) throws IOException {
    Path poolDir = devnetLayout(root);
    assertThrows(
        IllegalStateException.class,
        () ->
            ForgeServeMain.praosFromGenesis(
                ForgeServeMain.siblingGenesis(poolDir), 164L, OptionalLong.of(20)));
  }

  /** (−) K-KPARAM: no genesis, no constants — the harness refuses instead of assuming mainnet's. */
  @Test
  void aMissingGenesisRefuses(@TempDir Path root) throws IOException {
    Path poolDir = Files.createDirectories(root.resolve("pools").resolve("pool1"));
    assertThrows(
        IOException.class,
        () ->
            ForgeServeMain.praosFromGenesis(
                ForgeServeMain.siblingGenesis(poolDir), 164L, OptionalLong.empty()));
  }
}
