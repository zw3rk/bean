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

import com.zw3rk.bean.index.cnt.Cip25Metadata;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * The single value codec for a persisted CIP-25 mint-metadata record — the <b>resolver-read
 * subset</b> of {@link AssetMetadataProjection.Cip25Record}. It is shared, byte-for-byte, by the
 * two places that persist CIP-25 off-heap so they cannot drift:
 *
 * <ul>
 *   <li>the from-genesis export spill {@link OnDiskCip25Records} (an {@code LsmSortedStore} whose
 *       "max-by-sequence" merge needs a leading 8-byte fold {@code sequence} tag), and
 *   <li>the maintained {@code ASSET_CIP25} column family of {@link RocksDbIndex} (a RocksDB
 *       last-write-wins point put, so the sequence tag is unnecessary — fold order <em>is</em> the
 *       merge order).
 * </ul>
 *
 * <p><b>Body layout</b> (big-endian), holding only the fields {@link
 * com.zw3rk.bean.index.cnt.TokenMetadataResolver} actually reads:
 *
 * <pre>{@code
 * [8] slot | [8] block | [4+n] txId | [1] propertiesNonEmpty
 * then name, image, mediaType, description, ticker, url as [4+n] length-prefixed UTF-8
 * (length -1 == null), then decimals as [4+n] length-prefixed two's-complement (-1 == null).
 * }</pre>
 *
 * <p>The RocksDB CF stores exactly this body ({@link #encode}); {@link OnDiskCip25Records} prepends
 * an 8-byte sequence and decodes the body at offset 8 ({@link #decode(byte[], int)}). Either way
 * {@link #decode} reconstructs a {@link Cip25Metadata} that reproduces every read the resolver
 * makes (see {@link #reconstructProperties}).
 */
final class Cip25RecordCodec {

  private Cip25RecordCodec() {}

  /**
   * A key no CIP-25 property carries and the resolver never reads; only pins {@code
   * isEmpty()==false}.
   */
  static final String NONEMPTY_SENTINEL_KEY = " cip25.properties.nonempty";

  /**
   * Encode the resolver-read subset of {@code record} — no leading sequence tag (the CF variant).
   */
  static byte[] encode(AssetMetadataProjection.Cip25Record record) {
    Cip25Metadata md = record.metadata();
    String name = md.name();
    String image = md.image();
    String mediaType = md.mediaType();
    String description = md.description();
    String ticker = asString(md.properties().get("ticker"));
    BigInteger decimals = asBigInteger(md.properties().get("decimals"));
    String url = asString(md.properties().get("url"));
    boolean propertiesNonEmpty = !md.properties().isEmpty();

    byte[] txId = record.txId();
    byte[] nameB = utf8(name);
    byte[] imageB = utf8(image);
    byte[] mediaB = utf8(mediaType);
    byte[] descB = utf8(description);
    byte[] tickerB = utf8(ticker);
    byte[] urlB = utf8(url);
    byte[] decB = decimals == null ? null : decimals.toByteArray();

    int len =
        8 // slot
            + 8 // block
            + 4
            + txId.length
            + 1 // propertiesNonEmpty
            + lenOf(nameB)
            + lenOf(imageB)
            + lenOf(mediaB)
            + lenOf(descB)
            + lenOf(tickerB)
            + lenOf(urlB)
            + lenOf(decB);

    byte[] out = new byte[len];
    int p = 0;
    p = putLong(out, p, record.slotNo());
    p = putLong(out, p, record.blockNo());
    p = putBlob(out, p, txId);
    out[p++] = (byte) (propertiesNonEmpty ? 1 : 0);
    p = putNullable(out, p, nameB);
    p = putNullable(out, p, imageB);
    p = putNullable(out, p, mediaB);
    p = putNullable(out, p, descB);
    p = putNullable(out, p, tickerB);
    p = putNullable(out, p, urlB);
    putNullable(out, p, decB);
    return out;
  }

  /** Decode a body written by {@link #encode} at offset 0. */
  static AssetMetadataProjection.Cip25Record decode(byte[] body) {
    return decode(body, 0);
  }

  /**
   * Decode a body written by {@link #encode}, starting at {@code offset} (8 for the {@link
   * OnDiskCip25Records} variant, which prefixes an 8-byte fold sequence; 0 for the CF variant).
   */
  static AssetMetadataProjection.Cip25Record decode(byte[] v, int offset) {
    int[] p = {offset};
    long slot = readLong(v, p[0]);
    p[0] += 8;
    long block = readLong(v, p[0]);
    p[0] += 8;
    byte[] txId = readBlob(v, p);
    boolean propertiesNonEmpty = v[p[0]++] != 0;
    String name = readNullableUtf8(v, p);
    String image = readNullableUtf8(v, p);
    String mediaType = readNullableUtf8(v, p);
    String description = readNullableUtf8(v, p);
    String ticker = readNullableUtf8(v, p);
    String url = readNullableUtf8(v, p);
    byte[] decB = readNullable(v, p);
    BigInteger decimals = decB == null ? null : new BigInteger(decB);

    Map<String, Object> properties =
        reconstructProperties(ticker, decimals, url, propertiesNonEmpty);
    Cip25Metadata metadata = new Cip25Metadata(name, image, mediaType, description, properties);
    return new AssetMetadataProjection.Cip25Record(metadata, slot, block, txId);
  }

  /**
   * A property map that reproduces every read {@link
   * com.zw3rk.bean.index.cnt.TokenMetadataResolver} makes on the original: {@code
   * get("ticker") / get("decimals") / get("url")} return the stored resolved values, and {@code
   * isEmpty()} matches the original. When the original map was non-empty only through keys the
   * resolver never reads (e.g. {@code name} / {@code files} / arbitrary attributes) a single
   * sentinel entry — under a key the resolver never queries — restores the non-emptiness the {@code
   * properties_sources} provenance depends on, without altering any read value.
   */
  private static Map<String, Object> reconstructProperties(
      String ticker, BigInteger decimals, String url, boolean propertiesNonEmpty) {
    Map<String, Object> properties = new LinkedHashMap<>();
    if (ticker != null) {
      properties.put("ticker", ticker);
    }
    if (decimals != null) {
      properties.put("decimals", decimals);
    }
    if (url != null) {
      properties.put("url", url);
    }
    if (propertiesNonEmpty && properties.isEmpty()) {
      properties.put(NONEMPTY_SENTINEL_KEY, Boolean.TRUE);
    }
    return properties;
  }

  // ------------------------------------------------------------------ small codec helpers

  private static String asString(Object o) {
    return o instanceof String s ? s : null;
  }

  private static BigInteger asBigInteger(Object o) {
    return o instanceof BigInteger b ? b : null;
  }

  private static byte[] utf8(String s) {
    return s == null ? null : s.getBytes(StandardCharsets.UTF_8);
  }

  private static int lenOf(byte[] blob) {
    return 4 + (blob == null ? 0 : blob.length);
  }

  static long readLong(byte[] v, int p) {
    long r = 0;
    for (int b = 0; b < 8; b++) {
      r = (r << 8) | (v[p + b] & 0xffL);
    }
    return r;
  }

  private static int putLong(byte[] out, int p, long value) {
    for (int b = 0; b < 8; b++) {
      out[p + b] = (byte) (value >>> (8 * (7 - b)));
    }
    return p + 8;
  }

  private static int putBlob(byte[] out, int p, byte[] blob) {
    p = putInt(out, p, blob.length);
    System.arraycopy(blob, 0, out, p, blob.length);
    return p + blob.length;
  }

  private static int putNullable(byte[] out, int p, byte[] blob) {
    if (blob == null) {
      return putInt(out, p, -1);
    }
    return putBlob(out, p, blob);
  }

  private static int putInt(byte[] out, int p, int value) {
    out[p] = (byte) (value >>> 24);
    out[p + 1] = (byte) (value >>> 16);
    out[p + 2] = (byte) (value >>> 8);
    out[p + 3] = (byte) value;
    return p + 4;
  }

  private static int readInt(byte[] v, int p) {
    return ((v[p] & 0xff) << 24)
        | ((v[p + 1] & 0xff) << 16)
        | ((v[p + 2] & 0xff) << 8)
        | (v[p + 3] & 0xff);
  }

  private static byte[] readBlob(byte[] v, int[] p) {
    int len = readInt(v, p[0]);
    p[0] += 4;
    byte[] out = new byte[len];
    System.arraycopy(v, p[0], out, 0, len);
    p[0] += len;
    return out;
  }

  private static byte[] readNullable(byte[] v, int[] p) {
    int len = readInt(v, p[0]);
    p[0] += 4;
    if (len < 0) {
      return null;
    }
    byte[] out = new byte[len];
    System.arraycopy(v, p[0], out, 0, len);
    p[0] += len;
    return out;
  }

  private static String readNullableUtf8(byte[] v, int[] p) {
    byte[] blob = readNullable(v, p);
    return blob == null ? null : new String(blob, StandardCharsets.UTF_8);
  }
}
