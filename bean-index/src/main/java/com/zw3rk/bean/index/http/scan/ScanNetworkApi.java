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
import com.zw3rk.bean.ledger.conway.Ratio;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Reshapes network-wide state into cardanoscan.io's shapes ({@code /api/v1/network/state} + {@code
 * /api/v1/network/protocolParams}). The ada pots (reserves / treasury) and circulating supply are
 * <b>real</b> from the ledger-accounting projection (ada-pots evolution). Protocol parameters are
 * emitted from a {@link ProtocolParams} the server threads in (null → stubbed until wired).
 *
 * <p>The pparams come from one of two provenance modes (task&nbsp;#59): the <b>complete</b>
 * snapshot-decoded Conway pparams (every cardanoscan field is served, execution prices included),
 * or a <b>partial</b> from-genesis seed carrying only the Shelley-era fields the {@code
 * shelley-genesis} has (the later-era fields are absent, served as documented null stubs). {@code
 * paramsComplete} selects the mode.
 *
 * <p><b>Live pparams (task&nbsp;#71):</b> when an {@code accounting} projection is present the
 * served pparams are read <b>live from it per request</b> ({@link
 * LedgerAccountingProjection#protocolParams} / {@link
 * LedgerAccountingProjection#protocolParamsComplete}), not from the constructor snapshot — so a
 * governance {@code ParameterChange} the projection enacts at an epoch boundary (under {@code
 * -Dcardano.bean.ratify.enact=true}) is reflected immediately, rather than frozen at the
 * snapshot/genesis-initial value. Without an {@code accounting} projection the constructor-supplied
 * {@code protocolParams} / {@code paramsComplete} are used (the explicit-params callers + tests).
 */
public final class ScanNetworkApi {

  private final LedgerAccountingProjection
      accounting; // nullable — pots/circulation stubbed when absent; live pparams source (#71)
  private final ProtocolParams protocolParams; // nullable — fallback when accounting absent
  // Whether protocolParams is the full Conway set (snapshot) or a partial genesis seed (task #59) —
  // the fallback completeness flag used only when no accounting projection is present.
  private final boolean paramsComplete;

  /** Complete (snapshot-decoded) pparams — the full-set form (mirrors the pre-#59 behaviour). */
  public ScanNetworkApi(LedgerAccountingProjection accounting, ProtocolParams protocolParams) {
    this(accounting, protocolParams, true);
  }

  public ScanNetworkApi(
      LedgerAccountingProjection accounting,
      ProtocolParams protocolParams,
      boolean paramsComplete) {
    this.accounting = accounting;
    this.protocolParams = protocolParams;
    this.paramsComplete = paramsComplete;
  }

  /** {@code /api/v1/network/state}: circulating supply, reserves, treasury (from the ada pots). */
  public String state() {
    Json.Obj o = Json.obj();
    if (accounting == null) {
      ScanStubs.NETWORK.stub(o, "circulatingSupply");
      // liveCirculatingSupply is a served-when-wired derived value, not a documented stub.
      o.nul("liveCirculatingSupply");
      ScanStubs.NETWORK.stub(o, "reserves");
      ScanStubs.NETWORK.stub(o, "treasury");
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
      o.nul("liveCirculatingSupply"); // served-when-wired derived value, not a documented stub
    }
    if (pots.isPresent()) {
      o.num("reserves", pots.get().reserves()).num("treasury", pots.get().treasury());
    } else {
      ScanStubs.NETWORK.stub(o, "reserves");
      ScanStubs.NETWORK.stub(o, "treasury");
    }
    // The pots/circulation above are served as-of the accounting tip; flag it if that tip is
    // frozen.
    ScanJson.accountingStaleness(o, accounting);
    return o.build();
  }

  /**
   * {@code /api/v1/network/protocolParams}: the deployed protocol parameters (task&nbsp;#57/#59),
   * mapped from the ledger {@link ProtocolParams} onto cardanoscan's field names — note the
   * renames: {@code minFeeA}=txFeePerByte, {@code minFeeB}=txFeeFixed, {@code
   * utxoCostPerByte}=coinsPerUTxOByte, {@code collateralPercent}=collateralPercentage, {@code
   * maxValueSize}=maxValSize. Every branch emits the SAME 12 field names (the "full shape, stubbed"
   * contract):
   *
   * <ul>
   *   <li><b>No pparams wired</b> — the full shape with every field null (documented at {@code
   *       network.protocolParams}).
   *   <li><b>Complete (snapshot-decoded)</b> — every field served; the execution prices ({@code
   *       priceMem}/{@code priceSteps}) are rendered as decimals from the decoded idx-16 rationals
   *       (task&nbsp;#59; null only if that snapshot's pparams carried no prices).
   *   <li><b>Partial (from-genesis seed)</b> — the Shelley-era fields ({@code minFeeA}, {@code
   *       minFeeB}, {@code keyDeposit}, {@code poolDeposit}, {@code maxTxSize}) are served from the
   *       {@code shelley-genesis}; the later-era fields ({@code utxoCostPerByte}, {@code
   *       collateralPercent}, {@code maxValueSize}, {@code maxCollateralInputs}, {@code priceMem},
   *       {@code priceSteps}, {@code govActionDeposit}) are absent from a Shelley genesis and
   *       served as documented null stubs (never the zero placeholder they hold). The served value
   *       is as-of genesis and may lag later governance parameter changes.
   * </ul>
   */
  public String protocolParameters() {
    Json.Obj o = Json.obj();
    // #71: prefer the projection's CURRENT (possibly enacted) params over the constructor snapshot,
    // so an epoch-boundary ParameterChange is served immediately; fall back to the explicit params
    // only when no accounting projection is wired (the direct-params callers + tests).
    ProtocolParams p =
        accounting != null ? accounting.protocolParams().orElse(null) : protocolParams;
    boolean complete = accounting != null ? accounting.protocolParamsComplete() : paramsComplete;
    if (p == null) {
      // Not wired (a checkpoint-restored serve path carries no decoded pparams): emit the full
      // shape, every field null and documented at network.protocolParams.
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
        ScanStubs.PROTOCOL_PARAMS.stub(o, f);
      }
      return o.build();
    }
    // The Shelley-era fields — present in BOTH provenance modes (a Shelley genesis carries them).
    o.num("minFeeA", p.minFeeA())
        .num("minFeeB", p.minFeeB())
        .num("keyDeposit", p.keyDeposit())
        .num("poolDeposit", p.poolDeposit())
        .num("maxTxSize", p.maxTxSize());
    // The later-era fields — served from a complete (snapshot) set; on a partial from-genesis seed
    // they are absent (the Shelley genesis has none of them), so they are documented null stubs
    // rather than the zero placeholder the ProtocolParams record holds.
    laterLong(o, "utxoCostPerByte", p.coinsPerUtxoByte(), complete);
    laterLong(o, "collateralPercent", p.collateralPercentage(), complete);
    laterLong(o, "maxValueSize", p.maxValSize(), complete);
    laterLong(o, "maxCollateralInputs", p.maxCollateralInputs(), complete);
    price(o, "priceMem", p.priceMem(), complete);
    price(o, "priceSteps", p.priceSteps(), complete);
    laterLong(o, "govActionDeposit", p.govActionDeposit(), complete);
    return o.build();
  }

  /**
   * Serve a later-era numeric pparam: the decoded value when the resolved params are {@code
   * complete}, else a documented null stub (the from-genesis Shelley seed does not carry it).
   */
  private void laterLong(Json.Obj o, String field, long value, boolean complete) {
    if (complete) {
      o.num(field, value);
    } else {
      ScanStubs.PROTOCOL_PARAMS.stub(o, field);
    }
  }

  /**
   * Serve a Plutus execution-unit price (task&nbsp;#59): the decoded idx-16 rational rendered as a
   * JSON decimal when the resolved params are {@code complete} and present, else a documented null
   * stub — a partial genesis seed has no prices, and a pre-Alonzo snapshot's pparams carry none
   * ({@link Ratio#ZERO}).
   */
  private void price(Json.Obj o, String field, Ratio p, boolean complete) {
    if (complete && p != null && p.numerator().signum() != 0) {
      o.raw(field, decimalOf(p));
    } else {
      ScanStubs.PROTOCOL_PARAMS.stub(o, field);
    }
  }

  /**
   * The exact decimal of a non-negative rational for the JSON body — Cardano execution prices
   * always have a power-of-ten denominator so the division terminates; a hypothetical
   * non-terminating rational is rounded HALF_UP at scale 12 (never hit on-chain). Trailing zeros
   * are stripped.
   */
  private static String decimalOf(Ratio r) {
    BigDecimal num = new BigDecimal(r.numerator());
    BigDecimal den = new BigDecimal(r.denominator());
    BigDecimal d;
    try {
      d = num.divide(den); // exact when it terminates (the on-chain case)
    } catch (ArithmeticException nonTerminating) {
      d = num.divide(den, 12, RoundingMode.HALF_UP);
    }
    return d.stripTrailingZeros().toPlainString();
  }

  private static void numOrNull(Json.Obj o, String field, OptionalLong v) {
    if (v.isPresent()) {
      o.num(field, v.getAsLong());
    } else {
      o.nul(field);
    }
  }
}
