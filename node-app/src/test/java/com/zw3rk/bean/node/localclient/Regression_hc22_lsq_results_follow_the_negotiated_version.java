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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import java.lang.foreign.MemorySegment;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * HC22: the negotiated {@code NodeToClientVersion} selects the {@code GetGenesisConfig} encoding.
 *
 * <p>Upstream ({@code ouroboros-consensus 0ce94ef21}): N2C V16..V20 map to {@code
 * ShelleyNodeToClientVersion8..12} and V21..V23 to {@code 13..15} ({@code
 * Cardano/Node.hs:448-458}); {@code genesisConfigEnDecoding} writes {@code LegacyShelleyGenesis}
 * below version 13 and {@code encodeShelleyGenesisNoExtraConfig} from 13 to 15 ({@code
 * Shelley/Ledger/Query.hs:1113-1125}). Both are 15 fields; the legacy one embeds the Shelley {@code
 * LegacyPParams}, 18 fields with {@code pvMajor} and {@code pvMinor} flat ({@code
 * Query/LegacyShelleyGenesis.hs:32-53}, {@code Query/LegacyPParams.hs:43-66}), the current one the
 * 17-field {@code PParams ShelleyEra} with {@code [major, minor]} nested. {@code
 * GetCurrentPParams}'s legacy form is the current form for Conway and Dijkstra ({@code
 * LegacyPParams.hs:371-381}), so it does not depend on the version.
 */
final class Regression_hc22_lsq_results_follow_the_negotiated_version {

  private static final byte[] GENESIS_CONFIG =
      HexFormat.ofDelimiter(" ").parseHex("82 00 82 00 82 06 81 0b");

  private static final String GENESIS =
      "{\"networkMagic\": 164, \"networkId\": \"Testnet\", \"epochLength\": 21600,"
          + " \"slotLength\": 1, \"activeSlotsCoeff\": 0.05, \"securityParam\": 108,"
          + " \"slotsPerKESPeriod\": 129600, \"maxKESEvolutions\": 62, \"updateQuorum\": 5,"
          + " \"maxLovelaceSupply\": 45000000000000000, \"systemStart\": \"2026-08-07T00:00:00Z\","
          + " \"protocolParams\": {\"minFeeA\": 44, \"minFeeB\": 155381,"
          + " \"maxBlockBodySize\": 65536, \"maxTxSize\": 16384, \"maxBlockHeaderSize\": 1100,"
          + " \"keyDeposit\": 2000000, \"poolDeposit\": 500000000, \"eMax\": 18, \"nOpt\": 150,"
          + " \"a0\": 0.3, \"rho\": 0.003, \"tau\": 0.2, \"decentralisationParam\": 1,"
          + " \"minUTxOValue\": 1000000, \"minPoolCost\": 340000000,"
          + " \"protocolVersion\": {\"major\": 7, \"minor\": 1}}, \"genDelegs\": {}}";

  /** Read past the envelope and the 11 leading genesis fields to {@code sgProtocolParams}. */
  private static CborReader atProtocolParams(byte[] reply) {
    CborReader r = new CborReader(MemorySegment.ofArray(reply));
    assertEquals(1, r.readArrayHeader());
    assertEquals(15, r.readArrayHeader());
    for (int i = 0; i < 11; i++) {
      r.skipValue();
    }
    return r;
  }

  private static void assertLegacy(byte[] reply, long major, long minor) {
    CborReader r = atProtocolParams(reply);
    assertEquals(18, r.readArrayHeader(), "LegacyPParams ShelleyEra has 18 fields");
    for (int i = 0; i < 14; i++) {
      r.skipValue();
    }
    assertEquals(major, r.readUInt(), "pvMajor, flat");
    assertEquals(minor, r.readUInt(), "pvMinor, flat");
  }

  private static void assertCurrent(byte[] reply, long major, long minor) {
    CborReader r = atProtocolParams(reply);
    assertEquals(17, r.readArrayHeader(), "PParams ShelleyEra has 17 fields");
    for (int i = 0; i < 14; i++) {
      r.skipValue();
    }
    assertEquals(2, r.readArrayHeader(), "protocolVersion nested");
    assertEquals(major, r.readUInt());
    assertEquals(minor, r.readUInt());
  }

  private static LocalStateQueryHandler table(int version) {
    return new LocalStateQueryDispatcher(2).forNodeToClientVersion(version);
  }

  private static LocalStateQueryHandler loaded(int version) {
    return new LocalStateQueryDispatcher(
            164L,
            NodeQueryState.GENESIS,
            () -> Era.CONWAY,
            null,
            null,
            null,
            null,
            ShelleyGenesis.parse(GENESIS))
        .forNodeToClientVersion(version);
  }

  /** (−) V16..V20 get the legacy genesis, from the table and from a loaded genesis. */
  @Test
  void minus_versionsBelow21GetTheLegacyGenesis() {
    for (int v = 16; v <= 20; v++) {
      assertLegacy(table(v).answer(GENESIS_CONFIG), 6, 0);
      assertLegacy(loaded(v).answer(GENESIS_CONFIG), 7, 1);
    }
  }

  /** (+) V21..V23 keep the current 17-field form. */
  @Test
  void plus_versions21To23GetTheCurrentGenesis() {
    for (int v = 21; v <= 23; v++) {
      assertCurrent(table(v).answer(GENESIS_CONFIG), 6, 0);
      assertCurrent(loaded(v).answer(GENESIS_CONFIG), 7, 1);
    }
  }

  /** (+) An unversioned dispatcher answers as the newest version, as before. */
  @Test
  void plus_unversionedAnswersAsTheNewest() {
    assertArrayEquals(
        new LocalStateQueryDispatcher(2).answer(GENESIS_CONFIG), table(23).answer(GENESIS_CONFIG));
  }

  /** (+) The version survives the per-session snapshot an Acquire takes. */
  @Test
  void plus_theVersionSurvivesTheSessionSnapshot() {
    LocalStateQueryHandler session = table(16).snapshotForSession();
    assertLegacy(session.answer(GENESIS_CONFIG), 6, 0);
    assertFalse(
        java.util.Arrays.equals(
            session.answer(GENESIS_CONFIG),
            table(21).snapshotForSession().answer(GENESIS_CONFIG)));
  }
}
