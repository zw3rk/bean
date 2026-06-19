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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.ledger.byron.ByronGenesisUtxo;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.node.genesis.ByronGenesis;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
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
   *
   * <p><b>Zero-lovelace balances produce no UTxO.</b> A Shelley+ transaction output must carry
   * {@code positive_coin} (≥ 1 lovelace), so a 0-coin genesis balance is not — and never becomes —
   * a real UTxO entry; cardano-node's ledger UTxO does not contain it. Preview's byron-genesis
   * lists 8 {@code nonAvvmBalances}, but 7 of them are 0 (bootstrap placeholders) and only one
   * holds the whole supply. Including the 7 zeros made bean's replayed UTxO carry 7 phantom entries
   * cardano- node never had. This was caught empirically: the full genesis→snapshot cross-check
   * (lode/research/ledger/genesis-replay-snapshot-crosscheck.md) reconstructed cardano-node's
   * entire 3,064,929-entry UTxO domain with {@code MISSING=0}, the <em>only</em> difference being
   * exactly those 7 zero-coin placeholders ({@code EXTRA=7}). Filtering {@code lovelace == 0} here
   * makes the domains identical. (The phantom entries were harmless to the replay — being
   * unspendable they were never consumed — but they are not part of the ledger state, so we omit
   * them.)
   */
  public static List<Entry> fromByronGenesis(ByronGenesis genesis) {
    List<Entry> entries =
        new ArrayList<>(genesis.nonAvvmBalances().size() + genesis.avvmDistr().size());
    // nonAvvmBalances: a real Byron address per key; TxId = Blake2b256(address-CBOR).
    for (Map.Entry<String, Long> balance : genesis.nonAvvmBalances().entrySet()) {
      long lovelace = balance.getValue();
      if (lovelace == 0) {
        continue; // a 0-coin balance is not a UTxO (Shelley+ outputs require positive_coin)
      }
      ByronAddress address = ByronAddress.fromBase58(balance.getKey());
      byte[] txId = Blake2b.hash256(address.toCbor());
      entries.add(new Entry(txId, 0, address, lovelace));
    }
    // avvmDistr (mainnet): each key is a base64url Ed25519 redeem pubkey funding a redeem address.
    // ByronGenesisUtxo derives the address + its TxId = Blake2b256(redeem-address-CBOR); pinned by
    // the no-dangling replay over real mainnet Byron (MainnetByronUtxoReplayIT).
    for (Map.Entry<String, Long> balance : genesis.avvmDistr().entrySet()) {
      long lovelace = balance.getValue();
      if (lovelace == 0) {
        continue;
      }
      byte[] redeemPubKey = Base64.getUrlDecoder().decode(balance.getKey());
      byte[] addressCbor = ByronGenesisUtxo.redeemAddress(redeemPubKey);
      ByronAddress address = ByronAddress.decode(addressCbor);
      entries.add(new Entry(Blake2b.hash256(addressCbor), 0, address, lovelace));
    }
    return entries;
  }

  /** Total lovelace across the genesis UTxO. */
  public static long totalLovelace(List<Entry> entries) {
    return entries.stream().mapToLong(Entry::lovelace).sum();
  }

  // -------------------------------------------------------------- Shelley genesis

  /**
   * One Shelley/Conway genesis UTxO entry: the derived TxIn ({@code initialFundsPseudoTxIn}) and a
   * ready-to-store Conway TxOut for {@code (address, lovelace)}.
   */
  public record ShelleyEntry(byte[] txId, int outputIndex, byte[] address, long lovelace) {
    public ShelleyEntry {
      txId = txId.clone();
      address = address.clone();
    }

    public byte[] txId() {
      return txId.clone();
    }

    public byte[] address() {
      return address.clone();
    }

    /** The UTxO key {@code [txId, ix]}. */
    public Transaction.Input input() {
      return new Transaction.Input(txId(), outputIndex);
    }

    /**
     * The Conway TxOut CBOR for this genesis output — the ada-only map form {@code {0: address, 1:
     * coin}} (the same shape {@code SnapshotUtxo}'s overlay stores for block-created outputs, so it
     * decodes through {@link com.zw3rk.bean.ledger.conway.ConwayTx#decodeTxOutEntry}
     * unchanged).
     */
    public byte[] conwayTxOut() {
      return new CborWriter()
          .writeMapHeader(2)
          .writeUInt(0)
          .writeBytes(address)
          .writeUInt(1)
          .writeUInt(lovelace)
          .toByteArray();
    }
  }

  /**
   * Build the initial UTxO from a Shelley/Conway genesis's {@code initialFunds} (a {@code create-
   * testnet-data} devnet like the magic-164 Leios net seeds its funds here). Each key is the <b>hex
   * of the raw serialized address</b> ({@code serialiseAddr}); faithful to cardano-ledger {@code
   * initialFundsPseudoTxIn}, the TxIn is
   *
   * <pre>
   *   TxIn  = ( TxId = Blake2b256(serialiseAddr address), index 0 )   ; the RAW addr bytes, NOT CBOR
   *   TxOut = ( address, lovelace )
   * </pre>
   *
   * <p><b>NB</b> the hash is over the raw address bytes (unlike Byron's {@link #fromByronGenesis},
   * which hashes the address <em>CBOR</em>). Zero-coin entries are skipped ({@code positive_coin}).
   * The derivation is validated live: the faucet account's UTxO appears under exactly this TxIn.
   */
  public static List<ShelleyEntry> fromShelleyInitialFunds(Map<String, Long> initialFunds) {
    List<ShelleyEntry> entries = new ArrayList<>(initialFunds.size());
    for (Map.Entry<String, Long> e : initialFunds.entrySet()) {
      long lovelace = e.getValue();
      if (lovelace == 0) {
        continue; // a 0-coin balance is not a UTxO (Shelley+ outputs require positive_coin)
      }
      byte[] address = HexFormat.of().parseHex(e.getKey());
      byte[] txId = Blake2b.hash256(address); // initialFundsPseudoTxIn: Blake2b256(serialiseAddr)
      entries.add(new ShelleyEntry(txId, 0, address, lovelace));
    }
    return entries;
  }
}
