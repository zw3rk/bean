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
package com.zw3rk.bean.index.http.scan;

import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.Pots;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Reshapes network-wide state into cardanoscan.io's shapes ({@code /api/v1/network/state} + {@code
 * /api/v1/network/protocolParams}). The ada pots (reserves / treasury) and circulating supply are
 * <b>real</b> from the ledger-accounting projection (ada-pots evolution). Protocol parameters are
 * emitted from a {@link ProtocolParams} the server threads in from the bootstrap snapshot (null →
 * stubbed until wired).
 */
public final class ScanNetworkApi {

  private final LedgerAccountingProjection
      accounting; // nullable — pots/circulation stubbed when absent
  private final ProtocolParams protocolParams; // nullable — params stubbed until wired

  public ScanNetworkApi(LedgerAccountingProjection accounting, ProtocolParams protocolParams) {
    this.accounting = accounting;
    this.protocolParams = protocolParams;
  }

  /** {@code /api/v1/network/state}: circulating supply, reserves, treasury (from the ada pots). */
  public String state() {
    Json.Obj o = Json.obj();
    if (accounting == null) {
      ScanStubs.nul(o, "circulatingSupply");
      ScanStubs.nul(o, "liveCirculatingSupply");
      ScanStubs.nul(o, "reserves");
      ScanStubs.nul(o, "treasury");
      ScanJson.accountingStaleness(o, accounting);
      return o.build();
    }
    Optional<Pots> pots = accounting.pots();
    OptionalLong circ = accounting.circulation();
    numOrNull(o, "circulatingSupply", circ);
    // Live circulating ≈ circulation − treasury (both settled at the ada-pots).
    if (circ.isPresent() && pots.isPresent()) {
      o.num("liveCirculatingSupply", circ.getAsLong() - pots.get().treasury());
    } else {
      ScanStubs.nul(o, "liveCirculatingSupply");
    }
    if (pots.isPresent()) {
      o.num("reserves", pots.get().reserves()).num("treasury", pots.get().treasury());
    } else {
      ScanStubs.nul(o, "reserves");
      ScanStubs.nul(o, "treasury");
    }
    // The pots/circulation above are served as-of the accounting tip; flag it if that tip is
    // frozen.
    ScanJson.accountingStaleness(o, accounting);
    return o.build();
  }

  /**
   * {@code /api/v1/network/protocolParams}: the deployed protocol parameters (task&nbsp;#57),
   * mapped from the ledger {@link ProtocolParams} onto cardanoscan's field names — note the
   * renames: {@code minFeeA}=txFeePerByte, {@code minFeeB}=txFeeFixed, {@code
   * utxoCostPerByte}=coinsPerUTxOByte, {@code collateralPercent}=collateralPercentage, {@code
   * maxValueSize}=maxValSize. When no {@link ProtocolParams} is wired on this index the full
   * cardanoscan shape is emitted with every field null (never omitted, so a client schema stays
   * stable) — documented in {@link ScanStubs} under {@code network.protocolParams}. Both branches
   * emit the SAME 12 field names (the "full shape, stubbed" contract).
   */
  public String protocolParameters() {
    Json.Obj o = Json.obj();
    ProtocolParams p = protocolParams;
    if (p == null) {
      // Not wired (a from-genesis / checkpoint-restored serve path carries no decoded pparams):
      // emit the full shape, every field null and documented at network.protocolParams.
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
        ScanStubs.nul(o, f);
      }
      return o.build();
    }
    o.num("minFeeA", p.minFeeA())
        .num("minFeeB", p.minFeeB())
        .num("keyDeposit", p.keyDeposit())
        .num("poolDeposit", p.poolDeposit())
        .num("maxTxSize", p.maxTxSize())
        .num("utxoCostPerByte", p.coinsPerUtxoByte())
        .num("collateralPercent", p.collateralPercentage())
        .num("maxValueSize", p.maxValSize())
        .num("maxCollateralInputs", p.maxCollateralInputs());
    // priceMem / priceSteps (execution-unit prices) are NOT decoded into bean's ProtocolParams
    // (skipped at Conway pparams idx 16), so they stay null even when the rest are served — a
    // documented stub (network.protocolParams.priceMem/priceSteps), not an undocumented hole.
    ScanStubs.nul(o, "priceMem");
    ScanStubs.nul(o, "priceSteps");
    return o.num("govActionDeposit", p.govActionDeposit()).build();
  }

  private static void numOrNull(Json.Obj o, String field, OptionalLong v) {
    if (v.isPresent()) {
      o.num(field, v.getAsLong());
    } else {
      o.nul(field);
    }
  }
}
