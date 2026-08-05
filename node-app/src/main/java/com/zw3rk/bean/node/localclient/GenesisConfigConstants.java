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
package com.zw3rk.bean.node.localclient;

import java.util.HexFormat;
import java.util.List;

/**
 * Per-network Shelley genesis constants for {@code GetGenesisConfig} (LocalStateQuery Shelley
 * {@code BlockQuery} tag 11 — {@code Ouroboros.Consensus.Shelley.Ledger.Query.GetGenesisConfig}),
 * needed by {@code cardano-cli query kes-period-info} / {@code query leadership-schedule}.
 *
 * <p>Mirrors {@link com.zw3rk.bean.consensus.runtime.EpochSchedule} and {@link
 * com.zw3rk.bean.ledger.conway.SlotTime}: per-network anchors hardcoded by magic rather than
 * read from a loaded genesis file, so a stub node (no genesis loaded) can still serve this query.
 * Values are the network's real, public {@code shelley-genesis.json} (mainnet/preprod verified
 * against the copies bundled with {@code cardano-node}'s {@code configuration/cardano}; preview
 * against this repo's {@code config/preview/shelley-genesis.json}) — <b>except</b> {@code
 * sgInitialFunds}/{@code sgStaking}, which cardano-api's {@code fromShelleyGenesis} discards
 * unconditionally (its own comment: {@code -- unused, not retained by the node}) and which are
 * genuinely empty on all three real networks anyway, so bean always answers the empty form.
 * {@code activeSlotsCoeff} (1/20), {@code slotsPerKESPeriod} (129600), {@code maxKESEvolutions}
 * (62), {@code slotLength} (1s) and {@code updateQuorum} (5) are identical across all three
 * networks, so only {@code securityParam}, {@code networkId} and {@code genDelegs} vary here (the
 * remaining constants live directly in {@code LocalStateQueryDispatcher}).
 */
final class GenesisConfigConstants {

  private GenesisConfigConstants() {}

  private static final HexFormat HEX = HexFormat.of();

  /** One {@code sgGenDelegs} entry: genesis key hash → (delegate key hash, VRF key hash). */
  record GenDelegate(byte[] genesisKeyHash, byte[] delegateKeyHash, byte[] vrfKeyHash) {}

  /**
   * The per-network constants {@link #forMagic} resolves. {@code sgProtocolParamsMajor} is the
   * genesis-frozen {@code sgProtocolParams.protocolVersion.major} — mainnet/preprod declare 2
   * (Shelley), preview declares 6 (Alonzo, its Shelley ledger's initial version) — everything else
   * in the genesis-time Shelley {@code PParams} (minFeeA/B, deposits, {@code a0}/{@code rho}/{@code
   * tau}/{@code d}, {@code minUTxOValue}, {@code minPoolCost}) is identical across all three real
   * networks (verified against their public {@code shelley-genesis.json}).
   */
  record Network(int securityParam, int networkId, int sgProtocolParamsMajor, List<GenDelegate> genDelegs) {}

  private static GenDelegate d(String genesisKeyHash, String delegateKeyHash, String vrfKeyHash) {
    return new GenDelegate(
        HEX.parseHex(genesisKeyHash), HEX.parseHex(delegateKeyHash), HEX.parseHex(vrfKeyHash));
  }

  /** {@code securityParam = 2160}, {@code networkId = Mainnet(1)} — mainnet-shelley-genesis.json. */
  private static final Network MAINNET =
      new Network(
          2160,
          1,
          2,
          List.of(
              d(
                  "ad5463153dc3d24b9ff133e46136028bdc1edbb897f5a7cf1b37950c",
                  "d9e5c76ad5ee778960804094a389f0b546b5c2b140a62f8ec43ea54d",
                  "64fa87e8b29a5b7bfbd6795677e3e878c505bc4a3649485d366b50abadec92d7"),
              d(
                  "b9547b8a57656539a8d9bc42c008e38d9c8bd9c8adbb1e73ad529497",
                  "855d6fc1e54274e331e34478eeac8d060b0b90c1f9e8a2b01167c048",
                  "66d5167a1f426bd1adcc8bbf4b88c280d38c148d135cb41e3f5a39f948ad7fcc"),
              d(
                  "60baee25cbc90047e83fd01e1e57dc0b06d3d0cb150d0ab40bbfead1",
                  "7f72a1826ae3b279782ab2bc582d0d2958de65bd86b2c4f82d8ba956",
                  "c0546d9aa5740afd569d3c2d9c412595cd60822bb6d9a4e8ce6c43d12bd0f674"),
              d(
                  "f7b341c14cd58fca4195a9b278cce1ef402dc0e06deb77e543cd1757",
                  "69ae12f9e45c0c9122356c8e624b1fbbed6c22a2e3b4358cf0cb5011",
                  "6394a632af51a32768a6f12dac3485d9c0712d0b54e3f389f355385762a478f2"),
              d(
                  "162f94554ac8c225383a2248c245659eda870eaa82d0ef25fc7dcd82",
                  "4485708022839a7b9b8b639a939c85ec0ed6999b5b6dc651b03c43f6",
                  "aba81e764b71006c515986bf7b37a72fbb5554f78e6775f08e384dbd572a4b32"),
              d(
                  "2075a095b3c844a29c24317a94a643ab8e22d54a3a3a72a420260af6",
                  "6535db26347283990a252313a7903a45e3526ec25ddba381c071b25b",
                  "fcaca997b8105bd860876348fc2c6e68b13607f9bbd23515cd2193b555d267af"),
              d(
                  "268cfc0b89e910ead22e0ade91493d8212f53f3e2164b2e4bef0819b",
                  "1d4f2e1fda43070d71bb22a5522f86943c7c18aeb4fa47a362c27e23",
                  "63ef48bc5355f3e7973100c371d6a095251c80ceb40559f4750aa7014a6fb6db")));

  /**
   * {@code securityParam = 2160}, {@code networkId = Testnet(0)} — preprod's real genesis (fetched
   * {@code book.world.dev.cardano.org/environments/preprod/shelley-genesis.json}).
   */
  private static final Network PREPROD =
      new Network(
          2160,
          0,
          2,
          List.of(
              d(
                  "637f2e950b0fd8f8e3e811c5fbeb19e411e7a2bf37272b84b29c1a0b",
                  "aae9293510344ddd636364c2673e34e03e79e3eefa8dbaa70e326f7d",
                  "227116365af2ed943f1a8b5e6557bfaa34996f1578eec667a5e2b361c51e4ce7"),
              d(
                  "8a4b77c4f534f8b8cc6f269e5ebb7ba77fa63a476e50e05e66d7051c",
                  "d15422b2e8b60e500a82a8f4ceaa98b04e55a0171d1125f6c58f8758",
                  "0ada6c25d62db5e1e35d3df727635afa943b9e8a123ab83785e2281605b09ce2"),
              d(
                  "b00470cd193d67aac47c373602fccd4195aad3002c169b5570de1126",
                  "b3b539e9e7ed1b32fbf778bf2ebf0a6b9f980eac90ac86623d11881a",
                  "0ff0ce9b820376e51c03b27877cd08f8ba40318f1a9f85a3db0b60dd03f71a7a"),
              d(
                  "b260ffdb6eba541fcf18601923457307647dce807851b9d19da133ab",
                  "7c64eb868b4ef566391a321c85323f41d2b95480d7ce56ad2abcb022",
                  "7fb22abd39d550c9a022ec8104648a26240a9ff9c88b8b89a6e20d393c03098e"),
              d(
                  "ced1599fd821a39593e00592e5292bdc1437ae0f7af388ef5257344a",
                  "de7ca985023cf892f4de7f5f1d0a7181668884752d9ebb9e96c95059",
                  "c301b7fc4d1b57fb60841bcec5e3d2db89602e5285801e522fce3790987b1124"),
              d(
                  "dd2a7d71a05bed11db61555ba4c658cb1ce06c8024193d064f2a66ae",
                  "1e113c218899ee7807f4028071d0e108fc790dade9fd1a0d0b0701ee",
                  "faf2702aa4893c877c622ab22dfeaf1d0c8aab98b837fe2bf667314f0d043822"),
              d(
                  "f3b9e74f7d0f24d2314ea5dfbca94b65b2059d1ff94d97436b82d5b4",
                  "fd637b08cc379ef7b99c83b416458fcda8a01a606041779331008fb9",
                  "37f2ea7c843a688159ddc2c38a2f997ab465150164a9136dca69564714b73268")));

  /**
   * {@code securityParam = 432}, {@code networkId = Testnet(0)} — this repo's tracked {@code
   * config/preview/shelley-genesis.json} (the fallback bucket for any other magic, including a
   * {@code create-testnet-data} devnet — matching {@link
   * com.zw3rk.bean.consensus.runtime.EpochSchedule#networkName}'s existing fallback).
   */
  private static final Network PREVIEW =
      new Network(
          432,
          0,
          6,
          List.of(
              d(
                  "12b0f443d02861948a0fce9541916b014e8402984c7b83ad70a834ce",
                  "7c54a168c731f2f44ced620f3cca7c2bd90731cab223d5167aa994e6",
                  "62d546a35e1be66a2b06e29558ef33f4222f1c466adbb59b52d800964d4e60ec"),
              d(
                  "3df542796a64e399b60c74acfbdb5afa1e114532fa36b46d6368ef3a",
                  "c44bc2f3cc7e98c0f227aa399e4035c33c0d775a0985875fff488e20",
                  "4f9d334decadff6eba258b2df8ae1f02580a2628bce47ae7d957e1acd3f42a3c"),
              d(
                  "93fd5083ff20e7ab5570948831730073143bea5a5d5539852ed45889",
                  "82a02922f10105566b70366b07c758c8134fa91b3d8ae697dfa5e8e0",
                  "8a57e94a9b4c65ec575f35d41edb1df399fa30fdf10775389f5d1ef670ca3f9f"),
              d(
                  "a86cab3ea72eabb2e8aafbbf4abbd2ba5bdfd04eea26a39b126a78e4",
                  "10257f6d3bae913514bdc96c9170b3166bf6838cca95736b0e418426",
                  "1b54aad6b013145a0fc74bb5c2aa368ebaf3999e88637d78e09706d0cc29874a"),
              d(
                  "b799804a28885bd49c0e1b99d8b3b26de0fac17a5cf651ecf0c872f0",
                  "ebe606e22d932d51be2c1ce87e7d7e4c9a7d1f7df4a5535c29e23d22",
                  "b3fc06a1f8ee69ff23185d9af453503be8b15b2652e1f9fb7c3ded6797a2d6f9"),
              d(
                  "d125812d6ab973a2c152a0525b7fd32d36ff13555a427966a9cac9b1",
                  "e302198135fb5b00bfe0b9b5623426f7cf03179ab7ba75f945d5b79b",
                  "b45ca2ed95f92248fa0322ce1fc9f815a5a5aa2f21f1adc2c42c4dccfc7ba631"),
              d(
                  "ef27651990a26449a40767d5e06cdef1670a3f3ff4b951d385b51787",
                  "0e0b11e80d958732e587585d30978d683a061831d1b753878f549d05",
                  "b860ec844f6cd476c4fabb4aa1ca72d5c74d82f3835aed3c9515a35b6e048719")));

  /** The genesis constants for a network magic (Preprod=1, Mainnet=764824073, else Preview). */
  static Network forMagic(long networkMagic) {
    return networkMagic == 1 ? PREPROD : networkMagic == 764824073L ? MAINNET : PREVIEW;
  }
}
