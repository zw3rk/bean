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
import com.zw3rk.bean.ledger.byron.ByronGenesisUtxo;
import com.zw3rk.bean.node.genesis.ByronGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesisInjection;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;

/**
 * The outputs a from-genesis fold ({@link MultiEraReplay}) starts with: the UTxO of the chain's
 * initial ledger state, from the network's genesis files (C7).
 *
 * <ul>
 *   <li><b>Byron balances, always.</b> Every AVVM voucher and every non-AVVM balance is one output
 *       of {@code (Blake2b256(address CBOR), 0)}: cardano-ledger {@code genesisUtxo} (a8202cd7f3
 *       {@code eras/byron/ledger/impl/src/Cardano/Chain/UTxO/GenesisUTxO.hs:16-32}) and {@code
 *       fromBalances} / {@code fromTxOut} ({@code UTxO/UTxO.hs:121-131}). A balance of zero is an
 *       output too: neither function filters, so a transaction may name it as an input.
 *   <li><b>Shelley {@code initialFunds}, only when the chain does not start in Byron.</b> Each fund
 *       is one output of {@code (Blake2b256(address bytes), 0)}: {@code registerInitialFunds}
 *       ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Transition.hs:645-696}) and {@code
 *       initialFundsPseudoTxIn} ({@code Shelley/Genesis.hs:660-662}). Which networks get them is
 *       decided by ouroboros-consensus, not by the ledger: it registers the genesis data "when the
 *       initial ledger state is not in the Byron era" and leaves a Byron state as it is ({@code
 *       ouroboros-consensus-cardano/src/ouroboros-consensus-cardano/Ouroboros/Consensus/Cardano/
 *       Node.hs:961-986} at {@code 0ce94ef21}: {@code perEraInjections = fn (Comp . pure) :* ...}).
 *       The later translation from Byron carries the Byron outputs only.
 * </ul>
 *
 * <p>The relays' revision (cardano-ledger-conway-1.22.1.0) builds the same outputs: the Byron files
 * are identical, {@code registerInitialFunds} is {@code Transition.hs:474-523}. It differs in where
 * the funds are read from: only the pin reads {@code extraConfig.initialFunds}. This seed reads
 * them through {@link ShelleyGenesisInjection}, the tree's one reader of that block, which follows
 * the pin (owner ruling of 2026-10-13 on E4).
 *
 * <p><b>What decides "starts in Byron".</b> The caller passes it from the chain's first block. The
 * node decides it from its hard-fork configuration, which this fold does not read. The two agree
 * unless a network is configured to start in Byron and has no Byron block at all; no public network
 * is.
 *
 * <p>A seed is a superset-safe input of the {@code inputs ⊆ dom utxo} rule: an output the chain
 * never spends changes no verdict.
 */
public final class GenesisFoldSeed {

  /** One genesis output. */
  private record Entry(byte[] txId, long coin) {}

  /** No genesis: the fold starts empty (a caller that seeds its own outputs, or none). */
  public static final GenesisFoldSeed NONE = new GenesisFoldSeed(List.of(), List.of());

  private final List<Entry> byron;
  private final List<Entry> shelleyFunds;

  private GenesisFoldSeed(List<Entry> byron, List<Entry> shelleyFunds) {
    this.byron = byron;
    this.shelleyFunds = shelleyFunds;
  }

  /**
   * The seed of a network from its parsed genesis files; either may be {@code null} (a network
   * without that file, or a caller that has only one).
   */
  public static GenesisFoldSeed of(ByronGenesis byron, ShelleyGenesisInjection shelley) {
    List<Entry> byronEntries = new ArrayList<>();
    if (byron != null) {
      for (Map.Entry<String, Long> balance : byron.nonAvvmBalances().entrySet()) {
        ByronGenesisUtxo.GenesisEntry e =
            ByronGenesisUtxo.addressEntry(
                ByronAddress.fromBase58(balance.getKey()), balance.getValue());
        byronEntries.add(new Entry(e.input().txId(), balance.getValue()));
      }
      for (Map.Entry<String, Long> balance : byron.avvmDistr().entrySet()) {
        ByronGenesisUtxo.GenesisEntry e =
            ByronGenesisUtxo.avvmEntry(
                Base64.getUrlDecoder().decode(balance.getKey()), balance.getValue());
        byronEntries.add(new Entry(e.input().txId(), balance.getValue()));
      }
    }
    List<Entry> funds = new ArrayList<>();
    if (shelley != null) {
      for (Map.Entry<String, Long> fund : shelley.initialFunds().entrySet()) {
        byte[] address = HexFormat.of().parseHex(fund.getKey());
        funds.add(new Entry(Blake2b.hash256(address), fund.getValue()));
      }
    }
    return new GenesisFoldSeed(List.copyOf(byronEntries), List.copyOf(funds));
  }

  /**
   * Read the seed from the genesis files of the node configuration; either path may be {@code
   * null}.
   *
   * @throws UncheckedIOException if a file cannot be read
   * @throws IllegalArgumentException if a file is not a genesis document
   */
  public static GenesisFoldSeed read(Path byronGenesis, Path shelleyGenesis) {
    try {
      return of(
          byronGenesis == null
              ? null
              : ByronGenesis.parse(Files.readString(byronGenesis, StandardCharsets.UTF_8)),
          shelleyGenesis == null
              ? null
              : ShelleyGenesisInjection.parse(
                  Files.readString(shelleyGenesis, StandardCharsets.UTF_8)));
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read a genesis file: " + e.getMessage(), e);
    }
  }

  /** True when no genesis file was given: seeding changes nothing. */
  public boolean isEmpty() {
    return byron.isEmpty() && shelleyFunds.isEmpty();
  }

  /**
   * Put the genesis outputs into {@code replay}.
   *
   * @param chainStartsInByron whether the chain's first block is a Byron block; the Shelley {@code
   *     initialFunds} are outputs only when it is not
   * @return the number of outputs put
   */
  public int seedInto(MultiEraReplay replay, boolean chainStartsInByron) {
    for (Entry e : byron) {
      replay.seedOutput(e.txId(), 0, e.coin());
    }
    if (chainStartsInByron) {
      return byron.size();
    }
    for (Entry e : shelleyFunds) {
      replay.seedOutput(e.txId(), 0, e.coin());
    }
    return byron.size() + shelleyFunds.size();
  }
}
