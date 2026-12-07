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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.ledger.byron.ByronGenesisUtxo;
import com.zw3rk.bean.ledger.conway.Transaction;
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
   * <p><b>Zero-lovelace balances produce no UTxO here.</b> cardano-ledger's Byron→Shelley
   * translation ({@code translateUTxOByronToShelley}) carries only positive balances into Shelley
   * and drops the zero ones, so a 0-coin Byron balance never becomes a Shelley-start UTxO entry;
   * cardano-node's ledger UTxO does not contain it. (Contrast the Shelley side: {@code
   * registerInitialFunds} inserts <em>every</em> initial-funds pair, zero-coin stuffed outputs
   * included — see {@link #fromShelleyInitialFunds}.) Preview's byron-genesis lists 8 {@code
   * nonAvvmBalances}, but 7 of them are 0 (bootstrap placeholders) and only one holds the whole
   * supply. Including the 7 zeros made bean's replayed UTxO carry 7 phantom entries cardano- node
   * never had. This was caught empirically: the full genesis→snapshot cross-check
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
        continue; // dropped by translateUTxOByronToShelley: never a Shelley-start UTxO entry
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
        continue; // as above: the boundary drops zero balances
      }
      byte[] redeemPubKey = Base64.getUrlDecoder().decode(balance.getKey());
      byte[] addressCbor = ByronGenesisUtxo.redeemAddress(redeemPubKey, genesis.testnetMagic());
      ByronAddress address = ByronAddress.decode(addressCbor);
      entries.add(new Entry(Blake2b.hash256(addressCbor), 0, address, lovelace));
    }
    return entries;
  }

  /** Total lovelace across the genesis UTxO. */
  public static long totalLovelace(List<Entry> entries) {
    return entries.stream().mapToLong(Entry::lovelace).sum();
  }

  /** Total lovelace across the Shelley genesis UTxO (a separate name: same erasure as above). */
  public static long totalShelleyLovelace(List<ShelleyEntry> entries) {
    long total = 0L;
    for (ShelleyEntry e : entries) {
      total = Math.addExact(total, e.lovelace());
    }
    return total;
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
   * which hashes the address <em>CBOR</em>). Zero-coin entries are <em>kept</em>: cardano-ledger's
   * genesis injection ({@code registerInitialFunds}, {@code Transition.hs}, and {@code
   * genesisUTxO}, {@code Genesis.hs} — no zero filter in either, at {@code a8202cd7f3} and at
   * the workbench pin's ledger) inserts <em>every</em> initial-funds pair as a UTxO entry
   * — including the zero-coin stuffed outputs a {@code --stuffed-utxo} profile injects (WB-27:
   * skipping them left Bean 10,000,000 outputs short of the reference on {@code
   * forge-stress-plutus}). The {@code positive_coin} rule constrains transaction <em>outputs</em>
   * at validation; genesis injection bypasses rule validation and writes the UTxO map directly.
   * The derivation is validated live: the faucet account's UTxO appears under exactly this TxIn.
   */
  public static List<ShelleyEntry> fromShelleyInitialFunds(Map<String, Long> initialFunds) {
    List<ShelleyEntry> entries = new ArrayList<>(initialFunds.size());
    for (Map.Entry<String, Long> e : initialFunds.entrySet()) {
      byte[] address = HexFormat.of().parseHex(e.getKey());
      byte[] txId = Blake2b.hash256(address); // initialFundsPseudoTxIn: Blake2b256(serialiseAddr)
      entries.add(new ShelleyEntry(txId, 0, address, e.getValue()));
    }
    return entries;
  }

  /**
   * The Byron-carried prefix of a Shelley-start UTxO: the <em>funded</em> balances of a {@code
   * byron-genesis.json} as {@link ShelleyEntry} outputs, exactly as the reference carries them past
   * the Byron→Shelley boundary. cardano-ledger's {@code translateUTxOByronToShelley} ({@code
   * ByronTranslation.hs}) keeps each positive Byron balance under its Byron TxIn and drops only
   * the zero balances; the Byron TxIn is itself {@code (Blake2b256(address-CBOR), 0)} ({@code
   * fromTxOut}), so these entries slot into the Shelley seed unchanged. The zero-balance
   * placeholders stay excluded here — the same filter as {@link #fromByronGenesis}, which this
   * reuses. A workbench profile carries one funded Byron output per pool (WB-27: the +3 on {@code
   * forge-stress-plutus}, the +2 on the two-pool miniatures).
   *
   * <p>The address bytes are the Byron address CBOR (Bean's canonical Byron form); the entry
   * otherwise behaves like any Shelley seed entry and decodes through the stored-output reader
   * (bootstrap addresses carry no stake credential).
   */
  public static List<ShelleyEntry> fromByronGenesisCarryOver(ByronGenesis genesis) {
    List<ShelleyEntry> entries = new ArrayList<>();
    for (Entry e : fromByronGenesis(genesis)) {
      entries.add(new ShelleyEntry(e.txId(), 0, e.address().toCbor(), e.lovelace()));
    }
    return entries;
  }
}
