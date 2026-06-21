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
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.OutputRef;
import com.zw3rk.bean.index.TxRecord;
import com.zw3rk.bean.index.cnt.AdaHandle;
import com.zw3rk.bean.index.cnt.AssetFingerprint;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Credential;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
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

  private final InMemoryIndex index;
  private final HandleResolver handles;
  private final HandleIndex handleIndex; // nullable: historical $handle resolution (Workstream F)

  public EntityApi(InMemoryIndex index) {
    this(index, null);
  }

  public EntityApi(InMemoryIndex index, HandleIndex handleIndex) {
    this.index = Objects.requireNonNull(index, "index");
    this.handles = new HandleResolver(index);
    this.handleIndex = handleIndex;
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
    Credential stake = Addresses.stakeCredentialOf(address);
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
            .raw("holders", holders.build());
    return (stats.firstMintSlot().isPresent()
            ? o.num("first_mint_slot", stats.firstMintSlot().getAsLong())
            : o.nul("first_mint_slot"))
        .build();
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
