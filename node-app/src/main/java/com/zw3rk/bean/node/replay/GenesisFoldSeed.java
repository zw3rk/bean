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
import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.ledger.byron.ByronGenesisUtxo;
import com.zw3rk.bean.ledger.byron.ByronTxRules;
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
import java.util.OptionalLong;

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
 *
 * <p>The seed also carries the two deposits of the Shelley genesis ({@code
 * protocolParams.keyDeposit}, {@code poolDeposit}): the fold's value rule judges with them ({@link
 * FoldValueRule}), and {@link #newFold} builds a fold that does.
 *
 * <p>HC12 (c): when the chain starts in Byron, {@link #seedInto(MultiEraReplay, boolean)} also
 * installs the Byron transaction rules ({@link ByronTxRules}) with the Byron genesis's protocol
 * magic and {@code blockVersionData}. The node configuration's {@code RequiresNetworkMagic} is not
 * in a genesis file: for a network bean knows by its protocol magic it is that network's setting
 * ({@link ByronTxRules.NetworkMagicSetting#ofKnownNetwork}), {@link #withNetworkMagic} overrides
 * it, and without either the network-magic check refuses only an output that both settings refuse.
 */
public final class GenesisFoldSeed {

  /** One genesis output: its id, its coin and its address (Byron CBOR, or Shelley bytes). */
  private record Entry(byte[] txId, long coin, byte[] address) {}

  /** No genesis: the fold starts empty (a caller that seeds its own outputs, or none). */
  public static final GenesisFoldSeed NONE = new GenesisFoldSeed(List.of(), List.of());

  /** Mainnet's stake-key deposit, for a caller that has no Shelley genesis file. */
  public static final long MAINNET_KEY_DEPOSIT = 2_000_000L;

  /** Mainnet's pool deposit, for a caller that has no Shelley genesis file. */
  public static final long MAINNET_POOL_DEPOSIT = 500_000_000L;

  private final List<Entry> byron;
  private final List<Entry> shelleyFunds;
  private final OptionalLong keyDeposit;
  private final OptionalLong poolDeposit;
  private final ByronTxRules.Genesis byronTxRules; // null: no Byron genesis parameters
  private final ByronTxRules.NetworkMagicSetting networkMagic; // null: not known

  private GenesisFoldSeed(List<Entry> byron, List<Entry> shelleyFunds) {
    this(byron, shelleyFunds, OptionalLong.empty(), OptionalLong.empty(), null, null);
  }

  private GenesisFoldSeed(
      List<Entry> byron,
      List<Entry> shelleyFunds,
      OptionalLong keyDeposit,
      OptionalLong poolDeposit,
      ByronTxRules.Genesis byronTxRules,
      ByronTxRules.NetworkMagicSetting networkMagic) {
    this.byron = byron;
    this.shelleyFunds = shelleyFunds;
    this.keyDeposit = keyDeposit;
    this.poolDeposit = poolDeposit;
    this.byronTxRules = byronTxRules;
    this.networkMagic = networkMagic;
  }

  /**
   * This seed with the node configuration's {@code RequiresNetworkMagic}, which the Byron
   * network-magic check judges by ({@link ByronTxRules}).
   */
  public GenesisFoldSeed withNetworkMagic(ByronTxRules.NetworkMagicSetting setting) {
    return new GenesisFoldSeed(byron, shelleyFunds, keyDeposit, poolDeposit, byronTxRules, setting);
  }

  /**
   * The {@code keyDeposit} of the Shelley genesis ({@code protocolParams.keyDeposit}), or empty
   * when no Shelley genesis was read. The fold's value rule charges and refunds it ({@link
   * FoldValueRule}).
   */
  public OptionalLong keyDeposit() {
    return keyDeposit;
  }

  /** The {@code poolDeposit} of the Shelley genesis, or empty when none was read. */
  public OptionalLong poolDeposit() {
    return poolDeposit;
  }

  /**
   * A fold for this network, as the import tools build it: its value rule judges with the deposits
   * of the Shelley genesis, and with mainnet's when no Shelley genesis was read (every public
   * network has started with them; {@link MultiEraReplay#deposits()} says which values a run judged
   * with), and it applies the required-witness rule ({@link FoldWitnessRule}), so it keeps each
   * output's payment credential.
   */
  public MultiEraReplay newFold(int expectedUtxo) {
    return new MultiEraReplay(
        keyDeposit.orElse(MAINNET_KEY_DEPOSIT),
        poolDeposit.orElse(MAINNET_POOL_DEPOSIT),
        expectedUtxo,
        true);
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
        byronEntries.add(new Entry(e.input().txId(), balance.getValue(), e.output().address()));
      }
      for (Map.Entry<String, Long> balance : byron.avvmDistr().entrySet()) {
        ByronGenesisUtxo.GenesisEntry e =
            ByronGenesisUtxo.avvmEntry(
                Base64.getUrlDecoder().decode(balance.getKey()),
                balance.getValue(),
                byron.testnetMagic());
        byronEntries.add(new Entry(e.input().txId(), balance.getValue(), e.output().address()));
      }
    }
    List<Entry> funds = new ArrayList<>();
    if (shelley != null) {
      for (Map.Entry<String, Long> fund : shelley.initialFunds().entrySet()) {
        byte[] address = HexFormat.of().parseHex(fund.getKey());
        funds.add(new Entry(Blake2b.hash256(address), fund.getValue(), address));
      }
    }
    return new GenesisFoldSeed(
        List.copyOf(byronEntries),
        List.copyOf(funds),
        OptionalLong.empty(),
        OptionalLong.empty(),
        byron == null ? null : byron.txRules(),
        byron == null
            ? null
            : ByronTxRules.NetworkMagicSetting.ofKnownNetwork(byron.protocolMagic()));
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
      ByronGenesis byron =
          byronGenesis == null
              ? null
              : ByronGenesis.parse(Files.readString(byronGenesis, StandardCharsets.UTF_8));
      if (shelleyGenesis == null) {
        return of(byron, null);
      }
      String shelleyJson = Files.readString(shelleyGenesis, StandardCharsets.UTF_8);
      GenesisFoldSeed outputs = of(byron, ShelleyGenesisInjection.parse(shelleyJson));
      return new GenesisFoldSeed(
          outputs.byron,
          outputs.shelleyFunds,
          OptionalLong.of(protocolParam(shelleyJson, "keyDeposit")),
          OptionalLong.of(protocolParam(shelleyJson, "poolDeposit")),
          outputs.byronTxRules,
          outputs.networkMagic);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read a genesis file: " + e.getMessage(), e);
    }
  }

  /** A whole, non-negative {@code protocolParams.<name>} of a Shelley genesis document. */
  private static long protocolParam(String shelleyGenesisJson, String name) {
    if (DiagnosticsJson.parse(shelleyGenesisJson) instanceof Map<?, ?> genesis
        && genesis.get("protocolParams") instanceof Map<?, ?> params
        && params.get(name) instanceof Number value
        && value.doubleValue() == value.longValue()
        && value.longValue() >= 0) {
      return value.longValue();
    }
    throw new IllegalArgumentException(
        "shelley-genesis: protocolParams." + name + " is not a whole non-negative number");
  }

  /** True when no genesis file was given: seeding changes nothing. */
  public boolean isEmpty() {
    return byron.isEmpty() && shelleyFunds.isEmpty();
  }

  /**
   * Put the genesis outputs into {@code replay}, and for a chain that starts in Byron the Byron
   * transaction rules' genesis parameters ({@link MultiEraReplay#installByronTxRules}).
   *
   * @param chainStartsInByron whether the chain's first block is a Byron block; the Shelley {@code
   *     initialFunds} are outputs only when it is not
   * @return the number of outputs put
   */
  public int seedInto(MultiEraReplay replay, boolean chainStartsInByron) {
    for (Entry e : byron) {
      replay.seedOutput(e.txId(), 0, e.coin(), e.address());
    }
    if (chainStartsInByron) {
      replay.installByronTxRules(byronTxRules, networkMagic);
      return byron.size();
    }
    for (Entry e : shelleyFunds) {
      replay.seedOutput(e.txId(), 0, e.coin(), e.address());
    }
    return byron.size() + shelleyFunds.size();
  }

  /**
   * Put the same genesis outputs' coins into {@code utxo}, the coin map of the from-genesis staking
   * replay (P37): it prices a collateral input from it.
   *
   * @param chainStartsInByron whether the chain's first block is a Byron block; the Shelley {@code
   *     initialFunds} are outputs only when it is not
   * @return the number of outputs put
   */
  public int seedInto(CoinUtxoMap utxo, boolean chainStartsInByron) {
    for (Entry e : byron) {
      utxo.put(e.txId(), 0, e.coin());
    }
    if (chainStartsInByron) {
      return byron.size();
    }
    for (Entry e : shelleyFunds) {
      utxo.put(e.txId(), 0, e.coin());
    }
    return byron.size() + shelleyFunds.size();
  }
}
