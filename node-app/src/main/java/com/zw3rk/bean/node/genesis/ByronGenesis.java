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

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.ledger.byron.ByronAddress;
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
 * <p>The {@code avvmDistr} map is keyed by the base64url-encoded 32-byte Ed25519 redeem public key;
 * the redeem-address + genesis-TxId derivation ({@code Blake2b224(SHA3-256(...))}) lives in {@code
 * ByronGenesisUtxo} and is wired into the genesis UTxO by {@code GenesisUtxo.fromByronGenesis}.
 */
public record ByronGenesis(
    long protocolMagic,
    long startTime,
    Map<String, Long> nonAvvmBalances,
    Map<String, Long> avvmDistr) {

  public ByronGenesis {
    nonAvvmBalances = Map.copyOf(nonAvvmBalances);
    avvmDistr = Map.copyOf(avvmDistr);
  }

  /** Parse a {@code byron-genesis.json} document. */
  public static ByronGenesis parse(String json) {
    Object root = DiagnosticsJson.parse(json);
    if (!(root instanceof Map<?, ?> m)) {
      throw new IllegalArgumentException("byron-genesis must be a JSON object");
    }
    long magic = longField(map(m, "protocolConsts"), "protocolMagic");
    long startTime = longField(m, "startTime");
    return new ByronGenesis(
        magic, startTime, balances(m, "nonAvvmBalances"), balances(m, "avvmDistr"));
  }

  /** Parse a funding map ({@code nonAvvmBalances} or {@code avvmDistr}); absent ⇒ empty. */
  private static Map<String, Long> balances(Map<?, ?> root, String key) {
    Object v = root.get(key);
    if (!(v instanceof Map<?, ?> mm)) {
      return Map.of(); // a network may lack one of the two funding maps entirely
    }
    Map<String, Long> out = new LinkedHashMap<>();
    for (Map.Entry<?, ?> e : mm.entrySet()) {
      // Byron genesis encodes lovelace as JSON strings (values can exceed a safe integer).
      out.put(String.valueOf(e.getKey()), longOf(e.getValue()));
    }
    return out;
  }

  /**
   * Total lovelace funded at genesis: {@code nonAvvmBalances} plus {@code avvmDistr} (the rest of
   * max supply = reserves; Haskell {@code maxLovelaceSupply - sumCoinUTxO initialUtxo}).
   *
   * @throws ArithmeticException on overflow
   */
  public long totalGenesisLovelace() {
    long total = 0;
    for (long v : nonAvvmBalances.values()) {
      total = Math.addExact(total, v);
    }
    for (long v : avvmDistr.values()) {
      total = Math.addExact(total, v);
    }
    return total;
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
