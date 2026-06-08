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

import static java.lang.foreign.ValueLayout.JAVA_BYTE;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Serving {@code GetUTxOByTxIn}/{@code GetUTxOByAddress} from a UTxO-HD {@code tables} file: build
 * a tiny two-entry table (the value bytes are real MemPack TxOuts captured from a Preview snapshot
 * — a tag-0 enterprise output and a tag-2 compact base-address output), then assert each query
 * returns the matching {@code { [txid, ix] => txOut }} map and re-encodes the output as {@link
 * MemPackTxOut}.
 */
final class SnapshotUtxoTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] TAG0 =
      HEX.parseHex("001d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf0200eedd01");
  private static final byte[] TAG2 =
      HEX.parseHex(
          "02015691d68ad87582fc89b9ac43fd0227cfa4108efb791b9987b290a9ba"
              + "85b06c5a4edd9c1b857a1b55106ee40191bb091025984a9d01000000f68597d600c99f00");

  private static byte[] txInKey(int fill, int ix) {
    byte[] key = new byte[34]; // 32-byte tx id + 2-byte big-endian index
    Arrays.fill(key, 0, 32, (byte) fill);
    key[32] = (byte) (ix >>> 8);
    key[33] = (byte) ix;
    return key;
  }

  /** A two-entry {@code tables} file: {@code array(1)} wrapping {key => MemPack TxOut}. */
  private static Path writeTables(Path dir) throws Exception {
    CborWriter w = new CborWriter().writeArrayHeader(1).writeMapHeader(2);
    w.writeBytes(txInKey(0xAA, 0)).writeBytes(TAG0); // entry A: tag-0 enterprise
    w.writeBytes(txInKey(0xBB, 1)).writeBytes(TAG2); // entry B: tag-2 base address
    Path tables = dir.resolve("tables");
    Files.write(tables, w.toByteArray());
    return tables;
  }

  @Test
  void byTxInReturnsOnlyTheRequestedInput(@TempDir Path dir) throws Exception {
    SnapshotUtxo utxo = new SnapshotUtxo(writeTables(dir), /* testnet */ 0);

    // Set TxIn = 258([ [txidAA, 0] ]) — request entry A only.
    byte[] query =
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(Arrays.copyOf(txInKey(0xAA, 0), 32))
            .writeUInt(0)
            .toByteArray();

    CborReader r = new CborReader(MemorySegment.ofArray(utxo.byTxIn(query)));
    assertEquals(1, r.readMapHeader(), "exactly the one requested input");
    assertEquals(2, r.readArrayHeader()); // TxIn = [txid, ix]
    byte[] txid = r.readByteString().toArray(JAVA_BYTE);
    assertArrayEquals(Arrays.copyOf(txInKey(0xAA, 0), 32), txid);
    assertEquals(0, r.readUInt());
    byte[] txOut = r.readRawItem().toArray(JAVA_BYTE);
    assertArrayEquals(MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), 0), txOut);
  }

  @Test
  void byAddressFiltersToThePayingOutput(@TempDir Path dir) throws Exception {
    SnapshotUtxo utxo = new SnapshotUtxo(writeTables(dir), 0);
    byte[] addr0 = Arrays.copyOfRange(TAG0, 2, 2 + 29); // entry A's enterprise address

    // Set Addr = 258([ addr0 ]).
    byte[] query =
        new CborWriter().writeTag(258).writeArrayHeader(1).writeBytes(addr0).toByteArray();

    CborReader r = new CborReader(MemorySegment.ofArray(utxo.byAddress(query)));
    assertEquals(1, r.readMapHeader(), "only the output paying addr0");
    assertEquals(2, r.readArrayHeader());
    assertArrayEquals(Arrays.copyOf(txInKey(0xAA, 0), 32), r.readByteString().toArray(JAVA_BYTE));
    assertEquals(0, r.readUInt());
    byte[] txOut = r.readRawItem().toArray(JAVA_BYTE);
    assertArrayEquals(MemPackTxOut.toConwayTxOut(MemorySegment.ofArray(TAG0), 0), txOut);
  }

  @Test
  void unknownTxInYieldsEmptyMap(@TempDir Path dir) throws Exception {
    SnapshotUtxo utxo = new SnapshotUtxo(writeTables(dir), 0);
    byte[] query =
        new CborWriter()
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(new byte[32]) // a tx id not in the table
            .writeUInt(7)
            .toByteArray();
    CborReader r = new CborReader(MemorySegment.ofArray(utxo.byTxIn(query)));
    assertEquals(0, r.readMapHeader(), "no matches → empty UTxO map");
  }
}
