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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * WS74 (found by the WS65 finding-1 replay over real preprod history): a witness set whose
 * redeemers key is PRESENT but EMPTY binds nothing.
 *
 * <p>Upstream decides "nothing to bind" on the decoded redeemer map, not on the key: {@code
 * mkScriptIntegrity} returns {@code SNothing} when {@code null (txRedeemers ^. unRedeemersL)},
 * {@code null langViews} and {@code null (txDats ^. unTxDatsL)} (cardano-ledger {@code a8202cd7f3},
 * {@code eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Tx.hs:413-423}; Babbage re-exports it, {@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/Tx.hs:21}). Before protocol 9 the redeemer decoder
 * accepts an empty list ({@code Alonzo/TxWits.hs}, the {@code decodeList} arm of the {@code
 * RedeemersRaw} decoder), so a real transaction can carry {@code 05: []} and no {@code
 * script_data_hash}. bean tested the key instead and computed a hash for it, so every such
 * transaction was a {@code script_data_hash} mismatch: 11,530 of them on preprod (logs/
 * ws74-lsdh-scan.log). From protocol 9 the decoder refuses an empty container (bean: {@code
 * ConwayTx.decodeRedeemers}), so no production path, which judges only Conway or later blocks,
 * could reach this; the fix aligns the rule with upstream for every era.
 *
 * <p>The fixture is four real preprod Babbage (protocol 7) transactions, raw body and witness bytes
 * as they sit in the Mithril immutable chunks: one per witness shape with no redeemers.
 */
final class Regression_ws74_lsdh_empty_redeemers_bind_nothing {

  private static final HexFormat HEX = HexFormat.of();

  private record RealTx(
      String id, int major, long slot, String shape, byte[] body, byte[] witnessSet) {}

  private static Map<String, RealTx> fixture() throws IOException {
    Map<String, RealTx> out = new LinkedHashMap<>();
    try (InputStream in =
        Regression_ws74_lsdh_empty_redeemers_bind_nothing.class.getResourceAsStream(
            "/script-integrity/preprod-babbage-no-redeemers.tsv")) {
      assertNotNull(in, "fixture script-integrity/preprod-babbage-no-redeemers.tsv");
      for (String line : new String(in.readAllBytes(), StandardCharsets.US_ASCII).split("\n")) {
        if (line.isBlank()) {
          continue;
        }
        String[] f = line.split("\t", -1);
        RealTx t =
            new RealTx(
                f[1],
                Integer.parseInt(f[2]),
                Long.parseLong(f[3]),
                f[4],
                HEX.parseHex(f[5]),
                HEX.parseHex(f[6]));
        out.put(t.shape(), t);
      }
    }
    assertEquals(4, out.size());
    return out;
  }

  private static boolean matches(RealTx t, int major) {
    // No redeemers, so no Plutus language is used and no cost model enters the hash.
    return LedgerValidator.scriptIntegrityMismatch(
            t.body(), t.witnessSet(), Set.of(), CostModels.EMPTY, major)
        .isEmpty();
  }

  /** (−) {@code 05: []} and no datums: nothing to bind, and the chain declared no hash. */
  @Test
  void anEmptyRedeemerListWithoutDatumsBindsNothing() throws IOException {
    RealTx t = fixture().get("noDeclared k5present k4absent");
    assertNull(ConwayTx.scriptDataHash(t.body()), "the chain declared no script_data_hash");
    assertEquals(7, t.major());
    assertTrue(matches(t, t.major()), t.id());
  }

  /** (−) {@code 05: []} and an empty datum list: nothing to bind either. */
  @Test
  void anEmptyRedeemerListWithAnEmptyDatumListBindsNothing() throws IOException {
    RealTx t = fixture().get("noDeclared k5present k4empty");
    assertNull(ConwayTx.scriptDataHash(t.body()));
    assertTrue(matches(t, t.major()), t.id());
  }

  /**
   * (+) {@code 05: []} WITH datums: there is something to bind, and the redeemers' own bytes
   * ({@code 80}) are in the preimage — unchanged.
   */
  @Test
  void anEmptyRedeemerListWithDatumsStillBindsItsOwnBytes() throws IOException {
    RealTx t = fixture().get("declared k5present k4data");
    assertNotNull(ConwayTx.scriptDataHash(t.body()));
    assertTrue(matches(t, t.major()), t.id());
    // The redeemers' bytes are taken verbatim, so the protocol major does not enter.
    assertTrue(matches(t, 11), t.id());
  }

  /**
   * (+) No redeemers key and datums: the era's default enters the preimage — the empty list before
   * protocol 9, the empty map from 9 — so this shape matches only under its own era's major.
   */
  @Test
  void anAbsentRedeemerKeyBindsTheErasDefault() throws IOException {
    RealTx t = fixture().get("declared k5absent k4data");
    assertNotNull(ConwayTx.scriptDataHash(t.body()));
    assertTrue(matches(t, 7), t.id());
    assertTrue(matches(t, 8), t.id());
    assertTrue(!matches(t, 9) && !matches(t, 11), t.id());
  }
}
