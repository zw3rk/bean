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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborWriter;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Pins the owner-neutral registry facts decoded from a node snapshot. */
final class LedgerRegistrySnapshotProjectionTest {

  private static final byte[] POOL_A = filled(28, 0xA1);
  private static final byte[] POOL_B = filled(28, 0xB2);
  private static final byte[] HASH = filled(32, 0xC3);

  @Test
  void projectsOnlyPresentPoolMetadataInDeterministicPoolOrder() {
    Map<String, LedgerStateEventProjection.Anchor> metadata =
        LedgerRegistrySnapshotProjection.poolMetadata(snapshotState());

    assertEquals(
        List.of(hex(POOL_A), hex(POOL_B)),
        metadata.keySet().stream().toList(),
        "the facade must not inherit snapshot map iteration order");
    assertEquals("https://pool-a.example/meta.json", metadata.get(hex(POOL_A)).url());
    assertArrayEquals(HASH, metadata.get(hex(POOL_A)).hash());
    assertEquals("https://pool-b.example/meta.json", metadata.get(hex(POOL_B)).url());
    assertThrows(
        UnsupportedOperationException.class,
        () ->
            metadata.put(hex(filled(28, 0xD4)), new LedgerStateEventProjection.Anchor("x", HASH)));
  }

  @Test
  void projectedAnchorsDefensivelyCopyTheirHashes() {
    var anchor = LedgerRegistrySnapshotProjection.poolMetadata(snapshotState()).get(hex(POOL_A));

    byte[] exposed = anchor.hash();
    exposed[0] ^= 0x7F;

    assertArrayEquals(HASH, anchor.hash());
  }

  @Test
  void rejectsNullAndMalformedSnapshotState() {
    assertThrows(
        NullPointerException.class, () -> LedgerRegistrySnapshotProjection.poolMetadata(null));
    assertThrows(
        RuntimeException.class,
        () -> LedgerRegistrySnapshotProjection.poolMetadata(new byte[] {(byte) 0x80}));
  }

  @Test
  void rejectsASecondTopLevelCborItem() {
    byte[] snapshot = snapshotState();
    byte[] withTrailingItem = Arrays.copyOf(snapshot, snapshot.length + 1);
    withTrailingItem[snapshot.length] = 0;

    assertThrows(
        CborException.class, () -> LedgerRegistrySnapshotProjection.poolMetadata(withTrailingItem));
  }

  private static byte[] snapshotState() {
    CborWriter writer =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(1) // inner = [ledgerState]
            .writeArrayHeader(1) // ledgerState telescope = [current era]
            .writeArrayHeader(2) // current era = [bound, versioned state]
            .writeArrayHeader(3)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeArrayHeader(2) // shelley ledger state = [tip, NewEpochState]
            .writeUInt(0)
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2) // EpochState = [account state, LedgerState]
            .writeUInt(0)
            .writeArrayHeader(1) // LedgerState = [CertState]
            .writeArrayHeader(3) // CertState = [VState, PState, DState]
            .writeUInt(0)
            .writeArrayHeader(2) // PState = [psVRFKeyHashes, psStakePools]
            .writeMapHeader(0)
            .writeMapHeader(3);
    writePool(writer, POOL_B, "https://pool-b.example/meta.json", filled(32, 0xB2));
    writePool(writer, filled(28, 0xD4), null, null);
    writePool(writer, POOL_A, "https://pool-a.example/meta.json", HASH);
    return writer.writeUInt(0).toByteArray(); // DState
  }

  private static void writePool(CborWriter writer, byte[] poolId, String url, byte[] hash) {
    writer
        .writeBytes(poolId)
        .writeArrayHeader(8)
        .writeBytes(filled(32, 0x11))
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0x22))
        .writeArrayHeader(0)
        .writeArrayHeader(0);
    if (url == null) {
      writer.writeNull();
    } else {
      writer.writeArrayHeader(2).writeText(url).writeBytes(hash);
    }
  }

  private static byte[] filled(int size, int value) {
    byte[] bytes = new byte[size];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static String hex(byte[] bytes) {
    return java.util.HexFormat.of().formatHex(bytes);
  }
}
