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
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.CurrentPoolView;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Anchor;
import java.util.HexFormat;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * Reshapes stake pools into cardanoscan.io's pool shapes ({@code /pool/:x} + {@code /api/v1/pool}
 * (+list)). The registry (pledge / cost / margin / owners / relays / metadata anchor / retirement)
 * is on-chain-derivable from {@link LedgerProjection}; the <b>stake / pledge / saturation</b> come
 * from the ledger-accounting projection ({@link LedgerAccountingProjection}, when wired), matching
 * cardano-ledger's definitions (verified against the Haskell source):
 *
 * <ul>
 *   <li><b>liveStake</b> — the <em>current</em> ledger state, Σ over the pool's delegators of
 *       (UTxO-controlled coin + reward balance). cardano-ledger {@code
 *       poolsByTotalStakeFraction}/{@code currentSnapshot} (NOT a frozen snapshot).
 *   <li><b>activeStake</b> — the frozen <b>set</b> stake snapshot (σ) that drives THIS epoch's
 *       leader election (cardano-ledger {@code nesPd = calculatePoolDistr ssStakeSet}); null until
 *       the snapshots are seeded.
 *   <li><b>activePledge</b> — Σ of the pool owners' live stake delegating to the pool
 *       (cardano-ledger {@code accOwnerStake}; the pledge is met iff {@code activePledge ≥
 *       declaredPledge}).
 *   <li><b>saturationLevel</b> — {@code liveStake / (circulation / nOpt)}, {@code circulation =
 *       maxLovelaceSupply − reserves} (cardano-ledger {@code maxPool'}, {@code z0 = 1/nOpt});
 *       cardanoscan pairs saturation with the LIVE stake.
 * </ul>
 *
 * <p>The pool's <b>current-epoch and lifetime block counts</b> come from the same projection
 * (task&nbsp;#22 — {@code nesBcur} and the monotone lifetime accumulator); its <b>lifetime
 * rewards</b> come from the parallel monotone reward accumulator (task&nbsp;#76 — the leader +
 * member lovelace credited to the pool each completed epoch, attributed at reward-credit time so no
 * delegation graph is retained). All are null only when no accounting projection is wired.
 */
public final class ScanPoolApi {

  private static final HexFormat HEX = HexFormat.of();

  private final LedgerProjection ledger;
  private final LedgerAccountingProjection accounting; // nullable — pool stats stubbed when absent

  public ScanPoolApi(LedgerProjection ledger, LedgerAccountingProjection accounting) {
    this.ledger = ledger;
    this.accounting = accounting;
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
    // Lifetime *rewards* (task #76): the monotone leader + member lovelace credited to this pool
    // across all completed epochs, accumulated by the accounting projection exactly like
    // lifetimeBlocks (#22) — no delegation graph retained, the pool identity is in hand at
    // reward-credit time. Null only when no accounting is wired; 0 in σ-rotation mode (no reward
    // update is computed there).
    if (!accountingAvailable()) {
      // Served-when-wired fallback (task #76) — a plain null, not a documented ScanStubs stub.
      o.nul("lifetimeRewards");
    } else {
      o.num("lifetimeRewards", accounting.lifetimePoolRewardsOf(idHex));
    }
    // The stake / pledge / saturation / block counts above are as-of the accounting tip; flag it if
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
    if (!accountingAvailable()) {
      // Served-when-wired fallback (task #22) — plain nulls, not documented ScanStubs stubs.
      o.nul("currentEpochBlocks").nul("lifetimeBlocks");
      return;
    }
    o.num("currentEpochBlocks", accounting.currentEpochBlocksOf(idHex));
    o.num("lifetimeBlocks", accounting.lifetimeBlocksOf(idHex));
  }

  /**
   * The pool's live stake, frozen active (set-snapshot) stake, active pledge and saturation — all
   * from the ledger-accounting projection, in cardano-ledger's definitions (see the class javadoc).
   * All four are null-stubbed when no accounting is wired; {@code activeStake} is additionally null
   * until the set snapshot is seeded.
   */
  private void stakeAndSaturation(Json.Obj o, byte[] poolId) {
    Optional<CurrentPoolView> resolved =
        accountingAvailable() ? accounting.currentPool(poolId) : Optional.empty();
    if (resolved.isEmpty()) {
      ScanStubs.POOL.stub(o, "liveStake");
      ScanStubs.POOL.stub(o, "activeStake");
      ScanStubs.POOL.stub(o, "activePledge");
      ScanStubs.POOL.stub(o, "saturationLevel");
      return;
    }
    CurrentPoolView current = resolved.orElseThrow();
    // Live stake — the CURRENT ledger state: Σ over creds delegated to the pool of (UTxO coin +
    // reward balance). cardano-ledger poolsByTotalStakeFraction/currentSnapshot; not a snapshot.
    long live = current.delegatedStake();
    o.num("liveStake", live);
    // Active stake — the frozen SET snapshot (σ) that drives THIS epoch's leader election
    // (cardano-ledger nesPd = calculatePoolDistr ssStakeSet). Null until the snapshots are seeded;
    // a registered pool absent from the seeded set distribution has 0 active stake.
    OptionalLong active = current.setSnapshotStake();
    if (active.isPresent()) {
      o.num("activeStake", active.getAsLong());
    } else {
      ScanStubs.POOL.stub(o, "activeStake");
    }
    // Active pledge — Σ of the pool owners' live stake that delegates to this pool (cardano-ledger
    // accOwnerStake); the declared pledge is met iff activePledge ≥ declaredPledge.
    o.num("activePledge", current.ownerDelegatedStake());
    // Saturation — liveStake / (circulation / nOpt), circulation = maxLovelaceSupply − reserves
    // (cardano-ledger maxPool', z0 = 1/nOpt). cardanoscan pairs saturation with the LIVE stake, so
    // the numerator is the live stake, not the frozen active stake.
    OptionalLong circ = accounting.circulation();
    OptionalLong optimal = current.optimalPoolCount();
    if (optimal.isPresent()
        && optimal.getAsLong() > 0
        && circ.isPresent()
        && circ.getAsLong() > 0) {
      double saturationPoint = circ.getAsLong() / (double) optimal.getAsLong();
      o.str("saturationLevel", Double.toString(live / saturationPoint));
    } else {
      ScanStubs.POOL.stub(o, "saturationLevel");
    }
  }

  private int delegatorCount(String idHex) {
    int n = 0;
    for (var e : ledger.delegations().entrySet()) {
      if (HEX.formatHex(e.getValue()).equals(idHex)) {
        n++;
      }
    }
    return n;
  }

  private boolean accountingAvailable() {
    return accounting != null && accounting.isAvailable();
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

  private static String metadata(Anchor ref) {
    return Json.obj().str("url", ref.url()).str("metadataHash", HEX.formatHex(ref.hash())).build();
  }
}
