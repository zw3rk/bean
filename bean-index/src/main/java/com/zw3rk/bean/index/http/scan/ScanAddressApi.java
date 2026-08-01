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

import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.QueryIndex;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.http.Json;
import com.zw3rk.bean.kalxas.adapter.LedgerAddressAdapter;
import com.zw3rk.bean.kalxas.model.AssetId;
import com.zw3rk.bean.kalxas.model.Credential;
import com.zw3rk.bean.kalxas.model.MultiAsset;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;

/**
 * Reshapes an address into cardanoscan.io's address shapes (the {@code /address/:x} page + {@code
 * /api/v1/address/balance} + {@code /api/v1/utxo/list}). Folds the address's UTxO matches from the
 * index: unspent lovelace + native tokens (the balance), the UTxO set, the involved-transaction
 * set, and the associated stake (reward) address. This is bean-index's strongest surface — the full
 * UTxO graph by address is indexed directly.
 */
public final class ScanAddressApi {

  private static final HexFormat HEX = HexFormat.of();

  /**
   * The hard ceiling on rows a single list response emits (INDEX-5 / finding C5). Bounds hostile
   * heap growth from a whale address (10^5–10^6 UTxOs) whose full match set would otherwise fold
   * into one in-heap JSON string. Kept equal to {@code Page.MAX_LIMIT} (1000, that package-private
   * type is not visible from this sub-package). Over the cap the response carries {@code
   * "truncated":true}.
   */
  private static final int MAX_LIST_ITEMS = 1000;

  private final QueryIndex index;

  public ScanAddressApi(QueryIndex index) {
    this.index = index;
  }

  /** {@code /api/v1/address/balance}: the address's total unspent lovelace. */
  public String balance(byte[] address) {
    long coin = 0;
    for (Match m : index.matchesByAddress(address)) {
      if (m.isUnspent()) {
        coin += m.coin();
      }
    }
    return Json.obj().str("address", CardanoAddress.toBech32(address)).num("balance", coin).build();
  }

  /**
   * {@code /address/:x}: balance (lovelace + tokens), UTxO/tx counts, stake address, UTxOs, tx ids.
   *
   * <p>Bounded at {@code MAX_LIST_ITEMS} matches (INDEX-5): a whale address's full match set is
   * never folded into one in-heap response. When the cap is hit the response carries {@code
   * "truncated":true} and its balance/counts/arrays reflect only the processed prefix — the flag
   * tells the client the figures are partial (the by-cursor Rich routes serve exhaustive paging).
   */
  public String address(byte[] address) {
    long coin = 0;
    int utxoCount = 0;
    Map<AssetId, BigInteger> assets = new LinkedHashMap<>();
    Set<String> txs = new LinkedHashSet<>();
    Json.Arr utxos = Json.arr();
    boolean truncated = false;
    int processed = 0;
    for (Match m : index.matchesByAddress(address)) {
      if (processed >= MAX_LIST_ITEMS) {
        truncated = true;
        break;
      }
      processed++;
      txs.add(m.ref().txIdHex());
      if (m.isUnspent()) {
        coin += m.coin();
        utxoCount++;
        m.assets().quantities().forEach((id, q) -> assets.merge(id, q, BigInteger::add));
        utxos.raw(utxo(m));
      } else {
        txs.add(HEX.formatHex(m.spent().orElseThrow().spendingTxId()));
      }
    }
    Json.Arr txArr = Json.arr();
    txs.forEach(txArr::str);

    Json.Obj o =
        Json.obj()
            .str("address", CardanoAddress.toBech32(address))
            .raw("balance", ScanJson.value(coin, new MultiAsset(assets)))
            .num("utxoCount", utxoCount)
            .num("txCount", txs.size())
            .raw("transactions", txArr.build())
            .raw("utxos", utxos.build())
            .bool("truncated", truncated);
    Credential stake = LedgerAddressAdapter.stakeCredentialOf(address);
    return (stake == null
            ? o.nul("stakeAddress")
            : o.str("stakeAddress", rewardBech32(address, stake)))
        .build();
  }

  /**
   * {@code /api/v1/utxo/list?paymentAddress}: the address's unspent outputs, hard-capped at {@code
   * MAX_LIST_ITEMS} (INDEX-5). {@code "truncated":true} signals a whale address whose full UTxO set
   * did not fit the page.
   */
  public String utxoList(byte[] address) {
    Json.Arr arr = Json.arr();
    int emitted = 0;
    boolean truncated = false;
    for (Match m : index.matchesByAddress(address)) {
      if (m.isUnspent()) {
        if (emitted >= MAX_LIST_ITEMS) {
          truncated = true;
          break;
        }
        arr.raw(utxo(m));
        emitted++;
      }
    }
    return Json.obj()
        .str("address", CardanoAddress.toBech32(address))
        .raw("utxos", arr.build())
        .bool("truncated", truncated)
        .build();
  }

  /**
   * A single UTxO row: {@code {txId, index, address, value, datumHash, inlineDatum,
   * referenceScriptHash}}.
   */
  private static String utxo(Match m) {
    Match.DatumRef d = m.datum();
    return Json.obj()
        .str("txId", m.ref().txIdHex())
        .num("index", m.ref().index())
        .str("address", CardanoAddress.toBech32(m.address()))
        .raw("value", ScanJson.value(m.coin(), m.assets()))
        .str("datumHash", d.hasHash() ? HEX.formatHex(d.hash()) : null)
        .str("inlineDatum", d.hasInline() ? HEX.formatHex(d.inline()) : null)
        .str("referenceScriptHash", ScanJson.hexOrNull(m.scriptHash()))
        .build();
  }

  /**
   * Build the reward (stake) bech32 address sharing this payment address's network + stake cred.
   */
  private static String rewardBech32(byte[] paymentAddress, Credential stake) {
    int network = paymentAddress[0] & 0x0F;
    byte[] reward = new byte[29];
    reward[0] = (byte) ((stake.isScript() ? 0xF0 : 0xE0) | network);
    System.arraycopy(stake.hash(), 0, reward, 1, 28);
    return CardanoAddress.toBech32(reward);
  }
}
