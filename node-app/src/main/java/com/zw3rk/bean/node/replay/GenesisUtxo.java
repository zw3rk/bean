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
package com.zw3rk.bean.node.replay;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.node.genesis.ByronGenesis;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * The initial UTxO of a from-genesis replay (genesis-sync plan M8.3) — the state every later block
 * is applied to. Built from the Byron genesis funding ({@link ByronGenesis}); each {@code (address,
 * lovelace)} balance becomes one genesis output whose input is, faithful to cardano-ledger Byron
 * {@code UTxO.fromBalances}:
 *
 * <pre>
 *   TxIn  = ( TxId = serializeCborHash(address) = Blake2b256(address-CBOR), index 0 )
 *   TxOut = ( address, lovelace )
 * </pre>
 *
 * <p>{@code serializeCborHash} is the Blake2b-256 of the address's CBOR — which is exactly {@link
 * ByronAddress#toCbor()}. The TxIn derivation is pinned to upstream here; it is validated
 * end-to-end by the full genesis→snapshot replay (a wrong derivation makes the first tx that spends
 * a genesis output fail to find its input). AVVM funding (mainnet) is added when a mainnet replay
 * needs it.
 */
public final class GenesisUtxo {

  private GenesisUtxo() {}

  /** One genesis UTxO entry: the derived TxIn (txId, index) and its output (address, lovelace). */
  public record Entry(byte[] txId, int outputIndex, ByronAddress address, long lovelace) {
    public Entry {
      txId = txId.clone();
    }

    public byte[] txId() {
      return txId.clone();
    }
  }

  /**
   * Build the initial UTxO from a Byron genesis (its {@code nonAvvmBalances}), with each entry's
   * TxId = {@code Blake2b256(address-CBOR)} and output index 0.
   */
  public static List<Entry> fromByronGenesis(ByronGenesis genesis) {
    List<Entry> entries = new ArrayList<>(genesis.nonAvvmBalances().size());
    for (Map.Entry<String, Long> balance : genesis.nonAvvmBalances().entrySet()) {
      ByronAddress address = ByronAddress.fromBase58(balance.getKey());
      byte[] txId = Blake2b.hash256(address.toCbor());
      entries.add(new Entry(txId, 0, address, balance.getValue()));
    }
    return entries;
  }

  /** Total lovelace across the genesis UTxO. */
  public static long totalLovelace(List<Entry> entries) {
    return entries.stream().mapToLong(Entry::lovelace).sum();
  }
}
