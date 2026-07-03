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
package com.zw3rk.bean.index.http;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.http.scan.ScanNetworkApi;
import com.zw3rk.bean.index.http.scan.ScanStubs;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Task #57/#59 — {@code /api/v1/network/protocolParams} must serve the real deployed protocol
 * parameters under cardanoscan's field names, not an all-null hole. Two provenance modes: the
 * <b>complete</b> snapshot-decoded {@link ProtocolParams} (every field, execution prices included —
 * #59 decodes idx 16), and the <b>partial</b> from-genesis Shelley seed (the Shelley-era fields
 * served, the later-era ones null-stubbed + documented in {@link ScanStubs} — no undocumented
 * null). Synthetic + hand-computed, no network. Mirrors {@link ScanGovNetworkEpochTest}.
 */
final class ScanProtocolParamsTest {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  /**
   * A complete (snapshot-decoded) ProtocolParams with the deployed Conway/Preview values — every
   * field distinct + known, execution prices included (idx 16: priceMem 0.0577, priceSteps
   * 0.0000721 — the deployed mainnet values).
   */
  private static ProtocolParams deployedPreviewParams() {
    return new ProtocolParams(
        44L, // minFeeA (txFeePerByte)
        155_381L, // minFeeB (txFeeFixed)
        2_000_000L, // keyDeposit
        500_000_000L, // poolDeposit
        16_384L, // maxTxSize
        4_310L, // coinsPerUtxoByte
        Ratio.of(15, 1_000), // minFeeRefScriptCostPerByte
        150L, // collateralPercentage
        5_000L, // maxValSize
        3L, // maxCollateralInputs
        14_000_000L, // maxTxExUnitsMem
        10_000_000_000L, // maxTxExUnitsSteps
        100_000_000_000L, // govActionDeposit
        CostModels.EMPTY,
        Ratio.of(577, 10_000), // priceMem   = 0.0577
        Ratio.of(721, 10_000_000)); // priceSteps = 0.0000721
  }

  /**
   * A partial from-genesis seed: only the Shelley-era pparams the shelley-genesis carries (the
   * later-era fields default to zero and must be served as documented null stubs, not the zeros).
   * Same shape {@code GenesisAccounting.parseShelleyProtocolParams} builds.
   */
  private static ProtocolParams genesisPartialParams() {
    return new ProtocolParams(44L, 155_381L, 2_000_000L, 500_000_000L, 16_384L);
  }

  @Test
  void protocolParamsMappedOntoCardanoscanFieldNames() {
    // Positive: with a ProtocolParams present the reshaper maps each ledger field onto its
    // cardanoscan name (mind the renames: minFeeA=txFeePerByte, utxoCostPerByte=coinsPerUtxoByte,
    // collateralPercent=collateralPercentage, maxValueSize=maxValSize).
    ScanNetworkApi api = new ScanNetworkApi(null, deployedPreviewParams());
    String json = api.protocolParameters();

    assertTrue(json.contains("\"minFeeA\":44"), json);
    assertTrue(json.contains("\"minFeeB\":155381"), json);
    assertTrue(json.contains("\"keyDeposit\":2000000"), json);
    assertTrue(json.contains("\"poolDeposit\":500000000"), json);
    assertTrue(json.contains("\"maxTxSize\":16384"), json);
    assertTrue(json.contains("\"utxoCostPerByte\":4310"), json);
    assertTrue(json.contains("\"collateralPercent\":150"), json);
    assertTrue(json.contains("\"maxValueSize\":5000"), json);
    assertTrue(json.contains("\"maxCollateralInputs\":3"), json);
    assertTrue(json.contains("\"govActionDeposit\":100000000000"), json);
    // Not a single null on the served fields (the reported bug was every field null).
    assertFalse(json.contains("\"minFeeA\":null"), json);
    assertFalse(json.contains("\"govActionDeposit\":null"), json);
  }

  @Test
  void executionPricesServedAsDecimalsWhenComplete() {
    // Task #59: priceMem / priceSteps ARE now decoded (Conway pparams idx 16) and served as exact
    // decimals from a complete snapshot-decoded set — 577/10000 = 0.0577, 721/10000000 = 0.0000721.
    String json = new ScanNetworkApi(null, deployedPreviewParams()).protocolParameters();
    assertTrue(json.contains("\"priceMem\":0.0577"), json);
    assertTrue(json.contains("\"priceSteps\":0.0000721"), json);
    assertFalse(json.contains("\"priceMem\":null"), json);
    assertFalse(json.contains("\"priceSteps\":null"), json);
    // The wire shape must NOT leak bean-only fields absent from cardanoscan's schema.
    assertFalse(json.contains("maxTxExUnitsMem"), json);
    assertFalse(json.contains("maxTxExUnitsSteps"), json);
  }

  @Test
  void genesisPartialSeedServesShelleyFieldsAndStubsLaterEra() {
    // Task #59 — the from-genesis (deployed-indexer) path: a partial Shelley seed (complete=false).
    // The Shelley-era fields are served for real; the later-era fields (absent from a Shelley
    // genesis) are documented null stubs, never the zero placeholder the record holds.
    String json = new ScanNetworkApi(null, genesisPartialParams(), false).protocolParameters();
    // Shelley-era fields: real (and current on every network — unchanged since Shelley).
    assertTrue(json.contains("\"minFeeA\":44"), json);
    assertTrue(json.contains("\"minFeeB\":155381"), json);
    assertTrue(json.contains("\"keyDeposit\":2000000"), json);
    assertTrue(json.contains("\"poolDeposit\":500000000"), json);
    assertTrue(json.contains("\"maxTxSize\":16384"), json);
    // Later-era fields: null (documented), NOT the zero placeholder that would look like real data.
    for (String f :
        new String[] {
          "utxoCostPerByte",
          "collateralPercent",
          "maxValueSize",
          "maxCollateralInputs",
          "priceMem",
          "priceSteps",
          "govActionDeposit"
        }) {
      assertTrue(json.contains("\"" + f + "\":null"), "expected " + f + ":null in " + json);
      assertFalse(
          json.contains("\"" + f + "\":0"), "must not serve a bogus zero for " + f + ": " + json);
    }
  }

  @Test
  void protocolParamsStubbedWhenNotWired() {
    // Negative: no ProtocolParams threaded on this index → the FULL cardanoscan shape, every field
    // null (never omitted, so a client schema is stable) — the "full shape, stubbed" contract.
    String json = new ScanNetworkApi(null, null).protocolParameters();
    for (String f :
        new String[] {
          "minFeeA",
          "minFeeB",
          "keyDeposit",
          "poolDeposit",
          "maxTxSize",
          "utxoCostPerByte",
          "collateralPercent",
          "maxValueSize",
          "maxCollateralInputs",
          "priceMem",
          "priceSteps",
          "govActionDeposit"
        }) {
      assertTrue(json.contains("\"" + f + "\":null"), "expected " + f + ":null in " + json);
    }
  }

  @Test
  void stubRegistryDocumentsProtocolParams() {
    // The "no undocumented null" contract: the whole-block network.protocolParams key documents the
    // provenance modes (snapshot-complete, from-genesis-complete (#78), from-genesis-partial,
    // checkpoint-null). Task #78 makes the from-genesis path serve the later-era fields (complete
    // when the alonzo+conway genesis are provided), so the later-era PER-FIELD stub keys are
    // DROPPED
    // — the registry no longer lists network.protocolParams.<later-era>.
    Set<String> keys = ScanStubs.registeredKeys();
    assertTrue(keys.contains("network.protocolParams"), "whole-block key stays");
    for (String laterEra :
        new String[] {
          "utxoCostPerByte",
          "collateralPercent",
          "maxValueSize",
          "maxCollateralInputs",
          "govActionDeposit",
          "priceMem",
          "priceSteps"
        }) {
      assertFalse(
          keys.contains("network.protocolParams." + laterEra),
          "later-era per-field stub key dropped (#78): " + laterEra);
    }
  }

  @Test
  void servedThroughAccountingProjectionWiring() throws Exception {
    // End-to-end: a projection carrying the snapshot-decoded pparams → the server reads them via
    // accounting.protocolParams() and /api/v1/network/protocolParams returns the real values.
    LedgerAccountingProjection accounting =
        new LedgerAccountingProjection(new LedgerState(), s -> s / 86_400L, MAX_SUPPLY, 8)
            .withProtocolParams(deployedPreviewParams());
    try (CardanoscanHttpServer server =
        new CardanoscanHttpServer(
            new InMemoryIndex(), null, new LedgerProjection(), accounting, null, 0, null, 100)) {
      String base = "http://127.0.0.1:" + server.start(0);
      HttpResponse<String> r =
          HttpClient.newHttpClient()
              .send(
                  HttpRequest.newBuilder(URI.create(base + "/api/v1/network/protocolParams"))
                      .GET()
                      .build(),
                  HttpResponse.BodyHandlers.ofString());
      assertEquals(200, r.statusCode(), r.body());
      assertTrue(r.body().contains("\"minFeeA\":44"), r.body());
      assertTrue(r.body().contains("\"poolDeposit\":500000000"), r.body());
      assertTrue(r.body().contains("\"govActionDeposit\":100000000000"), r.body());
      // #59: a complete set serves the decoded execution prices, not null.
      assertTrue(r.body().contains("\"priceMem\":0.0577"), r.body());
    }
  }

  @Test
  void genesisPartialParamsServedThroughAccountingWiring() throws Exception {
    // End-to-end (task #59): the from-genesis path installs a PARTIAL Shelley seed via
    // withProtocolParams(params, false); the server serves the Shelley-era fields and null-stubs
    // the
    // later-era ones — so /api/v1/network/protocolParams is NON-NULL on the from-genesis path (the
    // deployed indexers), where it was previously an all-null hole.
    LedgerAccountingProjection accounting =
        new LedgerAccountingProjection(new LedgerState(), s -> s / 86_400L, MAX_SUPPLY, 8)
            .withProtocolParams(genesisPartialParams(), false);
    try (CardanoscanHttpServer server =
        new CardanoscanHttpServer(
            new InMemoryIndex(), null, new LedgerProjection(), accounting, null, 0, null, 100)) {
      String base = "http://127.0.0.1:" + server.start(0);
      HttpResponse<String> r =
          HttpClient.newHttpClient()
              .send(
                  HttpRequest.newBuilder(URI.create(base + "/api/v1/network/protocolParams"))
                      .GET()
                      .build(),
                  HttpResponse.BodyHandlers.ofString());
      assertEquals(200, r.statusCode(), r.body());
      assertTrue(r.body().contains("\"minFeeA\":44"), r.body());
      assertTrue(r.body().contains("\"poolDeposit\":500000000"), r.body());
      // The reported bug (all-null) is gone: the Shelley-era fields are non-null.
      assertFalse(r.body().contains("\"minFeeA\":null"), r.body());
      // Later-era fields stay honest null stubs on the partial seed.
      assertTrue(r.body().contains("\"govActionDeposit\":null"), r.body());
      assertTrue(r.body().contains("\"utxoCostPerByte\":null"), r.body());
    }
  }

  @Test
  void notWiredAccountingLeavesParamsStubbed() throws Exception {
    // +/- for the fallback: no accounting projection at all → params null but the full shape holds.
    try (CardanoscanHttpServer server =
        new CardanoscanHttpServer(
            new InMemoryIndex(), null, new LedgerProjection(), null, null, 0, null, 100)) {
      String base = "http://127.0.0.1:" + server.start(0);
      HttpResponse<String> r =
          HttpClient.newHttpClient()
              .send(
                  HttpRequest.newBuilder(URI.create(base + "/api/v1/network/protocolParams"))
                      .GET()
                      .build(),
                  HttpResponse.BodyHandlers.ofString());
      assertEquals(200, r.statusCode(), r.body());
      assertTrue(r.body().contains("\"minFeeA\":null"), r.body());
      assertTrue(r.body().contains("\"govActionDeposit\":null"), r.body());
    }
  }
}
