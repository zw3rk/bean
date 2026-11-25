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
package com.zw3rk.bean.node.localclient.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.node.localclient.NodeQueryState;
import org.junit.jupiter.api.Test;

/**
 * N2C38-1: cardano-cli query kes-period-info against mainnet. The command's QueryGenesisParameters
 * step decodes the GetGenesisConfig reply (Shelley block query 11 in a QueryIfCurrent Conway
 * wrapper) with the upstream 15-field codec; a file-loaded reply that prefixes sgActiveSlotsCoeff
 * with CBOR tag 30 fails the live decoder with DeserialiseFailure 26 "expected list len or
 * indef" (the 0xd8 tag byte sits at reply index 24 on mainnet: 81 8f envelope, 16-byte
 * [year, dayOfYear, picoseconds] systemStart, 5-byte magic, 1-byte network id; the cardano-cli
 * offset counts the 2-byte message envelope).
 *
 * <p>Upstream pins the bare pair at every NodeToClient version bean negotiates (V16..V23 map to
 * Shelley V8..V15): activeSlotsCoeffEncCBOR pins the generic version-gated ratio codec below the
 * tag-30 threshold (cardano-ledger Shelley/Genesis.hs, shelleyProtVer is natVersion 2), served
 * through encodeShelleyGenesisNoExtraConfig at Shelley V13..V15 and the 15-field
 * LegacyShelleyGenesis below V13 (ouroboros-consensus Shelley/Ledger/Query.hs
 * genesisConfigEnDecoding, Query/LegacyShelleyGenesis.hs). The tag-30 writer is for the
 * BoundedRatio pparams fields only. The genesis below carries mainnet's real constants (magic
 * 764824073, 7 federated delegates, slotLength 1s, coeff 1/20), so a short-decimal (0.2 encodes
 * as [1, 5], reduced like Haskell's Rational), multi-byte or sorted-map regression fails here
 * first.
 */
final class Regression_n2c38_1_kes_period_info_mainnet_genesis_config {

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private static final String MAINNET_GENESIS = "{\"networkMagic\":764824073,\"networkId\":\"Mainnet\",\"epochLength\":432000,\"slotLength\":1,\"activeSlotsCoeff\":0.05,\"securityParam\":2160,\"slotsPerKESPeriod\":129600,\"maxKESEvolutions\":62,\"updateQuorum\":5,\"maxLovelaceSupply\":45000000000000000,\"systemStart\":\"2017-09-23T21:44:51Z\",\"protocolParams\":{\"minFeeA\":44,\"minFeeB\":155381,\"maxBlockBodySize\":65536,\"maxTxSize\":16384,\"maxBlockHeaderSize\":1100,\"keyDeposit\":2000000,\"poolDeposit\":500000000,\"eMax\":18,\"nOpt\":150,\"a0\":0.3,\"rho\":0.003,\"tau\":0.2,\"decentralisationParam\":1,\"minUTxOValue\":1000000,\"minPoolCost\":340000000,\"protocolVersion\":{\"major\":2,\"minor\":0}},\"genDelegs\":{\"ad5463153dc3d24b9ff133e46136028bdc1edbb897f5a7cf1b37950c\":{\"delegate\":\"d9e5c76ad5ee778960804094a389f0b546b5c2b140a62f8ec43ea54d\",\"vrf\":\"64fa87e8b29a5b7bfbd6795677e3e878c505bc4a3649485d366b50abadec92d7\"},\"b9547b8a57656539a8d9bc42c008e38d9c8bd9c8adbb1e73ad529497\":{\"delegate\":\"855d6fc1e54274e331e34478eeac8d060b0b90c1f9e8a2b01167c048\",\"vrf\":\"66d5167a1f426bd1adcc8bbf4b88c280d38c148d135cb41e3f5a39f948ad7fcc\"},\"60baee25cbc90047e83fd01e1e57dc0b06d3d0cb150d0ab40bbfead1\":{\"delegate\":\"7f72a1826ae3b279782ab2bc582d0d2958de65bd86b2c4f82d8ba956\",\"vrf\":\"c0546d9aa5740afd569d3c2d9c412595cd60822bb6d9a4e8ce6c43d12bd0f674\"},\"f7b341c14cd58fca4195a9b278cce1ef402dc0e06deb77e543cd1757\":{\"delegate\":\"69ae12f9e45c0c9122356c8e624b1fbbed6c22a2e3b4358cf0cb5011\",\"vrf\":\"6394a632af51a32768a6f12dac3485d9c0712d0b54e3f389f355385762a478f2\"},\"162f94554ac8c225383a2248c245659eda870eaa82d0ef25fc7dcd82\":{\"delegate\":\"4485708022839a7b9b8b639a939c85ec0ed6999b5b6dc651b03c43f6\",\"vrf\":\"aba81e764b71006c515986bf7b37a72fbb5554f78e6775f08e384dbd572a4b32\"},\"2075a095b3c844a29c24317a94a643ab8e22d54a3a3a72a420260af6\":{\"delegate\":\"6535db26347283990a252313a7903a45e3526ec25ddba381c071b25b\",\"vrf\":\"fcaca997b8105bd860876348fc2c6e68b13607f9bbd23515cd2193b555d267af\"},\"268cfc0b89e910ead22e0ade91493d8212f53f3e2164b2e4bef0819b\":{\"delegate\":\"1d4f2e1fda43070d71bb22a5522f86943c7c18aeb4fa47a362c27e23\",\"vrf\":\"63ef48bc5355f3e7973100c371d6a095251c80ceb40559f4750aa7014a6fb6db\"}}}";

  private static LocalStateQueryHandler mainnetDispatcher(int nodeToClientVersion) {
    ShelleyGenesis genesis = ShelleyGenesis.parse(MAINNET_GENESIS);
    LocalStateQueryDispatcher d =
        new LocalStateQueryDispatcher(
            764824073L, NodeQueryState.GENESIS, () -> Era.CONWAY, null, null, null, null, genesis);
    if (nodeToClientVersion == 23) {
      return d;
    }
    return d.forNodeToClientVersion(nodeToClientVersion);
  }

  @Test
  void mainnetGenesisConfigCurrentVersionByteExact() {
    // N2C V21..V23 (Shelley V13..V15): the 15-field no-extra-config shape — bare coeff, tag-30
    // pparams rationals, paired protocol version. Index 24 is the bare pair's 0x82; a tag-30
    // 0xd8 there is what cardano-cli 10.15.1 rejects with DeserialiseFailure 26.
    byte[] out = mainnetDispatcher(23).answer(hex("82 00 82 00 82 06 81 0b"));
    assertEquals(0x82, out[24] & 0xff, "sgActiveSlotsCoeff is a bare [num, den] pair, no tag 30");
    String expected =
        "81 8f 83 19 07 e1 19 01 0a 1b 01 16 25 3f ec 1c 30 00 1a 2d 96 4a 09 01" +
        "82 01 14 19 08 70 1a 00 06 97 80 1a 00 01 fa 40 18 3e 1a 00 0f 42 40 05" +
        "1b 00 9f df 42 f6 e4 80 00 91 18 2c 1a 00 02 5e f5 1a 00 01 00 00 19 40" +
        "00 19 04 4c 1a 00 1e 84 80 1a 1d cd 65 00 12 18 96 d8 1e 82 03 0a d8 1e" +
        "82 03 19 03 e8 d8 1e 82 01 05 d8 1e 82 01 01 81 00 82 02 00 1a 00 0f 42" +
        "40 1a 14 43 fd 00 a7 58 1c 16 2f 94 55 4a c8 c2 25 38 3a 22 48 c2 45 65" +
        "9e da 87 0e aa 82 d0 ef 25 fc 7d cd 82 82 58 1c 44 85 70 80 22 83 9a 7b" +
        "9b 8b 63 9a 93 9c 85 ec 0e d6 99 9b 5b 6d c6 51 b0 3c 43 f6 58 20 ab a8" +
        "1e 76 4b 71 00 6c 51 59 86 bf 7b 37 a7 2f bb 55 54 f7 8e 67 75 f0 8e 38" +
        "4d bd 57 2a 4b 32 58 1c 20 75 a0 95 b3 c8 44 a2 9c 24 31 7a 94 a6 43 ab" +
        "8e 22 d5 4a 3a 3a 72 a4 20 26 0a f6 82 58 1c 65 35 db 26 34 72 83 99 0a" +
        "25 23 13 a7 90 3a 45 e3 52 6e c2 5d db a3 81 c0 71 b2 5b 58 20 fc ac a9" +
        "97 b8 10 5b d8 60 87 63 48 fc 2c 6e 68 b1 36 07 f9 bb d2 35 15 cd 21 93" +
        "b5 55 d2 67 af 58 1c 26 8c fc 0b 89 e9 10 ea d2 2e 0a de 91 49 3d 82 12" +
        "f5 3f 3e 21 64 b2 e4 be f0 81 9b 82 58 1c 1d 4f 2e 1f da 43 07 0d 71 bb" +
        "22 a5 52 2f 86 94 3c 7c 18 ae b4 fa 47 a3 62 c2 7e 23 58 20 63 ef 48 bc" +
        "53 55 f3 e7 97 31 00 c3 71 d6 a0 95 25 1c 80 ce b4 05 59 f4 75 0a a7 01" +
        "4a 6f b6 db 58 1c 60 ba ee 25 cb c9 00 47 e8 3f d0 1e 1e 57 dc 0b 06 d3" +
        "d0 cb 15 0d 0a b4 0b bf ea d1 82 58 1c 7f 72 a1 82 6a e3 b2 79 78 2a b2" +
        "bc 58 2d 0d 29 58 de 65 bd 86 b2 c4 f8 2d 8b a9 56 58 20 c0 54 6d 9a a5" +
        "74 0a fd 56 9d 3c 2d 9c 41 25 95 cd 60 82 2b b6 d9 a4 e8 ce 6c 43 d1 2b" +
        "d0 f6 74 58 1c ad 54 63 15 3d c3 d2 4b 9f f1 33 e4 61 36 02 8b dc 1e db" +
        "b8 97 f5 a7 cf 1b 37 95 0c 82 58 1c d9 e5 c7 6a d5 ee 77 89 60 80 40 94" +
        "a3 89 f0 b5 46 b5 c2 b1 40 a6 2f 8e c4 3e a5 4d 58 20 64 fa 87 e8 b2 9a" +
        "5b 7b fb d6 79 56 77 e3 e8 78 c5 05 bc 4a 36 49 48 5d 36 6b 50 ab ad ec" +
        "92 d7 58 1c b9 54 7b 8a 57 65 65 39 a8 d9 bc 42 c0 08 e3 8d 9c 8b d9 c8" +
        "ad bb 1e 73 ad 52 94 97 82 58 1c 85 5d 6f c1 e5 42 74 e3 31 e3 44 78 ee" +
        "ac 8d 06 0b 0b 90 c1 f9 e8 a2 b0 11 67 c0 48 58 20 66 d5 16 7a 1f 42 6b" +
        "d1 ad cc 8b bf 4b 88 c2 80 d3 8c 14 8d 13 5c b4 1e 3f 5a 39 f9 48 ad 7f" +
        "cc 58 1c f7 b3 41 c1 4c d5 8f ca 41 95 a9 b2 78 cc e1 ef 40 2d c0 e0 6d" +
        "eb 77 e5 43 cd 17 57 82 58 1c 69 ae 12 f9 e4 5c 0c 91 22 35 6c 8e 62 4b" +
        "1f bb ed 6c 22 a2 e3 b4 35 8c f0 cb 50 11 58 20 63 94 a6 32 af 51 a3 27" +
        "68 a6 f1 2d ac 34 85 d9 c0 71 2d 0b 54 e3 f3 89 f3 55 38 57 62 a4 78 f2" +
        "a0 82 a0 a0";
    assertArrayEquals(hex(expected), out);
  }

  @Test
  void mainnetGenesisConfigLegacyVersionByteExact() {
    // N2C V16..V20 (Shelley V8..V12): the 15-field legacy shape — same bare coeff, 18-field
    // pparams with the flat protocol major/minor.
    byte[] out = mainnetDispatcher(16).answer(hex("82 00 82 00 82 06 81 0b"));
    assertEquals(0x82, out[24] & 0xff, "sgActiveSlotsCoeff is a bare [num, den] pair, no tag 30");
    String expected =
        "81 8f 83 19 07 e1 19 01 0a 1b 01 16 25 3f ec 1c 30 00 1a 2d 96 4a 09 01" +
        "82 01 14 19 08 70 1a 00 06 97 80 1a 00 01 fa 40 18 3e 1a 00 0f 42 40 05" +
        "1b 00 9f df 42 f6 e4 80 00 92 18 2c 1a 00 02 5e f5 1a 00 01 00 00 19 40" +
        "00 19 04 4c 1a 00 1e 84 80 1a 1d cd 65 00 12 18 96 d8 1e 82 03 0a d8 1e" +
        "82 03 19 03 e8 d8 1e 82 01 05 d8 1e 82 01 01 81 00 02 00 1a 00 0f 42 40" +
        "1a 14 43 fd 00 a7 58 1c 16 2f 94 55 4a c8 c2 25 38 3a 22 48 c2 45 65 9e" +
        "da 87 0e aa 82 d0 ef 25 fc 7d cd 82 82 58 1c 44 85 70 80 22 83 9a 7b 9b" +
        "8b 63 9a 93 9c 85 ec 0e d6 99 9b 5b 6d c6 51 b0 3c 43 f6 58 20 ab a8 1e" +
        "76 4b 71 00 6c 51 59 86 bf 7b 37 a7 2f bb 55 54 f7 8e 67 75 f0 8e 38 4d" +
        "bd 57 2a 4b 32 58 1c 20 75 a0 95 b3 c8 44 a2 9c 24 31 7a 94 a6 43 ab 8e" +
        "22 d5 4a 3a 3a 72 a4 20 26 0a f6 82 58 1c 65 35 db 26 34 72 83 99 0a 25" +
        "23 13 a7 90 3a 45 e3 52 6e c2 5d db a3 81 c0 71 b2 5b 58 20 fc ac a9 97" +
        "b8 10 5b d8 60 87 63 48 fc 2c 6e 68 b1 36 07 f9 bb d2 35 15 cd 21 93 b5" +
        "55 d2 67 af 58 1c 26 8c fc 0b 89 e9 10 ea d2 2e 0a de 91 49 3d 82 12 f5" +
        "3f 3e 21 64 b2 e4 be f0 81 9b 82 58 1c 1d 4f 2e 1f da 43 07 0d 71 bb 22" +
        "a5 52 2f 86 94 3c 7c 18 ae b4 fa 47 a3 62 c2 7e 23 58 20 63 ef 48 bc 53" +
        "55 f3 e7 97 31 00 c3 71 d6 a0 95 25 1c 80 ce b4 05 59 f4 75 0a a7 01 4a" +
        "6f b6 db 58 1c 60 ba ee 25 cb c9 00 47 e8 3f d0 1e 1e 57 dc 0b 06 d3 d0" +
        "cb 15 0d 0a b4 0b bf ea d1 82 58 1c 7f 72 a1 82 6a e3 b2 79 78 2a b2 bc" +
        "58 2d 0d 29 58 de 65 bd 86 b2 c4 f8 2d 8b a9 56 58 20 c0 54 6d 9a a5 74" +
        "0a fd 56 9d 3c 2d 9c 41 25 95 cd 60 82 2b b6 d9 a4 e8 ce 6c 43 d1 2b d0" +
        "f6 74 58 1c ad 54 63 15 3d c3 d2 4b 9f f1 33 e4 61 36 02 8b dc 1e db b8" +
        "97 f5 a7 cf 1b 37 95 0c 82 58 1c d9 e5 c7 6a d5 ee 77 89 60 80 40 94 a3" +
        "89 f0 b5 46 b5 c2 b1 40 a6 2f 8e c4 3e a5 4d 58 20 64 fa 87 e8 b2 9a 5b" +
        "7b fb d6 79 56 77 e3 e8 78 c5 05 bc 4a 36 49 48 5d 36 6b 50 ab ad ec 92" +
        "d7 58 1c b9 54 7b 8a 57 65 65 39 a8 d9 bc 42 c0 08 e3 8d 9c 8b d9 c8 ad" +
        "bb 1e 73 ad 52 94 97 82 58 1c 85 5d 6f c1 e5 42 74 e3 31 e3 44 78 ee ac" +
        "8d 06 0b 0b 90 c1 f9 e8 a2 b0 11 67 c0 48 58 20 66 d5 16 7a 1f 42 6b d1" +
        "ad cc 8b bf 4b 88 c2 80 d3 8c 14 8d 13 5c b4 1e 3f 5a 39 f9 48 ad 7f cc" +
        "58 1c f7 b3 41 c1 4c d5 8f ca 41 95 a9 b2 78 cc e1 ef 40 2d c0 e0 6d eb" +
        "77 e5 43 cd 17 57 82 58 1c 69 ae 12 f9 e4 5c 0c 91 22 35 6c 8e 62 4b 1f" +
        "bb ed 6c 22 a2 e3 b4 35 8c f0 cb 50 11 58 20 63 94 a6 32 af 51 a3 27 68" +
        "a6 f1 2d ac 34 85 d9 c0 71 2d 0b 54 e3 f3 89 f3 55 38 57 62 a4 78 f2 a0" +
        "82 a0 a0";
    assertArrayEquals(hex(expected), out);
  }
}
