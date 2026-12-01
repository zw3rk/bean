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
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.node.genesis.ByronGenesis;
import com.zw3rk.bean.node.genesis.GenesisUtxo;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WB-27: the stuffed-genesis starting state. A {@code --stuffed-utxo} workbench profile injects
 * millions of zero-coin funds into {@code extraConfig.initialFunds} beside ~1.3M funded ones, and
 * funds one Byron output per pool. The reference starts with <em>every</em> Shelley fund as a UTxO
 * (cardano-ledger {@code registerInitialFunds} has no zero filter) plus the funded Byron balances
 * the Byron→Shelley translation carries over (which drops only the zero placeholders): 11,300,001
 * + 3 on {@code forge-stress-plutus}, 600,001 + 2 on the two-pool miniatures.
 *
 * <p>These tests pin the derivation halves at small scale: zero-coin Shelley funds are UTxO entries
 * under the raw-address pseudo-TxIn, Byron carry-over keeps only funded balances under the
 * CBOR-address TxIn, and the two halves add up to the reference rule.
 */
final class Regression_wb27_stuffed_genesis_parity {

  /** A funded enterprise (faucet) address, as initialFunds keys spell it: raw serialised bytes. */
  private static final String FAUCET_ADDR =
      "60353dfa8f7a333c0f4428730951eb48a0e194a4725616752a079127dd";

  /** A funded base address (payment + stake halves). */
  private static final String BASE_ADDR =
      "004b27a251d23c51a361ca99fc6cf088e723cda9ff10cf49b1dfc858f5"
          + "5e83190aa60e7892f18628a79fda535ef804b8e927ce7463224aa567";

  /**
   * A zero-coin stuffed address from the real {@code k2-100kD-500kU} miniature dataset (type-6
   * enterprise, coin 0). Its pseudo-TxIn below is from an independent Python {@code blake2b}
   * oracle over the same key, not from this implementation.
   */
  private static final String STUFFED_ADDR =
      "600000029c250ff3e2eff61c6963070d2a7c6fccc285fa9f063885271c";

  private static final String STUFFED_PSEUDO_TX_IN =
      "7ddccf223c32f572cb7eb538623010e79e2d01ef53cf537636ab5682609aad98";

  /**
   * (+) Every Shelley fund — stuffed zeros included — becomes one UTxO entry under
   * {@code TxIn =
   * (Blake2b256(raw address), 0)}, and the entry's coin (0 included) round-trips.
   */
  @Test
  void shelleyZeroCoinFundsAreUtxoEntriesWithPseudoTxInIdentity() {
    Map<String, Long> funds = new LinkedHashMap<>();
    funds.put(FAUCET_ADDR, 30_000_000_000_000_000L);
    funds.put(BASE_ADDR, 900_000_000L);
    funds.put(STUFFED_ADDR, 0L);
    List<GenesisUtxo.ShelleyEntry> entries = GenesisUtxo.fromShelleyInitialFunds(funds);
    assertEquals(3, entries.size(), "funded and stuffed funds are all UTxO entries");

    for (Map.Entry<String, Long> fund : funds.entrySet()) {
      byte[] address = HexFormat.of().parseHex(fund.getKey());
      GenesisUtxo.ShelleyEntry e =
          entries.stream()
              .filter(en -> java.util.Arrays.equals(en.address(), address))
              .findFirst()
              .orElseThrow(() -> new AssertionError("no entry for " + fund.getKey()));
      assertArrayEquals(Blake2b.hash256(address), e.txId(), "pseudo-TxIn hashes the raw address");
      assertEquals(0, e.outputIndex());
      assertEquals(fund.getValue(), e.lovelace(), "the funded coin");
      assertEquals(
          e.lovelace(),
          ConwayTx.decodeTxOutEntry(e.conwayTxOut()).coin(),
          "the stored TxOut decodes with the same coin");
    }
    assertEquals(
        30_000_000_900_000_000L,
        GenesisUtxo.totalShelleyLovelace(entries),
        "the total counts the zero fund as nothing");
  }

  /**
   * (+) The stuffed entry's pseudo-TxIn matches the independent oracle: Python {@code
   * hashlib.blake2b(raw, digest_size=32)} over the dataset key gives {@link #STUFFED_PSEUDO_TX_IN}.
   * This breaks the circle of checking the derivation against its own hash function.
   */
  @Test
  void stuffedPseudoTxInMatchesTheIndependentOracle() {
    GenesisUtxo.ShelleyEntry stuffed =
        GenesisUtxo.fromShelleyInitialFunds(Map.of(STUFFED_ADDR, 0L)).get(0);
    assertArrayEquals(HexFormat.of().parseHex(STUFFED_PSEUDO_TX_IN), stuffed.txId());
    assertEquals(0, stuffed.outputIndex());
    assertEquals(0L, stuffed.lovelace());
    assertEquals(
        0L, ConwayTx.decodeTxOutEntry(stuffed.conwayTxOut()).coin(), "a coin-0 TxOut decodes");
  }

  /**
   * (+) The Byron carry-over keeps each funded balance under {@code TxIn =
   * (Blake2b256(address-CBOR), 0)} and drops the zero placeholders — the {@code
   * translateUTxOByronToShelley} rule. Uses two real workbench Byron addresses (random test keys):
   * one funded with 3,000,000,000 lovelace (as in the {@code k2-100kD-500kU} dataset), one a
   * zero-balance placeholder.
   */
  @Test
  void byronCarryOverKeepsFundedBalancesAndDropsPlaceholders() {
    ByronGenesis byron =
        ByronGenesis.parse(
            "{\"protocolConsts\": {\"protocolMagic\": 42}, \"startTime\": 1795718572,"
                + " \"nonAvvmBalances\":"
                + " {\"2657WMsDfac4x9k8K2uJ4AgRzMjESiunuBMoE37efQctC5jjf27pjuNGXA4BEDyDa\":"
                + " \"3000000000\","
                + " \"2657WMsDfac6mnZnZdwHi8V4bhjsMGJUB8Qq1T1W4phRs1Dr7Bszxo2SojaaafVTB\": \"0\"},"
                + " \"avvmDistr\": {}}");
    List<GenesisUtxo.ShelleyEntry> carried = GenesisUtxo.fromByronGenesisCarryOver(byron);
    assertEquals(1, carried.size(), "one funded balance carried; the zero placeholder dropped");

    GenesisUtxo.ShelleyEntry entry = carried.get(0);
    assertEquals(3_000_000_000L, entry.lovelace());
    assertEquals(0, entry.outputIndex());
    assertEquals(
        1,
        GenesisUtxo.fromByronGenesis(byron).size(),
        "the carry-over agrees with fromByronGenesis on what is funded");
    assertArrayEquals(
        GenesisUtxo.fromByronGenesis(byron).get(0).txId(),
        entry.txId(),
        "the carried TxIn is the Byron TxIn, preserved past the boundary");
    assertEquals(
        3_000_000_000L,
        GenesisUtxo.totalShelleyLovelace(carried),
        "the carried coin counts toward the starting total");

    // The carried output decodes through the stored-output reader: the coin, and no stake
    // credential (a bootstrap address carries none), so the live stake seed ignores it.
    com.zw3rk.bean.ledger.conway.UtxoEntry decoded =
        ConwayTx.decodeTxOutEntry(entry.conwayTxOut());
    assertEquals(3_000_000_000L, decoded.coin());
    assertNull(decoded.paymentCredential(), "a bootstrap output has no payment credential");
    assertNull(decoded.stakingCredential(), "a bootstrap output has no stake credential");
  }

  /**
   * (+) The reference rule at small scale: starting entries = funded Byron balances carried over +
   * every Shelley fund. A 2-funded + 1-stuffed Shelley half plus a 1-funded + 1-zero Byron half
   * seed 2 + 3 = 5 outputs with the exact total coin.
   */
  @Test
  void combinedSeedCountsFollowTheReferenceRule() {
    Map<String, Long> funds = new LinkedHashMap<>();
    funds.put(FAUCET_ADDR, 30_000_000_000_000_000L);
    funds.put(BASE_ADDR, 900_000_000L);
    funds.put(STUFFED_ADDR, 0L);
    ByronGenesis byron =
        ByronGenesis.parse(
            "{\"protocolConsts\": {\"protocolMagic\": 42}, \"startTime\": 0,"
                + " \"nonAvvmBalances\":"
                + " {\"2657WMsDfac4x9k8K2uJ4AgRzMjESiunuBMoE37efQctC5jjf27pjuNGXA4BEDyDa\":"
                + " \"3000000000\","
                + " \"2657WMsDfac6mnZnZdwHi8V4bhjsMGJUB8Qq1T1W4phRs1Dr7Bszxo2SojaaafVTB\": \"0\"},"
                + " \"avvmDistr\": {}}");

    List<GenesisUtxo.ShelleyEntry> seed = GenesisUtxo.fromShelleyInitialFunds(funds);
    List<GenesisUtxo.ShelleyEntry> carried = GenesisUtxo.fromByronGenesisCarryOver(byron);
    carried.addAll(seed);

    assertEquals(4, carried.size(), "1 carried Byron + 3 Shelley funds (2 funded, 1 stuffed)");
    assertEquals(
        30_000_003_900_000_000L,
        GenesisUtxo.totalShelleyLovelace(carried),
        "the starting total counts every funded coin and no placeholder");
    assertEquals(
        List.of(STUFFED_ADDR),
        carried.stream()
            .filter(e -> e.lovelace() == 0L)
            .map(e -> HexFormat.of().formatHex(e.address()))
            .toList(),
        "the only zero-coin entry carried is the stuffed Shelley fund — no Byron placeholder");
  }
}
