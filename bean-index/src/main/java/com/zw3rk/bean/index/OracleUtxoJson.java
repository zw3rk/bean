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
package com.zw3rk.bean.index;

import com.zw3rk.bean.index.http.JsonParser;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Parse a stock {@code cardano-cli query utxo --output-json} result into the {@link
 * OracleCrossCheck} feed (ADR-0011 — the soak oracle). The node is the authority; this turns its
 * UTxO dump into {@code OutputRef → (coin, assets)} so the index's unspent set can be diffed
 * against it. Shape:
 *
 * <pre>
 *   { "&lt;txhash&gt;#&lt;ix&gt;": { "address": "addr…",
 *       "value": { "lovelace": 12345, "&lt;policyHex&gt;": { "&lt;assetNameHex&gt;": 7 } }, … }, … }
 * </pre>
 */
public final class OracleUtxoJson {

  private static final HexFormat HEX = HexFormat.of();

  private OracleUtxoJson() {}

  /** Parse a {@code query utxo --output-json} document into the oracle UTxO map. */
  @SuppressWarnings("unchecked")
  public static Map<OutputRef, OracleCrossCheck.OracleUtxo> parse(String json) {
    if (!(JsonParser.parse(json) instanceof Map<?, ?> utxos)) {
      throw new IllegalArgumentException("utxo JSON must be an object");
    }
    Map<OutputRef, OracleCrossCheck.OracleUtxo> out = new LinkedHashMap<>();
    for (Map.Entry<?, ?> e : utxos.entrySet()) {
      String ref = (String) e.getKey();
      int hash = ref.lastIndexOf('#');
      if (hash < 0) {
        throw new IllegalArgumentException("bad utxo ref (expected txhash#ix): " + ref);
      }
      OutputRef outputRef =
          new OutputRef(
              HEX.parseHex(ref.substring(0, hash)), Long.parseLong(ref.substring(hash + 1)));
      Map<String, Object> entry = (Map<String, Object>) e.getValue();
      Map<String, Object> value = (Map<String, Object>) entry.get("value");
      long coin = ((Number) value.get("lovelace")).longValue();

      Map<AssetId, BigInteger> assets = new HashMap<>();
      for (Map.Entry<String, Object> policyEntry : value.entrySet()) {
        if ("lovelace".equals(policyEntry.getKey())) {
          continue;
        }
        byte[] policy = HEX.parseHex(policyEntry.getKey());
        Map<String, Object> names = (Map<String, Object>) policyEntry.getValue();
        for (Map.Entry<String, Object> nameEntry : names.entrySet()) {
          assets.put(
              new AssetId(policy, HEX.parseHex(nameEntry.getKey())),
              BigInteger.valueOf(((Number) nameEntry.getValue()).longValue()));
        }
      }
      out.put(outputRef, new OracleCrossCheck.OracleUtxo(coin, new MultiAsset(assets)));
    }
    return out;
  }
}
