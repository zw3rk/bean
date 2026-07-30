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

import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.index.http.JsonParser;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The single, site-derived registry of cardanoscan.io response fields the bean-index substrate
 * emits as JSON {@code null} — the "full shape, stubbed" contract of the cardanoscan-compat
 * surface. Every such field is listed under exactly one {@link Resource} (a reshaper's co-located
 * stub table) together with the {@code reason} that says why it is null and what would fill it.
 * This is the <em>one</em> source of truth: a reshaper's stub site ({@link Resource#stub(Json.Obj,
 * String)}) resolves its reason from the same table it registers under, so a null and its reason
 * cannot drift; the global {@code /api/v1/_meta/stubs} registry is the {@link #registeredKeys()
 * union} of these tables (not a parallel hand-maintained map); and the per-response {@code
 * ?meta=stubs} annotation ({@link #withMeta}) walks a built response back through the same tables.
 * A stub site for an un-registered field fails loudly (an undocumented stub is a bug); a registry
 * entry no reshaper emits is caught by the derived-registry drift guard (see {@code
 * ScanStubsRegistryTest}).
 *
 * <p>The tables document two kinds of null:
 *
 * <ul>
 *   <li><b>Served-when-wired</b> — mostly derived from a projection when it is wired, and listed
 *       here only to document the JSON {@code null} the field carries when that projection is
 *       <em>absent</em> (pool live/active stake, active pledge and saturation; reward-account stake
 *       / rewards-available / registration status / cumulative withdrawn; network reserves /
 *       treasury / circulating supply and protocol parameters; the settled-epoch aggregates and
 *       genesis-derived epoch start/end; DRep + per-action governance voting power; the
 *       constitutional-committee state).
 *   <li><b>Genesis-clock</b> — the block / transaction / epoch wall-clock timestamps, served from
 *       the era-aware genesis clock when one is wired, {@code null} otherwise.
 * </ul>
 *
 * <p>Fields that are <em>served-when-wired but whose null fallback is not a documented
 * contract</em> — the deep Praos header crypto (vrfVKey, the operational-cert
 * hot-vkey/kes-period/sigma, the leader/nonce VRF split), the derived {@code
 * liveCirculatingSupply}, and the pool lifetime/current-epoch block counts and lifetime rewards —
 * are emitted with a plain {@code Json.Obj#nul}, not through a {@link Resource}, so they never
 * enter this registry.
 */
public final class ScanStubs {

  private ScanStubs() {}

  /** One stubbed leaf: its JSON field name, its dotted registry key, and the reason it is null. */
  private record Leaf(String field, String key, String reason) {}

  /**
   * A reshaper's co-located stub table — the (JSON field → dotted key + reason) mapping for every
   * cardanoscan field that one reshaper emits as a documented JSON null. The reshaper calls {@link
   * #stub(Json.Obj, String)} at each such site so the field, its registry key, and its reason are
   * defined together (no separate map to drift), and so the site is greppable + validated.
   */
  public static final class Resource {
    private final String name;
    private final Map<String, Leaf> leaves; // JSON field -> Leaf, insertion-ordered

    private Resource(String name, Map<String, Leaf> leaves) {
      this.name = name;
      this.leaves = leaves;
    }

    /**
     * Emit {@code field} as JSON {@code null} on {@code o} — the single stub site so every
     * intentionally-null cardanoscan field is greppable, consistent, and documented. {@code field}
     * MUST be a registered stub leaf of this resource; an un-registered field throws (an
     * undocumented stub is a bug, surfaced the first time that path renders). Returns {@code o} so
     * the caller can chain / {@code build()}.
     */
    public Json.Obj stub(Json.Obj o, String field) {
      if (!leaves.containsKey(field)) {
        throw new IllegalArgumentException(
            "undocumented cardanoscan stub '"
                + name
                + "."
                + field
                + "' — register it in ScanStubs");
      }
      return o.nul(field);
    }

    /** Whether {@code field} is a registered stub leaf of this resource. */
    boolean isStub(String field) {
      return leaves.containsKey(field);
    }

    /** The reason {@code field} is null (caller ensures {@link #isStub}). */
    String reasonOf(String field) {
      return leaves.get(field).reason();
    }

    /** The dotted registry key {@code field} contributes to, or {@code null} when un-registered. */
    String keyOf(String field) {
      Leaf leaf = leaves.get(field);
      return leaf == null ? null : leaf.key();
    }

    private Map<String, Leaf> leaves() {
      return leaves;
    }
  }

  /** A builder that co-locates a resource's stub leaves with their reasons. */
  private static final class Builder {
    private final String name;
    private final Map<String, Leaf> leaves = new LinkedHashMap<>();

    private Builder(String name) {
      this.name = name;
    }

    /** A leaf whose dotted registry key is {@code <resource>.<field>}. */
    private Builder leaf(String field, String reason) {
      return leaf(field, name + "." + field, reason);
    }

    /** A leaf with an explicit dotted key (grouped keys — several fields share one key/reason). */
    private Builder leaf(String field, String key, String reason) {
      leaves.put(field, new Leaf(field, key, reason));
      return this;
    }

    private Resource build() {
      return new Resource(name, Collections.unmodifiableMap(new LinkedHashMap<>(leaves)));
    }
  }

  private static Builder resource(String name) {
    return new Builder(name);
  }

  // ---- the resource tables (the single source of truth) ----------------------------------------

  /** Block — the genesis-clock wall-clock timestamp. */
  public static final Resource BLOCK =
      resource("block")
          .leaf(
              "timestamp",
              "served from the era-aware genesis wall-clock (SlotClock: systemStart +"
                  + " slot·slotLength, Byron-prefix on mainnet) when a genesis is wired; null when"
                  + " no genesis wall-clock is available (task #64)")
          .build();

  /** Transaction — the genesis-clock timestamp and the per-tx auxiliary-data metadata. */
  public static final Resource TRANSACTION =
      resource("transaction")
          .leaf(
              "timestamp",
              "served from the era-aware genesis wall-clock (the containing block slot's"
                  + " begin-of-slot instant) when a genesis is wired; null when no genesis"
                  + " wall-clock is available (task #64)")
          .leaf(
              "metadata",
              "served from the per-tx TxMetadataProjection (a rollback-aware fold of each tx's"
                  + " auxiliary-data label map, cardanoscan no-schema JSON) when wired; null when"
                  + " the projection is not wired or the transaction carries no metadata")
          .build();

  /** Asset — on-chain CIP-25/68 (+ optional off-chain CIP-26) token metadata. */
  public static final Resource ASSET =
      resource("asset")
          .leaf(
              "metadata",
              "on-chain CIP-25 (mint-time label-721 snapshot) + CIP-68 (live reference-NFT datum)"
                  + " are served when the AssetMetadataProjection is wired; null when the asset"
                  + " carries no on-chain metadata. PARTIAL: the CIP-26 off-chain registry"
                  + " (ticker/decimals/logo/url) is served when a token-registry source is"
                  + " configured (--token-registry=<mirror-dir|url>, signature-verified via"
                  + " Cip26TokenRegistrySource); the default network-free build wires none, so"
                  + " those off-chain-only fields stay absent")
          .build();

  /** Pool — the ledger-accounting stake / pledge / saturation surface. */
  public static final Resource POOL =
      resource("pool")
          .leaf(
              "liveStake",
              "served from the accounting projection: the live delegated stake (Σ over the pool's"
                  + " delegators of UTxO coin + reward balance, current ledger state —"
                  + " cardano-ledger poolsByTotalStakeFraction); null when no current provider pool"
                  + " view is available")
          .leaf(
              "activePledge",
              "served from the accounting projection: Σ of the pool owners' live stake that"
                  + " delegates to the pool (cardano-ledger accOwnerStake); null when no current"
                  + " provider pool view is available")
          .leaf(
              "saturationLevel",
              "served from the accounting projection: liveStake / (circulation / nOpt), circulation"
                  + " = maxLovelaceSupply − reserves (cardano-ledger maxPool', z0 = 1/nOpt); null"
                  + " when no current provider pool view / circulation / nOpt is available")
          .leaf(
              "activeStake",
              "served from the accounting projection: the frozen set stake snapshot (σ) that drives"
                  + " this epoch's leader election (cardano-ledger nesPd = calculatePoolDistr"
                  + " ssStakeSet); null when no current provider pool view is available or the"
                  + " mark/set/go snapshots are not yet seeded")
          .build();

  /** Reward account / stake key — registration status, stake, rewards available / withdrawn. */
  public static final Resource REWARD_ACCOUNT =
      resource("rewardAccount")
          .leaf(
              "status",
              "served from the accounting projection's registered-stake set (cardano-ledger:"
                  + " registered ⇔ credential ∈ dom(rewards) in the DState UMap — the projection"
                  + " folds the reg_cert/unreg_cert certs): registered/deregistered when wired,"
                  + " null when absent. A snapshot-bootstrapped index may under-report a"
                  + " pre-snapshot registration that never delegated; a from-genesis fold tracks"
                  + " every cert exactly")
          .leaf(
              "stake",
              "served from the accounting projection: the credential's live stake (UTxO coin +"
                  + " reward balance) when wired; null when no accounting is wired")
          .leaf(
              "rewardsAvailable",
              "served from the accounting projection's reward balance when wired; null when no"
                  + " accounting is wired")
          .leaf(
              "rewardsWithdrawn",
              "the cumulative lovelace withdrawn is served from the accounting facade's"
                  + " rollback-aware fold of tx_body withdrawals when wired, else null;"
                  + " reward-earned history is served at /api/v1/rewardAccount/history")
          .build();

  /** Network state — the ada-pots-derived circulating supply / reserves / treasury. */
  public static final Resource NETWORK =
      resource("network")
          .leaf(
              "circulatingSupply",
              "served from the accounting projection's ada-pots (maxLovelaceSupply − reserves) when"
                  + " wired; null when no accounting is wired")
          .leaf(
              "reserves",
              "served from the accounting projection's ada-pots when wired; null when no accounting"
                  + " is wired")
          .leaf(
              "treasury",
              "served from the accounting projection's ada-pots when wired; null when no accounting"
                  + " is wired")
          .build();

  /**
   * Network protocol parameters — every cardanoscan pparams field maps to the ONE whole-block
   * {@code network.protocolParams} key (the provenance modes are documented there); the per-field
   * nulls fire together on the not-wired / partial-genesis paths.
   */
  public static final Resource PROTOCOL_PARAMS = protocolParams();

  private static Resource protocolParams() {
    String reason =
        "served from the accounting provider's current ProtocolView (complete when"
            + " snapshot-seeded or assembled from the shelley+alonzo+conway genesis launch"
            + " defaults); a Shelley-only view serves the Shelley-era fields with the later-era"
            + " ones null; null (whole block) when no provider protocol view is available";
    Builder b = resource("network.protocolParams");
    for (String field :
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
      b.leaf(field, "network.protocolParams", reason);
    }
    return b.build();
  }

  /**
   * Epoch — the settled-epoch aggregates (all under the ONE {@code epoch.aggregates} key) and the
   * genesis-derived start/end times.
   */
  public static final Resource EPOCH =
      resource("epoch")
          .leaf(
              "blockCount",
              "epoch.aggregates",
              "settled-epoch activeStake/poolCount/blockCount/txCount/fees/rewards are retained per"
                  + " epoch (LedgerAccountingHistory); start/end time need the genesis wall-clock")
          .leaf(
              "txCount",
              "epoch.aggregates",
              "settled-epoch activeStake/poolCount/blockCount/txCount/fees/rewards are retained per"
                  + " epoch (LedgerAccountingHistory); start/end time need the genesis wall-clock")
          .leaf(
              "fees",
              "epoch.aggregates",
              "settled-epoch activeStake/poolCount/blockCount/txCount/fees/rewards are retained per"
                  + " epoch (LedgerAccountingHistory); start/end time need the genesis wall-clock")
          .leaf(
              "rewards",
              "epoch.aggregates",
              "settled-epoch activeStake/poolCount/blockCount/txCount/fees/rewards are retained per"
                  + " epoch (LedgerAccountingHistory); start/end time need the genesis wall-clock")
          .leaf(
              "activeStake",
              "epoch.aggregates",
              "settled-epoch activeStake/poolCount/blockCount/txCount/fees/rewards are retained per"
                  + " epoch (LedgerAccountingHistory); start/end time need the genesis wall-clock")
          .leaf(
              "poolCount",
              "epoch.aggregates",
              "settled-epoch activeStake/poolCount/blockCount/txCount/fees/rewards are retained per"
                  + " epoch (LedgerAccountingHistory); start/end time need the genesis wall-clock")
          .leaf(
              "startTime",
              "served from the era-aware genesis wall-clock (uniform on the testnets, Byron-prefix"
                  + " on mainnet) when a genesis is wired; null when none is (task #64)")
          .leaf(
              "endTime",
              "served from the era-aware genesis wall-clock when a genesis is wired; null when none"
                  + " is")
          .build();

  /** Governance — DRep + per-action voting power and the constitutional-committee state. */
  public static final Resource GOVERNANCE =
      resource("governance")
          .leaf(
              "votingPower",
              "DRep voting power on /drep/:x + the per-action DRep/SPO/committee accepted ratios on"
                  + " /govAction/:x are served from the vote-delegation graph weighted by the"
                  + " ledger set-snapshot / per-pool set stake (and the folded committee bridged"
                  + " as-of the current epoch) when the accounting projection is seeded (else"
                  + " null); the committee ratio is null when no committee fold + epoch source are"
                  + " wired (task #77)")
          .leaf(
              "committeeState",
              "the constitutional-committee members (cold → hot credential + term epoch), quorum"
                  + " threshold, and standing are served on /governance/committee from the"
                  + " governance query service/provider committee state (seeded committee +"
                  + " auth_committee_hot/resign_committee_cold certs, statuses as-of the current"
                  + " epoch) when wired, else null; enacting a proposed"
                  + " update_committee/no_confidence is WIRED (#80) through the boundary"
                  + " RATIFY/ENACT and monitor→enforce gated like #75 (-Dcardano.bean.ratify.enact"
                  + " enacts the membership change; monitor-only by default leaves it byte-exact)")
          .build();

  /** Every resource table, in registry order (used to derive the global registry). */
  private static final List<Resource> RESOURCES =
      List.of(
          BLOCK,
          TRANSACTION,
          ASSET,
          POOL,
          REWARD_ACCOUNT,
          NETWORK,
          PROTOCOL_PARAMS,
          EPOCH,
          GOVERNANCE);

  /**
   * The global registry ({@code dotted-key → reason}), DERIVED from the resource tables — the union
   * of every leaf's ({@code key}, {@code reason}). Grouped keys ({@code epoch.aggregates}, {@code
   * network.protocolParams}) collapse their several leaves to one entry (identical reason).
   */
  private static final Map<String, String> REGISTRY = deriveRegistry();

  private static Map<String, String> deriveRegistry() {
    Map<String, String> registry = new LinkedHashMap<>();
    for (Resource r : RESOURCES) {
      for (Leaf leaf : r.leaves().values()) {
        registry.putIfAbsent(leaf.key(), leaf.reason());
      }
    }
    return Collections.unmodifiableMap(registry);
  }

  /** The reason a given stub key is null, or a generic note when the key is not registered. */
  public static String reason(String key) {
    return REGISTRY.getOrDefault(key, "not derivable from the current bean-index substrate");
  }

  /**
   * The live set of registered stub keys ({@code "<resource>.<field-path>"}) — the single source of
   * truth for "which cardanoscan fields does bean deliberately null-stub", DERIVED from the
   * resource tables. The golden-vectors + parity tests read this so a stubbed field is never scored
   * as a value mismatch, and so <em>un-stubbing</em> a field (dropping its leaf here + serving it
   * for real) automatically re-enables that field's golden check with no test edit. Unmodifiable
   * and iteration-ordered (matches {@link #notesJson()}).
   */
  public static Set<String> registeredKeys() {
    return REGISTRY.keySet();
  }

  /**
   * The whole stub registry as JSON ({@code {"<key>":"<reason>", …}}) for {@code
   * /api/v1/_meta/stubs} — DERIVED from the resource tables, never hand-listed.
   */
  public static String notesJson() {
    Json.Obj o = Json.obj();
    REGISTRY.forEach(o::str);
    return o.build();
  }

  /**
   * Opt-in per-response stub annotation ({@code ?meta=stubs}). When {@code on}, walks the built
   * object {@code body} and appends a namespaced {@code "_meta":{"stubbed":{…}}} listing exactly
   * the top-level fields THIS response emitted as JSON {@code null} that are registered stub leaves
   * of {@code resource}, each mapped to its reason — so a field shows stubbed only in a response
   * where it is actually null (served-when-wired captured correctly). When {@code off} (or the body
   * is not a JSON object), returns {@code body} unchanged, byte-identical to the cardanoscan
   * default shape.
   *
   * <p>Pure + thread-safe: it reads immutable resource tables and the per-request body string,
   * holds no shared mutable state, and touches no {@code ThreadLocal} — each request annotates its
   * own response independently.
   */
  public static String withMeta(boolean on, Resource resource, String body) {
    if (!on || body == null || body.isEmpty() || body.charAt(0) != '{') {
      return body;
    }
    Object parsed;
    try {
      parsed = JsonParser.parse(body);
    } catch (RuntimeException notAnObject) {
      return body;
    }
    if (!(parsed instanceof Map<?, ?> map)) {
      return body;
    }
    Json.Obj stubbed = Json.obj();
    for (Map.Entry<?, ?> e : map.entrySet()) {
      String field = String.valueOf(e.getKey());
      if (e.getValue() == null && resource.isStub(field)) {
        stubbed.str(field, resource.reasonOf(field));
      }
    }
    String meta = Json.obj().raw("stubbed", stubbed.build()).build();
    // Splice `,"_meta":<meta>` before the top-level closing brace (always the final char of a
    // Json.Obj#build() string); an empty object ("{}") takes no leading comma.
    String head = body.substring(0, body.length() - 1);
    String sep = head.stripTrailing().endsWith("{") ? "" : ",";
    return head + sep + "\"_meta\":" + meta + "}";
  }
}
