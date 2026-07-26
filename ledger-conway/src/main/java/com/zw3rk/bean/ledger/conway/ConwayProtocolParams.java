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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborWriter;

/**
 * The canonical built-in deployed-Conway protocol-parameters baseline.
 *
 * <p>Ledger overlays, historical diagnostics, and N2C's no-snapshot fallback all need the same
 * valid 31-field array, so the value lives with the Conway ledger rather than in an application
 * wiring package.
 */
public final class ConwayProtocolParams {

  private ConwayProtocolParams() {}

  /**
   * The deployed {@code maxBlockBodySize} protocol parameter (bytes) — {@code 90_112} on Cardano
   * mainnet / preview / preprod (and the pre-freeze Dijkstra default). The single source of truth
   * for the value {@link #pparams()} encodes below AND the one the forge-report fullness gauge
   * divides by ({@code fullness = 100 · block-body-bytes / maxBlockBodySize}). Sourced here — the
   * deployed-Conway pparams table — rather than hardcoded blindly at each use site.
   */
  public static final long MAX_BLOCK_BODY_SIZE = 90_112L;

  /**
   * A CBOR rational ({@code UnitInterval}/{@code NonNegativeInterval}) = tag 30 {@code [num, den]}.
   */
  private static void ratio(CborWriter w, long num, long den) {
    w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }

  /**
   * A complete <b>deployed-Conway</b> {@code PParams} — the <b>31</b>-field positional array {@code
   * cardano-cli 10.15.1} expects (verified live), with plausible Preview-like values and an
   * <em>empty</em> cost-model map (no Plutus cost models; enough for {@code query
   * protocol-parameters} and non-script fee calc). Coin/size/count fields are bare uints; intervals
   * are tag-30 ratios; protocol version is {@code [major, minor]}; ex-units are {@code [mem,
   * steps]}; poolVotingThresholds is 5 unit intervals (incl. ppSecurityGroup) and
   * drepVotingThresholds 10; a trailing {@code minFeeRefScriptCostPerByte} (a NonNegativeInterval)
   * is field 31. (The current cardano-ledger HEAD {@code Conway/PParams.hs} encodes a newer,
   * divergent 30-field layout — poolVT 4, no ref-script field — so we follow the live wire here.)
   */
  public static byte[] pparams() {
    CborWriter w = new CborWriter().writeArrayHeader(31);
    w.writeUInt(44); // 1 minFeeA
    w.writeUInt(155_381); // 2 minFeeB
    w.writeUInt(MAX_BLOCK_BODY_SIZE); // 3 maxBlockBodySize
    w.writeUInt(16_384); // 4 maxTxSize
    w.writeUInt(1_100); // 5 maxBlockHeaderSize
    w.writeUInt(2_000_000); // 6 keyDeposit
    w.writeUInt(500_000_000); // 7 poolDeposit
    w.writeUInt(18); // 8 eMax (poolRetireMaxEpoch)
    w.writeUInt(500); // 9 nOpt (stakePoolTargetNum)
    ratio(w, 3, 10); // 10 a0 (poolPledgeInfluence)
    ratio(w, 3, 1_000); // 11 rho (monetaryExpansion)
    ratio(w, 2, 10); // 12 tau (treasuryCut)
    w.writeArrayHeader(2).writeUInt(10).writeUInt(0); // 13 protocolVersion [major, minor]
    w.writeUInt(170_000_000); // 14 minPoolCost
    w.writeUInt(4_310); // 15 coinsPerUTxOByte
    w.writeMapHeader(0); // 16 costModels (empty)
    w.writeArrayHeader(2); // 17 prices [mem, steps]
    ratio(w, 577, 10_000);
    ratio(w, 721, 10_000_000);
    w.writeArrayHeader(2).writeUInt(14_000_000).writeUInt(10_000_000_000L); // 18 maxTxExUnits
    w.writeArrayHeader(2).writeUInt(62_000_000).writeUInt(20_000_000_000L); // 19 maxBlockExUnits
    w.writeUInt(5_000); // 20 maxValSize
    w.writeUInt(150); // 21 collateralPercentage
    w.writeUInt(3); // 22 maxCollateralInputs
    w.writeArrayHeader(5); // 23 poolVotingThresholds (5 incl. ppSecurityGroup — deployed Conway)
    for (int i = 0; i < 5; i++) {
      ratio(w, 51, 100);
    }
    w.writeArrayHeader(10); // 24 drepVotingThresholds (10 unit intervals)
    for (int i = 0; i < 10; i++) {
      ratio(w, 51, 100);
    }
    w.writeUInt(0); // 25 committeeMinSize
    w.writeUInt(146); // 26 committeeMaxTermLength
    w.writeUInt(6); // 27 govActionLifetime
    w.writeUInt(100_000_000_000L); // 28 govActionDeposit
    w.writeUInt(500_000_000); // 29 drepDeposit
    w.writeUInt(20); // 30 drepActivity
    ratio(w, 15, 1); // 31 minFeeRefScriptCostPerByte (NonNegativeInterval; deployed Conway, PV9+)
    return w.toByteArray();
  }
}
