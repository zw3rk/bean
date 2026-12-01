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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.node.genesis.GenesisUtxo;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link GenesisUtxo#fromShelleyInitialFunds} — the Shelley/Conway genesis UTxO seed ({@code
 * initialFundsPseudoTxIn}). Uses the real magic-164 Leios devnet {@code initialFunds} (the faucet
 * enterprise address + a base address) to pin the derivation: TxId = Blake2b256(raw address bytes),
 * index 0, and a {@code {0: addr, 1: coin}} Conway TxOut that round-trips through bean's decoder.
 */
final class GenesisUtxoShelleyTest {

  // The live magic-164 shelley-genesis initialFunds (cardano-playground next-2026-05-15).
  private static final String FAUCET_ADDR =
      "60353dfa8f7a333c0f4428730951eb48a0e194a4725616752a079127dd"; // enterprise (faucet)
  private static final long FAUCET_COIN = 30_000_000_000_000_000L;
  private static final String BASE_ADDR =
      "004b27a251d23c51a361ca99fc6cf088e723cda9ff10cf49b1dfc858f5"
          + "5e83190aa60e7892f18628a79fda535ef804b8e927ce7463224aa567";
  private static final long BASE_COIN = 900_000_000L;

  private static Map<String, Long> magic164InitialFunds() {
    Map<String, Long> f = new LinkedHashMap<>();
    f.put(FAUCET_ADDR, FAUCET_COIN);
    f.put(BASE_ADDR, BASE_COIN);
    return f;
  }

  @Test
  void derivesTheTwoGenesisUtxos() {
    List<GenesisUtxo.ShelleyEntry> entries =
        GenesisUtxo.fromShelleyInitialFunds(magic164InitialFunds());
    assertEquals(2, entries.size());

    GenesisUtxo.ShelleyEntry faucet =
        entries.stream().filter(e -> e.lovelace() == FAUCET_COIN).findFirst().orElseThrow();
    byte[] faucetAddr = java.util.HexFormat.of().parseHex(FAUCET_ADDR);
    assertArrayEquals(faucetAddr, faucet.address());
    assertEquals(0, faucet.outputIndex());
    // initialFundsPseudoTxIn: TxId = Blake2b256 of the RAW serialised address bytes.
    assertArrayEquals(Blake2b.hash256(faucetAddr), faucet.txId());
    assertArrayEquals(faucet.txId(), faucet.input().txId());
    assertEquals(0, faucet.input().index());
  }

  @Test
  void pseudoTxIdHashesRawAddressNotItsCbor() {
    // The Shelley rule hashes serialiseAddr (raw bytes), NOT the address CBOR (the Byron rule).
    // Lock
    // the distinction: the derived id must equal Blake2b256(raw) and differ from Blake2b256(CBOR).
    byte[] addr = java.util.HexFormat.of().parseHex(FAUCET_ADDR);
    byte[] derived =
        GenesisUtxo.fromShelleyInitialFunds(Map.of(FAUCET_ADDR, FAUCET_COIN)).get(0).txId();
    assertArrayEquals(Blake2b.hash256(addr), derived);
    byte[] addrCbor = new CborWriter().writeBytes(addr).toByteArray();
    assertFalse(
        java.util.Arrays.equals(Blake2b.hash256(addrCbor), derived),
        "Shelley hashes the raw address, not its CBOR");
  }

  @Test
  void conwayTxOutRoundTripsThroughBeansDecoder() {
    GenesisUtxo.ShelleyEntry faucet =
        GenesisUtxo.fromShelleyInitialFunds(Map.of(FAUCET_ADDR, FAUCET_COIN)).get(0);
    byte[] txOut = faucet.conwayTxOut();
    assertEquals(FAUCET_COIN, ConwayTx.decodeTxOutEntry(txOut).coin(), "coin round-trips");
  }

  /**
   * WB-27: zero-coin entries are <em>kept</em>. This test used to pin the skip ({@code a 0-coin
   * balance is not a UTxO}), which left Bean 10,000,000 outputs short of the reference on {@code
   * forge-stress-plutus}. cardano-ledger's {@code registerInitialFunds} inserts every pair, so a
   * zero-coin stuffed fund is a real UTxO entry with the same pseudo-TxIn derivation — and its
   * {@code {0: addr, 1: 0}} TxOut round-trips through the decoder (ada-only coin 0 is storable;
   * only multiasset amounts are {@code positive_coin}-gated).
   */
  @Test
  void keepsZeroCoinEntries() {
    Map<String, Long> funds = new LinkedHashMap<>();
    funds.put(FAUCET_ADDR, 0L); // a 0-coin balance IS a UTxO (WB-27)
    funds.put(BASE_ADDR, BASE_COIN);
    List<GenesisUtxo.ShelleyEntry> entries = GenesisUtxo.fromShelleyInitialFunds(funds);
    assertEquals(2, entries.size());
    GenesisUtxo.ShelleyEntry zero =
        entries.stream().filter(e -> e.lovelace() == 0L).findFirst().orElseThrow();
    byte[] faucetAddr = java.util.HexFormat.of().parseHex(FAUCET_ADDR);
    assertArrayEquals(faucetAddr, zero.address());
    assertArrayEquals(Blake2b.hash256(faucetAddr), zero.txId());
    assertEquals(0, zero.outputIndex());
    assertEquals(0L, ConwayTx.decodeTxOutEntry(zero.conwayTxOut()).coin(), "coin 0 round-trips");
  }
}
