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
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import org.junit.jupiter.api.Test;

/**
 * Task #57 — {@code /api/v1/network/protocolParams} must serve the real deployed protocol
 * parameters (from the ledger-accounting projection's snapshot-decoded {@link ProtocolParams})
 * under cardanoscan's field names, not an all-null hole. Any field that genuinely has no ledger
 * source (the execution-unit prices) stays null but is documented in {@link ScanStubs} — no
 * undocumented null. Synthetic + hand-computed, no network. Mirrors {@link
 * ScanGovNetworkEpochTest}.
 */
final class ScanProtocolParamsTest {

  private static final long MAX_SUPPLY = 45_000_000_000_000_000L;

  /** A ProtocolParams with the deployed Conway/Preview values — every field distinct + known. */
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
        100_000_000_000L); // govActionDeposit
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
  void executionPricesStayStubbedEvenWhenParamsPresent() {
    // priceMem / priceSteps (execution-unit prices) are NOT decoded into bean's ProtocolParams
    // (skipped at Conway pparams idx 16) — so they stay null even with the rest served, and are
    // registered in ScanStubs (no undocumented null).
    String json = new ScanNetworkApi(null, deployedPreviewParams()).protocolParameters();
    assertTrue(json.contains("\"priceMem\":null"), json);
    assertTrue(json.contains("\"priceSteps\":null"), json);
    // The wire shape must NOT leak bean-only fields absent from cardanoscan's schema.
    assertFalse(json.contains("maxTxExUnitsMem"), json);
    assertFalse(json.contains("maxTxExUnitsSteps"), json);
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
    // The "no undocumented null" contract: every intentionally-null protocolParams field has a
    // reason in the stub registry at /api/v1/_meta/stubs.
    String stubs = ScanStubs.notesJson();
    assertTrue(stubs.contains("network.protocolParams"), stubs);
    assertTrue(stubs.contains("network.protocolParams.priceMem"), stubs);
    assertTrue(stubs.contains("network.protocolParams.priceSteps"), stubs);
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
      assertTrue(r.body().contains("\"priceMem\":null"), r.body());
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
