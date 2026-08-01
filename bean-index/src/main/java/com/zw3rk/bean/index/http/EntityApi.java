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

import com.zw3rk.bean.index.AssetAnalytics;
import com.zw3rk.bean.index.HandleIndex;
import com.zw3rk.bean.index.HandleResolver;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.TxRecord;
import com.zw3rk.bean.index.cnt.AdaHandle;
import com.zw3rk.bean.index.cnt.AssetFingerprint;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.cnt.Cip25;
import com.zw3rk.bean.index.cnt.Cip25Metadata;
import com.zw3rk.bean.index.cnt.Cip26Cache;
import com.zw3rk.bean.index.cnt.Cip68;
import com.zw3rk.bean.kalxas.adapter.LedgerAddressAdapter;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.Credential;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;

/**
 * The rich, entity-centric read model (ADR-0011, Cardanoscan-style presentation) — the cross-linked
 * entity graph an explorer / bean-wallet renders. Every entity is built from the Tier-1/1.5 index
 * and emits JSON with the identifiers that link to other entities (an address's transactions, a
 * transaction's outputs and consumed inputs, an asset's holders, a policy's assets). Entities that
 * need ledger-accounting state (pool/stake/epoch) are Tier-2 ({@code LedgerProjection}).
 */
public final class EntityApi {

  private static final HexFormat HEX = HexFormat.of();
  private static final int MAINNET = 1;

  private final QueryIndex index;
  private final HandleResolver handles;
  private final HandleIndex handleIndex; // nullable: historical $handle resolution (Workstream F)
  private final Cip26Cache cip26; // nullable: off-chain CIP-26 registry overlay (ticker/decimals)
  private final int
      networkId; // 1 = mainnet, 0 = testnet — the nibble for account_list stake bech32
  private final java.util.function.LongUnaryOperator
      epochToFirstSlot; // nullable: epoch→first-slot map

  public EntityApi(QueryIndex index) {
    this(index, null, null);
  }

  public EntityApi(QueryIndex index, HandleIndex handleIndex) {
    this(index, handleIndex, null);
  }

  public EntityApi(QueryIndex index, HandleIndex handleIndex, Cip26Cache cip26) {
    this(index, handleIndex, cip26, MAINNET);
  }

  public EntityApi(QueryIndex index, HandleIndex handleIndex, Cip26Cache cip26, int networkId) {
    this(index, handleIndex, cip26, networkId, null);
  }

  public EntityApi(
      QueryIndex index,
      HandleIndex handleIndex,
      Cip26Cache cip26,
      int networkId,
      java.util.function.LongUnaryOperator epochToFirstSlot) {
    this.index = Objects.requireNonNull(index, "index");
    this.handles = new HandleResolver(index);
    this.handleIndex = handleIndex;
    this.cip26 = cip26;
    this.networkId = networkId & 0x0F;
    this.epochToFirstSlot = epochToFirstSlot;
  }

  /** Address entity: unspent balance (ada + assets), utxo/tx counts, tx list, stake address. */
  public String address(byte[] address) {
    long ada = 0;
    int utxoCount = 0;
    Map<AssetId, BigInteger> assets = new LinkedHashMap<>();
    Set<String> txs = new LinkedHashSet<>();
    for (Match m : index.matchesByAddress(address)) {
      txs.add(m.ref().txIdHex());
      if (m.isUnspent()) {
        ada += m.coin();
        utxoCount++;
        m.assets().quantities().forEach((id, q) -> assets.merge(id, q, BigInteger::add));
      } else {
        txs.add(HEX.formatHex(m.spent().orElseThrow().spendingTxId()));
      }
    }
    Json.Obj balance = Json.obj().num("coins", ada).raw("assets", assetMap(assets));
    Json.Arr txArr = Json.arr();
    txs.forEach(txArr::str);

    Json.Arr handleArr = Json.arr();
    handles.handlesOf(address).forEach(h -> handleArr.str("$" + h));

    Json.Obj o =
        Json.obj()
            .str("address", CardanoAddress.toBech32(address))
            .raw("balance", balance.build())
            .num("utxo_count", utxoCount)
            .num("transaction_count", txs.size())
            .raw("transactions", txArr.build())
            .raw("handles", handleArr.build());
    Credential stake = LedgerAddressAdapter.stakeCredentialOf(address);
    return (stake == null
            ? o.nul("stake_address")
            : o.str("stake_address", rewardBech32(address, stake)))
        .build();
  }

  /**
   * Handle entity: resolve {@code $name} to the address currently holding it. Empty when no live
   * UTxO holds the handle (unregistered or never seen by the index).
   */
  public Optional<String> handle(String name) {
    return handles
        .resolve(name)
        .map(
            address ->
                Json.obj()
                    .str("handle", "$" + AdaHandle.normalize(name))
                    .str("address", CardanoAddress.toBech32(address))
                    .build());
  }

  /**
   * Historical handle entity: the address that held {@code $name} at {@code slot} (Workstream F's
   * {@link HandleIndex}). Empty when no historical index is wired or the handle had no holder then.
   */
  public Optional<String> handleAt(String name, long slot) {
    if (handleIndex == null) {
      return Optional.empty();
    }
    return handleIndex
        .resolveAt(name, slot)
        .map(
            address ->
                Json.obj()
                    .str("handle", "$" + AdaHandle.normalize(name))
                    .str("address", CardanoAddress.toBech32(address))
                    .num("at_slot", slot)
                    .build());
  }

  /** Transaction entity: location, produced outputs (full matches), and consumed input refs. */
  public Optional<String> transaction(byte[] txId) {
    Optional<TxRecord> located = index.tx(txId);
    if (located.isEmpty()) {
      return Optional.empty();
    }
    TxRecord loc = located.get();
    List<Match> created = index.createdBy(txId);
    List<Match> spent = index.spentBy(txId);

    Json.Obj block =
        Json.obj()
            .num("slot_no", loc.slot())
            .num("block_no", loc.blockNo())
            .str("header_hash", loc.point().hashHex())
            .num("transaction_index", loc.blockIndex());
    Json.Arr outs = Json.arr();
    created.forEach(m -> outs.raw(KupoJson.match(m)));
    Json.Arr ins = Json.arr();
    spent.forEach(m -> ins.str(m.ref().toString()));

    return Optional.of(
        Json.obj()
            .str("transaction_id", HEX.formatHex(txId))
            .raw("block", block.build())
            .num("output_count", created.size())
            .raw("outputs", outs.build())
            .num("input_count", spent.size())
            .raw("inputs", ins.build())
            .build());
  }

  /** Asset entity: fingerprint, supply, holder count + distribution, first-mint. */
  public String asset(AssetId id) {
    AssetAnalytics.AssetStats stats = AssetAnalytics.stats(index, id);
    Json.Obj holders = Json.obj();
    AssetAnalytics.holders(index, id).forEach(holders::num);

    Json.Obj o =
        Json.obj()
            .str("policy_id", HEX.formatHex(id.policyId()))
            .str("asset_name", HEX.formatHex(id.assetName()))
            .str("fingerprint", stats.fingerprint())
            .num("total_supply", stats.totalSupply())
            .num("holder_count", stats.holderCount())
            .raw("holders", holders.build())
            .raw("metadata", assetMetadata(id, stats.firstMintSlot()));
    return (stats.firstMintSlot().isPresent()
            ? o.num("first_mint_slot", stats.firstMintSlot().getAsLong())
            : o.nul("first_mint_slot"))
        .build();
  }

  /**
   * Token leaderboard: the top {@code limit} assets by {@code ranking} (TOP_SUPPLY / MOST_HOLDERS /
   * NEWEST) — the "which tokens" view. Each row links to its full asset entity by policy/name.
   */
  public String tokens(AssetAnalytics.Ranking ranking, int limit) {
    Json.Arr arr = Json.arr();
    for (AssetAnalytics.RankedToken t : AssetAnalytics.leaderboard(index, ranking, limit)) {
      Json.Obj o =
          Json.obj()
              .str("policy_id", HEX.formatHex(t.asset().policyId()))
              .str("asset_name", HEX.formatHex(t.asset().assetName()))
              .str("fingerprint", t.fingerprint())
              .num("supply", t.supply())
              .num("holder_count", t.holderCount());
      arr.raw(
          (t.firstMintSlot().isPresent()
                  ? o.num("first_mint_slot", t.firstMintSlot().getAsLong())
                  : o.nul("first_mint_slot"))
              .build());
    }
    return arr.build();
  }

  /**
   * The asset's metadata, layered by provenance — only sources that have data appear: {@code
   * registry} (off-chain CIP-26: ticker/decimals/name/…), {@code cip68} (on-chain datum-based,
   * mutable), {@code cip25} (on-chain mint metadata at the first-mint tx). Best-effort and never
   * blocks — CIP-26 is a non-blocking cache read, the on-chain sources read the index.
   */
  private String assetMetadata(AssetId id, OptionalLong firstMintSlot) {
    Json.Obj meta = Json.obj();

    // Off-chain CIP-26 registry overlay (ticker/decimals — the ledger has no decimals concept).
    if (cip26 != null) {
      cip26
          .lookup(id)
          .ifPresent(
              e -> {
                Json.Obj r = Json.obj();
                e.tickerOpt().ifPresent(t -> r.str("ticker", t));
                e.decimalsOpt().ifPresent(d -> r.num("decimals", d));
                e.nameOpt().ifPresent(n -> r.str("name", n));
                if (e.description() != null) {
                  r.str("description", e.description());
                }
                if (e.url() != null) {
                  r.str("url", e.url());
                }
                meta.raw("registry", r.bool("has_logo", e.logoBase64() != null).build());
              });
    }

    // On-chain CIP-68 datum metadata (resolved via the reference NFT's live UTxO; mutable).
    Cip68.resolve(index, id)
        .ifPresent(
            m -> {
              Json.Obj c = Json.obj();
              m.nameOpt().ifPresent(n -> c.str("name", n));
              m.imageOpt().ifPresent(i -> c.str("image", i));
              if (m.description() != null) {
                c.str("description", m.description());
              }
              meta.raw("cip68", c.build());
            });

    // On-chain CIP-25 mint metadata (label 721 in the first-mint tx's auxiliary data).
    if (firstMintSlot.isPresent()) {
      for (var entry : index.metadata(firstMintSlot.getAsLong())) {
        if (entry.bytes().length == 0) {
          continue; // a mint tx with no auxiliary data carries no CIP-25
        }
        Optional<Cip25Metadata> found = Cip25.find(entry.bytes(), id.policyId(), id.assetName());
        if (found.isPresent()) {
          Cip25Metadata m = found.get();
          Json.Obj c = Json.obj();
          m.nameOpt().ifPresent(n -> c.str("name", n));
          m.imageOpt().ifPresent(i -> c.str("image", i));
          m.mediaTypeOpt().ifPresent(mt -> c.str("media_type", mt));
          m.descriptionOpt().ifPresent(d -> c.str("description", d));
          meta.raw("cip25", c.build());
          break;
        }
      }
    }
    return meta.build();
  }

  /**
   * Asset mint/burn history (Koios {@code asset_history}), oldest first — each event's slot,
   * minting tx, signed quantity, and a mint/burn action label. Empty for an asset the index never
   * saw minted.
   */
  public String assetHistory(AssetId id) {
    Json.Arr arr = Json.arr();
    for (QueryIndex.MintEvent e : index.assetMintHistory(id)) {
      arr.raw(
          Json.obj()
              .num("slot", e.slot())
              .str("tx_hash", HEX.formatHex(e.txId()))
              .str("quantity", e.quantity().toString())
              .str("action", e.quantity().signum() >= 0 ? "mint" : "burn")
              .build());
    }
    return arr.build();
  }

  /**
   * Per-asset mint/burn counts under a policy (Koios {@code policy_asset_mints}): one row per
   * minted asset with its mint and burn event counts.
   */
  public String policyMints(byte[] policyId) {
    Json.Arr arr = Json.arr();
    for (AssetId id : index.mintedAssets()) {
      if (!Arrays.equals(id.policyId(), policyId)) {
        continue;
      }
      int mints = 0;
      int burns = 0;
      for (QueryIndex.MintEvent e : index.assetMintHistory(id)) {
        if (e.quantity().signum() >= 0) {
          mints++;
        } else {
          burns++;
        }
      }
      arr.raw(
          Json.obj()
              .str("asset_name", HEX.formatHex(id.assetName()))
              .str("fingerprint", AssetFingerprint.of(id))
              .num("mint_cnt", mints)
              .num("burn_cnt", burns)
              .build());
    }
    return arr.build();
  }

  /**
   * Distinct transaction-metadata labels (Koios {@code tx_metalabels}) — every top-level metadatum
   * label the index has seen, ascending. Decoded from the stored aux-data at query time.
   */
  public String txMetalabels() {
    java.util.TreeSet<Long> labels = new java.util.TreeSet<>();
    index.forEachMetadata(e -> labels.addAll(Cip25.labels(e.bytes())));
    Json.Arr arr = Json.arr();
    labels.forEach(l -> arr.raw(Long.toString(l)));
    return arr.build();
  }

  /**
   * Tx hashes whose metadata carries a given label (Koios {@code tx_by_metalabel}). Scans the
   * indexed aux-data and returns the distinct minting/carrying tx ids, in first-seen order.
   */
  public String txByMetalabel(long label) {
    java.util.LinkedHashSet<String> txs = new java.util.LinkedHashSet<>();
    index.forEachMetadata(
        e -> {
          if (Cip25.labels(e.bytes()).contains(label)) {
            txs.add(e.txId());
          }
        });
    Json.Arr arr = Json.arr();
    txs.forEach(arr::str);
    return arr.build();
  }

  /**
   * One page of used addresses (Koios {@code address_list}) — the {@link Page} cursor envelope of
   * distinct bech32 addresses. {@code after} is the previous page's {@code next_cursor} (raw
   * address bytes); {@code null} starts from the beginning.
   */
  public String addressList(byte[] after, int limit) {
    List<byte[]> keys = index.pageDistinctAddresses(after, limit);
    java.util.List<String> items = new java.util.ArrayList<>(keys.size());
    for (byte[] k : keys) {
      items.add(Json.obj().str("address", CardanoAddress.toBech32(k)).build());
    }
    byte[] cursor = keys.size() < limit ? null : keys.get(keys.size() - 1);
    return Page.envelope(items, cursor);
  }

  /**
   * One page of stake accounts (Koios {@code account_list}) — distinct stake credentials as bech32
   * reward addresses (using the wired network nibble) + the raw credential. Cursor = the raw {@code
   * credKey} ({@code isScript ‖ hash28}).
   */
  public String accountList(byte[] after, int limit) {
    List<byte[]> keys = index.pageDistinctStakeCredKeys(after, limit);
    java.util.List<String> items = new java.util.ArrayList<>(keys.size());
    for (byte[] k : keys) {
      boolean isScript = k[0] == 1;
      byte[] reward = new byte[29];
      reward[0] = (byte) ((isScript ? 0xF0 : 0xE0) | networkId);
      System.arraycopy(k, 1, reward, 1, 28);
      items.add(
          Json.obj()
              .str("stake_address", CardanoAddress.toBech32(reward))
              .str("stake_credential", HEX.formatHex(Arrays.copyOfRange(k, 1, 29)))
              .bool("is_script", isScript)
              .build());
    }
    byte[] cursor = keys.size() < limit ? null : keys.get(keys.size() - 1);
    return Page.envelope(items, cursor);
  }

  /**
   * Stake-account update history (Koios {@code account_updates} / {@code account_update_history}) —
   * the registration / deregistration / delegation events for a stake credential, oldest first.
   */
  public String accountUpdates(Credential stake) {
    Json.Arr arr = Json.arr();
    for (QueryIndex.AccountUpdate u : index.accountUpdates(stake)) {
      Json.Obj o =
          Json.obj()
              .str("action", u.typeName())
              .num("slot", u.slot())
              .str("tx_hash", HEX.formatHex(u.txId()));
      if (u.target().length > 0) {
        o.str("pool_id", HEX.formatHex(u.target()));
      }
      arr.raw(o.build());
    }
    return arr.build();
  }

  /**
   * Outputs created in an epoch (Koios {@code tx_outs_epoch}) — the {@link Page} cursor envelope of
   * outputs in the epoch's slot range, sorted by (slot, ref). Requires the epoch→slot map.
   */
  public String txOutsEpoch(long epoch, byte[] after, int limit) {
    long from = firstSlotOfEpoch(epoch);
    long to = firstSlotOfEpoch(epoch + 1);
    List<Match> outs = index.outputsBySlotRange(from, to, after, limit);
    java.util.List<String> items = new java.util.ArrayList<>(outs.size());
    for (Match m : outs) {
      items.add(
          Json.obj()
              .str("tx_hash", HEX.formatHex(m.ref().txId()))
              .num("tx_index", m.ref().index())
              .str("address", CardanoAddress.toBech32(m.address()))
              .num("value", m.coin())
              .build());
    }
    byte[] cursor = outs.size() < limit ? null : QueryIndex.outputCursor(outs.get(outs.size() - 1));
    return Page.envelope(items, cursor);
  }

  /** Block counts per protocol version in an epoch (Koios {@code epoch_block_protocols}). */
  public String epochBlockProtocols(long epoch) {
    long from = firstSlotOfEpoch(epoch);
    long to = firstSlotOfEpoch(epoch + 1);
    Json.Arr arr = Json.arr();
    for (QueryIndex.BlockProtoCount c : index.blockProtocols(from, to)) {
      arr.raw(
          Json.obj()
              .num("proto_major", c.major())
              .num("proto_minor", c.minor())
              .num("blocks", c.count())
              .build());
    }
    return arr.build();
  }

  /** The first absolute slot of {@code epoch}; throws if the epoch→slot map was not wired. */
  private long firstSlotOfEpoch(long epoch) {
    if (epochToFirstSlot == null) {
      throw new IllegalStateException("epoch→slot mapping not configured for this index");
    }
    return epochToFirstSlot.applyAsLong(epoch);
  }

  /** Policy entity: the distinct assets minted/seen under a policy and their supplies. */
  public String policy(byte[] policyId) {
    Set<AssetId> assets = new LinkedHashSet<>();
    for (Match m : index.matchesByPolicy(policyId)) {
      for (AssetId id : m.assets().quantities().keySet()) {
        if (Arrays.equals(id.policyId(), policyId)) {
          assets.add(id);
        }
      }
    }
    Json.Arr arr = Json.arr();
    for (AssetId id : assets) {
      arr.raw(
          Json.obj()
              .str("asset_name", HEX.formatHex(id.assetName()))
              .str("fingerprint", AssetFingerprint.of(id))
              .num("supply", index.assetSupply(id))
              .build());
    }
    return Json.obj()
        .str("policy_id", HEX.formatHex(policyId))
        .num("asset_count", assets.size())
        .raw("assets", arr.build())
        .build();
  }

  /** Output entity: the full match (creating + spending tx, value, datum, script) for a ref. */
  public Optional<String> output(OutputRef ref) {
    return index.getMatch(ref).map(KupoJson::match);
  }

  private static String assetMap(Map<AssetId, BigInteger> assets) {
    Json.Obj a = Json.obj();
    assets.forEach(
        (id, q) -> a.num(HEX.formatHex(id.policyId()) + "." + HEX.formatHex(id.assetName()), q));
    return a.build();
  }

  /**
   * Build the bech32 reward (stake) address sharing this payment address's network + stake cred.
   */
  private static String rewardBech32(byte[] paymentAddress, Credential stake) {
    int network = paymentAddress[0] & 0x0F;
    byte[] reward = new byte[29];
    reward[0] = (byte) (((stake.isScript() ? 0xF0 : 0xE0)) | network);
    System.arraycopy(stake.hash(), 0, reward, 1, 28);
    return CardanoAddress.toBech32(reward);
  }
}
