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
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Re-encode a ledger value the way a stock node's {@code EncCBOR} writes it (WS80, owner decision
 * 2026-10-01: N2C answers are encoded at serve time exactly as a stock node encodes them).
 *
 * <p>A stock node keeps few values as bytes. It decodes a transaction output, a proposal, the
 * protocol parameters or a pool's relays into Haskell values, and a local-state query answers with
 * those values encoded again. A {@link Shape} describes one such type: it reads a value in any form
 * the node's decoder accepts and writes the single form its encoder produces. The rules,
 * cardano-ledger {@code a8202cd7f3}, {@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/}:
 *
 * <ul>
 *   <li>integers and lengths in their shortest head ({@code cborg}); text and bytes definite;
 *   <li>a record ({@code Rec}, {@code encodeListLen n}) or a sum ({@code Sum}) is a definite array
 *       ({@code Encoding/Coders.hs:192-200}) — read here in either indefinite form too, including
 *       the header-first {@code 9f ff f1 … fk} that {@code RecD} accepts below decoder version 12
 *       (WS75);
 *   <li>a list, sequence or map is definite up to 23 entries and indefinite above ({@code
 *       Encoding/Encoder.hs:397-407} {@code encodeMap}, {@code :433-443}, {@code :458-466} {@code
 *       variableListLenEncoding}, {@code :499-508} {@code encodeList}); a map's entries and a set's
 *       elements follow the Haskell {@code Ord} of the key type, not byte order;
 *   <li>a set is tag 258 then that list ({@code Encoder.hs:479-490}, version 9 and later);
 *   <li>a bounded rational is tag 30 over the reduced fraction: the decoder builds {@code n % d}
 *       ({@code Plain.hs:159-167}) and the encoder writes {@code numerator}/{@code denominator}
 *       ({@code Plain.hs:173-178}).
 * </ul>
 *
 * <p>Values a stock node keeps as bytes (a timelock's {@code MemoBytes}, an inline datum's {@code
 * BinaryData}) are copied ({@link #RAW}).
 */
public final class StockCbor {

  private StockCbor() {}

  /** The largest container {@code cardano-ledger-binary} still writes definite. */
  public static final int LENGTH_THRESHOLD = 23; // Encoder.hs:440-443

  private static final int SET_TAG = 258;
  private static final int RATIONAL_TAG = 30;

  /** Reads one value from {@code in} and writes the stock node's encoding of it to {@code out}. */
  @FunctionalInterface
  public interface Shape {
    void copy(CborReader in, CborWriter out);
  }

  /**
   * The stock node's encoding of {@code held}, a single value of {@code shape}. Throws {@link
   * CborException} when {@code held} is not one well-formed value of that shape.
   */
  public static byte[] reencode(Shape shape, byte[] held) {
    CborWriter out = new CborWriter(held.length + 16);
    reencodeInto(shape, held, out);
    return out.toByteArray();
  }

  /**
   * As {@link #reencode(Shape, byte[])} but appending to {@code out} instead of allocating the
   * result: a caller embedding the stock value inside a larger encoding avoids the intermediate
   * copy.
   */
  public static void reencodeInto(Shape shape, byte[] held, CborWriter out) {
    CborReader in = new CborReader(MemorySegment.ofArray(held));
    shape.copy(in, out);
    if (in.hasRemaining()) {
      throw new CborException("trailing bytes after the value");
    }
  }

  // ---- primitives -------------------------------------------------------------------------------

  /** An unsigned integer up to 2^64-1 ({@code Word*}, {@code Coin}, an epoch). */
  public static final Shape UINT = (in, out) -> out.writeUInt(in.readUInt());

  /** A signed integer ({@code Integer}, {@code Int64}); bignums are not used by these types. */
  public static final Shape INT = (in, out) -> out.writeInteger(in.readBigInteger());

  /** A byte string (hash, key, address, plutus script), definite. */
  public static final Shape BYTES = (in, out) -> out.writeBytes(in.readByteString());

  /** A text string ({@code Url}, {@code DnsName}), definite. */
  public static final Shape TEXT = (in, out) -> out.writeText(in.readTextString());

  /** A value the stock node keeps as bytes: copied as held. */
  public static final Shape RAW =
      (in, out) -> out.writeEncoded(CborSegments.bytes(in.readRawItem()));

  /**
   * A {@code BoundedRatio} ({@code UnitInterval}, {@code NonNegativeInterval}, {@code
   * PositiveInterval}): tag 30 over the reduced fraction (see the class doc). The tag is optional
   * on input. A term is read as {@code decodeInteger} reads it below decoder version 12 ({@link
   * #readInteger}), a bignum included, so a value has one encoding whatever the spelling of its
   * terms.
   */
  public static final Shape RATIONAL =
      (in, out) -> {
        if (in.peekMajorType() == 6) {
          long tag = in.readTag();
          if (tag != RATIONAL_TAG) {
            throw new CborException("expected rational tag 30, found " + tag);
          }
        }
        BigInteger[] nd = new BigInteger[2];
        readFields(in, 2, i -> nd[i] = readInteger(in));
        BigInteger gcd = nd[0].gcd(nd[1]);
        if (gcd.signum() == 0) {
          throw new CborException("rational 0/0");
        }
        if (nd[1].signum() == 0) { // AD95: decodeRational fails a zero denominator
          throw new CborException("rational zero denominator");
        }
        if (nd[1].signum() < 0) {
          gcd = gcd.negate(); // Haskell's (%) keeps the sign on the numerator
        }
        out.writeTag(RATIONAL_TAG)
            .writeArrayHeader(2)
            .writeInteger(nd[0].divide(gcd))
            .writeInteger(nd[1].divide(gcd));
      };

  /**
   * An integer as cardano-ledger's {@code decodeInteger} reads it, which is cborg's: major type 0
   * or 1 in any width, or a bignum, the one-byte head {@code 0xC2} ({@code n}) or {@code 0xC3}
   * ({@code -1 - n}) over a <em>definite</em> byte string of the big-endian magnitude (cborg {@code
   * tryConsumeInteger} and {@code tryConsumeBytes}, {@code Codec/CBOR/Read.hs:1757-1885} at cborg
   * 0.2.10.0). The terms of a ratio below decoder version 12 ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168} at {@code a8202cd7f3});
   * the same domain as {@link ConwayCbor#readRational(CborReader)}'s terms.
   */
  static BigInteger readInteger(CborReader in) {
    if (in.peekMajorType() != 6) {
      return in.readBigInteger(); // major type 0 or 1; any other is the reader's CborException
    }
    int head = in.copyBytes(in.position(), in.position() + 1)[0] & 0xFF;
    if (head != 0xC2 && head != 0xC3) {
      throw new CborException("expected an integer, found a tag that is not a bignum");
    }
    in.readTag();
    if (in.peekMajorType() != 2) {
      throw new CborException("a bignum must hold a byte string");
    }
    BigInteger magnitude = new BigInteger(1, CborSegments.bytes(in.readByteStringDefinite()));
    return head == 0xC2 ? magnitude : magnitude.negate().subtract(BigInteger.ONE);
  }

  /** {@code encodeNullStrictMaybe}: {@code null} or the value. */
  public static Shape nullable(Shape shape) {
    return (in, out) -> {
      if (in.peekMajorType() == 7) { // no wrapped shape here is a simple value: this is null
        in.readNull();
        out.writeNull();
      } else {
        shape.copy(in, out);
      }
    };
  }

  /** A record of fixed fields, written as a definite array. */
  public static Shape rec(Shape... fields) {
    return (in, out) -> {
      out.writeArrayHeader(fields.length);
      readFields(in, fields.length, i -> fields[i].copy(in, out));
    };
  }

  /**
   * A sum {@code [tag, fields…]}: {@code arms[tag]} are the fields of that constructor. Written as
   * a definite array of {@code 1 + fields}.
   */
  public static Shape sum(Shape[]... arms) {
    return (in, out) -> {
      long n = in.readArrayHeader();
      long tag = in.readUInt();
      if (tag < 0 || tag >= arms.length || arms[(int) tag] == null) {
        throw new CborException("unknown constructor tag " + tag);
      }
      Shape[] fields = arms[(int) tag];
      if (n >= 0 && n != 1 + fields.length) {
        throw new CborException("constructor " + tag + ": expected " + (1 + fields.length));
      }
      out.writeArrayHeader(1 + fields.length).writeUInt(tag);
      for (Shape f : fields) {
        f.copy(in, out);
      }
      if (n < 0 && !in.tryReadBreak()) {
        throw new CborException("constructor " + tag + ": missing break");
      }
    };
  }

  /** {@code encodeList} / {@code encodeSeq} / {@code encodeStrictSeq}: order kept. */
  public static Shape list(Shape element) {
    return (in, out) -> {
      List<byte[]> items = new ArrayList<>();
      forEachItem(in, in.readArrayHeader(), () -> items.add(one(element, in)));
      writeList(out, items);
    };
  }

  /** {@code encodeSet}: tag 258 (optional on input), sorted by {@code order}, duplicates merged. */
  public static Shape set(Shape element, Comparator<byte[]> order) {
    return (in, out) -> {
      if (in.peekMajorType() == 6) {
        long tag = in.readTag();
        if (tag != SET_TAG) {
          throw new CborException("expected set tag 258, found " + tag);
        }
      }
      TreeMap<byte[], byte[]> items = new TreeMap<>(order);
      forEachItem(
          in,
          in.readArrayHeader(),
          () -> {
            byte[] item = one(element, in);
            items.put(item, item);
          });
      out.writeTag(SET_TAG);
      writeList(out, new ArrayList<>(items.values()));
    };
  }

  /** {@code encodeOSet}: tag 258 (optional on input), insertion order preserved. */
  public static Shape oset(Shape element) {
    return (in, out) -> {
      if (in.peekMajorType() == 6) {
        long tag = in.readTag();
        if (tag != SET_TAG) {
          throw new CborException("expected set tag 258, found " + tag);
        }
      }
      List<byte[]> items = new ArrayList<>();
      forEachItem(in, in.readArrayHeader(), () -> items.add(one(element, in)));
      out.writeTag(SET_TAG);
      writeList(out, items);
    };
  }

  /** {@code encodeMap}: entries sorted by the key's {@code Ord} ({@code order}). */
  public static Shape map(Shape key, Shape value, Comparator<byte[]> order) {
    return (in, out) -> {
      TreeMap<byte[], byte[]> entries = new TreeMap<>(order);
      forEachItem(
          in,
          in.readMapHeader(),
          () -> {
            byte[] k = one(key, in);
            entries.put(k, one(value, in));
          });
      writeMap(out, entries);
    };
  }

  /**
   * A {@code PParamsUpdate}: the present fields keyed by their update tag, written as a definite
   * map in field order, which for every era here is ascending tag order ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:248-259}).
   */
  public static Shape keyed(Map<Integer, Shape> fields) {
    return (in, out) -> {
      TreeMap<Long, byte[]> present = new TreeMap<>();
      forEachItem(
          in,
          in.readMapHeader(),
          () -> {
            long key = in.readUInt();
            Shape s = key >= 0 && key <= Integer.MAX_VALUE ? fields.get((int) key) : null;
            if (s == null) {
              throw new CborException("unknown protocol parameter update key " + key);
            }
            present.put(key, one(s, in));
          });
      out.writeMapHeader(present.size());
      present.forEach((k, v) -> out.writeUInt(k).writeEncoded(v));
    };
  }

  // ---- key orders (the Haskell Ord of the key type, over its stock encoding) --------------------

  /** {@code Word*} keys: numeric. */
  public static final Comparator<byte[]> UINT_ORDER = Comparator.comparing(StockCbor::readUnsigned);

  /** Hash, key-hash and asset-name keys: unsigned byte order of the content. */
  public static final Comparator<byte[]> BYTES_ORDER =
      (a, b) -> Arrays.compareUnsigned(bytesContent(a), bytesContent(b));

  /**
   * {@code Credential} keys ({@code [0, keyhash]} / {@code [1, scripthash]}): the derived {@code
   * Ord} puts {@code ScriptHashObj} before {@code KeyHashObj}, then the hash ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:98-101}).
   */
  public static final Comparator<byte[]> CREDENTIAL_ORDER =
      (a, b) -> {
        CborReader ra = new CborReader(MemorySegment.ofArray(a));
        CborReader rb = new CborReader(MemorySegment.ofArray(b));
        ra.readArrayHeader();
        rb.readArrayHeader();
        int byKind = Long.compare(rb.readUInt(), ra.readUInt()); // script (1) before key (0)
        return byKind != 0
            ? byKind
            : Arrays.compareUnsigned(
                CborSegments.bytes(ra.readByteString()), CborSegments.bytes(rb.readByteString()));
      };

  /**
   * {@code AccountAddress} keys (a reward address, header {@code 111s000n} then the hash): {@code
   * Ord} by network ({@code Testnet} before {@code Mainnet}), then the credential, script before
   * key ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Address.hs:183-191}; {@code
   * BaseTypes.hs:885-888}).
   */
  public static final Comparator<byte[]> ACCOUNT_ADDRESS_ORDER =
      (a, b) -> {
        byte[] x = bytesContent(a);
        byte[] y = bytesContent(b);
        int byNetwork = Integer.compare(x[0] & 0x0f, y[0] & 0x0f);
        if (byNetwork != 0) {
          return byNetwork;
        }
        int byKind = Integer.compare(y[0] & 0x10, x[0] & 0x10); // script (bit 4 set) first
        return byKind != 0 ? byKind : Arrays.compareUnsigned(x, 1, x.length, y, 1, y.length);
      };

  // ---- writers shared with StockTxOut -----------------------------------------------------------

  /** A list in the {@code encodeList} form: definite up to 23 items, indefinite above. */
  static void writeList(CborWriter out, List<byte[]> items) {
    if (items.size() <= LENGTH_THRESHOLD) {
      out.writeArrayHeader(items.size());
    } else {
      out.beginIndefiniteArray();
    }
    items.forEach(out::writeEncoded);
    if (items.size() > LENGTH_THRESHOLD) {
      out.writeBreak();
    }
  }

  /** A map in the {@code encodeMap} form, entries in the given (already sorted) order. */
  static void writeMap(CborWriter out, Map<byte[], byte[]> entries) {
    if (entries.size() <= LENGTH_THRESHOLD) {
      out.writeMapHeader(entries.size());
    } else {
      out.beginIndefiniteMap();
    }
    entries.forEach((k, v) -> out.writeEncoded(k).writeEncoded(v));
    if (entries.size() > LENGTH_THRESHOLD) {
      out.writeBreak();
    }
  }

  /**
   * Read the {@code k} fields of a record whose header is next: definite {@code 8k}, indefinite
   * {@code 9f f1 … fk ff}, or header-first {@code 9f ff f1 … fk}.
   */
  static void readFields(CborReader in, int k, FieldReader field) {
    long n = in.readArrayHeader();
    boolean headerFirst = n < 0 && in.tryReadBreak();
    if (n >= 0 && n != k) {
      throw new CborException("record of " + k + " fields has length " + n);
    }
    for (int i = 0; i < k; i++) {
      field.read(i);
    }
    if (n < 0 && !headerFirst && !in.tryReadBreak()) {
      throw new CborException("record of " + k + " fields: missing break");
    }
  }

  /** Reads field {@code i} of a record. */
  @FunctionalInterface
  interface FieldReader {
    void read(int i);
  }

  /** Iterate the items of a container whose header ({@code n}, or -1) was just read. */
  static void forEachItem(CborReader in, long n, Runnable item) {
    for (long i = 0; n < 0 ? !in.tryReadBreak() : i < n; i++) {
      item.run();
    }
  }

  /** The stock encoding of the next value of {@code shape}, on its own. */
  static byte[] one(Shape shape, CborReader in) {
    CborWriter w = new CborWriter();
    shape.copy(in, w);
    return w.toByteArray();
  }

  private static BigInteger readUnsigned(byte[] encodedUInt) {
    long v = new CborReader(MemorySegment.ofArray(encodedUInt)).readUInt();
    return v >= 0 ? BigInteger.valueOf(v) : BigInteger.valueOf(v).add(BigInteger.ONE.shiftLeft(64));
  }

  private static byte[] bytesContent(byte[] encodedBytes) {
    return CborSegments.bytes(new CborReader(MemorySegment.ofArray(encodedBytes)).readByteString());
  }
}
