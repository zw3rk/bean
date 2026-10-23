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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.node.localclient.NodeQueryState;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import org.junit.jupiter.api.Test;

/**
 * N2C14-1: {@code GetGenesisConfig} must answer the loaded {@code shelley-genesis.json}'s constants
 * — not the hardcoded Preview {@code GenesisConfigConstants} table — when the dispatcher is built
 * with a custom {@link ShelleyGenesis}. Every value below differs from the table so the test fails
 * if the table path is used.
 */
final class Regression_n2c14_1_genesis_config_uses_loaded_shelley_genesis {

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  private static final String CUSTOM_GENESIS =
      "{"
          + "\"networkMagic\": 164,"
          + "\"networkId\": \"Testnet\","
          + "\"epochLength\": 21600,"
          + "\"slotLength\": 2,"
          + "\"activeSlotsCoeff\": 0.1,"
          + "\"securityParam\": 108,"
          + "\"slotsPerKESPeriod\": 100,"
          + "\"maxKESEvolutions\": 10,"
          + "\"updateQuorum\": 3,"
          + "\"maxLovelaceSupply\": 12345,"
          + "\"systemStart\": \"2026-08-07T00:00:00Z\","
          + "\"protocolParams\": {"
          + "\"minFeeA\": 45,"
          + "\"minFeeB\": 155382,"
          + "\"maxBlockBodySize\": 65537,"
          + "\"maxTxSize\": 16385,"
          + "\"maxBlockHeaderSize\": 1101,"
          + "\"keyDeposit\": 2000001,"
          + "\"poolDeposit\": 500000001,"
          + "\"eMax\": 19,"
          + "\"nOpt\": 151,"
          + "\"a0\": {\"numerator\": 1, \"denominator\": 4},"
          + "\"rho\": 0.004,"
          + "\"tau\": 0.21,"
          + "\"decentralisationParam\": 0.9,"
          + "\"minUTxOValue\": 1000001,"
          + "\"minPoolCost\": 340000001,"
          + "\"protocolVersion\": {\"major\": 10, \"minor\": 0}"
          + "},"
          + "\"genDelegs\": {\""
          + "aa".repeat(28)
          + "\": {\"delegate\": \""
          + "bb".repeat(28)
          + "\", \"vrf\": \""
          + "cc".repeat(32)
          + "\"}}"
          + "}";

  private static LocalStateQueryDispatcher customDispatcher() {
    ShelleyGenesis genesis = ShelleyGenesis.parse(CUSTOM_GENESIS);
    return new LocalStateQueryDispatcher(
        164L, NodeQueryState.GENESIS, () -> Era.CONWAY, null, null, null, null, genesis);
  }

  // ----- (-) the loaded genesis's constants are served, not the table's -----

  @Test
  void genesisConfigServesTheLoadedShelleyGenesis() {
    byte[] out = customDispatcher().answer(hex("82 00 82 00 82 06 81 0b"));
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(1, r.readArrayHeader()); // current-era success envelope [1, ...]
    assertEquals(15, r.readArrayHeader()); // CompactGenesis's 15 fields

    assertEquals(3, r.readArrayHeader()); // systemStart [year, dayOfYear, ps]
    assertEquals(2026, r.readUInt());
    assertEquals(219, r.readUInt(), "2026-08-07 is the 219th day");
    assertEquals(0, r.readUInt(), "midnight UTC has no sub-day picoseconds");

    assertEquals(164L, r.readUInt()); // sgNetworkMagic from the file
    assertEquals(0, r.readUInt(), "Testnet networkId");
    assertEquals(30, r.readTag()); // activeSlotsCoeff 1/10, tag 30 [num, den]
    assertEquals(2, r.readArrayHeader());
    assertEquals(1, r.readUInt());
    assertEquals(10, r.readUInt());
    assertEquals(108, r.readUInt()); // securityParam
    assertEquals(21_600, r.readUInt()); // epochLength
    assertEquals(100, r.readUInt()); // slotsPerKESPeriod
    assertEquals(10, r.readUInt()); // maxKESEvolutions
    assertEquals(2_000_000, r.readUInt()); // slotLength, microseconds
    assertEquals(3, r.readUInt()); // updateQuorum
    assertEquals(12_345, r.readUInt()); // maxLovelaceSupply

    assertEquals(17, r.readArrayHeader()); // sgProtocolParams
    assertEquals(45, r.readUInt()); // minFeeA
    assertEquals(155_382, r.readUInt()); // minFeeB
    assertEquals(65_537, r.readUInt()); // maxBBSize
    assertEquals(16_385, r.readUInt()); // maxTxSize
    assertEquals(1_101, r.readUInt()); // maxBHSize
    assertEquals(2_000_001, r.readUInt()); // keyDeposit
    assertEquals(500_000_001, r.readUInt()); // poolDeposit
    assertEquals(19, r.readUInt()); // eMax
    assertEquals(151, r.readUInt()); // nOpt
    assertEquals(30, r.readTag()); // a0 = 1/4
    assertEquals(2, r.readArrayHeader());
    assertEquals(1, r.readUInt());
    assertEquals(4, r.readUInt());
    assertEquals(30, r.readTag()); // rho = 0.004 = 1/250 reduced
    assertEquals(2, r.readArrayHeader());
    assertEquals(1, r.readUInt());
    assertEquals(250, r.readUInt());
    assertEquals(30, r.readTag()); // tau = 0.21 = 21/100
    assertEquals(2, r.readArrayHeader());
    assertEquals(21, r.readUInt());
    assertEquals(100, r.readUInt());
    assertEquals(30, r.readTag()); // d = 0.9 = 9/10
    assertEquals(2, r.readArrayHeader());
    assertEquals(9, r.readUInt());
    assertEquals(10, r.readUInt());
    assertEquals(1, r.readArrayHeader()); // extraEntropy = NeutralNonce
    assertEquals(0, r.readUInt());
    assertEquals(2, r.readArrayHeader()); // protocolVersion [major, minor]
    assertEquals(10, r.readUInt());
    assertEquals(0, r.readUInt());
    assertEquals(1_000_001, r.readUInt()); // minUTxOValue
    assertEquals(340_000_001, r.readUInt()); // minPoolCost

    assertEquals(1, r.readMapHeader(), "the file's single federated delegate");
    assertArrayEquals(hex("aa".repeat(28)), r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    assertEquals(2, r.readArrayHeader());
    assertArrayEquals(hex("bb".repeat(28)), r.readByteString().toArray(ValueLayout.JAVA_BYTE));
    assertArrayEquals(hex("cc".repeat(32)), r.readByteString().toArray(ValueLayout.JAVA_BYTE));

    assertEquals(0, r.readMapHeader()); // initialFunds = {}
    assertEquals(2, r.readArrayHeader()); // staking = [pools, stake]
    assertEquals(0, r.readMapHeader());
    assertEquals(0, r.readMapHeader());
  }

  // ----- (+) without a loaded genesis the table encoding is untouched -----

  @Test
  void nullGenesisKeepsTheTableEncoding() {
    LocalStateQueryDispatcher mainnet = new LocalStateQueryDispatcher(764_824_073L);
    byte[] out = mainnet.answer(hex("82 00 82 00 82 06 81 0b"));
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(1, r.readArrayHeader());
    assertEquals(15, r.readArrayHeader());
    // systemStart: mainnet's real Byron genesis instant (registers the table path ran).
    assertArrayEquals(
        hex("83 19 07 e1 19 01 0a 1b 01 16 25 3f ec 1c 30 00"),
        r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    assertEquals(764_824_073L, r.readUInt());
    assertEquals(1, r.readUInt());
    assertEquals(2, r.readArrayHeader()); // 1/20, legacy no-tag rational
    assertEquals(1, r.readUInt());
    assertEquals(20, r.readUInt());
    assertEquals(2160, r.readUInt());
    assertEquals(432_000, r.readUInt());
    assertEquals(129_600, r.readUInt());
    assertEquals(62, r.readUInt());
    assertEquals(1_000_000, r.readUInt());
    assertEquals(5, r.readUInt());
    assertEquals(45_000_000_000_000_000L, r.readUInt());
  }
}
