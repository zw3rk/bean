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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.AssetMetadataProjection.Cip25Record;
import com.zw3rk.bean.index.cnt.Cip25Metadata;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The shared CIP-25 record value codec (Phase 0): the resolver-read subset must round-trip for
 * every present/null field combination, empty-vs-non-empty property maps must be preserved, and the
 * codec body must be identical whether read at offset 0 (the RocksDB {@code ASSET_CIP25} CF
 * variant) or at offset 8 (the {@link OnDiskCip25Records} LSM spill, which prefixes a fold
 * sequence). This is what guarantees the two off-heap CIP-25 stores cannot drift (rules 4/8).
 */
final class Cip25RecordCodecTest {

  private static final byte[] TX = new byte[] {0x11, 0x22, 0x33, 0x44};

  private static Cip25Record record(
      String name,
      String image,
      String mediaType,
      String description,
      Map<String, Object> properties) {
    return new Cip25Record(
        new Cip25Metadata(name, image, mediaType, description, properties), 4242L, 99L, TX);
  }

  private static Map<String, Object> props(Object... kv) {
    Map<String, Object> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put((String) kv[i], kv[i + 1]);
    }
    return m;
  }

  private static void assertRoundTrips(Cip25Record original) {
    byte[] body = Cip25RecordCodec.encode(original);
    Cip25Record decoded = Cip25RecordCodec.decode(body);
    assertEquals(original.slotNo(), decoded.slotNo(), "slot");
    assertEquals(original.blockNo(), decoded.blockNo(), "block");
    assertArrayEquals(original.txId(), decoded.txId(), "txId");
    Cip25Metadata a = original.metadata();
    Cip25Metadata b = decoded.metadata();
    assertEquals(a.name(), b.name(), "name");
    assertEquals(a.image(), b.image(), "image");
    assertEquals(a.mediaType(), b.mediaType(), "mediaType");
    assertEquals(a.description(), b.description(), "description");
    // The resolver only ever reads ticker / decimals / url off properties, plus isEmpty().
    assertEquals(a.properties().get("ticker"), b.properties().get("ticker"), "ticker");
    assertEquals(a.properties().get("decimals"), b.properties().get("decimals"), "decimals");
    assertEquals(a.properties().get("url"), b.properties().get("url"), "url");
    assertEquals(a.properties().isEmpty(), b.properties().isEmpty(), "properties.isEmpty");
  }

  @Test
  void roundTripsAllFieldsPresent() {
    assertRoundTrips(
        record(
            "Bean #1",
            "ipfs://Q",
            "image/png",
            "a fine bean",
            props("ticker", "BEAN", "decimals", BigInteger.valueOf(6), "url", "https://b.io")));
  }

  @Test
  void roundTripsAllTopLevelFieldsNull() {
    Cip25Record original = record(null, null, null, null, props());
    byte[] body = Cip25RecordCodec.encode(original);
    Cip25Record decoded = Cip25RecordCodec.decode(body);
    assertNull(decoded.metadata().name());
    assertNull(decoded.metadata().image());
    assertNull(decoded.metadata().mediaType());
    assertNull(decoded.metadata().description());
    assertTrue(decoded.metadata().properties().isEmpty(), "empty stays empty");
  }

  @Test
  void roundTripsResolverPropertiesOnly() {
    assertRoundTrips(
        record("N", null, null, null, props("ticker", "AB", "decimals", BigInteger.ONE)));
    assertRoundTrips(record(null, null, null, null, props("url", "https://x")));
    assertRoundTrips(
        record(null, null, null, null, props("decimals", BigInteger.valueOf(-3)))); // signed
  }

  @Test
  void nonEmptyPropertiesWithNoResolverKeysStaysNonEmpty() {
    // The original map is non-empty only through keys the resolver never reads (name/files/attrs);
    // the decoded map must still report isEmpty()==false via the sentinel, without a read value.
    Cip25Record original = record("N", null, null, null, props("files", "ignored", "attr", "x"));
    Cip25Record decoded = Cip25RecordCodec.decode(Cip25RecordCodec.encode(original));
    assertFalse(decoded.metadata().properties().isEmpty(), "non-emptiness preserved");
    assertNull(decoded.metadata().properties().get("ticker"));
    assertNull(decoded.metadata().properties().get("decimals"));
    assertNull(decoded.metadata().properties().get("url"));
  }

  @Test
  void bodyIsIdenticalReadAtOffsetZeroOrAfterASequencePrefix() {
    // The CF stores the bare body (offset 0); the LSM spill prefixes an 8-byte fold sequence and
    // decodes at offset 8. Both must yield the identical record -> the two stores cannot drift.
    Cip25Record original =
        record("N", "ipfs://Q", "image/png", "d", props("ticker", "T", "url", "https://u"));
    byte[] body = Cip25RecordCodec.encode(original);

    byte[] withSeq = new byte[8 + body.length];
    // an arbitrary non-zero sequence in the leading 8 bytes
    for (int i = 0; i < 8; i++) {
      withSeq[i] = (byte) (0xA0 + i);
    }
    System.arraycopy(body, 0, withSeq, 8, body.length);

    Cip25Record atZero = Cip25RecordCodec.decode(body, 0);
    Cip25Record atEight = Cip25RecordCodec.decode(withSeq, 8);
    assertEquals(atZero.metadata().name(), atEight.metadata().name());
    assertEquals(atZero.metadata().image(), atEight.metadata().image());
    assertEquals(atZero.slotNo(), atEight.slotNo());
    assertEquals(atZero.blockNo(), atEight.blockNo());
    assertArrayEquals(atZero.txId(), atEight.txId());
    assertArrayEquals(
        body, java.util.Arrays.copyOfRange(withSeq, 8, withSeq.length), "body bytes unchanged");
  }
}
