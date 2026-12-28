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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.storage.RawUtxoStore;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The live r-at crash: a snapshot-encoding-v3 {@code tables} (cardano-node 12.0.0) carries the
 * sequential {@code packMultiAssetM} CompactValue rep, which the legacy flat-rep reader refused
 * ("asset count 64 does not fit its 1-byte rep"). The bootstrap must select the v3 layout from the
 * sibling {@code state} version header — or from the explicit overload — using the verbatim first
 * two entries of Preview {@code 131742700/tables}.
 */
class RawUtxoBootstrapV3Test {

  private static final HexFormat HEX = HexFormat.of();

  private static final String ENTRY0_KEY =
      "00000c339a7d28e08060a69e3d9adf16846382f59a4d321f8b9580ffdb597c0b0001";
  private static final String ENTRY0 =
      "041d70bbaf8ca900440d2bf53afe3697d041392cb3cac4bc509ada17b8f8da01d8b1604001e3865ada8b457dcf10524e600158d6a1a15a8f3d51c117f4fbbf6b810180016cfb0d04d2c8cd2e094e06e1416d9516de43f2f297d7c2070a19077466772066225820cc54e3d1fa5cccde13ea321d7170d8f1a4c7946d2ee8389a542d1d673e714280";
  private static final String ENTRY1_KEY =
      "00001773cd4fd5947bdf73a7f3aa92b7988917bbd9b31570cac861620dbc7a670000";
  private static final String ENTRY1 =
      "041d704ab17afc9a19a4f06b6fe229f9501e727d3968bff03acb1a8f86acf501f5cb2a27017c833f1eb9b70c2e700d028e0ee28d421edad2af4222061be525382d01125904852e555344438144d8799fd8799f581c7c833f1eb9b70c2e700d028e0ee28d421edad2af4222061be525382d4455534443ffd8799f4040ffd8799f581c7c833f1eb9b70c2e700d028e0ee28d421edad2af4222061be525382d514144415f555344435f4944454e54495459ff1903e31b0011460f3a1407cd1b002386f26fc10000581cbfd59e8bb9d6448f58f46c34379ad913989ecfd6413d3da40d016d72d8799f581c473cae93b0651c74e06e5506cf55f1821514c6bbfc7e42556e2bae31ff1a2e8504591a002f131bff";

  private static Path writeTables(Path dir) throws Exception {
    CborWriter w = new CborWriter().writeArrayHeader(1).writeMapHeader(2);
    w.writeBytes(HEX.parseHex(ENTRY0_KEY)).writeBytes(HEX.parseHex(ENTRY0));
    w.writeBytes(HEX.parseHex(ENTRY1_KEY)).writeBytes(HEX.parseHex(ENTRY1));
    Path tables = dir.resolve("tables");
    Files.write(tables, w.toByteArray());
    return tables;
  }

  private static void writeStateVersion(Path dir, long version) throws Exception {
    // Only the version prefix is probed: [version, payload...].
    Files.write(dir.resolve("state"), new CborWriter().writeArrayHeader(2).writeUInt(version).writeUInt(0).toByteArray());
  }

  private static void assertUsdc(byte[] conwayTxOut) {
    var entry = ConwayTx.decodeTxOutEntry(conwayTxOut);
    assertEquals(1_926_570, entry.coin());
    assertEquals(
        BigInteger.valueOf(780_469_337),
        entry
            .assets()
            .quantities()
            .get(
                new AssetId(
                    HEX.parseHex("7c833f1eb9b70c2e700d028e0ee28d421edad2af4222061be525382d"),
                    "USDC".getBytes(StandardCharsets.US_ASCII))));
  }

  @Test
  void siblingStateV3SelectsTheSequentialRep(@TempDir Path tmp) throws Exception {
    Path tables = writeTables(tmp);
    writeStateVersion(tmp, 3);
    byte[] entry1TxId = HEX.parseHex(ENTRY1_KEY.substring(0, 64));
    try (RawUtxoStore store = RawUtxoBootstrap.fromTables(tables, 0, tmp.resolve("utxo"))) {
      assertEquals(2, store.size());
      assertUsdc(store.get(entry1TxId, 0).orElseThrow());
    }
  }

  @Test
  void explicitV3OverloadWorksWithoutSiblingState(@TempDir Path tmp) throws Exception {
    Path tables = writeTables(tmp);
    byte[] entry1TxId = HEX.parseHex(ENTRY1_KEY.substring(0, 64));
    try (RawUtxoStore store = RawUtxoBootstrap.fromTables(tables, 0, tmp.resolve("utxo"), true)) {
      assertUsdc(store.get(entry1TxId, 0).orElseThrow());
    }
  }

  @Test
  void legacyDefaultRefusesV3Bytes(@TempDir Path tmp) throws Exception {
    Path tables = writeTables(tmp);
    writeStateVersion(tmp, 2);
    assertThrows(
        IllegalStateException.class,
        () -> RawUtxoBootstrap.fromTables(tables, 0, tmp.resolve("utxo")));
    assertThrows(
        IllegalStateException.class,
        () -> RawUtxoBootstrap.fromTables(tables, 0, tmp.resolve("utxo2"), false));
  }
}
