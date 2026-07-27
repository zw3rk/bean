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

import com.zw3rk.bean.index.AssetMetadataProjection;
import com.zw3rk.bean.index.BlockStore;
import com.zw3rk.bean.index.CommitteeStateTracker;
import com.zw3rk.bean.index.EpochTime;
import com.zw3rk.bean.index.GovernanceStateTracker;
import com.zw3rk.bean.index.HandleIndex;
import com.zw3rk.bean.index.LedgerAccountingHistory;
import com.zw3rk.bean.index.LedgerAccountingProjection;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.TxMetadataProjection;
import com.zw3rk.bean.index.TxRecord;
import com.zw3rk.bean.index.WithdrawalTracker;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.index.cnt.OffChainTokenMetadataSource;
import com.zw3rk.bean.index.http.scan.ScanAccountApi;
import com.zw3rk.bean.index.http.scan.ScanAddressApi;
import com.zw3rk.bean.index.http.scan.ScanAssetApi;
import com.zw3rk.bean.index.http.scan.ScanBlockApi;
import com.zw3rk.bean.index.http.scan.ScanEpochApi;
import com.zw3rk.bean.index.http.scan.ScanGovApi;
import com.zw3rk.bean.index.http.scan.ScanNetworkApi;
import com.zw3rk.bean.index.http.scan.ScanPoolApi;
import com.zw3rk.bean.index.http.scan.ScanStubs;
import com.zw3rk.bean.index.http.scan.ScanTxApi;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerIndexingProjection;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.function.LongUnaryOperator;
import java.util.function.Supplier;

/**
 * The cardanoscan.io-compatible HTTP surface — mirrors cardanoscan's routes over the bean-index
 * substrate so kalxas.com (web paths) and kalxas.rest (the {@code /api/v1} REST API,
 * reverse-proxied) can serve the same block/transaction/… shapes. A separate server from {@link
 * RichHttpServer} (whose bean-native field names have their own consumers): it shares the same
 * {@link QueryIndex} / {@link BlockStore} / {@link LedgerProjection} instances and emits
 * cardanoscan's exact JSON field names, delegating the reshaping to the {@code scan} package.
 * Fields the indexer does not derive are emitted as {@code null} per {@link ScanStubs} (the "full
 * shape, stubbed" contract).
 *
 * <p>Every route runs the same transport-neutral {@link HttpRoute} on {@link QueryHttpTransport}
 * (Helidon by default, the JDK server under {@code --legacy-http}), so it is cross-checked
 * byte-for-byte on both. Reads run under {@link QueryIndex#read} (a shared read lock, concurrent
 * with other reads).
 *
 * <p>Resources served: block + transaction detail, address (balance / UTxO / history), asset /
 * token (supply / holders / policy), pool (registry + live/active stake + saturation), reward
 * account / stake key, governance (DReps / actions / votes), network state (ada pots), and epoch.
 * Pool live stake, reward balances, network pots and epoch σ come from the ledger-accounting
 * projection; the remaining ledger-history fields are null-stubbed (see {@link ScanStubs}).
 */
public final class CardanoscanHttpServer implements AutoCloseable {

  private static final HexFormat HEX = HexFormat.of();

  private final QueryIndex index;
  private final BlockStore blockStore; // nullable — block/tx-detail routes 503 when absent
  private final LedgerProjection ledger; // nullable — Tier-2 pool/gov registry
  private final LedgerAccountingProjection accounting; // nullable — reward/σ/pots accounting
  private final TxMetadataProjection txMetadata; // nullable — per-tx aux-data (metadata) index
  private final AssetMetadataProjection assetMetadata; // nullable — per-asset CIP-25 metadata index
  private final HandleIndex handleIndex; // nullable — historical $handle (later phases)
  private final int networkId;
  private final LongUnaryOperator epochToFirstSlot; // nullable — epoch derivation from slot
  private final ScanAddressApi addressApi;
  private final ScanAssetApi assetApi;
  private final ScanPoolApi poolApi; // nullable — needs the ledger projection
  private final ScanAccountApi accountApi; // nullable — needs the ledger projection
  private final ScanGovApi govApi; // nullable — needs the ledger projection
  private final ScanNetworkApi
      networkApi; // always present (accounting-derived fields stubbed if absent)
  private final ScanEpochApi epochApi; // always present
  private QueryHttpTransport transport;

  public CardanoscanHttpServer(QueryIndex index, BlockStore blockStore) {
    this(index, blockStore, null, null, null, 1, null, 0);
  }

  public CardanoscanHttpServer(
      QueryIndex index,
      BlockStore blockStore,
      LedgerProjection ledger,
      HandleIndex handleIndex,
      int networkId,
      LongUnaryOperator epochToFirstSlot) {
    this(index, blockStore, ledger, null, handleIndex, networkId, epochToFirstSlot, 0);
  }

  public CardanoscanHttpServer(
      QueryIndex index,
      BlockStore blockStore,
      LedgerProjection ledger,
      LedgerAccountingProjection accounting,
      HandleIndex handleIndex,
      int networkId,
      LongUnaryOperator epochToFirstSlot,
      long optimalPoolCount) {
    this(
        index,
        blockStore,
        ledger,
        accounting,
        null,
        handleIndex,
        networkId,
        epochToFirstSlot,
        optimalPoolCount,
        null);
  }

  public CardanoscanHttpServer(
      QueryIndex index,
      BlockStore blockStore,
      LedgerProjection ledger,
      LedgerAccountingProjection accounting,
      LedgerAccountingHistory history,
      HandleIndex handleIndex,
      int networkId,
      LongUnaryOperator epochToFirstSlot,
      long optimalPoolCount) {
    this(
        index,
        blockStore,
        ledger,
        accounting,
        history,
        handleIndex,
        networkId,
        epochToFirstSlot,
        optimalPoolCount,
        null);
  }

  /**
   * With the governance vote-delegation graph ({@code govTracker}) so a DRep's {@code votingPower}
   * is served (weighted by the accounting stake snapshot). {@code govTracker} is nullable — absent,
   * the DRep voting-power field stays null-stubbed. Delegates with no withdrawal tracker.
   */
  public CardanoscanHttpServer(
      QueryIndex index,
      BlockStore blockStore,
      LedgerProjection ledger,
      LedgerAccountingProjection accounting,
      LedgerAccountingHistory history,
      HandleIndex handleIndex,
      int networkId,
      LongUnaryOperator epochToFirstSlot,
      long optimalPoolCount,
      GovernanceStateTracker govTracker) {
    this(
        index,
        blockStore,
        ledger,
        accounting,
        history,
        handleIndex,
        networkId,
        epochToFirstSlot,
        optimalPoolCount,
        govTracker,
        null);
  }

  /**
   * With the {@link WithdrawalTracker} ({@code withdrawalTracker}) backing a reward account's
   * {@code rewardsWithdrawn}. Nullable — absent, that field stays null-stubbed. Delegates with no
   * per-tx metadata index (the tx {@code metadata} field then stays null).
   */
  public CardanoscanHttpServer(
      QueryIndex index,
      BlockStore blockStore,
      LedgerProjection ledger,
      LedgerAccountingProjection accounting,
      LedgerAccountingHistory history,
      HandleIndex handleIndex,
      int networkId,
      LongUnaryOperator epochToFirstSlot,
      long optimalPoolCount,
      GovernanceStateTracker govTracker,
      WithdrawalTracker withdrawalTracker) {
    this(
        index,
        blockStore,
        ledger,
        accounting,
        history,
        handleIndex,
        networkId,
        epochToFirstSlot,
        optimalPoolCount,
        govTracker,
        withdrawalTracker,
        null);
  }

  /**
   * With the {@link TxMetadataProjection} ({@code txMetadata}) backing a transaction's {@code
   * metadata} field (its rendered auxiliary-data label map). Nullable — absent, that field stays
   * null. Delegates with no per-asset CIP-25 metadata index (the asset {@code metadata} field then
   * serves only the live CIP-68 datum path).
   */
  public CardanoscanHttpServer(
      QueryIndex index,
      BlockStore blockStore,
      LedgerProjection ledger,
      LedgerAccountingProjection accounting,
      LedgerAccountingHistory history,
      HandleIndex handleIndex,
      int networkId,
      LongUnaryOperator epochToFirstSlot,
      long optimalPoolCount,
      GovernanceStateTracker govTracker,
      WithdrawalTracker withdrawalTracker,
      TxMetadataProjection txMetadata) {
    this(
        index,
        blockStore,
        ledger,
        accounting,
        history,
        handleIndex,
        networkId,
        epochToFirstSlot,
        optimalPoolCount,
        govTracker,
        withdrawalTracker,
        txMetadata,
        null);
  }

  /**
   * Fullest form: also with the {@link AssetMetadataProjection} ({@code assetMetadata}) backing an
   * asset's {@code metadata} field (its mint-time CIP-25 label-721 snapshot). Nullable — absent,
   * the asset {@code metadata} field serves only the live CIP-68 reference-NFT datum path. The
   * default build wires no off-chain (CIP-26) source; a deployment supplies its own {@link
   * com.zw3rk.bean.index.cnt.OffChainTokenMetadataSource} by constructing the {@link
   * ScanAssetApi} directly.
   */
  public CardanoscanHttpServer(
      QueryIndex index,
      BlockStore blockStore,
      LedgerProjection ledger,
      LedgerAccountingProjection accounting,
      LedgerAccountingHistory history,
      HandleIndex handleIndex,
      int networkId,
      LongUnaryOperator epochToFirstSlot,
      long optimalPoolCount,
      GovernanceStateTracker govTracker,
      WithdrawalTracker withdrawalTracker,
      TxMetadataProjection txMetadata,
      AssetMetadataProjection assetMetadata) {
    this(
        index,
        blockStore,
        ledger,
        accounting,
        history,
        handleIndex,
        networkId,
        epochToFirstSlot,
        optimalPoolCount,
        govTracker,
        withdrawalTracker,
        txMetadata,
        assetMetadata,
        null);
  }

  /**
   * Fullest form: also with the constitutional-committee fold ({@code committeeTracker}) backing
   * the {@code /governance/committee} route (the members + quorum + standing). Nullable — absent,
   * the committee state stays null-stubbed. Member term-expiry statuses are evaluated against the
   * accounting projection's current epoch when one is wired (task #69).
   */
  public CardanoscanHttpServer(
      QueryIndex index,
      BlockStore blockStore,
      LedgerProjection ledger,
      LedgerAccountingProjection accounting,
      LedgerAccountingHistory history,
      HandleIndex handleIndex,
      int networkId,
      LongUnaryOperator epochToFirstSlot,
      long optimalPoolCount,
      GovernanceStateTracker govTracker,
      WithdrawalTracker withdrawalTracker,
      TxMetadataProjection txMetadata,
      AssetMetadataProjection assetMetadata,
      CommitteeStateTracker committeeTracker) {
    this(
        index,
        blockStore,
        ledger,
        accounting,
        history,
        handleIndex,
        networkId,
        epochToFirstSlot,
        optimalPoolCount,
        govTracker,
        withdrawalTracker,
        txMetadata,
        assetMetadata,
        committeeTracker,
        OffChainTokenMetadataSource.NONE);
  }

  /**
   * Fullest form: also with an off-chain <b>CIP-26</b> token-registry source ({@code offChain})
   * backing the asset {@code metadata} field's off-chain ticker/decimals/logo/url enrichment.
   * {@link OffChainTokenMetadataSource#NONE} keeps the deterministic network-free default; a
   * deployment wires a {@link com.zw3rk.bean.index.cnt.Cip26TokenRegistrySource} via {@code
   * --token-registry} (see {@code BeanIndexMain}).
   */
  public CardanoscanHttpServer(
      QueryIndex index,
      BlockStore blockStore,
      LedgerProjection ledger,
      LedgerAccountingProjection accounting,
      LedgerAccountingHistory history,
      HandleIndex handleIndex,
      int networkId,
      LongUnaryOperator epochToFirstSlot,
      long optimalPoolCount,
      GovernanceStateTracker govTracker,
      WithdrawalTracker withdrawalTracker,
      TxMetadataProjection txMetadata,
      AssetMetadataProjection assetMetadata,
      CommitteeStateTracker committeeTracker,
      OffChainTokenMetadataSource offChain) {
    this.index = Objects.requireNonNull(index, "index");
    this.blockStore = blockStore;
    this.ledger = ledger;
    this.accounting = accounting;
    this.txMetadata = txMetadata;
    this.assetMetadata = assetMetadata;
    this.handleIndex = handleIndex;
    this.networkId = networkId & 0x0F;
    this.epochToFirstSlot = epochToFirstSlot;
    this.addressApi = new ScanAddressApi(index);
    this.assetApi =
        new ScanAssetApi(
            index, assetMetadata, offChain == null ? OffChainTokenMetadataSource.NONE : offChain);
    this.poolApi = ledger == null ? null : new ScanPoolApi(ledger, accounting, optimalPoolCount);
    this.accountApi =
        ledger == null ? null : new ScanAccountApi(ledger, accounting, history, withdrawalTracker);
    // A DRep's voting power weights each vote-delegator's stake by the ledger set-snapshot stake
    // (the per-epoch distribution ratification uses); served only when both the graph + accounting
    // stake source are present, else the field stays null-stubbed. The accounting projection also
    // backs a gov action's per-action stake-weighted RATIFY tally (DRep + SPO accepted ratios on
    // /govAction/:x's votingPower — task #70): the DRep distribution + per-pool set stake. The
    // committee fold (task #69) is served on /governance/committee with each member's status
    // evaluated against the accounting projection's current epoch when one is wired (else without
    // an
    // epoch-relative status).
    this.govApi =
        ledger == null
            ? null
            : new ScanGovApi(
                ledger,
                govTracker,
                accounting == null ? null : accounting.ledger()::setSnapshotStakeOf,
                committeeTracker,
                accounting == null ? null : accounting::currentEpoch,
                accounting);
    // Protocol parameters (task #57/#59): the accounting projection carries the decoded
    // ProtocolParams (installed at bootstrap via LedgerAccountingProjection.withProtocolParams) —
    // read them here so /api/v1/network/protocolParams serves the real values, else null-stubbed.
    // The completeness flag distinguishes the full snapshot-decoded set (all fields) from a partial
    // from-genesis Shelley seed (later-era fields served as documented null stubs — #59).
    this.networkApi =
        new ScanNetworkApi(
            accounting,
            accounting == null ? null : accounting.protocolParams().orElse(null),
            accounting != null && accounting.protocolParamsComplete());
    this.epochApi = new ScanEpochApi(accounting, history);
  }

  /** Start on {@code port} (0 = ephemeral) on the default (Helidon) transport; returns the port. */
  public int start(int port) {
    return start(port, null, false);
  }

  /** Start on {@code bindHost}:{@code port}; {@code legacy} selects the JDK fallback transport. */
  public int start(int port, String bindHost, boolean legacy) {
    transport = QueryHttpTransport.create(legacy);
    return transport.start(port, bindHost, this::handle, CardanoscanHttpServer::error);
  }

  @Override
  public void close() {
    if (transport != null) {
      transport.close();
      transport = null;
    }
  }

  private HttpReply handle(HttpReq req) {
    if (!"GET".equals(req.method())) {
      return HttpReply.json(405, err("method not allowed"));
    }
    return route(req, req.path());
  }

  /**
   * Uncaught route exception → 400 for bad input, 503 when a needed store is not wired, else 500
   * (mirrors the Rich server contract).
   */
  private static HttpReply error(Throwable t) {
    if (t instanceof Unavailable u) {
      return HttpReply.json(503, err(u.getMessage()));
    }
    int status = t instanceof IllegalArgumentException ? 400 : 500;
    return HttpReply.json(status, err(String.valueOf(t.getMessage())));
  }

  private HttpReply route(HttpReq req, String path) {
    // Introspection: liveness + the honest registry of null-stubbed cardanoscan fields.
    if (path.equals("/api/v1/health")) {
      return HttpReply.json(200, Json.obj().str("status", "ok").build());
    }
    if (path.equals("/api/v1/_meta/stubs")) {
      return HttpReply.json(200, ScanStubs.notesJson());
    }
    // Block — REST (query selectors) + web path (hash or height).
    if (path.equals("/api/v1/block/latest")) {
      return block(req, readIndex(this::latestBlockJson));
    }
    if (path.equals("/api/v1/block")) {
      return blockByQuery(req);
    }
    if (path.startsWith("/block/")) {
      return blockBySegment(req, segment(path, "/block/"));
    }
    // Transaction — REST (?hash=) + web path.
    if (path.equals("/api/v1/transaction")) {
      byte[] txId = HEX.parseHex(required(req, "hash"));
      return respondOrNotFound(
          req, ScanStubs.TRANSACTION, readIndex(() -> transactionJson(txId)), "transaction");
    }
    if (path.startsWith("/transaction/")) {
      byte[] txId = HEX.parseHex(segment(path, "/transaction/"));
      return respondOrNotFound(
          req, ScanStubs.TRANSACTION, readIndex(() -> transactionJson(txId)), "transaction");
    }
    // Address — REST balance / utxo list + web path (full address entity).
    if (path.equals("/api/v1/address/balance")) {
      byte[] a = addressBytes(required(req, "address"));
      return HttpReply.json(200, readIndex(() -> addressApi.balance(a)));
    }
    if (path.equals("/api/v1/utxo/list")) {
      byte[] a = addressBytes(requireAny(req, "paymentAddress", "address"));
      return HttpReply.json(200, readIndex(() -> addressApi.utxoList(a)));
    }
    if (path.startsWith("/address/")) {
      byte[] a = addressBytes(segment(path, "/address/"));
      return HttpReply.json(200, readIndex(() -> addressApi.address(a)));
    }
    // Asset / token — REST + web paths.
    if (path.equals("/api/v1/asset")) {
      AssetId id = assetIdFromQuery(req);
      return ok(req, ScanStubs.ASSET, readIndex(() -> assetApi.asset(id)));
    }
    if (path.equals("/api/v1/asset/list/byPolicyId")) {
      byte[] p = HEX.parseHex(required(req, "policyId"));
      return HttpReply.json(200, readIndex(() -> assetApi.assetsByPolicy(p)));
    }
    if (path.equals("/api/v1/asset/holders/byAssetId")) {
      AssetId id = assetId(required(req, "assetId"));
      return HttpReply.json(200, readIndex(() -> assetApi.holdersByAsset(id)));
    }
    if (path.startsWith("/token/")) {
      AssetId id = assetId(segment(path, "/token/"));
      return ok(req, ScanStubs.ASSET, readIndex(() -> assetApi.asset(id)));
    }
    if (path.startsWith("/tokenPolicy/")) {
      byte[] p = HEX.parseHex(segment(path, "/tokenPolicy/"));
      return HttpReply.json(200, readIndex(() -> assetApi.assetsByPolicy(p)));
    }
    if (path.startsWith("/tokenHolders/")) {
      AssetId id = assetId(segment(path, "/tokenHolders/"));
      return HttpReply.json(200, readIndex(() -> assetApi.holdersByAsset(id)));
    }
    // Pool — REST list/detail + web path.
    if (path.equals("/api/v1/pool/list")) {
      return HttpReply.json(200, requirePool().pools());
    }
    if (path.equals("/api/v1/pool")) {
      return respondOrNotFound(
          req, ScanStubs.POOL, requirePool().pool(poolIdBytes(required(req, "poolId"))), "pool");
    }
    if (path.startsWith("/pool/")) {
      return respondOrNotFound(
          req, ScanStubs.POOL, requirePool().pool(poolIdBytes(segment(path, "/pool/"))), "pool");
    }
    // Reward account / stake key — per-epoch reward history (checked before the generic account
    // routes so the `/rewards` suffix and the `/history` path are not swallowed by them).
    if (path.equals("/api/v1/rewardAccount/history")) {
      byte[] acct = rewardAccountBytes(required(req, "rewardAddress"));
      return ok(req, ScanStubs.REWARD_ACCOUNT, requireAccount().rewardHistory(acct));
    }
    if (path.startsWith("/stakeKey/") && path.endsWith("/rewards")) {
      String inner = path.substring("/stakeKey/".length(), path.length() - "/rewards".length());
      byte[] acct = rewardAccountBytes(URLDecoder.decode(inner, StandardCharsets.UTF_8));
      return ok(req, ScanStubs.REWARD_ACCOUNT, requireAccount().rewardHistory(acct));
    }
    // Reward account / stake key — REST + web path.
    if (path.equals("/api/v1/rewardAccount")) {
      byte[] acct = rewardAccountBytes(required(req, "rewardAddress"));
      return ok(req, ScanStubs.REWARD_ACCOUNT, requireAccount().account(acct));
    }
    if (path.startsWith("/stakeKey/")) {
      byte[] acct = rewardAccountBytes(segment(path, "/stakeKey/"));
      return ok(req, ScanStubs.REWARD_ACCOUNT, requireAccount().account(acct));
    }
    // Governance — DReps, actions, votes.
    if (path.equals("/api/v1/governance/dRep/list") || path.equals("/dreps")) {
      return HttpReply.json(200, requireGov().dreps());
    }
    if (path.equals("/api/v1/governance/dRep")) {
      return respondOrNotFound(
          req,
          ScanStubs.GOVERNANCE,
          requireGov().drep(drepCredential(required(req, "dRepId"))),
          "drep");
    }
    if (path.startsWith("/drep/")) {
      return respondOrNotFound(
          req,
          ScanStubs.GOVERNANCE,
          requireGov().drep(drepCredential(segment(path, "/drep/"))),
          "drep");
    }
    if (path.equals("/api/v1/governance/action/list") || path.equals("/govActions")) {
      return HttpReply.json(200, requireGov().proposals());
    }
    if (path.equals("/api/v1/governance/action")) {
      return respondOrNotFound(
          req,
          ScanStubs.GOVERNANCE,
          requireGov().action(govActionId(required(req, "actionId"))),
          "action");
    }
    if (path.startsWith("/govAction/")) {
      return respondOrNotFound(
          req,
          ScanStubs.GOVERNANCE,
          requireGov().action(govActionId(segment(path, "/govAction/"))),
          "action");
    }
    if (path.equals("/api/v1/votes/byAction")) {
      return HttpReply.json(
          200, requireGov().votesByAction(govActionId(required(req, "actionId"))));
    }
    // Constitutional committee — current members + quorum + standing (task #69).
    if (path.equals("/api/v1/governance/committee") || path.equals("/committee")) {
      return ok(req, ScanStubs.GOVERNANCE, requireGov().committeeState());
    }
    // Network.
    if (path.equals("/api/v1/network/state")) {
      return ok(req, ScanStubs.NETWORK, networkApi.state());
    }
    if (path.equals("/api/v1/network/protocolParams")) {
      return ok(req, ScanStubs.PROTOCOL_PARAMS, networkApi.protocolParameters());
    }
    // Epoch.
    if (path.equals("/epoch/latest")) {
      return ok(req, ScanStubs.EPOCH, epochApi.current());
    }
    if (path.equals("/api/v1/epoch")) {
      return ok(req, ScanStubs.EPOCH, epochApi.epoch(Long.parseLong(required(req, "epoch"))));
    }
    if (path.startsWith("/epoch/")) {
      return ok(req, ScanStubs.EPOCH, epochApi.epoch(Long.parseLong(segment(path, "/epoch/"))));
    }
    return HttpReply.json(404, err("not found"));
  }

  private ScanGovApi requireGov() {
    if (govApi == null) {
      throw new Unavailable("ledger projection is not enabled on this index");
    }
    return govApi;
  }

  private ScanPoolApi requirePool() {
    if (poolApi == null) {
      throw new Unavailable("ledger projection is not enabled on this index");
    }
    return poolApi;
  }

  private ScanAccountApi requireAccount() {
    if (accountApi == null) {
      throw new Unavailable("ledger projection is not enabled on this index");
    }
    return accountApi;
  }

  // ---- Block ---------------------------------------------------------------------------------

  /**
   * Route {@code /api/v1/block?blockHash=|blockHeight=} (the cardanoscan block selectors we serve).
   */
  private HttpReply blockByQuery(HttpReq req) {
    Optional<String> hash = req.q("blockHash").filter(s -> !s.isEmpty());
    Optional<String> height = req.q("blockHeight").filter(s -> !s.isEmpty());
    if (hash.isPresent()) {
      byte[] h = HEX.parseHex(hash.get());
      return block(req, readIndex(() -> blockJson(() -> blockStore().blockByHash(h))));
    }
    if (height.isPresent()) {
      long n = Long.parseLong(height.get().trim());
      return block(req, readIndex(() -> blockJson(() -> blockStore().blockByHeight(n))));
    }
    // absoluteSlot / epoch+slot selectors need a slot→block map bean-index does not keep.
    throw new IllegalArgumentException(
        "supply blockHash or blockHeight (absoluteSlot/epoch not supported)");
  }

  /**
   * Route the web {@code /block/{hashOrHeight}} segment: 64-hex ⇒ by hash, all-digits ⇒ by height.
   */
  private HttpReply blockBySegment(HttpReq req, String seg) {
    if (seg.equals("latest")) {
      return block(req, readIndex(this::latestBlockJson));
    }
    if (seg.matches("[0-9a-fA-F]{64}")) {
      byte[] h = HEX.parseHex(seg);
      return block(req, readIndex(() -> blockJson(() -> blockStore().blockByHash(h))));
    }
    if (seg.matches("\\d+")) {
      long n = Long.parseLong(seg);
      return block(req, readIndex(() -> blockJson(() -> blockStore().blockByHeight(n))));
    }
    throw new IllegalArgumentException("block selector must be a 64-hex hash or a numeric height");
  }

  private String latestBlockJson() {
    return blockJson(() -> blockStore().tipBlock());
  }

  /**
   * Decode a block from its stored bytes (supplied lazily) and reshape it. Returns {@code null}
   * when the block is absent (⇒ 404) and a decoded-false envelope for a recognised non-Conway era.
   */
  private String blockJson(Supplier<Optional<byte[]>> fetch) {
    Optional<byte[]> raw = fetch.get();
    if (raw.isEmpty()) {
      return null;
    }
    BlockView view = BlockView.decode(raw.get());
    if (!view.isConway()) {
      return Json.obj()
          .bool("decoded", false)
          .num("eraArm", view.eraIndex())
          .str("note", "non-Conway block not decoded by the cardanoscan surface")
          .build();
    }
    BlockHeader h = view.header();
    List<LedgerIndexingProjection.IndexingView> txs =
        ConwayBlockBody.decode(view.bodySegments()).transactions().stream()
            .map(LedgerIndexingProjection::fromBlockTransaction)
            .toList();
    return ScanBlockApi.block(view.headerHash(), h, txs, deriveEpoch(h.slot()), slotTimeOrNull());
  }

  /**
   * The genesis-derived era-aware slot→time clock ({@code SlotTime}) carried by the accounting
   * projection's installed {@link EpochTime} (task&nbsp;#64), or {@code null} when no genesis
   * wall-clock is wired — then block/transaction {@code timestamp} stays null-stubbed. Shared by
   * the block and transaction reshapers so their timestamps use the identical clock the epoch
   * reshaper does.
   */
  private SlotTime slotTimeOrNull() {
    return accounting == null ? null : accounting.epochTime().map(EpochTime::slotTime).orElse(null);
  }

  // ---- Transaction ---------------------------------------------------------------------------

  /**
   * Reshape a transaction: locate it (index), fetch + decode its block, resolve inputs from the
   * UTxO.
   */
  private Optional<String> transactionJson(byte[] txId) {
    Optional<TxRecord> located = index.tx(txId);
    if (located.isEmpty()) {
      return Optional.empty();
    }
    TxRecord loc = located.get();
    Optional<byte[]> raw = blockStore().blockByHeight(loc.blockNo());
    if (raw.isEmpty()) {
      return Optional.empty();
    }
    BlockView view = BlockView.decode(raw.get());
    // cardanoscan-compat tx lookup is Conway-shaped (it decodes the four Conway segwit body
    // segments below); a non-Conway block (e.g. a Dijkstra ranking block's six segments) must not
    // reach ConwayBlockBody.decode. Assert Conway loudly — the era-neutral
    // BlockView.requireConway()
    // was renamed requireParsed() (Conway OR Dijkstra), which is too permissive here.
    if (!view.isConway()) {
      throw new IllegalStateException("cardanoscan tx lookup expects a Conway block");
    }
    List<ConwayBlockBody.BlockTransaction> txs =
        ConwayBlockBody.decode(view.bodySegments()).transactions();
    int idx = loc.blockIndex();
    if (idx < 0 || idx >= txs.size()) {
      throw new IllegalStateException(
          "tx index " + idx + " out of range for block " + loc.blockNo());
    }
    ConwayBlockBody.BlockTransaction bt = txs.get(idx);
    // scriptDataHash: re-parse the body CBOR (tx_body key 11), not modelled on the decoded tx.
    byte[] scriptDataHash = ConwayTx.scriptDataHash(bt.bodyBytes());
    // metadata: the per-tx auxiliary-data index (null when unwired or the tx carries none).
    String metadataJson = txMetadata == null ? null : txMetadata.metadataJson(txId).orElse(null);
    return Optional.of(
        ScanTxApi.transaction(
            bt.tx(),
            LedgerIndexingProjection.fromBlockTransaction(bt),
            bt.witnessSet(),
            loc.point().hashHex(),
            loc.blockNo(),
            loc.slot(),
            idx,
            deriveEpoch(loc.slot()),
            scriptDataHash,
            metadataJson,
            in -> index.getMatch(new OutputRef(in.txId(), in.index())),
            slotTimeOrNull()));
  }

  // ---- helpers -------------------------------------------------------------------------------

  private BlockStore blockStore() {
    if (blockStore == null) {
      throw new Unavailable("block store is not available on this index");
    }
    return blockStore;
  }

  /** Marker for "this route needs the block store, which is not wired" → mapped to 503. */
  /** A required store/projection isn't wired on this index → mapped to 503 with the message. */
  private static final class Unavailable extends RuntimeException {
    Unavailable(String message) {
      super(message);
    }
  }

  private <T> T readIndex(Supplier<T> read) {
    return index.read(read);
  }

  /**
   * Invert the monotonic {@code epoch→first-slot} map to the epoch containing {@code slot}; empty
   * when the map is not wired (⇒ a null cardanoscan {@code epoch}). Exponential bound + binary
   * search.
   */
  private OptionalLong deriveEpoch(long slot) {
    if (epochToFirstSlot == null) {
      return OptionalLong.empty();
    }
    try {
      long lo = 0;
      long hi = 1;
      while (epochToFirstSlot.applyAsLong(hi) <= slot) {
        hi <<= 1;
        if (hi > (1L << 40)) {
          break;
        }
      }
      while (lo < hi) {
        long mid = (lo + hi + 1) >>> 1;
        if (epochToFirstSlot.applyAsLong(mid) <= slot) {
          lo = mid;
        } else {
          hi = mid - 1;
        }
      }
      return OptionalLong.of(lo);
    } catch (RuntimeException e) {
      return OptionalLong.empty();
    }
  }

  /**
   * Map a nullable block body to a reply: null ⇒ 404, else 200 (with the {@code ?meta=stubs}
   * annotation when requested) — 503 when the block store is absent.
   */
  private static HttpReply block(HttpReq req, String body) {
    return body == null
        ? HttpReply.json(404, err("block not found"))
        : ok(req, ScanStubs.BLOCK, body);
  }

  /**
   * A 200 cardanoscan-object reply, annotated with a per-response {@code _meta.stubbed} object when
   * the request carries {@code ?meta=stubs} (else byte-identical to the cardanoscan default shape).
   */
  private static HttpReply ok(HttpReq req, ScanStubs.Resource resource, String body) {
    return HttpReply.json(200, ScanStubs.withMeta(metaStubs(req), resource, body));
  }

  /** Whether the request opted in to the per-response stub annotation ({@code ?meta=stubs}). */
  private static boolean metaStubs(HttpReq req) {
    return req.q("meta").filter("stubs"::equals).isPresent();
  }

  private static HttpReply respondOrNotFound(
      HttpReq req, ScanStubs.Resource resource, Optional<String> body, String kind) {
    return body.isPresent()
        ? ok(req, resource, body.get())
        : HttpReply.json(404, err(kind + " not found"));
  }

  private static String required(HttpReq req, String name) {
    return req.q(name)
        .filter(s -> !s.isEmpty())
        .orElseThrow(
            () -> new IllegalArgumentException("missing required query parameter: " + name));
  }

  /** The first present of {@code names}, or a 400 naming all of them. */
  private static String requireAny(HttpReq req, String... names) {
    for (String name : names) {
      Optional<String> v = req.q(name).filter(s -> !s.isEmpty());
      if (v.isPresent()) {
        return v.get();
      }
    }
    throw new IllegalArgumentException("supply one of: " + String.join(", ", names));
  }

  /** A path/query address: bech32 ({@code addr…}/{@code stake…}) or raw hex. */
  private static byte[] addressBytes(String s) {
    return (s.startsWith("addr") || s.startsWith("stake"))
        ? Bech32.decode(s).data()
        : HEX.parseHex(s);
  }

  /** A pool id: CIP-5 bech32 ({@code pool1…}) or the raw 28-byte operator key hash hex. */
  private static byte[] poolIdBytes(String s) {
    return s.startsWith("pool") ? Bech32.decode(s).data() : HEX.parseHex(s);
  }

  /**
   * A reward account: bech32 ({@code stake…}) or the raw 29-byte hex (header ‖ 28-byte cred hash).
   */
  private static byte[] rewardAccountBytes(String s) {
    return s.startsWith("stake") ? Bech32.decode(s).data() : HEX.parseHex(s);
  }

  /**
   * A DRep credential from a 28-byte key-hash hex (the common case). CIP-129 {@code drep1…} bech32
   * and the script-cred variant are not yet distinguished — a hex hash is read as a key credential.
   */
  private static Credential drepCredential(String s) {
    return Credential.keyHash(HEX.parseHex(s));
  }

  /** A governance action id: {@code txIdHex#index}. */
  private static GovActionId govActionId(String s) {
    int hash = s.indexOf('#');
    if (hash < 0) {
      throw new IllegalArgumentException("gov action id must be txIdHex#index");
    }
    return new GovActionId(
        HEX.parseHex(s.substring(0, hash)), Integer.parseInt(s.substring(hash + 1)));
  }

  /** The {@code /api/v1/asset} selector: {@code ?assetId=} (fingerprint lookup is unsupported). */
  private static AssetId assetIdFromQuery(HttpReq req) {
    if (req.q("fingerprint").filter(s -> !s.isEmpty()).isPresent()) {
      throw new IllegalArgumentException(
          "fingerprint lookup is not supported (no fingerprint→asset index)");
    }
    return assetId(required(req, "assetId"));
  }

  /**
   * Parse a cardanoscan asset id: {@code policyId(56 hex)‖assetNameHex} (concat) or {@code
   * policyHex.assetNameHex} (dot form). A {@code asset1…} fingerprint is rejected — bean-index has
   * no fingerprint→asset reverse index.
   */
  private static AssetId assetId(String s) {
    if (s.startsWith("asset1")) {
      throw new IllegalArgumentException(
          "fingerprint lookup is not supported (no fingerprint→asset index)");
    }
    String policyHex;
    String nameHex;
    int dot = s.indexOf('.');
    if (dot >= 0) {
      policyHex = s.substring(0, dot);
      nameHex = s.substring(dot + 1);
    } else {
      if (s.length() < 56) {
        throw new IllegalArgumentException(
            "asset id must be policyId(56 hex)+assetName or policy.name");
      }
      policyHex = s.substring(0, 56);
      nameHex = s.substring(56);
    }
    return new AssetId(
        HEX.parseHex(policyHex), nameHex.isEmpty() ? new byte[0] : HEX.parseHex(nameHex));
  }

  private static String segment(String path, String prefix) {
    return URLDecoder.decode(path.substring(prefix.length()), StandardCharsets.UTF_8);
  }

  private static String err(String message) {
    return Json.obj().str("error", message).build();
  }
}
