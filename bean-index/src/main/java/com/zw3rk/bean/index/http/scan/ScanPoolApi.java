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
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.LedgerProjection.PoolParams;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Reshapes stake pools into cardanoscan.io's pool shapes ({@code /pool/:x} + {@code /api/v1/pool}
 * (+list)). The registry (pledge / cost / margin / owners / relays / metadata anchor / retirement)
 * is on-chain-derivable from {@link LedgerProjection}; the <b>live/active stake + saturation</b>
 * come from the ledger-accounting projection ({@link LedgerAccountingProjection}, when wired). The
 * pool's <b>current-epoch and lifetime block counts</b> come from the same projection
 * (task&nbsp;#22 — {@code nesBcur} and the monotone lifetime accumulator); lifetime <b>rewards</b>
 * stay null-stubbed (the reward {@code Result} is per-credential, not per-pool — see {@link
 * ScanStubs}).
 */
public final class ScanPoolApi {

  private static final HexFormat HEX = HexFormat.of();

  private final LedgerProjection ledger;
  private final LedgerAccountingProjection accounting; // nullable — pool stats stubbed when absent
  private final long optimalPoolCount; // k (nOpt) for saturation; 0 = unknown → saturation null

  public ScanPoolApi(
      LedgerProjection ledger, LedgerAccountingProjection accounting, long optimalPoolCount) {
    this.ledger = ledger;
    this.accounting = accounting;
    this.optimalPoolCount = optimalPoolCount;
  }

  /** {@code /pool/:x} + {@code /api/v1/pool}: one pool's registry + live stake + saturation. */
  public Optional<String> pool(byte[] poolId) {
    String idHex = HEX.formatHex(poolId);
    PoolParams p = ledger.poolParams().get(idHex);
    if (p == null) {
      return Optional.empty();
    }
    return Optional.of(poolJson(poolId, idHex, p));
  }

  /** {@code /api/v1/pool/list}: every registered pool with its core params + stake. */
  public String pools() {
    Json.Arr arr = Json.arr();
    ledger.poolParams().forEach((idHex, p) -> arr.raw(poolJson(HEX.parseHex(idHex), idHex, p)));
    return arr.build();
  }

  private String poolJson(byte[] poolId, String idHex, PoolParams p) {
    Json.Obj o =
        Json.obj()
            .str("poolId", Bech32.encode("pool", poolId))
            .str("poolIdHex", idHex)
            .str("status", p.retiredEpoch().isPresent() ? "retiring" : "registered")
            .num("declaredPledge", p.pledge())
            .num("cost", p.cost())
            .num("margin", java.math.BigInteger.valueOf((long) (p.margin() * 1_000_000_000L)))
            .str("marginRatio", Double.toString(p.margin()))
            .str("rewardAccount", CardanoAddress.toBech32(p.rewardAccount()))
            .raw("owners", ownerHashes(p))
            .raw("relays", relays(p));
    ledger
        .poolVrf(poolId)
        .ifPresentOrElse(vrf -> o.str("vrfKeyHash", HEX.formatHex(vrf)), () -> o.nul("vrfKeyHash"));
    ledger
        .poolMetadata(poolId)
        .ifPresentOrElse(ref -> o.raw("metadata", metadata(ref)), () -> o.nul("metadata"));
    if (p.retiredEpoch().isPresent()) {
      o.num("retiringEpoch", p.retiredEpoch().get());
    } else {
      o.nul("retiringEpoch");
    }
    o.num("delegatorCount", delegatorCount(idHex));
    stakeAndSaturation(o, poolId);
    blockCounts(o, idHex);
    // Live stake needs the ledger epoch stake distribution; lifetime rewards are not cleanly
    // attributable per pool (the reward Result is per-credential) — both stay stubbed.
    ScanStubs.nul(o, "liveStake");
    ScanStubs.nul(o, "lifetimeRewards");
    // The active stake / saturation / block counts above are as-of the accounting tip; flag it if
    // that tip is frozen (stale).
    ScanJson.accountingStaleness(o, accounting);
    return o.build();
  }

  /**
   * Per-pool block production (task&nbsp;#22): the current epoch's {@code nesBcur} count and the
   * monotone lifetime total, both from the ledger-accounting projection. Stubbed when no accounting
   * is wired.
   */
  private void blockCounts(Json.Obj o, String idHex) {
    if (accounting == null) {
      ScanStubs.nul(o, "currentEpochBlocks");
      ScanStubs.nul(o, "lifetimeBlocks");
      return;
    }
    o.num("currentEpochBlocks", accounting.currentEpochBlocksOf(idHex));
    o.num("lifetimeBlocks", accounting.lifetimeBlocksOf(idHex));
  }

  /**
   * Active stake (from the frozen σ distribution) + saturation level, when the accounting is wired.
   */
  private void stakeAndSaturation(Json.Obj o, byte[] poolId) {
    if (accounting == null) {
      ScanStubs.nul(o, "activeStake");
      ScanStubs.nul(o, "saturationLevel");
      return;
    }
    OptionalLong active = activeStakeOf(poolId);
    if (active.isEmpty()) {
      o.num("activeStake", 0L);
      o.num("saturationLevel", java.math.BigInteger.ZERO);
      return;
    }
    o.num("activeStake", active.getAsLong());
    OptionalLong circ = accounting.circulation();
    if (optimalPoolCount > 0 && circ.isPresent() && circ.getAsLong() > 0) {
      double saturationPoint = circ.getAsLong() / (double) optimalPoolCount;
      double level = active.getAsLong() / saturationPoint;
      o.str("saturationLevel", Double.toString(level));
    } else {
      ScanStubs.nul(o, "saturationLevel");
    }
  }

  private OptionalLong activeStakeOf(byte[] poolId) {
    for (LedgerState.TotalStakePool tsp : accounting.ledger().totalStakeFractionDistribution()) {
      if (java.util.Arrays.equals(tsp.poolId(), poolId)) {
        return OptionalLong.of(tsp.activeStake());
      }
    }
    return OptionalLong.empty();
  }

  private int delegatorCount(String idHex) {
    int n = 0;
    for (Map.Entry<Credential, byte[]> e : ledger.delegations().entrySet()) {
      if (HEX.formatHex(e.getValue()).equals(idHex)) {
        n++;
      }
    }
    return n;
  }

  private static String ownerHashes(PoolParams p) {
    Json.Arr arr = Json.arr();
    p.owners().forEach(h -> arr.str(HEX.formatHex(h)));
    return arr.build();
  }

  private static String relays(PoolParams p) {
    Json.Arr arr = Json.arr();
    p.relays().forEach(arr::str);
    return arr.build();
  }

  private static String metadata(Cert.PoolRegister.MetadataRef ref) {
    return Json.obj().str("url", ref.url()).str("metadataHash", HEX.formatHex(ref.hash())).build();
  }
}
