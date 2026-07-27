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
package com.zw3rk.bean.index;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.index.InMemoryIndex.MetadataEntry;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.Credential;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

final class IndexCodecsTest {

  @Test
  void outputRefKeyRoundTripsAndSortsLikeOutputRef() {
    OutputRef low = new OutputRef(txId(0x10), 1);
    OutputRef highIndex = new OutputRef(txId(0x10), 2);
    OutputRef highTx = new OutputRef(txId(0x11), 0);

    assertEquals(low, IndexCodecs.refFromKey(IndexCodecs.refKey(low)));
    assertEquals(highIndex, IndexCodecs.refFromKey(IndexCodecs.refKey(highIndex)));
    assertEquals(highTx, IndexCodecs.refFromKey(IndexCodecs.refKey(highTx)));
    assertEquals(IndexCodecs.OUTPUT_REF_KEY_BYTES, IndexCodecs.refKey(low).length);

    assertEquals(
        -1,
        Integer.signum(compareUnsigned(IndexCodecs.refKey(low), IndexCodecs.refKey(highIndex))));
    assertEquals(
        -1,
        Integer.signum(compareUnsigned(IndexCodecs.refKey(highIndex), IndexCodecs.refKey(highTx))));
  }

  @Test
  void outputRefKeyRejectsWrongLength() {
    assertThrows(IllegalArgumentException.class, () -> IndexCodecs.refFromKey(new byte[39]));
    assertThrows(IllegalArgumentException.class, () -> IndexCodecs.refFromKey(new byte[41]));
  }

  @Test
  void credentialKeyTagsKeyAndScriptCredentials() {
    byte[] hash = fill(28, 0xA0);

    byte[] key = IndexCodecs.credKey(Credential.keyHash(hash));
    byte[] script = IndexCodecs.credKey(Credential.scriptHash(hash));

    assertEquals(0, key[0]);
    assertEquals(1, script[0]);
    assertArrayEquals(hash, Arrays.copyOfRange(key, 1, key.length));
    assertArrayEquals(hash, Arrays.copyOfRange(script, 1, script.length));
  }

  @Test
  void assetKeyIsTheLegacyPolicyThenNameByteLayout() {
    AssetId asset = new AssetId(fill(28, 0x21), "TOKEN".getBytes(StandardCharsets.UTF_8));
    byte[] legacyKey =
        HexFormat.of()
            .parseHex("21212121212121212121212121212121212121212121212121212121" + "544f4b454e");

    byte[] key = IndexCodecs.assetKey(asset);

    assertArrayEquals(legacyKey, key, "asset key remains policy-id || asset-name");
    assertEquals(asset, IndexCodecs.assetIdFromKey(key));
    assertEquals(asset, IndexCodecs.assetIdFromKey(legacyKey));
    for (int length = 0; length < IndexCodecs.POLICY_ID_BYTES; length++) {
      byte[] truncated = new byte[length];
      assertThrows(
          IllegalArgumentException.class,
          () -> IndexCodecs.assetIdFromKey(truncated),
          "legacy asset keys shorter than the policy id must stay invalid");
    }
  }

  @Test
  void slotKeyRoundTrips() {
    long slot = 4_294_967_296L + 42L;

    assertEquals(slot, IndexCodecs.readLong(IndexCodecs.slotKey(slot), 0));
  }

  @Test
  void txRecordRoundTrips() {
    TxRecord record = new TxRecord(new IndexPoint(1234L, txId(0x31)), 99L, 7);

    assertEquals(record, IndexCodecs.decodeTxRecord(IndexCodecs.encodeTxRecord(record)));
  }

  @Test
  void scriptEntryRoundTrips() {
    ScriptEntry entry =
        new ScriptEntry(ScriptEntry.PLUTUS_V3, new byte[] {(byte) 0xA1, 0x02, 0x03});

    assertEquals(entry, IndexCodecs.decodeScript(IndexCodecs.encodeScript(entry)));
  }

  @Test
  void metadataEntryRoundTrips() {
    MetadataEntry entry =
        new MetadataEntry("tx-1", new byte[] {(byte) 0xA1, 0x01, 0x62, 0x6F, 0x6B});

    assertEquals(entry, IndexCodecs.decodeMetadata(IndexCodecs.encodeMetadata(entry)));
  }

  private static byte[] txId(int fill) {
    return fill(32, fill);
  }

  private static byte[] fill(int length, int value) {
    byte[] bytes = new byte[length];
    Arrays.fill(bytes, (byte) value);
    return bytes;
  }

  private static int compareUnsigned(byte[] a, byte[] b) {
    return Arrays.compareUnsigned(a, b);
  }
}
