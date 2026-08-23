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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.node.genesis.ByronGenesis;
import com.zw3rk.bean.node.genesis.GenesisUtxo;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Build the from-genesis initial UTxO from the real Preview byron-genesis (M8.3). Grounds the
 * structure (one entry per funded balance; total = the genesis funding) and the upstream-pinned
 * TxIn derivation (TxId = Blake2b256(address CBOR), index 0; deterministic; distinct per address).
 * The derivation's end-to-end correctness is established later by the full genesis→snapshot replay.
 */
final class GenesisUtxoTest {

  private static ByronGenesis previewByron() throws IOException {
    try (InputStream in =
        GenesisUtxoTest.class.getResourceAsStream("/genesis/preview-byron-genesis.json")) {
      if (in == null) {
        throw new IllegalStateException("fixture not found");
      }
      return ByronGenesis.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  @Test
  void buildsOneEntryPerFundedBalanceWithTheFullFundingTotal() throws IOException {
    // Preview's byron-genesis lists 8 nonAvvmBalances, but 7 are 0-lovelace bootstrap placeholders
    // (not UTxOs — Shelley+ outputs require positive_coin); only the funded balance becomes an
    // entry.
    // Proven by the genesis→snapshot cross-check (see GenesisUtxo's javadoc): carrying the 7 zeros
    // was the *only* difference (EXTRA=7) from cardano-node's UTxO. So: exactly one entry.
    List<GenesisUtxo.Entry> utxo = GenesisUtxo.fromByronGenesis(previewByron());
    assertEquals(
        1, utxo.size(), "one genesis output per FUNDED balance (zero-coin balances skipped)");
    assertEquals(30_000_000_000_000_000L, GenesisUtxo.totalLovelace(utxo), "genesis funding total");
  }

  @Test
  void txInIsBlake2b256OfTheAddressCborAtIndexZero() throws IOException {
    Set<String> txIds = new HashSet<>();
    for (GenesisUtxo.Entry e : GenesisUtxo.fromByronGenesis(previewByron())) {
      assertEquals(0, e.outputIndex());
      assertEquals(32, e.txId().length, "Byron TxId is Blake2b-256 (32 bytes)");
      assertTrue(e.lovelace() > 0, "only funded balances become UTxO entries");
      // The TxId is exactly Blake2b256 of the output address's CBOR (upstream fromBalances).
      assertArrayEquals(Blake2b.hash256(e.address().toCbor()), e.txId());
      txIds.add(java.util.HexFormat.of().formatHex(e.txId()));
    }
    assertEquals(1, txIds.size(), "Preview: the single funded genesis TxIn");
  }

  @Test
  void zeroCoinBalancesAreNotUtxoEntries() throws IOException {
    // Every produced entry is funded; the 7 zero-coin nonAvvmBalances produce no UTxO at all.
    List<GenesisUtxo.Entry> utxo = GenesisUtxo.fromByronGenesis(previewByron());
    assertEquals(1, utxo.stream().filter(e -> e.lovelace() > 0).count(), "one funded entry");
    assertEquals(0, utxo.stream().filter(e -> e.lovelace() == 0).count(), "no zero-coin entries");
    assertTrue(GenesisUtxo.totalLovelace(utxo) > 0);
  }

  /**
   * The end-to-end genesis→replay link the M8.3 derivation was deferring (the docstring above): the
   * <em>first real on-chain transaction</em> (chunk 0, Alonzo — the faucet split) spends exactly
   * the genesis UTxO TxIn this code derives, with <em>exact ADA value conservation</em> (genesis
   * input = Σ outputs + fee — the core of the UTXO rule). This proves the {@code Blake2b256(addr
   * CBOR)@0} derivation is correct by <em>spending</em> it on the real chain, not just by
   * reproducing a hash, and that {@link UtxoReplay#applyBlock} composes from the genesis state.
   * Grounded on the real Preview byron-genesis + the real first block; no validator or network
   * needed.
   */
  @Test
  void firstChainSpendResolvesAgainstGenesisWithExactValueConservation() throws IOException {
    List<GenesisUtxo.Entry> genesis = GenesisUtxo.fromByronGenesis(previewByron());

    SegwitBlock block;
    try (InputStream in =
        GenesisUtxoTest.class.getResourceAsStream("/block/preview-alonzo-block-txs.cbor")) {
      if (in == null) {
        throw new IllegalStateException("Alonzo block fixture not found");
      }
      block = SegwitBlock.decode(in.readAllBytes());
    }
    Transaction tx = ConwayTx.decodeBodies(block.segments().get(0)).get(0);
    assertEquals(1, tx.inputs().size(), "the faucet-split tx spends a single input");
    Transaction.Input spent = tx.inputs().get(0);

    // The spend resolves against a genesis UTxO: its (txId, index) is exactly a derived genesis
    // TxIn.
    GenesisUtxo.Entry funded =
        genesis.stream()
            .filter(e -> Arrays.equals(e.txId(), spent.txId()) && e.outputIndex() == spent.index())
            .findFirst()
            .orElseThrow(() -> new AssertionError("first chain spend is not a genesis UTxO"));
    assertEquals(
        30_000_000_000_000_000L,
        funded.lovelace(),
        "the spend draws the whole-supply genesis output");

    // Exact ADA value conservation: genesis input lovelace == Σ outputs + fee.
    long out = tx.outputs().stream().mapToLong(o -> o.value().coin()).sum();
    assertEquals(
        funded.lovelace(),
        out + tx.fee(),
        "genesis input == sum(outputs) + fee (UTXO conservation)");

    // The replay composes from the genesis state: seed it, apply the first block; the genesis
    // output is consumed and the tx's output produced at (txId, 0).
    Map<Transaction.Input, Transaction.Output> utxo = new HashMap<>();
    for (GenesisUtxo.Entry e : genesis) {
      utxo.put(new Transaction.Input(e.txId(), e.outputIndex()), tx.outputs().get(0));
    }
    UtxoReplay.applyBlock(utxo, block);
    assertFalse(utxo.containsKey(spent), "the genesis UTxO is consumed by the first chain spend");
    assertTrue(
        utxo.containsKey(new Transaction.Input(tx.txId(), 0)),
        "the first transaction's output is produced");
  }
}
