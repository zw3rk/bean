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
package com.zw3rk.bean.sentry.validator;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.api.LedgerSnapshotReader;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.zip.CRC32;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Proves the supported snapshot cursor fully replaces the deleted sentry snapshot scanner. */
final class LiveLedgerSnapshotBootstrapTest {

  private static final byte[] PPARAMS =
      new CborWriter().writeArrayHeader(2).writeUInt(44).writeUInt(155_381).toByteArray();
  private static final String ENTERPRISE =
      "1d60986cdecfc4f555a8605d621505a4a82c25c574f59fd0b79e2acdaf";
  private static final byte[] TAG0 = HexFormat.of().parseHex("00" + ENTERPRISE + "0200eedd01");

  @Test
  void originSnapshotBootstrapsAnEmptyOriginStore(@TempDir Path dir) throws Exception {
    Path snapshot =
        writeSnapshot(dir.resolve("snapshot"), stateOrigin(PPARAMS), table(false, List.of()), true);

    try (LiveLedgerState state =
        LiveLedgerState.bootstrap(
            snapshot, 0, dir.resolve("store"), ValidatorTestState.chainIdentity())) {
      assertTrue(state.tip().isEmpty());
      assertTrue(state.basePoint().isEmpty());
      assertTrue(state.settledTip().isEmpty());
      assertArrayEquals(PPARAMS, state.protocolParamsSnapshot().cbor());
    }
  }

  @Test
  void definiteSnapshotStreamsExactOutputsIntoRollbackStore(@TempDir Path dir) throws Exception {
    assertSnapshotOutputBootstraps(dir, false, true);
  }

  @Test
  void indefiniteSnapshotCountsThenStreamsExactOutputsIntoRollbackStore(@TempDir Path dir)
      throws Exception {
    assertSnapshotOutputBootstraps(dir, true, false);
  }

  private static void assertSnapshotOutputBootstraps(
      Path dir, boolean indefinite, boolean nestedTable) throws Exception {
    byte[] pointHash = filled(0x22, 32);
    Path snapshot =
        writeSnapshot(
            dir.resolve("snapshot"),
            stateAt(42, pointHash, 7, PPARAMS),
            table(indefinite, List.of(TAG0)),
            nestedTable);
    byte[] expected;
    try (LedgerSnapshotReader reader =
            LedgerSnapshotReader.open(snapshot, 0, LedgerSnapshotReader.Limits.defaults());
        LedgerSnapshotReader.OutputCursor cursor = reader.openOutputs()) {
      expected = cursor.next().canonicalTxOutCbor();
    }

    try (LiveLedgerState state =
        LiveLedgerState.bootstrap(
            snapshot, 0, dir.resolve("store"), ValidatorTestState.chainIdentity())) {
      assertEquals(new LedgerStatePoint(42, pointHash), state.tip().orElseThrow());
      assertEquals(state.tip(), state.basePoint());
      assertEquals(state.tip(), state.settledTip());
      assertArrayEquals(expected, state.resolve(filled(1, 32), 0).orElseThrow());
      assertArrayEquals(PPARAMS, state.protocolParamsSnapshot().cbor());
    }
  }

  private static Path writeSnapshot(Path root, byte[] state, byte[] table, boolean nestedTable)
      throws IOException {
    Files.createDirectories(root);
    Files.write(root.resolve("state"), state);
    Files.writeString(
        root.resolve("meta"),
        "{\"backend\":\"utxohd-mem\",\"checksum\":" + crc32(state) + ",\"tablesCodecVersion\":1}");
    if (nestedTable) {
      Files.createDirectories(root.resolve("tables"));
      Files.write(root.resolve("tables/tvar"), table);
    } else {
      Files.write(root.resolve("tables"), table);
    }
    return root;
  }

  private static byte[] table(boolean indefinite, List<byte[]> values) {
    CborWriter writer = new CborWriter().writeArrayHeader(1);
    if (indefinite) {
      writer.beginIndefiniteMap();
    } else {
      writer.writeMapHeader(values.size());
    }
    for (int i = 0; i < values.size(); i++) {
      writer.writeBytes(txIn(i + 1, i)).writeBytes(values.get(i));
    }
    if (indefinite) {
      writer.writeBreak();
    }
    return writer.toByteArray();
  }

  private static byte[] txIn(int fill, long index) {
    return concat(filled(fill, 32), new byte[] {(byte) index});
  }

  private static byte[] stateOrigin(byte[] pparams) {
    return state(pparams, new CborWriter().writeArrayHeader(0).toByteArray());
  }

  private static byte[] stateAt(long slot, byte[] hash, long blockNo, byte[] pparams) {
    byte[] tip =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(6)
            .writeArrayHeader(3)
            .writeUInt(slot)
            .writeBytes(hash)
            .writeUInt(blockNo)
            .toByteArray();
    return state(pparams, tip);
  }

  private static byte[] state(byte[] pparams, byte[] tip) {
    byte[] ledger =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeArrayHeader(3)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeArrayHeader(4)
            .writeMapHeader(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeEncoded(pparams)
            .toByteArray();
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(2)
        .writeEncoded(ledger)
        .writeArrayHeader(2)
        .writeEncoded(tip)
        .writeUInt(0)
        .toByteArray();
  }

  private static long crc32(byte[] bytes) {
    CRC32 crc = new CRC32();
    crc.update(bytes);
    return crc.getValue();
  }

  private static byte[] filled(int value, int length) {
    byte[] result = new byte[length];
    Arrays.fill(result, (byte) value);
    return result;
  }

  private static byte[] concat(byte[]... arrays) {
    int length = Arrays.stream(arrays).mapToInt(array -> array.length).sum();
    byte[] result = new byte[length];
    int offset = 0;
    for (byte[] array : arrays) {
      System.arraycopy(array, 0, result, offset, array.length);
      offset += array.length;
    }
    return result;
  }
}
