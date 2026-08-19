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
package com.zw3rk.bean.plutus.uplc;

import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

/**
 * CBOR codec for Plutus Core {@code Data} values — a self-contained, behaviour-preserving split out
 * of {@link Builtins}. It carries the minimal CBOR encoding / decoding sufficient for the {@code
 * Data} type ({@code I}/{@code B}/{@code Constr}/{@code Map}/{@code List}), plus {@code Data}
 * classification ({@link #classifyData}), a structural value-skipper ({@link #skipCborValue}), and
 * the canonical re-encoder ({@link #canonicalizeData}) used by {@code serialiseData}.
 *
 * <p>This is consensus-critical: the byte shapes here must mirror {@code PlutusCore.Data} exactly.
 * The code was moved verbatim from {@link Builtins} (which now forwards to it) to keep that file
 * under the size limit; no behaviour changed. {@link Builtins} re-exposes the externally-referenced
 * entry points as thin forwarders so callers (UplcParser, ExMemory, CekMachine, ScriptDataBuilder,
 * tests) see an unchanged surface.
 */
final class BuiltinCbor {

  private BuiltinCbor() {}

  private static final BigInteger SEVEN = BigInteger.valueOf(7);
  private static final BigInteger ONE_TWENTY_EIGHT = BigInteger.valueOf(128);

  /**
   * Generous {@code Data} nesting backstop. The phase-2 eval runs on a large stack (DeepStack), so
   * realistic-deep Data (a ~8 000-deep redeemer) is handled like cardano-node; this cap only fails
   * closed on a truly-pathological depth, keeping the worker stack from overflowing (U-2).
   */
  static final int MAX_DATA_DEPTH = 100_000;

  // ===========================================================================
  // CBOR encoding helpers (minimal, sufficient for Plutus Core Data)
  // ===========================================================================

  /**
   * Encodes a BigInteger as a CBOR integer. Uses the smallest representation: 0-23 as single byte,
   * otherwise bignum tag 2/3 for large values.
   */
  static byte[] encodeCborInteger(BigInteger n) {
    // Plutus Core iData encodes integers as raw CBOR integers
    // For values 0-23: single byte
    // For values -1 to -24: single byte
    // For larger values: use tag 2 (positive bignum) or tag 3 (negative bignum - 1)
    if (n.signum() >= 0) {
      if (n.compareTo(BigInteger.valueOf(24)) < 0) {
        // 0..23
        return new byte[] {(byte) n.intValue()};
      }
    } else {
      if (n.compareTo(BigInteger.valueOf(-24)) >= 0) {
        // -1..-24 → CBOR negative integer encoding: 0x20 to 0x37
        // -1 → 0x20, -2 → 0x21, ..., -24 → 0x37
        return new byte[] {(byte) (0x20 + (-n.intValue() - 1))};
      }
    }

    // For bignums: use tag 2/3 with bytestring
    // But for values up to 23 bits, use 1/2/4/8-byte CBOR integers
    if (n.signum() >= 0) {
      // Positive: try to fit in CBOR uint
      return encodeCborUint(n);
    } else {
      // Negative: try to fit in CBOR nint (-1-n)
      return encodeCborNint(n);
    }
  }

  private static byte[] encodeCborUint(BigInteger n) {
    if (n.compareTo(BigInteger.valueOf(24)) < 0) {
      return new byte[] {(byte) n.intValue()};
    }
    if (n.compareTo(BigInteger.valueOf(256)) < 0) {
      return new byte[] {0x18, (byte) n.intValue()};
    }
    if (n.compareTo(BigInteger.valueOf(65536)) < 0) {
      int v = n.intValue();
      return new byte[] {0x19, (byte) (v >> 8), (byte) v};
    }
    if (n.compareTo(BigInteger.valueOf(1L << 32)) < 0) {
      long v = n.longValue();
      return new byte[] {0x1a, (byte) (v >> 24), (byte) (v >> 16), (byte) (v >> 8), (byte) v};
    }
    if (n.compareTo(BigInteger.ONE.shiftLeft(64)) < 0) {
      long v = n.longValue();
      return new byte[] {
        0x1b,
        (byte) (v >> 56),
        (byte) (v >> 48),
        (byte) (v >> 40),
        (byte) (v >> 32),
        (byte) (v >> 24),
        (byte) (v >> 16),
        (byte) (v >> 8),
        (byte) v
      };
    }
    // Bignum: tag 2
    return encodeCborBignum(n, 2);
  }

  private static byte[] encodeCborNint(BigInteger n) {
    // CBOR negative integer: encode -(n+1) as uint
    BigInteger v = n.negate().subtract(BigInteger.ONE);
    if (v.compareTo(BigInteger.valueOf(24)) < 0) {
      return new byte[] {(byte) (0x20 + v.intValue())};
    }
    if (v.compareTo(BigInteger.valueOf(256)) < 0) {
      return new byte[] {0x38, (byte) v.intValue()};
    }
    if (v.compareTo(BigInteger.valueOf(65536)) < 0) {
      int iv = v.intValue();
      return new byte[] {0x39, (byte) (iv >> 8), (byte) iv};
    }
    if (v.compareTo(BigInteger.valueOf(1L << 32)) < 0) {
      long lv = v.longValue();
      return new byte[] {0x3a, (byte) (lv >> 24), (byte) (lv >> 16), (byte) (lv >> 8), (byte) lv};
    }
    if (v.compareTo(BigInteger.ONE.shiftLeft(64)) < 0) {
      long lv = v.longValue();
      return new byte[] {
        0x3b,
        (byte) (lv >> 56),
        (byte) (lv >> 48),
        (byte) (lv >> 40),
        (byte) (lv >> 32),
        (byte) (lv >> 24),
        (byte) (lv >> 16),
        (byte) (lv >> 8),
        (byte) lv
      };
    }
    // Bignum: tag 3
    return encodeCborBignum(n, 3);
  }

  private static byte[] encodeCborBignum(BigInteger n, int tag) {
    byte[] bytes;
    if (n.signum() < 0) {
      // For tag 3: encode -(n+1) as unsigned bignum
      bytes = n.negate().subtract(BigInteger.ONE).toByteArray();
    } else {
      bytes = n.toByteArray();
    }
    // Remove leading zero if present (BigInteger.toByteArray adds sign byte)
    int offset = 0;
    if (bytes.length > 1 && bytes[0] == 0) {
      offset = 1;
    }
    int dataLen = bytes.length - offset;

    byte[] cbor = new byte[1 + headerSize(dataLen) + dataLen];
    int pos = 0;
    cbor[pos++] = (byte) ((byte) 0xC0 | tag); // 0xC2 or 0xC3
    // encodeCborByteStringHeader returns the NEW absolute position, not a size.
    pos = encodeCborByteStringHeader(cbor, pos, dataLen);
    System.arraycopy(bytes, offset, cbor, pos, dataLen);
    return cbor;
  }

  static byte[] encodeCborByteString(byte[] bs) {
    byte[] cbor = new byte[headerSize(bs.length) + bs.length];
    int pos = encodeCborByteStringHeader(cbor, 0, bs.length);
    System.arraycopy(bs, 0, cbor, pos, bs.length);
    return cbor;
  }

  private static int encodeCborByteStringHeader(byte[] buf, int pos, int len) {
    return encodeCborHeader(buf, pos, 2, len);
  }

  private static int encodeCborHeader(byte[] buf, int pos, int majorType, long value) {
    if (value < 24) {
      buf[pos] = (byte) ((majorType << 5) | (int) value);
      return pos + 1;
    } else if (value < 256) {
      buf[pos] = (byte) ((majorType << 5) | 24);
      buf[pos + 1] = (byte) value;
      return pos + 2;
    } else if (value < 65536) {
      buf[pos] = (byte) ((majorType << 5) | 25);
      buf[pos + 1] = (byte) (value >> 8);
      buf[pos + 2] = (byte) value;
      return pos + 3;
    } else if (value <= 0xFFFFFFFFL) {
      buf[pos] = (byte) ((majorType << 5) | 26);
      buf[pos + 1] = (byte) (value >> 24);
      buf[pos + 2] = (byte) (value >> 16);
      buf[pos + 3] = (byte) (value >> 8);
      buf[pos + 4] = (byte) value;
      return pos + 5;
    } else {
      buf[pos] = (byte) ((majorType << 5) | 27);
      buf[pos + 1] = (byte) (value >> 56);
      buf[pos + 2] = (byte) (value >> 48);
      buf[pos + 3] = (byte) (value >> 40);
      buf[pos + 4] = (byte) (value >> 32);
      buf[pos + 5] = (byte) (value >> 24);
      buf[pos + 6] = (byte) (value >> 16);
      buf[pos + 7] = (byte) (value >> 8);
      buf[pos + 8] = (byte) value;
      return pos + 9;
    }
  }

  private static int headerSize(long len) {
    if (len < 24) return 1;
    if (len < 256) return 2;
    if (len < 65536) return 3;
    if (len <= 0xFFFFFFFFL) return 5;
    return 9;
  }

  static byte[] encodeCborConstr(BigInteger tag, UplcAst.Const.ProtoList args) {
    // The Constr index is an arbitrary-precision Integer; dispatch on the BigInteger directly so a
    // large index (e.g. 2^64-1) reaches the general (tag-102) branch instead of overflowing a
    // signed Java long (2^64-1 -> -1, which wrongly tripped the "negative tag" guard and broke the
    // round trip of node-produced data). See Regression_unconstrdata_word64_tag.
    // A NEGATIVE index is legal for the pre-vanRossem denotation (see BuiltinData.constrData): it
    // takes the general (tag-102) form, whose index upstream writes with `CBOR.encodeInteger i`
    // when it does not fit a Word64 (Data.hs:151-160). The caller decides whether a negative index
    // is admissible at all; this encoder only has to place it in the right form. (Note the general
    // form of a negative index does NOT round-trip through decodeData — upstream calls that a
    // "soft failure" in the same comment — so `serialiseData` output of such a Constr is
    // deliberately not re-readable, on either side.)

    // Calculate total size
    int argsCborLen = 0;
    for (var arg : args.elements()) {
      argsCborLen += ((UplcAst.Const.DataValue) arg).cbor().length;
    }

    if (tag.signum() >= 0 && tag.compareTo(SEVEN) < 0) {
      // Compact: tag 121+t, then array of args. 0 <= t < 7, so the int cast is safe.
      int t = tag.intValueExact();
      int arrayHeaderSize = headerSize(args.elements().size());
      byte[] cbor = new byte[2 + arrayHeaderSize + argsCborLen];
      int pos = 0;
      cbor[pos++] = (byte) 0xD8; // CBOR tag (1-byte argument)
      cbor[pos++] = (byte) (121 + t); // tag 121+n
      pos = encodeCborHeader(cbor, pos, 4, args.elements().size()); // array
      copyDataCbor(cbor, pos, args);
      return cbor;
    } else if (tag.signum() >= 0 && tag.compareTo(ONE_TWENTY_EIGHT) < 0) {
      // Alternative: tag 1280+(t-7) as 2-byte tag (0xD9). 7 <= t < 128, so the int cast is safe.
      int t = tag.intValueExact();
      int cborTag = 1280 + (t - 7);
      int arrayHeaderSize = headerSize(args.elements().size());
      byte[] cbor = new byte[3 + arrayHeaderSize + argsCborLen];
      int pos = 0;
      cbor[pos++] = (byte) 0xD9; // CBOR tag (2-byte argument)
      cbor[pos++] = (byte) (cborTag >> 8);
      cbor[pos++] = (byte) cborTag;
      pos = encodeCborHeader(cbor, pos, 4, args.elements().size());
      copyDataCbor(cbor, pos, args);
      return cbor;
    } else {
      // General: tag 102, then array of [tag, args]
      byte[] tagCbor = encodeCborInteger(tag);
      int arrayOf2HeaderSize = 1; // 0x82
      int argsArrayHeaderSize = headerSize(args.elements().size());
      byte[] cbor =
          new byte[2 + arrayOf2HeaderSize + tagCbor.length + argsArrayHeaderSize + argsCborLen];
      int pos = 0;
      cbor[pos++] = (byte) 0xD8; // CBOR tag
      cbor[pos++] = (byte) 102; // tag 102
      cbor[pos++] = (byte) 0x82; // array of 2
      System.arraycopy(tagCbor, 0, cbor, pos, tagCbor.length);
      pos += tagCbor.length;
      pos = encodeCborHeader(cbor, pos, 4, args.elements().size());
      copyDataCbor(cbor, pos, args);
      return cbor;
    }
  }

  private static void copyDataCbor(byte[] buf, int pos, UplcAst.Const.ProtoList args) {
    for (var arg : args.elements()) {
      var dv = (UplcAst.Const.DataValue) arg;
      System.arraycopy(dv.cbor(), 0, buf, pos, dv.cbor().length);
      pos += dv.cbor().length;
    }
  }

  static byte[] encodeCborMap(List<UplcAst.Const.ProtoPair> pairs) {
    // Map is CBOR major type 5
    int totalLen = 0;
    for (var pair : pairs) {
      totalLen += ((UplcAst.Const.DataValue) pair.fst()).cbor().length;
      totalLen += ((UplcAst.Const.DataValue) pair.snd()).cbor().length;
    }
    int headerSz = headerSize(pairs.size());
    byte[] cbor = new byte[headerSz + totalLen];
    int pos = encodeCborHeader(cbor, 0, 5, pairs.size());
    for (var pair : pairs) {
      byte[] keyCbor = ((UplcAst.Const.DataValue) pair.fst()).cbor();
      byte[] valCbor = ((UplcAst.Const.DataValue) pair.snd()).cbor();
      System.arraycopy(keyCbor, 0, cbor, pos, keyCbor.length);
      pos += keyCbor.length;
      System.arraycopy(valCbor, 0, cbor, pos, valCbor.length);
      pos += valCbor.length;
    }
    return cbor;
  }

  static byte[] encodeCborList(UplcAst.Const.ProtoList list) {
    // List data uses indefinite-length array: 0x9f ... 0xff
    int totalLen = 0;
    for (var elem : list.elements()) {
      totalLen += ((UplcAst.Const.DataValue) elem).cbor().length;
    }
    byte[] cbor = new byte[1 + totalLen + 1]; // 0x9f + items + 0xff
    int pos = 0;
    cbor[pos++] = (byte) 0x9f; // indefinite array
    for (var elem : list.elements()) {
      byte[] elemCbor = ((UplcAst.Const.DataValue) elem).cbor();
      System.arraycopy(elemCbor, 0, cbor, pos, elemCbor.length);
      pos += elemCbor.length;
    }
    cbor[pos] = (byte) 0xff; // break
    return cbor;
  }

  // ===========================================================================
  // CBOR decoding helpers
  // ===========================================================================

  static BigInteger decodeCborInteger(byte[] cbor) {
    if (cbor.length == 0) {
      throw new IllegalArgumentException("empty CBOR data for integer");
    }
    int pos = 0;
    return decodeCborInteger(cbor, new int[] {pos});
  }

  private static BigInteger decodeCborInteger(byte[] cbor, int[] posRef) {
    int pos = posRef[0];
    int initial = cbor[pos] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;
    posRef[0] = pos + 1;

    if (majorType == 0) {
      // Positive integer
      return decodeCborUintValue(cbor, posRef, additional);
    } else if (majorType == 1) {
      // Negative integer: -1 - n
      // decodeCborUintValue already advances posRef past the uint value
      BigInteger n = decodeCborUintValue(cbor, posRef, additional);
      return n.negate().subtract(BigInteger.ONE);
    } else if (majorType == 6 && (additional == 2 || additional == 3)) {
      // Tagged bignum: tag 2 = positive, tag 3 = negative. The 1-byte tag
      // (0xC2/0xC3) is followed by the magnitude byte string — skip the tag.
      posRef[0] = pos + 1;
      byte[] bytes = decodeCborByteString(cbor, posRef);
      BigInteger n = new BigInteger(1, bytes); // unsigned
      if (additional == 3) {
        // Negative bignum: tag 3 means -(n+1)
        n = n.negate().subtract(BigInteger.ONE);
      }
      return n;
    } else {
      throw new IllegalArgumentException("expected CBOR integer, got major type " + majorType);
    }
  }

  /**
   * Read a <em>definite</em> CBOR length/value at {@code posRef[0]} (positioned just past the
   * initial byte) given that byte's {@code additional} bits, advancing posRef past the length
   * bytes. Returns the raw value as a {@code long} — the 8-byte ({@code additional == 27}) form may
   * be a negative long for an unsigned value ≥ 2^63, which callers needing the magnitude correct.
   * Throws on a truncated encoding or any non-definite {@code additional} (only 0-27 are definite;
   * 31/indefinite must be handled by the caller <em>before</em> calling).
   *
   * <p>The single definite-length unroll the Data codec shares, so the 24/25/26/27 cursor advance
   * and the bounds guard live in exactly one place (the prior per-method copies had subtly
   * divergent guards — an off-by-one hazard in a consensus-critical decoder). The Constr TAG reads
   * in {@code decodeCborConstr} and {@code classifyData} now route here too: upstream reads tags
   * with {@code CBOR.decodeTag64}, so their old 2-/4-byte caps false-rejected the wider — legal,
   * non-canonical — forms. {@code decodeCborArrayElements}' count unroll and the truncation-lenient
   * {@code readCborLength} keep their own form.
   */
  private static long decodeCborLength(byte[] data, int[] posRef, int additional) {
    int pos = posRef[0];
    if (additional < 24) {
      return additional;
    } else if (additional == 24 && pos < data.length) {
      posRef[0] = pos + 1;
      return data[pos] & 0xFF;
    } else if (additional == 25 && pos + 1 < data.length) {
      posRef[0] = pos + 2;
      return ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
    } else if (additional == 26 && pos + 3 < data.length) {
      posRef[0] = pos + 4;
      return ((long) (data[pos] & 0xFF) << 24)
          | ((long) (data[pos + 1] & 0xFF) << 16)
          | ((long) (data[pos + 2] & 0xFF) << 8)
          | (data[pos + 3] & 0xFF);
    } else if (additional == 27 && pos + 7 < data.length) {
      posRef[0] = pos + 8;
      return ((long) (data[pos] & 0xFF) << 56)
          | ((long) (data[pos + 1] & 0xFF) << 48)
          | ((long) (data[pos + 2] & 0xFF) << 40)
          | ((long) (data[pos + 3] & 0xFF) << 32)
          | ((long) (data[pos + 4] & 0xFF) << 24)
          | ((long) (data[pos + 5] & 0xFF) << 16)
          | ((long) (data[pos + 6] & 0xFF) << 8)
          | (data[pos + 7] & 0xFF);
    }
    throw new IllegalArgumentException("invalid CBOR length encoding");
  }

  private static BigInteger decodeCborUintValue(byte[] cbor, int[] posRef, int additional) {
    long v = decodeCborLength(cbor, posRef, additional);
    // additional==27 may carry an unsigned 64-bit value that overflowed signed long: correct it.
    if (additional == 27 && v < 0) {
      return BigInteger.valueOf(v).add(BigInteger.ONE.shiftLeft(64));
    }
    return BigInteger.valueOf(v);
  }

  static byte[] decodeCborByteString(byte[] cbor) {
    if (cbor.length == 0) {
      throw new IllegalArgumentException("empty CBOR data for bytestring");
    }
    int[] posRef = new int[] {0};
    return decodeCborByteString(cbor, posRef);
  }

  private static byte[] decodeCborByteString(byte[] cbor, int[] posRef) {
    int pos = posRef[0];
    int initial = cbor[pos] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;
    pos++;

    if (majorType != 2) {
      throw new IllegalArgumentException(
          "expected CBOR bytestring (major type 2), got " + majorType);
    }

    if (additional == 31) {
      // Indefinite-length byte string: a run of definite-length chunks terminated
      // by a break (0xFF). Plutus serialises Data bytestrings > 64 bytes this way.
      java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
      while (pos < cbor.length && (cbor[pos] & 0xFF) != 0xFF) {
        int[] chunkRef = {pos};
        out.writeBytes(decodeCborByteString(cbor, chunkRef)); // each chunk is definite
        pos = chunkRef[0];
      }
      if (pos < cbor.length && (cbor[pos] & 0xFF) == 0xFF) {
        pos++; // consume the break
      }
      posRef[0] = pos;
      return out.toByteArray();
    }

    int[] lenRef = {pos};
    long len = decodeCborLength(cbor, lenRef, additional);
    pos = lenRef[0];

    // The CBOR length is UNSIGNED-64. decodeCborLength returns it as a signed long, so a header with
    // the high bit set (e.g. 0x5b 80 00 00 00 7f ff ff ff) yields a negative `len`; the old guard
    // `pos + len > cbor.length` then underflowed and passed, and `new byte[(int) len]` allocated the
    // low 32 bits (~2 GB) → OutOfMemoryError. Reject before allocating: a negative (i.e. ≥2^63) length
    // and any length exceeding the remaining bytes. (C1 / DOS-01; mirrors CborReader's bounds check.)
    if (len < 0 || Long.compareUnsigned(len, cbor.length - pos) > 0) {
      throw new IllegalArgumentException("CBOR bytestring length out of bounds: " + len);
    }

    byte[] result = new byte[(int) len];
    if (len > 0) {
      System.arraycopy(cbor, pos, result, 0, (int) len);
    }
    posRef[0] = pos + (int) len;
    return result;
  }

  static UplcAst.Const.ProtoPair decodeCborConstr(byte[] cbor) {
    if (cbor.length == 0) {
      throw new IllegalArgumentException("unConstrData: empty data");
    }

    int pos = 0;
    int initial = cbor[pos++] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;

    if (majorType != 6) {
      throw new IllegalArgumentException(
          "unConstrData: expected tagged CBOR, got major type " + majorType);
    }

    // Read the tag value at any definite width — upstream uses `CBOR.decodeTag64`
    // (Data.hs:288), which accepts the 8-byte form as well. A tag in [2^63, 2^64) comes back as a
    // negative long and matches no Data tag range, so it lands on the "not a constructor" verdict
    // below, i.e. upstream's `fail ("Unrecognized tag " ++ show t)`.
    long tag;
    int[] tagPos = {pos};
    try {
      tag = decodeCborLength(cbor, tagPos, additional);
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("unConstrData: invalid tag encoding");
    }
    pos = tagPos[0];

    // The Plutus Data Constr index is an arbitrary-precision Integer (the node keeps it unbounded),
    // so it must stay a BigInteger end-to-end. The general (tag-102) form can carry an index up to
    // (and past) maxBound Word64 = 2^64-1; routing it through a signed Java long truncated 2^64-1
    // to -1, so a validator that re-serialised such a Constr (then hashed/equalsData'd it) diverged
    // from the node and hit `error`. See Regression_unconstrdata_word64_tag.
    BigInteger constructorTag;
    int argsStart;

    if (tag >= 121 && tag <= 127) {
      // Compact constructor 0-6
      constructorTag = BigInteger.valueOf(tag - 121);
      argsStart = pos;
    } else if (tag >= 1280 && tag <= 1400) {
      // Alternative constructor 7-127
      constructorTag = BigInteger.valueOf(tag - 1280 + 7);
      argsStart = pos;
    } else if (tag == 102) {
      // General constructor: array of [tag, args]
      if (pos >= cbor.length) {
        throw new IllegalArgumentException(
            "unConstrData: unexpected end of data for general constructor");
      }
      int arrHeader = cbor[pos++] & 0xFF;
      if ((arrHeader >> 5) != 4 || (arrHeader & 0x1F) != 2) {
        throw new IllegalArgumentException(
            "unConstrData: general constructor must have array of 2");
      }

      // Decode constructor tag — keep the full BigInteger (no long truncation).
      int[] posRef = new int[] {pos};
      constructorTag = decodeCborInteger(cbor, posRef);
      argsStart = posRef[0];
    } else {
      throw new IllegalArgumentException("unConstrData: not a constructor (tag " + tag + ")");
    }

    // Decode the list of arguments
    List<UplcAst.Const> args = decodeCborArrayElements(cbor, argsStart);

    return new UplcAst.Const.ProtoPair(
        new UplcAst.Const.IntegerValue(constructorTag), new UplcAst.Const.ProtoList(args));
  }

  static UplcAst.Const.ProtoList decodeCborMap(byte[] cbor) {
    if (cbor.length == 0) {
      throw new IllegalArgumentException("unMapData: empty data");
    }
    int pos = 0;
    int initial = cbor[pos++] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;

    if (majorType != 5) {
      throw new IllegalArgumentException(
          "unMapData: expected map (major type 5), got " + majorType);
    }

    long numPairs;
    if (additional == 31) {
      numPairs = Long.MAX_VALUE; // indefinite map — sentinel, terminated by a break below
    } else {
      int[] lenRef = {pos};
      numPairs = decodeCborLength(cbor, lenRef, additional);
      pos = lenRef[0];
      // AR2-24: >= 2^63 pairs wraps negative as a long, which would make the loop below run zero
      // times and return an EMPTY map — `0x5b FFFFFFFFFFFFFFFF` decoding as `Map []`. The array
      // path already refuses this (see decodeCborArrayElements); the map path did not.
      if (numPairs < 0) {
        throw new IllegalArgumentException("unMapData: map length exceeds the signed 64-bit bound");
      }
    }

    List<UplcAst.Const> pairList = new ArrayList<>();
    boolean sawBreak = false;
    for (long i = 0; i < numPairs; i++) {
      // AR2-24: running out of input mid-map is a DECODE FAILURE, not a short map. Upstream reads a
      // definite-length map with `decodeSequenceLenN … n decodePair`
      // (IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4,
      // plutus-core/plutus-core/src/PlutusCore/Data.hs:277-283), which runs the pair decoder
      // exactly n times and fails on end-of-input; the indefinite form uses
      // `decodeSequenceLenIndef`, which requires the break. bean's loop carried
      // `&& pos < cbor.length`, so a map header promising N pairs over truncated bytes silently
      // yielded fewer — the same silent-truncation class the array path closed under -42.
      if (pos >= cbor.length) {
        if (additional == 31) {
          throw new IllegalArgumentException(
              "unMapData: indefinite-length map is not terminated by a break");
        }
        throw new IllegalArgumentException(
            "unMapData: map claims "
                + numPairs
                + " pairs but the data ends after "
                + pairList.size());
      }
      // Check for break in indefinite-length map
      if (additional == 31 && (cbor[pos] & 0xFF) == 0xFF) {
        pos++;
        sawBreak = true;
        break;
      }

      // Read key
      int keyStart = pos;
      int[] posRef = new int[] {pos};
      skipCborValue(cbor, posRef);
      pos = posRef[0];
      int keyEnd = pos;
      byte[] keyCbor = java.util.Arrays.copyOfRange(cbor, keyStart, keyEnd);

      // Read value
      int valStart = pos;
      posRef[0] = pos;
      skipCborValue(cbor, posRef);
      pos = posRef[0];
      int valEnd = pos;
      byte[] valCbor = java.util.Arrays.copyOfRange(cbor, valStart, valEnd);

      pairList.add(
          new UplcAst.Const.ProtoPair(
              new UplcAst.Const.DataValue(keyCbor), new UplcAst.Const.DataValue(valCbor)));
    }
    if (additional == 31 && !sawBreak) {
      throw new IllegalArgumentException(
          "unMapData: indefinite-length map is not terminated by a break");
    }

    return new UplcAst.Const.ProtoList(pairList);
  }

  static UplcAst.Const.ProtoList decodeCborList(byte[] cbor) {
    if (cbor.length == 0) {
      throw new IllegalArgumentException("unListData: empty data");
    }
    int pos = 0;
    int initial = cbor[pos++] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;

    if (majorType != 4) {
      throw new IllegalArgumentException(
          "unListData: expected array (major type 4), got " + majorType);
    }

    List<UplcAst.Const> elements;
    if (additional == 31) {
      // Indefinite array
      elements = new ArrayList<>();
      while (pos < cbor.length && (cbor[pos] & 0xFF) != 0xFF) {
        int itemStart = pos;
        int[] posRef = new int[] {pos};
        skipCborValue(cbor, posRef);
        pos = posRef[0];
        byte[] itemCbor = java.util.Arrays.copyOfRange(cbor, itemStart, pos);
        elements.add(new UplcAst.Const.DataValue(itemCbor));
      }
      // AR2-24: the break is MANDATORY. Upstream decodes an indefinite list with
      // `decodeSequenceLenIndef` (Data.hs:271-275), which terminates only on a break token and
      // fails on end-of-input; bean returned the prefix it had managed to read, so a truncated
      // indefinite list silently became a shorter list a script could destructure.
      if (pos >= cbor.length || (cbor[pos] & 0xFF) != 0xFF) {
        throw new IllegalArgumentException(
            "unListData: indefinite-length array is not terminated by a break");
      }
      pos++; // skip break
    } else {
      // decodeCborArrayElements re-reads the array header itself, so pass its
      // position (0), not the position past it.
      elements = decodeCborArrayElements(cbor, 0);
    }

    return new UplcAst.Const.ProtoList(elements);
  }

  private static List<UplcAst.Const> decodeCborArrayElements(byte[] cbor, int pos) {
    // AR2-24: no array header at all is a decode failure, not an empty field list. `d8 79` (tag
    // 121) with nothing after it decoded as `Constr 0 []` — a Constr a script could destructure,
    // conjured out of two bytes. Upstream's decodeConstr runs `decodeListOf decodeData`
    // unconditionally (Data.hs:286-296) and fails on end-of-input.
    if (pos >= cbor.length) {
      throw new IllegalArgumentException("expected CBOR array but the data ends");
    }
    int initial = cbor[pos++] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;

    if (majorType != 4) {
      throw new IllegalArgumentException("expected CBOR array, got major type " + majorType);
    }

    long numElements;
    if (additional < 24) {
      numElements = additional;
    } else if (additional == 31) {
      // Indefinite array
      List<UplcAst.Const> elems = new ArrayList<>();
      while (pos < cbor.length && (cbor[pos] & 0xFF) != 0xFF) {
        int itemStart = pos;
        int[] posRef = new int[] {pos};
        skipCborValue(cbor, posRef);
        pos = posRef[0];
        byte[] itemCbor = java.util.Arrays.copyOfRange(cbor, itemStart, pos);
        elems.add(new UplcAst.Const.DataValue(itemCbor));
      }
      // AR2-24: the break is mandatory — see decodeCborList.
      if (pos >= cbor.length || (cbor[pos] & 0xFF) != 0xFF) {
        throw new IllegalArgumentException(
            "indefinite-length CBOR array is not terminated by a break");
      }
      return elems;
    } else if (additional == 24 && pos < cbor.length) {
      numElements = cbor[pos++] & 0xFF;
    } else if (additional == 25 && pos + 1 < cbor.length) {
      numElements = ((cbor[pos] & 0xFF) << 8) | (cbor[pos + 1] & 0xFF);
      pos += 2;
    } else if (additional == 26 && pos + 3 < cbor.length) {
      numElements =
          ((long) (cbor[pos] & 0xFF) << 24)
              | ((long) (cbor[pos + 1] & 0xFF) << 16)
              | ((long) (cbor[pos + 2] & 0xFF) << 8)
              | (cbor[pos + 3] & 0xFF);
      pos += 4;
    } else if (additional == 27 && pos + 7 < cbor.length) {
      // BEAN-AR-20260818-42: an 8-byte length header is legal CBOR and upstream ACCEPTS it, so
      // rejecting it was a false-reject — bean refusing a script the network evaluates.
      //
      // Established at bean's pinned plutus rev 252301cbb7: PlutusCore.Data.decodeData reads array
      // and map headers with CBOR.decodeListLenOrIndef / decodeMapLenOrIndef and integers with
      // CBOR.decodeInteger — the PLAIN cborg decoders. There is no decodeCanonical* anywhere in that
      // module, so cborg accepts any valid width, including the non-canonical 8-byte form for a
      // small count.
      numElements =
          ((long) (cbor[pos] & 0xFF) << 56)
              | ((long) (cbor[pos + 1] & 0xFF) << 48)
              | ((long) (cbor[pos + 2] & 0xFF) << 40)
              | ((long) (cbor[pos + 3] & 0xFF) << 32)
              | ((long) (cbor[pos + 4] & 0xFF) << 24)
              | ((long) (cbor[pos + 5] & 0xFF) << 16)
              | ((long) (cbor[pos + 6] & 0xFF) << 8)
              | (cbor[pos + 7] & 0xFF);
      pos += 8;
      if (numElements < 0) {
        // >= 2^63 elements can never be satisfied. Rejecting beats letting it wrap negative, which
        // would make the element loop below run zero times and return an EMPTY Constr — the silent
        // truncation this same finding is about, reintroduced through the back door.
        throw new IllegalArgumentException(
            "unConstrData: array length exceeds the signed 64-bit bound");
      }
    } else {
      throw new IllegalArgumentException("unConstrData: invalid array length encoding");
    }

    List<UplcAst.Const> elems = new ArrayList<>();
    int[] posRef = new int[] {pos};
    for (long i = 0; i < numElements; i++) {
      if (posRef[0] >= cbor.length) {
        // BEAN-AR-20260818-42: this loop used to carry `&& posRef[0] < cbor.length` as a condition,
        // so a Constr whose header promised N fields but whose bytes ran out returned FEWER fields
        // and no error at all. A script destructuring it then saw a short field list and evaluated
        // to something, instead of failing — a silently wrong answer from truncated input, which is
        // strictly worse than a rejection whichever way the canonicity question above resolves.
        throw new IllegalArgumentException(
            "unConstrData: Constr claims "
                + numElements
                + " fields but the data ends after "
                + elems.size());
      }
      int itemStart = posRef[0];
      skipCborValue(cbor, posRef);
      byte[] itemCbor = java.util.Arrays.copyOfRange(cbor, itemStart, posRef[0]);
      elems.add(new UplcAst.Const.DataValue(itemCbor));
    }
    return elems;
  }

  // ===========================================================================
  // Data classification (for chooseData)
  // ===========================================================================

  /**
   * Classifies a CBOR-encoded Data value.
   *
   * <p>Exhaustive over the five real Plutus {@code Data} constructors ({@code Constr}/{@code
   * Map}/{@code List}/{@code I}/{@code B}) — every shape below is one of those, matching upstream's
   * exhaustive {@code case d of Constr{} -> ...; Map{} -> ...; List{} -> ...; I{} -> ...; B{} ->
   * ...} pattern match ({@code IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4},
   * {@code plutus-core/plutus-core/src/PlutusCore/Default/Builtins.hs:1726-1732}), which has no
   * default case because upstream's {@code Data} is a validated ADT, never raw bytes. bean instead
   * stores {@code Data} as unvalidated CBOR (see {@code UplcFlatDecoder}'s {@code DATA} case /
   * {@code UplcParser.parseDataValue}), so a crafted {@code con data #<hex>} literal can reach this
   * classifier with a byte sequence that is <em>not</em> a valid Data shape (CBOR major type 3
   * text-string, major type 7 bool/float/simple, or an unrecognised major-type-6 tag). Upstream's
   * {@code decodeData}/{@code decodeConstr} ({@code PlutusCore/Data.hs:194-208,270-286}) reject
   * exactly those same shapes with a hard decode failure — and {@code Data}'s {@code Flat} instance
   * is derived {@code via FlatViaSerialise} ({@code PlutusCore/FlatInstances.hs:126}), so upstream
   * runs that validating decode the moment such a literal is flat-decoded, failing the whole
   * script's decode before evaluation ever starts. bean cannot reject that early within this method
   * (decode-time Data validation is a separate, broader change — out of scope here), but it must
   * still fail the evaluation rather than silently misclassifying the malformed bytes as an integer
   * (BEAN-AR-20260818-06).
   *
   * @return index into the branch array: 1 = constr, 2 = map, 3 = list, 4 = integer, 5 = bytestring
   * @throws CekMachine.CekException if {@code cbor} is not a well-formed Plutus Data CBOR shape
   */
  static int classifyData(byte[] cbor) {
    if (cbor.length == 0) {
      throw new CekMachine.CekException("classifyData: empty CBOR is not a valid Data shape");
    }
    int initial = cbor[0] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;

    return switch (majorType) {
      case 0, 1 -> 4; // integer
      case 2 -> 5; // bytestring
      case 4 -> 3; // list (array)
      case 5 -> 2; // map
      case 6 -> {
        // Read the CBOR tag value (inline for ai<24, 1-byte for 24, 2-byte for 25).
        // Plutus Data uses: tag 2/3 = bignum integer; tags 121-127 / 1280-1400 /
        // 102 = Constr. (There are NO "iData/bData/list/mapData wrapper" tags.)
        // Every definite tag width, not just 1 and 2 bytes: upstream reads the tag with
        // `CBOR.decodeTag64` (Data.hs:288), i.e. cborg's plain decoder, which accepts the 4- and
        // 8-byte forms too. Refusing them was a FALSE REJECT — `da 00000079 80` is `Constr 0 []`
        // upstream and threw here — the same non-canonical-header direction the -42 remediation
        // settled for array lengths.
        long tag;
        try {
          tag = decodeCborLength(cbor, new int[] {1}, additional);
        } catch (RuntimeException e) {
          throw new CekMachine.CekException(
              "classifyData: truncated/unrecognised CBOR tag encoding is not a valid Data shape");
        }
        // An 8-byte tag in [2^63, 2^64) comes back as a negative long. No such tag is a Data tag,
        // so it falls through to the "not a valid Data Constr/bignum tag" verdict below — which is
        // exactly upstream's `fail ("Unrecognized tag " ++ show t)`.
        if (tag == 2 || tag == 3) {
          yield 4; // bignum → integer
        }
        if ((tag >= 121 && tag <= 127) || (tag >= 1280 && tag <= 1400) || tag == 102) {
          yield 1; // Constr
        }
        throw new CekMachine.CekException(
            "classifyData: CBOR tag " + tag + " is not a valid Data Constr/bignum tag");
      }
      default ->
          throw new CekMachine.CekException(
              "classifyData: CBOR major type " + majorType + " is not a valid Data shape");
    };
  }

  // ===========================================================================
  // skipCborValue: advances position past one CBOR value
  // ===========================================================================

  static void skipCborValue(byte[] data, int[] posRef) {
    skipCborValue(data, posRef, 0);
  }

  private static void skipCborValue(byte[] data, int[] posRef, int depth) {
    // F6: explicit nesting cap, for parity with equalsData/serialiseData (both MAX_DATA_DEPTH).
    // Not wire-reachable today (this runs only inside budget-gated CEK eval on the DeepStack
    // thread,
    // over a Data buffer bounded by maxTxSize), but a counter is cheaper than relying on the stack.
    if (depth > MAX_DATA_DEPTH) {
      throw new CekMachine.CekException("skipCborValue: CBOR nesting exceeds " + MAX_DATA_DEPTH);
    }
    int pos = posRef[0];
    if (pos >= data.length) return;

    int initial = data[pos++] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;

    long len = readCborLength(data, pos, additional);
    // The readCborLength implicitly advances pos internally;
    // we need to know where the value body starts.
    // Let's compute: the header is 1 byte + extra bytes for length encoding.

    switch (majorType) {
      case 0, 1 -> {
        // unsigned/negative int: pos was already advanced by readCborLength
        posRef[0] = pos + sizeOfAdditional(additional);
      }
      case 2, 3 -> {
        // byte / text string
        if (additional == 31) {
          // indefinite-length: skip definite chunks until the break
          pos = posHeaderEnd(pos, additional);
          while (pos < data.length && (data[pos] & 0xFF) != 0xFF) {
            posRef[0] = pos;
            skipCborValue(data, posRef, depth + 1);
            pos = posRef[0];
          }
          if (pos < data.length && (data[pos] & 0xFF) == 0xFF) {
            pos++; // skip break
          }
          posRef[0] = pos;
        } else {
          posRef[0] = posHeaderEnd(pos, additional) + (int) len;
        }
      }
      case 4 -> {
        // array: skip each element
        pos = posHeaderEnd(pos, additional);
        if (additional == 31) {
          // indefinite: skip until break
          while (pos < data.length && (data[pos] & 0xFF) != 0xFF) {
            posRef[0] = pos;
            skipCborValue(data, posRef, depth + 1);
            pos = posRef[0];
          }
          if (pos < data.length && (data[pos] & 0xFF) == 0xFF) {
            pos++; // skip break
          }
          posRef[0] = pos;
        } else {
          posRef[0] = pos;
          for (long i = 0; i < len && posRef[0] < data.length; i++) {
            skipCborValue(data, posRef, depth + 1);
          }
        }
      }
      case 5 -> {
        // map: skip each key-value pair
        pos = posHeaderEnd(pos, additional);
        if (additional == 31) {
          while (pos < data.length && (data[pos] & 0xFF) != 0xFF) {
            posRef[0] = pos;
            skipCborValue(data, posRef, depth + 1); // key
            skipCborValue(data, posRef, depth + 1); // value
            pos = posRef[0];
          }
          if (pos < data.length && (data[pos] & 0xFF) == 0xFF) {
            pos++;
          }
          posRef[0] = pos;
        } else {
          posRef[0] = pos;
          for (long i = 0; i < len * 2 && posRef[0] < data.length; i++) {
            skipCborValue(data, posRef, depth + 1);
          }
        }
      }
      case 6 -> {
        // tag: skip the tagged value
        posRef[0] = posHeaderEnd(pos, additional);
        skipCborValue(data, posRef, depth + 1);
      }
      case 7 -> {
        // simple/float/break
        if (additional < 20 || additional == 20) {
          // simple value or false
          posRef[0] = posHeaderEnd(pos, additional);
        } else if (additional == 21) {
          // true
          posRef[0] = posHeaderEnd(pos, additional);
        } else if (additional == 22) {
          // null
          posRef[0] = posHeaderEnd(pos, additional);
        } else if (additional == 23) {
          // undefined
          posRef[0] = posHeaderEnd(pos, additional);
        } else if (additional == 25) {
          // half-precision float (2 bytes)
          posRef[0] = posHeaderEnd(pos, additional) + 2;
        } else if (additional == 26) {
          // single-precision float (4 bytes)
          posRef[0] = posHeaderEnd(pos, additional) + 4;
        } else if (additional == 27) {
          // double-precision float (8 bytes)
          posRef[0] = posHeaderEnd(pos, additional) + 8;
        } else if (additional == 31) {
          // break
          posRef[0] = posHeaderEnd(pos, additional);
        } else {
          // other (unassigned)
          posRef[0] = posHeaderEnd(pos, additional);
        }
      }
    }
  }

  private static long readCborLength(byte[] data, int pos, int additional) {
    if (additional < 24) return additional;
    if (additional == 24 && pos < data.length) return data[pos] & 0xFF;
    if (additional == 25 && pos + 1 < data.length)
      return ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
    if (additional == 26 && pos + 3 < data.length)
      return ((long) (data[pos] & 0xFF) << 24)
          | ((long) (data[pos + 1] & 0xFF) << 16)
          | ((long) (data[pos + 2] & 0xFF) << 8)
          | (data[pos + 3] & 0xFF);
    if (additional == 27 && pos + 7 < data.length)
      return ((long) (data[pos] & 0xFF) << 56)
          | ((long) (data[pos + 1] & 0xFF) << 48)
          | ((long) (data[pos + 2] & 0xFF) << 40)
          | ((long) (data[pos + 3] & 0xFF) << 32)
          | ((long) (data[pos + 4] & 0xFF) << 24)
          | ((long) (data[pos + 5] & 0xFF) << 16)
          | ((long) (data[pos + 6] & 0xFF) << 8)
          | (data[pos + 7] & 0xFF);
    return additional; // 31 (indefinite) or other
  }

  private static int posHeaderEnd(int pos, int additional) {
    if (additional < 24) return pos;
    if (additional == 24) return pos + 1;
    if (additional == 25) return pos + 2;
    if (additional == 26) return pos + 4;
    if (additional == 27) return pos + 8;
    return pos;
  }

  private static int sizeOfAdditional(int additional) {
    if (additional < 24) return 0;
    if (additional == 24) return 1;
    if (additional == 25) return 2;
    if (additional == 26) return 4;
    if (additional == 27) return 8;
    return 0;
  }

  // ===========================================================================
  // Canonical Data re-encoding (serialiseData)
  // ===========================================================================

  /**
   * Re-encode a Plutus {@code Data} CBOR value into its canonical form, matching {@code
   * PlutusCore.Data.encodeData}: {@code Constr 0..6} → CBOR tag {@code 121+i}; {@code 7..127} → tag
   * {@code 1280+(i-7)}; otherwise → tag {@code 102}, {@code [i, fields]}. A Constr field list and a
   * {@code List} are encoded INDEFINITE ({@code 0x9f … 0xff}) when non-empty, DEFINITE {@code 0x80}
   * when empty. A {@code Map} is a definite-length map. An integer is minimal, or a tag-2/3 bignum
   * when it exceeds 64 bits. A byte string ≤64 bytes is single, else 64-byte indefinite chunks.
   * Idempotent on already-canonical input.
   */
  static byte[] canonicalizeData(byte[] cbor) {
    return canonicalizeData(cbor, 0);
  }

  private static byte[] canonicalizeData(byte[] cbor, int depth) {
    if (depth > MAX_DATA_DEPTH) {
      throw new CekMachine.CekException("serialiseData: Data nesting exceeds " + MAX_DATA_DEPTH);
    }
    return switch (classifyData(cbor)) {
      case 1 -> { // Constr
        UplcAst.Const.ProtoPair p = decodeCborConstr(cbor);
        BigInteger tag = ((UplcAst.Const.IntegerValue) p.fst()).value();
        List<byte[]> fields = new ArrayList<>();
        for (UplcAst.Const e : ((UplcAst.Const.ProtoList) p.snd()).elements()) {
          fields.add(canonicalizeData(((UplcAst.Const.DataValue) e).cbor(), depth + 1));
        }
        yield canonicalConstr(tag, fields);
      }
      case 2 -> { // Map (definite-length)
        List<UplcAst.Const> entries = decodeCborMap(cbor).elements();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] header = new byte[headerSize(entries.size())];
        encodeCborHeader(header, 0, 5, entries.size());
        out.writeBytes(header);
        for (UplcAst.Const e : entries) {
          UplcAst.Const.ProtoPair kv = (UplcAst.Const.ProtoPair) e;
          out.writeBytes(canonicalizeData(((UplcAst.Const.DataValue) kv.fst()).cbor(), depth + 1));
          out.writeBytes(canonicalizeData(((UplcAst.Const.DataValue) kv.snd()).cbor(), depth + 1));
        }
        yield out.toByteArray();
      }
      case 3 -> { // List
        List<byte[]> elems = new ArrayList<>();
        for (UplcAst.Const e : decodeCborList(cbor).elements()) {
          elems.add(canonicalizeData(((UplcAst.Const.DataValue) e).cbor(), depth + 1));
        }
        yield canonicalArray(elems);
      }
      case 4 -> encodeCborInteger(decodeCborInteger(cbor)); // minimal / tag-2|3 bignum
      case 5 -> canonicalBytes(decodeCborByteString(cbor));
      default -> cbor;
    };
  }

  /** Canonical {@code Constr} head + its (already-canonical) field encodings. */
  private static byte[] canonicalConstr(BigInteger tag, List<byte[]> fields) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    if (tag.signum() >= 0 && tag.compareTo(SEVEN) < 0) {
      out.write(0xD8);
      out.write(121 + tag.intValueExact());
    } else if (tag.compareTo(SEVEN) >= 0 && tag.compareTo(ONE_TWENTY_EIGHT) < 0) {
      int ct = 1280 + (tag.intValueExact() - 7);
      out.write(0xD9);
      out.write((ct >> 8) & 0xff);
      out.write(ct & 0xff);
    } else {
      out.write(0xD8);
      out.write(102);
      out.write(0x82); // [tag, fields]
      out.writeBytes(encodeCborInteger(tag));
    }
    out.writeBytes(canonicalArray(fields));
    return out.toByteArray();
  }

  /**
   * A Plutus {@code Data} array: indefinite ({@code 0x9f … 0xff}) if non-empty, else {@code 0x80}.
   */
  private static byte[] canonicalArray(List<byte[]> items) {
    if (items.isEmpty()) {
      return new byte[] {(byte) 0x80};
    }
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(0x9f);
    for (byte[] it : items) {
      out.writeBytes(it);
    }
    out.write(0xff);
    return out.toByteArray();
  }

  /** A byte string: single CBOR bytes ≤64, else 64-byte indefinite chunks ({@code 0x5f … 0xff}). */
  private static byte[] canonicalBytes(byte[] b) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    if (b.length <= 64) {
      byte[] header = new byte[headerSize(b.length)];
      encodeCborHeader(header, 0, 2, b.length);
      out.writeBytes(header);
      out.writeBytes(b);
      return out.toByteArray();
    }
    out.write(0x5f); // indefinite-length byte string
    for (int off = 0; off < b.length; off += 64) {
      int len = Math.min(64, b.length - off);
      byte[] header = new byte[headerSize(len)];
      encodeCborHeader(header, 0, 2, len);
      out.writeBytes(header);
      out.write(b, off, len);
    }
    out.write(0xff);
    return out.toByteArray();
  }
}
