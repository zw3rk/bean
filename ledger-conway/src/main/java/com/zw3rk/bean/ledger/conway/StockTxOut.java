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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.TreeMap;

/**
 * A transaction output encoded the way a stock node serves it over N2C (WS80): {@code GetUTxO*}
 * answers {@code EncCBOR (BabbageTxOut era)} of the decoded output, not the bytes the transaction
 * carried (ouroboros-consensus {@code 0ce94ef21} {@code Shelley/Ledger/Query.hs:1014}, {@code
 * :1022}, {@code :1160-1176}; cardano-ledger {@code a8202cd7f3} {@code
 * libs/cardano-ledger-core/src/Cardano/Ledger/State/UTxO.hs:95-96}). Conway's and Dijkstra's {@code
 * TxOut} is {@code BabbageTxOut} ({@code Conway/TxOut.hs:37}, {@code Dijkstra/TxOut.hs:29}).
 *
 * <p>All references below are cardano-ledger {@code a8202cd7f3}, {@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs} unless named:
 *
 * <ul>
 *   <li>The constructor follows the content, not the wire form ({@code mkTxOut}, {@code :427-460}):
 *       no datum and no reference script is {@code [addr, value]}; a datum hash and no script is
 *       {@code [addr, value, hash]} ({@code EncCBOR}, {@code :505-510}); otherwise a definite map
 *       of the present keys 0–3 ({@code encodeTxOut}, {@code :585-599}).
 *   <li>The value: the bare coin when it carries no assets, else {@code [coin, multiasset]} ({@code
 *       eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:350-357}); policies and asset names in byte
 *       order ({@code Ord} of {@code Hash} and {@code ShortByteString}), maps indefinite above 23
 *       entries; zero quantities and empty policies dropped, as the pre-Conway decoder prunes them
 *       ({@code Value.hs:327-348}).
 *   <li>A datum is {@code [0, hash]} or {@code [1, #6.24(bytes)]} with the inline datum's bytes
 *       kept ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/Data.hs:211-218}, {@code
 *       :297-301}); a reference script is {@code #6.24(bytes)} of {@code [0, timelock]} (the
 *       timelock's bytes kept) or {@code [n, plutus bytes]} ({@code Encoding.hs:82-85}; {@code
 *       eras/alonzo/impl/src/Cardano/Ledger/Alonzo/Scripts.hs:718-726}).
 *   <li>The address is the decoder's {@code CompactAddr} ({@code
 *       libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:459-475}): the bytes it consumed (a
 *       pre-Babbage decoder drops trailing bytes, {@code :491-503}), with a pointer address
 *       re-serialized ({@code :471-474}, {@code putPtr} {@code :347-351}) unless it is out of range
 *       (see {@link #pointer}).
 * </ul>
 */
public final class StockTxOut {

  private StockTxOut() {}

  private static final int NO_DATUM = 0;
  private static final int DATUM_HASH = 1;
  private static final int INLINE_DATUM = 2;
  private static final int NESTED_CBOR_TAG = 24;

  /**
   * The stock node's encoding of the output {@code held} (either wire form, a header-first value
   * record, or bean's normalized {@code 98 02} record). Throws {@link CborException} if {@code
   * held} is not one well-formed output.
   */
  public static byte[] encode(byte[] held) {
    CborWriter out = new CborWriter(held.length + 8);
    encodeInto(held, out);
    return out.toByteArray();
  }

  /**
   * As {@link #encode(byte[])} but appending to {@code out} instead of allocating the result: a
   * caller embedding the stock output inside a larger encoding (a block body, a witness set) avoids
   * the intermediate copy.
   */
  public static void encodeInto(byte[] held, CborWriter out) {
    CborReader in = new CborReader(MemorySegment.ofArray(held));
    byte[] address = null;
    byte[] value = null;
    int datumKind = NO_DATUM;
    byte[] datum = null;
    byte[] script = null;
    int major = in.peekMajorType();
    if (major == 4) { // [addr, value] / [addr, value, datum_hash]
      long n = in.readArrayHeader();
      if (n >= 0 && n != 2 && n != 3) {
        throw new CborException("transaction output array of " + n + " elements");
      }
      address = CborSegments.bytes(in.readByteString());
      value = value(in);
      if (n == 3 || (n < 0 && !in.atBreak())) {
        datumKind = DATUM_HASH;
        datum = CborSegments.bytes(in.readByteString());
      }
      if (n < 0 && !in.tryReadBreak()) {
        throw new CborException("transaction output: missing break");
      }
    } else if (major == 5) { // {0: addr, 1: value, ? 2: datum_option, ? 3: script_ref}
      long n = in.readMapHeader();
      for (long i = 0; n < 0 ? !in.tryReadBreak() : i < n; i++) {
        long key = in.readUInt();
        switch ((int) key) {
          case 0 -> address = CborSegments.bytes(in.readByteString());
          case 1 -> value = value(in);
          case 2 -> {
            long len = in.readArrayHeader();
            long kind = in.readUInt();
            if (kind == 0) {
              datumKind = DATUM_HASH;
              datum = CborSegments.bytes(in.readByteString());
            } else if (kind == 1) {
              datumKind = INLINE_DATUM;
              nestedTag(in);
              datum = CborSegments.bytes(in.readByteString());
            } else {
              throw new CborException("datum_option kind " + kind);
            }
            if (len < 0 && !in.tryReadBreak()) {
              throw new CborException("datum_option: missing break");
            }
          }
          case 3 -> {
            nestedTag(in);
            script = script(CborSegments.bytes(in.readByteString()));
          }
          default -> throw new CborException("transaction output key " + key);
        }
      }
      if (address == null || value == null) {
        throw new CborException("transaction output without address or value");
      }
    } else {
      throw new CborException("transaction output of major type " + major);
    }
    if (in.hasRemaining()) {
      throw new CborException("trailing bytes after the transaction output");
    }
    byte[] addr = compactAddress(address);
    if (datumKind == NO_DATUM && script == null) {
      out.writeArrayHeader(2).writeBytes(addr).writeEncoded(value);
    } else if (datumKind == DATUM_HASH && script == null) {
      out.writeArrayHeader(3).writeBytes(addr).writeEncoded(value).writeBytes(datum);
    } else {
      int keys = 2 + (datumKind != NO_DATUM ? 1 : 0) + (script != null ? 1 : 0);
      out.writeMapHeader(keys).writeUInt(0).writeBytes(addr).writeUInt(1).writeEncoded(value);
      if (datumKind == DATUM_HASH) {
        out.writeUInt(2).writeArrayHeader(2).writeUInt(0).writeBytes(datum);
      } else if (datumKind == INLINE_DATUM) {
        out.writeUInt(2).writeArrayHeader(2).writeUInt(1).writeTag(NESTED_CBOR_TAG);
        out.writeBytes(datum);
      }
      if (script != null) {
        out.writeUInt(3).writeTag(NESTED_CBOR_TAG).writeBytes(script);
      }
    }
  }

  /** Read a {@code Value} (any accepted form) and return its stock encoding. */
  private static byte[] value(CborReader in) {
    if (in.peekMajorType() == 0) {
      return new CborWriter().writeUInt(in.readUInt()).toByteArray();
    }
    BigInteger[] coin = new BigInteger[1];
    TreeMap<byte[], TreeMap<byte[], BigInteger>> assets = new TreeMap<>(Arrays::compareUnsigned);
    StockCbor.readFields(
        in,
        2,
        i -> {
          if (i == 0) {
            coin[0] = in.readBigInteger();
          } else {
            readMultiAsset(in, assets);
          }
        });
    CborWriter out = new CborWriter();
    if (assets.isEmpty()) {
      return out.writeInteger(coin[0]).toByteArray(); // Value.hs:351-353
    }
    out.writeArrayHeader(2).writeInteger(coin[0]);
    mapHeader(out, assets.size());
    assets.forEach(
        (policy, names) -> {
          out.writeBytes(policy);
          mapHeader(out, names.size());
          names.forEach((name, quantity) -> out.writeBytes(name).writeInteger(quantity));
          mapEnd(out, names.size());
        });
    mapEnd(out, assets.size());
    return out.toByteArray();
  }

  private static void readMultiAsset(
      CborReader in, TreeMap<byte[], TreeMap<byte[], BigInteger>> assets) {
    StockCbor.forEachItem(
        in,
        in.readMapHeader(),
        () -> {
          byte[] policy = CborSegments.bytes(in.readByteString());
          TreeMap<byte[], BigInteger> names = new TreeMap<>(Arrays::compareUnsigned);
          StockCbor.forEachItem(
              in,
              in.readMapHeader(),
              () -> {
                byte[] name = CborSegments.bytes(in.readByteString());
                BigInteger quantity = in.readBigInteger();
                if (quantity.signum() != 0) {
                  names.put(name, quantity);
                }
              });
          if (!names.isEmpty()) {
            assets.put(policy, names);
          }
        });
  }

  /** The inner bytes of a reference script, re-encoded as {@code EncCBOR AlonzoScript}. */
  private static byte[] script(byte[] inner) {
    CborReader in = new CborReader(MemorySegment.ofArray(inner));
    long n = in.readArrayHeader();
    long language = in.readUInt();
    CborWriter out = new CborWriter(inner.length + 4).writeArrayHeader(2).writeUInt(language);
    if (language == 0) {
      StockCbor.RAW.copy(in, out); // a timelock keeps its bytes (MemoBytes)
    } else {
      StockCbor.BYTES.copy(in, out);
    }
    if ((n < 0 && !in.tryReadBreak()) || (n >= 0 && n != 2) || in.hasRemaining()) {
      throw new CborException("reference script is not [language, script]");
    }
    return out.toByteArray();
  }

  private static void nestedTag(CborReader in) {
    long tag = in.readTag();
    if (tag != NESTED_CBOR_TAG) {
      throw new CborException("expected tag 24, found " + tag);
    }
  }

  private static void mapHeader(CborWriter out, int size) {
    if (size <= StockCbor.LENGTH_THRESHOLD) {
      out.writeMapHeader(size);
    } else {
      out.beginIndefiniteMap();
    }
  }

  private static void mapEnd(CborWriter out, int size) {
    if (size > StockCbor.LENGTH_THRESHOLD) {
      out.writeBreak();
    }
  }

  /**
   * The {@code CompactAddr} a stock node holds for an output address: the bytes its decoder
   * consumed, and a pointer address re-serialized from the decoded pointer.
   */
  static byte[] compactAddress(byte[] address) {
    if (address.length == 0) {
      return address;
    }
    int type = (address[0] & 0xff) >>> 4;
    return switch (type) {
      case 0, 1, 2, 3 -> crop(address, 57); // base: header, payment hash, stake hash
      case 6, 7 -> crop(address, 29); // enterprise: header, payment hash
      case 4, 5 -> pointer(address);
      default -> bootstrap(address); // Byron: canonical; anything else is kept as held
    };
  }

  /**
   * The canonical encoding of a Byron (bootstrap) address ({@code
   * Addresses.canonicalBootstrapAddress}): the stock node's {@code CompactAddr} is the {@code
   * serialize byronProtVer} bytes, not the bytes the transaction carried, so a wide payload head
   * ({@code 9803}) re-encodes as {@code 83} with a recomputed CRC. An address that does not decode
   * as Byron is kept as held — the output validators, not this encoder, refuse it.
   */
  private static byte[] bootstrap(byte[] address) {
    if ((address[0] & 0xff) != 0x82) {
      return address;
    }
    try {
      return Addresses.canonicalBootstrapAddress(address);
    } catch (RuntimeException notByron) {
      return address;
    }
  }

  private static byte[] crop(byte[] address, int length) {
    return address.length > length ? Arrays.copyOf(address, length) : address;
  }

  /**
   * Re-serialize a pointer address: the three variable-length words decoded (a redundant leading
   * {@code 80} group is accepted, {@code Address.hs:808-824}) and written minimal ({@code
   * putVariableLengthWord64}, {@code :372-373}), as Conway's decoder does for a new output ({@code
   * :459-475}, strict {@code decodePtr} {@code :769-778}).
   *
   * <p>A pointer out of the {@code Word32}/{@code Word16} range is kept as held. Conway's decoder
   * refuses one, so bean holds it only from a stock node's snapshot (or a pre-Conway output), and a
   * stock node serves the address it holds: the {@code MemPack} value keeps its bytes. Mainnet's
   * UTxO has two such outputs (the WS80 tables scan of the epoch-652 snapshot).
   */
  private static byte[] pointer(byte[] address) {
    if (address.length < 29) {
      return address;
    }
    int[] pos = {29};
    long slot = varWord(address, pos);
    long txIx = varWord(address, pos);
    long certIx = varWord(address, pos);
    if (Long.compareUnsigned(slot, 0xffffffffL) > 0
        || Long.compareUnsigned(txIx, 0xffffL) > 0
        || Long.compareUnsigned(certIx, 0xffffL) > 0) {
      return address;
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream(36);
    out.write(address, 0, 29);
    putVarWord(out, slot);
    putVarWord(out, txIx);
    putVarWord(out, certIx);
    return out.toByteArray();
  }

  private static long varWord(byte[] b, int[] pos) {
    long acc = 0;
    while (true) {
      if (pos[0] >= b.length) {
        throw new CborException("pointer address: not enough bytes");
      }
      int b8 = b[pos[0]++] & 0xff;
      acc = (acc << 7) | (b8 & 0x7f);
      if ((b8 & 0x80) == 0) {
        return acc;
      }
    }
  }

  private static void putVarWord(ByteArrayOutputStream out, long value) {
    int groups = 1;
    while (groups < 10 && (value >>> (7 * groups)) != 0) {
      groups++;
    }
    for (int g = groups - 1; g >= 0; g--) {
      int bits = (int) ((value >>> (7 * g)) & 0x7f);
      out.write(g > 0 ? bits | 0x80 : bits);
    }
  }
}
