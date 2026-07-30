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
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.PotsView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.ProtocolView;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.RationalView;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.Supplier;

/**
 * Reshapes network-wide state into cardanoscan.io's shapes ({@code /api/v1/network/state} + {@code
 * /api/v1/network/protocolParams}). The ada pots (reserves / treasury) and circulating supply are
 * <b>real</b> from the ledger-accounting projection (ada-pots evolution). Protocol parameters are
 * emitted from its owner-neutral {@link ProtocolView} (absent → stubbed until wired).
 *
 * <p>The view preserves its provenance mode: a complete checkpoint exposes every cardanoscan field
 * (including execution prices), while a partial from-genesis seed leaves later-era values absent so
 * they remain documented null stubs. It is read live per request, so an enacted governance
 * parameter change is reflected immediately.
 */
public final class ScanNetworkApi {

  private final LedgerAccountingProjection
      accounting; // nullable — state and protocol views are stubbed when absent
  private final Supplier<Optional<ProtocolView>> protocols;

  public ScanNetworkApi(LedgerAccountingProjection accounting) {
    this(accounting, accounting == null ? Optional::empty : accounting::protocol);
  }

  private ScanNetworkApi(
      LedgerAccountingProjection accounting, Supplier<Optional<ProtocolView>> protocols) {
    this.accounting = accounting;
    this.protocols = Objects.requireNonNull(protocols, "protocols");
  }

  /**
   * A protocol-only reshaper over an already owner-neutral immutable view.
   *
   * <p>This keeps offline shape/golden tests independent of the stateful accounting provider
   * without reintroducing a private ledger-model or raw-parameter fallback.
   */
  public static ScanNetworkApi protocolOnly(ProtocolView protocol) {
    Objects.requireNonNull(protocol, "protocol");
    return new ScanNetworkApi(null, () -> Optional.of(protocol));
  }

  /** {@code /api/v1/network/state}: circulating supply, reserves, treasury (from the ada pots). */
  public String state() {
    Json.Obj o = Json.obj();
    if (!accountingAvailable()) {
      ScanStubs.NETWORK.stub(o, "circulatingSupply");
      // liveCirculatingSupply is a served-when-wired derived value, not a documented stub.
      o.nul("liveCirculatingSupply");
      ScanStubs.NETWORK.stub(o, "reserves");
      ScanStubs.NETWORK.stub(o, "treasury");
      ScanJson.accountingStaleness(o, accounting);
      return o.build();
    }
    Optional<PotsView> pots = accounting.pots();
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
   * mapped from the ledger {@link ProtocolView} onto cardanoscan's field names — note the renames:
   * {@code minFeeA}=txFeePerByte, {@code minFeeB}=txFeeFixed, {@code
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
    // Read the projection's CURRENT (possibly enacted) owner-neutral view on every request.
    ProtocolView p = protocols.get().orElse(null);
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
    // The Shelley-era fields are present in both provenance modes.
    o.num("minFeeA", p.minFeeA())
        .num("minFeeB", p.minFeeB())
        .num("keyDeposit", p.keyDeposit())
        .num("poolDeposit", p.poolDeposit())
        .num("maxTxSize", p.maxTxSize());
    // The later-era fields are null in a partial view, preserving the existing honest stubs.
    laterLong(o, "utxoCostPerByte", p.coinsPerUtxoByte());
    laterLong(o, "collateralPercent", p.collateralPercentage());
    laterLong(o, "maxValueSize", p.maxValueSize());
    laterLong(o, "maxCollateralInputs", p.maxCollateralInputs());
    price(o, "priceMem", p.priceMemory());
    price(o, "priceSteps", p.priceSteps());
    laterLong(o, "govActionDeposit", p.govActionDeposit());
    return o.build();
  }

  /**
   * Serve a later-era numeric pparam: the decoded value when the resolved params are {@code
   * non-null}, else a documented null stub (the from-genesis Shelley seed does not carry it).
   */
  private void laterLong(Json.Obj o, String field, Long value) {
    if (value != null) {
      o.num(field, value);
    } else {
      ScanStubs.PROTOCOL_PARAMS.stub(o, field);
    }
  }

  /**
   * Serve a Plutus execution-unit price (task&nbsp;#59): the decoded idx-16 rational rendered as a
   * JSON decimal when present, else a documented null stub — a partial genesis seed has no prices,
   * and a pre-Alonzo checkpoint carries none.
   */
  private void price(Json.Obj o, String field, RationalView p) {
    if (p != null && p.numerator().signum() != 0) {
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
  private static String decimalOf(RationalView r) {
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

  private boolean accountingAvailable() {
    return accounting != null && accounting.isAvailable();
  }
}
