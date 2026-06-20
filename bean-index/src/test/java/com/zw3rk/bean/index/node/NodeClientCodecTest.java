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
package com.zw3rk.bean.index.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.era.Era;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import org.junit.jupiter.api.Test;

/** N2C client codecs: LSQ query wrapping + the Conway GenTx envelope/txid (rules 4/8). */
final class NodeClientCodecTest {

  @Test
  void pparamsQueryIsBlockQueryIfCurrentConway() {
    CborReader r = new CborReader(MemorySegment.ofArray(LsqQueries.currentProtocolParameters()));
    assertEquals(2, r.readArrayHeader());
    assertEquals(0, r.readUInt()); // BlockQuery
    assertEquals(2, r.readArrayHeader());
    assertEquals(0, r.readUInt()); // QueryIfCurrent
    assertEquals(2, r.readArrayHeader());
    assertEquals(Era.CONWAY.telescopeIndex(), r.readUInt()); // era index
    assertEquals(1, r.readArrayHeader());
    assertEquals(3, r.readUInt()); // GetCurrentPParams (no argument)
  }

  @Test
  void stakeDistributionQueryUsesTag5() {
    CborReader r = new CborReader(MemorySegment.ofArray(LsqQueries.stakeDistribution()));
    r.readArrayHeader();
    r.readUInt();
    r.readArrayHeader();
    r.readUInt();
    r.readArrayHeader();
    assertEquals(Era.CONWAY.telescopeIndex(), r.readUInt());
    assertEquals(1, r.readArrayHeader());
    assertEquals(5, r.readUInt()); // GetStakeDistribution
  }

  @Test
  void delegationsAndRewardsCarriesCredentialSet() {
    byte[] credSet =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeBytes(new byte[28])
            .toByteArray();
    CborReader r = new CborReader(MemorySegment.ofArray(LsqQueries.delegationsAndRewards(credSet)));
    r.readArrayHeader();
    r.readUInt();
    r.readArrayHeader();
    r.readUInt();
    r.readArrayHeader();
    assertEquals(Era.CONWAY.telescopeIndex(), r.readUInt());
    assertEquals(2, r.readArrayHeader());
    assertEquals(10, r.readUInt()); // GetFilteredDelegationsAndRewardAccounts (one argument)
    byte[] arg = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    assertArrayEquals(credSet, arg, "credential set carried verbatim");
  }

  @Test
  void conwayGenTxWrapsAndComputesTxId() {
    // A minimal 4-element tx array [body, witness_set, is_valid, auxiliary_data].
    byte[] tx =
        new CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(new byte[] {(byte) 0xA0}) // body = {}
            .writeEncoded(new byte[] {(byte) 0xA0}) // witness set = {}
            .writeEncoded(new byte[] {(byte) 0xF5}) // is_valid = true
            .writeEncoded(new byte[] {(byte) 0xF6}) // auxiliary data = null
            .toByteArray();

    CborReader r = new CborReader(MemorySegment.ofArray(ConwayGenTx.wrap(tx)));
    assertEquals(2, r.readArrayHeader());
    assertEquals(6, r.readUInt()); // Conway HardFork era index
    assertEquals(24, r.readTag()); // CBOR-in-CBOR
    assertArrayEquals(tx, r.readByteString().toArray(ValueLayout.JAVA_BYTE), "inner tx preserved");

    // txid = Blake2b-256 of the body (the first element, {} here).
    assertArrayEquals(Blake2b.hash256(new byte[] {(byte) 0xA0}), ConwayGenTx.txId(tx));
  }
}
