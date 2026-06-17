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
package com.zw3rk.bean.node.genesis;

import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.node.mithril.MithrilJson;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The Byron genesis funding — the source of a network's <b>initial UTxO</b> for a from-genesis
 * replay (genesis-sync plan M8.8/M8.0c). Two funding maps exist: {@code avvmDistr} (AVVM redeem
 * vouchers, keyed by base64 Ed25519 pubkey) and {@code nonAvvmBalances} (keyed by base58 Byron
 * address). Mainnet's funding is overwhelmingly AVVM; testnets created with {@code
 * create-testnet-data} (Preview, Preprod) put their funds in {@code nonAvvmBalances} (Preview: 8
 * entries, one holding all 30e15 lovelace, the rest zero placeholders; {@code avvmDistr} empty).
 *
 * <p>Each {@code nonAvvmBalances} key is a real Byron address — decoded + CRC-validated via {@link
 * ByronAddress} ({@link #fundedAddresses()}), so this also exercises the Byron address codec
 * against real genesis data. The genesis UTxO is these (address, lovelace) pairs; the rest of the
 * max supply is the reserves.
 *
 * <p>AVVM redeem-address construction ({@code avvmDistr}) is added when a network with AVVM funding
 * (mainnet) is replayed — it needs the {@code Blake2b224(SHA3-256(...))} redeem-address derivation.
 */
public record ByronGenesis(long protocolMagic, long startTime, Map<String, Long> nonAvvmBalances) {

  public ByronGenesis {
    nonAvvmBalances = Map.copyOf(nonAvvmBalances);
  }

  /** Parse a {@code byron-genesis.json} document. */
  public static ByronGenesis parse(String json) {
    Object root = MithrilJson.parse(json);
    if (!(root instanceof Map<?, ?> m)) {
      throw new IllegalArgumentException("byron-genesis must be a JSON object");
    }
    long magic = longField(map(m, "protocolConsts"), "protocolMagic");
    long startTime = longField(m, "startTime");
    Map<?, ?> nav = map(m, "nonAvvmBalances");
    Map<String, Long> balances = new LinkedHashMap<>();
    for (Map.Entry<?, ?> e : nav.entrySet()) {
      // Byron genesis encodes lovelace as JSON strings (values can exceed a safe integer).
      balances.put(String.valueOf(e.getKey()), longOf(e.getValue()));
    }
    return new ByronGenesis(magic, startTime, balances);
  }

  /**
   * Total lovelace funded at genesis via {@code nonAvvmBalances} (the rest of max supply =
   * reserves).
   */
  public long totalGenesisLovelace() {
    return nonAvvmBalances.values().stream().mapToLong(Long::longValue).sum();
  }

  /**
   * The funded addresses, each decoded + CRC-validated as a Byron address.
   *
   * @throws IllegalArgumentException if any key is not a CRC-valid Byron address
   */
  public List<ByronAddress> fundedAddresses() {
    return nonAvvmBalances.keySet().stream().map(ByronAddress::fromBase58).toList();
  }

  private static long longField(Map<?, ?> m, String key) {
    return longOf(m.get(key));
  }

  /**
   * An integer field — Byron genesis encodes some as JSON numbers and some (lovelace) as strings.
   */
  private static long longOf(Object v) {
    if (v instanceof Number n) {
      return n.longValue();
    }
    if (v instanceof String s) {
      try {
        return Long.parseLong(s.trim());
      } catch (NumberFormatException e) {
        throw new IllegalArgumentException("byron-genesis: not a numeric value: " + s);
      }
    }
    throw new IllegalArgumentException("byron-genesis: expected a number or numeric string");
  }

  private static Map<?, ?> map(Map<?, ?> m, String key) {
    Object v = m.get(key);
    if (!(v instanceof Map<?, ?> mm)) {
      throw new IllegalArgumentException("byron-genesis: expected an object for '" + key + "'");
    }
    return mm;
  }
}
