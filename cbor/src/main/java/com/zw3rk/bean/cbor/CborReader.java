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
package com.zw3rk.bean.cbor;

import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CharsetDecoder;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

/**
 * A streaming, zero-copy CBOR decoder over a {@link MemorySegment}. The segment may be heap- or
 * off-heap-backed (network/mmap), so the same reader serves wire decoding and on-disk reads.
 * Decoded byte-string payloads are zero-copy slices for the definite-length form and concatenated
 * copies for the indefinite-length form ({@link #readByteString}); raw encoded items are always
 * zero-copy slices over the original bytes ({@link #readRawItem}).
 *
 * <p>Decoding is <em>lenient</em> about minimal-length form: integer/length arguments encoded in a
 * wider-than-necessary form (non-canonical, e.g. {@code 1a 00 00 04 d2} for 1234) are accepted and
 * decoded to their value, matching Cardano's wire decoder (Haskell {@code cborg}; such encodings
 * appear on-chain — see {@code lode/research/cbor/non-canonical-integer-leniency.md}). {@link
 * CborWriter} still <em>encodes</em> canonically, and block/header hashes are taken over the
 * preserved original bytes (CBOR-in-CBOR tag 24), never a re-encoding — so decode leniency never
 * affects a computed hash. Genuinely ill-formed shapes are still rejected (reserved additional-info
 * 28–30). Indefinite-length arrays, maps <em>and strings</em> are accepted: Cardano emits all three
 * on-chain (a live Preview block at slot 114401367 carries an indefinite-length string), so a
 * chain-following decoder must accept what {@code cborg} produces — the same leniency rationale as
 * non-canonical integers (an earlier reject of indefinite-length strings, audit item CBOR-5, wedged
 * the follower on that block; see {@code Regression_cbor_indefinite_length_strings}). The leniency
 * belongs to this generic reader. Below decoder version 12 the typed string positions of a
 * transaction are gated by the grammar walk ({@link TxPartGrammar}, {@link
 * #skipValueDefiniteStrings()}), because upstream refuses the chunked form there.
 *
 * <p>The leniency is about <em>length form</em> only. Where {@code cborg} itself rejects, this
 * reader rejects: invalid UTF-8 in a text string fails the decode rather than being repaired into
 * U+FFFD replacement characters (see {@link #readTextString()}).
 *
 * <h2>Slice lifetime — the aliasing contract (AR4 L-03)</h2>
 *
 * <p>{@link #readByteString()} returns a <em>view</em> of the source for the definite-length form
 * and a <em>fresh copy</em> (concatenated chunks) for the indefinite-length form, while {@link
 * #readRawItem()} always returns a <em>view</em> over the original encoded item bytes, including
 * the indefinite-length framing. Callers must therefore not reason about lifetime from the returned
 * segment alone: the same {@code readByteString} call returns an alias or a copy depending on what
 * the wire happened to carry. <strong>A returned segment is only guaranteed valid for the duration
 * of the decode call that produced it.</strong> To retain bytes beyond that, copy them with {@link
 * CborSegments#bytes(MemorySegment)} — the module's single owning-copy entry point. This is a
 * contract, not a discipline note: {@code :cbor} is a published artifact, so external consumers are
 * bound by it.
 *
 * <p>Violating the contract fails <em>loudly</em>, not silently, for every backing this repository
 * actually uses. The off-heap readers map their source through an {@link java.lang.foreign.Arena}
 * scoped to a try-with-resources block (the snapshot-table and LSM scans), so a retained slice
 * throws {@link IllegalStateException} once the arena closes and {@link
 * java.lang.WrongThreadException} if touched from another thread — the JDK's foreign-memory
 * safety net, which the L-03 note predates. Silent corruption would require a heap array that is
 * <em>reused</em> under a live slice; no decode path in this repository reuses one, and adding a
 * buffer pool in front of a decoder would reintroduce exactly that hazard.
 */
public final class CborReader {

  private final MemorySegment src;
  private final long limit;
  private long pos;

  public CborReader(MemorySegment src) {
    this(src, 0, src.byteSize());
  }

  /**
   * A reader over {@code [offset, limit)} of {@code src}. The window is validated here rather than
   * left to fail later inside a slice: an out-of-bounds window would otherwise surface as an {@link
   * IndexOutOfBoundsException} from the first read, escaping the {@code catch (CborException)}
   * guards that decoding call sites rely on.
   */
  public CborReader(MemorySegment src, long offset, long limit) {
    if (offset < 0 || limit < offset || limit > src.byteSize()) {
      throw new CborException(
          "invalid CBOR window [" + offset + ", " + limit + ") over " + src.byteSize() + " bytes");
    }
    this.src = src;
    this.pos = offset;
    this.limit = limit;
  }

  /** Current read offset within the segment. */
  public long position() {
    return pos;
  }

  /**
   * Copy the original encoded bytes in {@code [start, end)}. Callers use this after decoding a data
   * item when hashes must be computed over the exact inbound representation rather than a canonical
   * re-encoding. Every rejection is a {@link CborException} — a slice wider than a {@code byte[]}
   * can hold included, so no caller sees a raw {@link ArithmeticException} from this module.
   */
  public byte[] copyBytes(long start, long end) {
    if (start < 0 || end < start || end > limit) {
      throw new CborException("invalid CBOR byte slice [" + start + ", " + end + ")");
    }
    long len = end - start;
    if (len > Integer.MAX_VALUE) {
      throw new CborException("CBOR byte slice of " + len + " bytes exceeds the array limit");
    }
    return src.asSlice(start, len).toArray(ValueLayout.JAVA_BYTE);
  }

  /** Whether any bytes remain to be read. */
  public boolean hasRemaining() {
    return pos < limit;
  }

  /** Number of unread bytes. */
  public long remaining() {
    return limit - pos;
  }

  /** Major type (0..7) of the next item, without consuming it. */
  public int peekMajorType() {
    if (pos >= limit) {
      throw new CborUnderflowException("unexpected end of CBOR input");
    }
    return (src.get(ValueLayout.JAVA_BYTE, pos) & 0xFF) >>> 5;
  }

  /**
   * The initial byte of the next item, without consuming it. This is the {@code TokenType} the
   * Haskell {@code cborg} decoder reports ({@code Codec.CBOR.Read.decodeTokenTypeTable}): most
   * additional infos share one token per major type, but an 8-byte definite length is its own token
   * ({@code 0xBB} is {@code TypeMapLen64}, {@code 0xDB} is {@code TypeListLen64}, {@code 0x9B}/{@code
   * 0x5B}/{@code 0x1B} stay {@code TypeListLen}/{@code TypeBytes}/{@code TypeUInt}). A decoder that
   * picks its branch from the token type — rather than the major type — takes the non-map branch
   * for {@code 0xBB}, even though major type 5 says "map".
   */
  public int peekHeadByte() {
    if (pos >= limit) {
      throw new CborUnderflowException("unexpected end of CBOR input");
    }
    return src.get(ValueLayout.JAVA_BYTE, pos) & 0xFF;
  }

  /**
   * Read an unsigned integer (major type 0). Note that values &ge; 2<sup>63</sup> appear as
   * negative {@code long}s because Java's {@code long} is signed; use {@link #readBigInteger()} if
   * the full unsigned 64-bit range is needed.
   */
  public long readUInt() {
    int initial = readRawByte() & 0xFF;
    int major = initial >>> 5;
    if (major != 0) {
      throw new CborException(
          "expected unsigned integer (major type 0) but found major type " + major);
    }
    return readArgument(initial & 0x1F);
  }

  /**
   * Read a signed integer: major type 0 yields {@code n}, major type 1 yields {@code -1 - n}. The
   * value must fit in a {@code long} (bignums, tags 2/3, are not handled here).
   */
  public long readInt() {
    int initial = readRawByte() & 0xFF;
    int major = initial >>> 5;
    if (major != 0 && major != 1) {
      throw new CborException("expected integer (major 0/1) but found major type " + major);
    }
    long arg = readArgument(initial & 0x1F);
    // An argument with the high bit set is ≥ 2^63: too large for major 0 to represent as a signed
    // long, and it would overflow major 1's -1 - arg. (Bignums — tags 2/3 — are out of scope.)
    if (arg < 0) {
      throw new CborException("integer out of signed 64-bit range");
    }
    return major == 0 ? arg : -1L - arg;
  }

  private static final BigInteger TWO_POW_64 = BigInteger.ONE.shiftLeft(64);

  /**
   * Read a CBOR {@code Integer} as an exact {@link BigInteger}: major type 0 (unsigned), major
   * type 1 ({@code -1 - n}), or a bignum — tag 2 (positive, {@code 0xC2 <bstr>}) / tag 3
   * (negative, {@code 0xC3 <bstr>}, value {@code -1 - magnitude}) wrapping the big-endian magnitude
   * byte string. This is cborg/{@code Cardano.Binary decodeInteger}'s domain, and the reader
   * paired with {@link CborWriter#writeInteger(BigInteger)}: values beyond {@code ±2^64} (HardFork
   * {@code RelativeTime} picoseconds on chains older than ~213.5 days, large {@code Rational}
   * components) round-trip exactly. Positions whose upstream grammar admits only major 0/1 terms
   * (e.g. Word64 ledger terms) keep using {@link #readBigInteger()}, which refuses tags.
   */
  public BigInteger readInteger() {
    if (pos < limit && peekMajorType() == 6) {
      long tag = readTag();
      if (tag != 2 && tag != 3) {
        throw new CborException("expected integer bignum tag 2/3 but found tag " + tag);
      }
      byte[] magnitude = readByteString().toArray(ValueLayout.JAVA_BYTE);
      BigInteger n = magnitude.length == 0 ? BigInteger.ZERO : new BigInteger(1, magnitude);
      return tag == 2 ? n : BigInteger.valueOf(-1).subtract(n);
    }
    return readBigInteger();
  }

  /**
   * Read an integer (major 0/1) as an exact {@link BigInteger}. A major-0 value is treated as an
   * <em>unsigned</em> 64-bit number, so {@code 2^63 .. 2^64-1} are positive (not wrapped to a
   * negative {@code long}); a major-1 value is the negative {@code -1 - n}. Asset quantities
   * ({@code positive_coin} on outputs, {@code nonZeroInt64} on mint) need the full unsigned range,
   * which a signed {@code long} cannot hold — using one silently corrupts value conservation.
   * Bignums (tags 2/3) are out of range for asset quantities and are not accepted here; use
   * {@link #readInteger()} where the upstream grammar is a CBOR {@code Integer}.
   */
  public BigInteger readBigInteger() {
    int initial = readRawByte() & 0xFF;
    int major = initial >>> 5;
    if (major != 0 && major != 1) {
      throw new CborException("expected integer (major 0/1) but found major type " + major);
    }
    long arg = readArgument(initial & 0x1F);
    if (major == 1 && arg >= 0) {
      // The common negative-int case needs no BigInteger arithmetic: -1 - arg fits a signed long.
      return BigInteger.valueOf(-1L - arg);
    }
    BigInteger n = arg >= 0 ? BigInteger.valueOf(arg) : BigInteger.valueOf(arg).add(TWO_POW_64);
    return major == 0 ? n : BigInteger.valueOf(-1).subtract(n); // major 1: -1 - n
  }

  /**
   * Read a byte string. A definite-length string is returned as a zero-copy slice of the source; an
   * indefinite-length string ({@code 0x5F} … chunks … {@code 0xFF}) is materialised by
   * concatenating its chunks into a fresh segment (Cardano emits these — see {@link
   * #readIndefiniteString}).
   */
  public MemorySegment readByteString() {
    if (atIndefiniteString(2)) { // 0x5F … chunks … 0xFF
      return MemorySegment.ofArray(readIndefiniteString(2));
    }
    long len = readLength(2);
    long start = pos;
    advance(len);
    return src.asSlice(start, len); // zero-copy slice for the definite-length form (hot path)
  }

  /**
   * Read a byte string's length without materialising its bytes. A definite-length string advances
   * past its bytes and returns the declared length; an indefinite-length string ({@code 0x5F} …
   * chunks … {@code 0xFF}) walks its definite chunks, summing their lengths without allocating a
   * concatenated copy. Chunk framing is validated exactly as {@link #readByteString} validates it.
   */
  public long readByteStringLength() {
    if (pos < limit && (src.get(ValueLayout.JAVA_BYTE, pos) & 0xFF) == 0x5F) {
      pos++; // consume the indefinite-length marker
      long total = 0;
      while (true) {
        int b = readRawByte() & 0xFF;
        if (b == 0xFF) {
          return total; // the break terminates the indefinite-length string
        }
        if ((b >>> 5) != 2 || (b & 0x1F) == 31) {
          throw new CborException(
              "indefinite-length string chunk must be a definite-length string of major type 2");
        }
        long len = readArgument(b & 0x1F);
        if (len < 0 || len > limit - pos) {
          throw new CborUnderflowException(
              "unexpected end of CBOR input: declared length exceeds remaining bytes");
        }
        if (total > Long.MAX_VALUE - len) {
          throw new CborException("indefinite-length string exceeds the supported range");
        }
        advance(len);
        total += len;
      }
    }
    long len = readLength(2);
    advance(len);
    return len;
  }

  /**
   * If the cursor sits on the indefinite-length string marker for {@code major} ({@code
   * (major<<5)|0x1F}: 0x5F byte-string, 0x7F text), consume it and return {@code true}; otherwise
   * leave the cursor and return {@code false}. Shared peek for {@link #readByteString} and {@link
   * #readTextString}.
   */
  private boolean atIndefiniteString(int major) {
    if (pos < limit && (src.get(ValueLayout.JAVA_BYTE, pos) & 0xFF) == ((major << 5) | 0x1F)) {
      pos++; // consume the indefinite marker
      return true;
    }
    return false;
  }

  /**
   * Read a UTF-8 text string (major type 3), definite- or indefinite-length. The indefinite form is
   * validated <em>per chunk</em>, exactly as upstream does — see {@link #readIndefiniteText()}.
   *
   * <p><b>Invalid UTF-8 is rejected, not repaired</b> (audit item A-HIGH-02). {@code new String(…,
   * UTF_8)} silently substitutes U+FFFD for every malformed or unmappable byte sequence, but
   * Cardano's wire decoder (Haskell {@code cborg}, whose {@code decodeString} produces a {@code
   * Text}) <em>fails the whole decode</em> on invalid UTF-8. Substituting would make bean accept —
   * and, as a block producer, forge — a transaction the network rejects, and would additionally
   * corrupt any length check taken on the decoded string: one malformed byte becomes a 3-byte
   * U+FFFD, so a Cardano tx-metadata text just under the 64-byte limit can be inflated past it (or
   * an over-limit one shrunk under it). We therefore decode through a {@link CharsetDecoder} with
   * {@link CodingErrorAction#REPORT} and raise {@link CborException} — same idiom as {@code
   * consensus/…/leios/LeiosVotingKey} for the TextEnvelope read.
   *
   * <p>Note that {@link #skipValue()} does <em>not</em> validate the UTF-8 of a text string it
   * passes over: it never materialises the text, and a skipped item is by construction one bean
   * does not interpret.
   *
   * <p>Decodes zero-copy via {@link MemorySegment#asSlice} straight into the {@link CharsetDecoder}
   * — no intermediate {@code byte[]} copy, unlike {@link #readByteString()}'s indefinite form.
   */
  public String readTextString() {
    if (atIndefiniteString(3)) { // 0x7F … chunks … 0xFF
      return readIndefiniteText();
    }
    long len = readLength(3);
    long start = pos;
    advance(len);
    if (len == 0) {
      return "";
    }
    return decodeUtf8(src.asSlice(start, len));
  }

  /**
   * Lazily created strict UTF-8 decoder for {@link #readTextString()}. A {@link CharsetDecoder} is
   * stateful and must not be shared between threads; one per reader is safe for the same reason the
   * {@code pos} cursor is — a reader is used by a single thread — and avoids re-allocating a
   * decoder for every text string in a metadata-heavy transaction.
   */
  private CharsetDecoder utf8Decoder;

  /**
   * Decode {@code slice} as UTF-8, throwing {@link CborException} on malformed or unmappable input
   * rather than substituting U+FFFD. See {@link #readTextString()} for why.
   */
  private String decodeUtf8(MemorySegment slice) {
    long byteLen = slice.byteSize();
    if (byteLen == 0) {
      return "";
    }
    CharsetDecoder decoder = utf8Decoder;
    if (decoder == null) {
      decoder =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT);
      utf8Decoder = decoder;
    }
    try {
      // CharsetDecoder.decode(ByteBuffer) resets the decoder itself, so a decoder left mid-error by
      // a previous rejected string is safe to reuse.
      return decoder.decode(slice.asByteBuffer()).toString();
    } catch (CharacterCodingException malformedUtf8) {
      throw new CborException(
          "invalid UTF-8 in CBOR text string (" + byteLen + " byte(s))", malformedUtf8);
    }
  }

  /** Read an array header: element count, or {@code -1} for indefinite length. */
  public long readArrayHeader() {
    return readContainerHeader(4);
  }

  /** Read a map header: pair count, or {@code -1} for indefinite length. */
  public long readMapHeader() {
    return readContainerHeader(5);
  }

  /** Read a tag (major type 6) and return its value. */
  public long readTag() {
    int initial = readRawByte() & 0xFF;
    int major = initial >>> 5;
    if (major != 6) {
      throw new CborException("expected tag (major type 6) but found major type " + major);
    }
    return readArgument(initial & 0x1F);
  }

  /** Read a boolean (CBOR simple values false=0xF4 / true=0xF5). */
  public boolean readBool() {
    int b = readRawByte() & 0xFF;
    return switch (b) {
      case 0xF4 -> false;
      case 0xF5 -> true;
      default -> throw new CborException("expected boolean but found 0x" + Integer.toHexString(b));
    };
  }

  /** Read the null simple value (0xF6). */
  public void readNull() {
    int b = readRawByte() & 0xFF;
    if (b != 0xF6) {
      throw new CborException("expected null (0xF6) but found 0x" + Integer.toHexString(b));
    }
  }

  /**
   * Whether the cursor sits on the break marker (0xFF) <em>without</em> consuming it. The
   * non-mutating companion to {@link #tryReadBreak()}: a strict decoder uses it to distinguish an
   * empty indefinite-length container (an immediate break) from a non-empty one before iterating.
   */
  public boolean atBreak() {
    return pos < limit && (src.get(ValueLayout.JAVA_BYTE, pos) & 0xFF) == 0xFF;
  }

  /**
   * Whether the cursor sits on a boolean (0xF4 / 0xF5) <em>without</em> consuming it — the
   * counterpart of cborg's {@code peekTokenType == TypeBool}, which the ledger uses to decide
   * whether an optional flag is present (e.g. the standalone transaction's {@code is_valid}).
   */
  public boolean atBool() {
    if (pos >= limit) {
      return false;
    }
    int b = src.get(ValueLayout.JAVA_BYTE, pos) & 0xFF;
    return b == 0xF4 || b == 0xF5;
  }

  /**
   * If the next byte is the break marker (0xFF), consume it and return true; otherwise leave the
   * position unchanged and return false. Used to terminate indefinite-length arrays/maps.
   */
  public boolean tryReadBreak() {
    if (pos < limit && (src.get(ValueLayout.JAVA_BYTE, pos) & 0xFF) == 0xFF) {
      pos++;
      return true;
    }
    return false;
  }

  /**
   * Read a CBOR-in-CBOR item — tag 24 wrapping a byte string — and return the inner encoded bytes.
   * This delegates to {@link #readByteString()} after the tag, so the result is a zero-copy slice
   * when the inner byte string is definite-length and a concatenated copy when it is
   * indefinite-length. The original bytes are preserved (never re-encoded), which is essential:
   * Cardano block/header hashes are computed over exactly these bytes.
   */
  public MemorySegment readCborInCbor() {
    long tag = readTag();
    if (tag != 24) {
      throw new CborException("expected CBOR-in-CBOR tag 24 but found tag " + tag);
    }
    return readByteString();
  }

  /**
   * {@link #readCborInCbor()}, refusing an indefinite-length byte string with a {@link
   * CborException}: the read counterpart of {@link #readByteStringDefinite()}, for the Byron
   * address payload, which upstream's {@code decodeNestedCborBytes} reads with {@code decodeBytes}
   * — definite-only below decoder version 12, and Byron decodes at {@code byronProtVer} ({@code
   * Cardano/Chain/Common/CBOR.hs:97-98}).
   */
  public MemorySegment readCborInCborDefinite() {
    long tag = readTag();
    if (tag != 24) {
      throw new CborException("expected CBOR-in-CBOR tag 24 but found tag " + tag);
    }
    return readByteStringDefinite();
  }

  /*
   * Work-stack bound for {@link #skipValue()} is the bytes still in the reader, not a fixed depth.
   *
   * <p>cardano-ledger {@code a8202cd7f3} has no nesting counter. {@code TimelockRaw.decRaw} recurses
   * through {@code decCBOR} ({@code Allegra/Scripts.hs:240}), {@code decodeMetadatum} recurses
   * through {@code decodeListN} ({@code Metadata.hs:223-229}), and {@code decodeNestedCbor} ({@code
   * Binary/Decoding.hs:222-225}) only checks tag 24. cborg 0.2.10.0 ({@code cborg >=0.2.10} at that
   * pin; {@code Codec.CBOR.Read} and {@code Codec.CBOR.Decoding}) has no depth check. Plutus {@code
   * decodeData} at {@code 252301cbb7} ({@code Data.hs:209-307}) recurses through {@code
   * decodeListOf} with no counter. The only ceiling is the enclosing object's size (BND-25).
   * {@code maxBlockBodySize} is a protocol parameter governance can raise, so a constant cap is a
   * future wedge. 8 192 rejected preprod slot 133883340 (container depth 10 773, {@code sp} 10 775).
   * The retired cap ({@code 90_112 + 1_100 + 3 + 2}) still rejects a well-formed chain deeper than
   * today's block once that parameter moves, so it is not the bound.
   *
   * <p>A frame is a {@code long} plus a {@code boolean} (about 9 bytes) and a walk gains at most one
   * frame per input byte. The stack therefore never allocates more slots than {@code limit - pos}
   * at the start of the skip (S-MED-01). A well-formed item fits in those bytes and is not rejected
   * for depth. A frame past that budget names a child the buffer does not hold, which is truncation
   * ({@link CborUnderflowException}), not a depth error. A Java array cannot be longer than {@link
   * Integer#MAX_VALUE}; a remaining window that does not fit in an {@code int} saturates there,
   * which is still one slot per byte rather than a protocol constant.
   */
  /** Initial work-stack capacity for {@link #skipValue()} (covers ordinary Cardano nesting). */
  private static final int INITIAL_SKIP_STACK = 32;

  /**
   * Reusable work-stack for {@link #skipValue()}. Allocated lazily, and only when an actual
   * container/indefinite-length item is skipped — a tag-wrapped scalar takes the fast path in
   * {@link #skipValue0} and never touches it. Reused across calls, reallocated only when a larger
   * window needs a bigger budget (a push past the budget is end-of-input, not depth — see {@link
   * SkipStack#push}).
   */
  private SkipStack skipStack;

  /**
   * Peak frames of the latest {@link #skipValue()}. Read by {@link #skipStackHighWaterForTest()}.
   */
  private int skipStackHighWater;

  /** Slots allocated by the latest {@link #skipValue()}. Never above the input length. */
  private int skipStackCapacity;

  /** Test seam: frames reached by the latest {@link #skipValue()}. */
  int skipStackHighWaterForTest() {
    return skipStackHighWater;
  }

  /** Test seam: work-stack slots allocated by the latest {@link #skipValue()}. */
  int skipStackCapacityForTest() {
    return skipStackCapacity;
  }

  /**
   * Consume exactly one CBOR item of any type (descending into arrays/maps/tags), advancing past
   * it. Used to skip header/transaction fields we do not need to interpret, and by {@link
   * #readRawItem()} to bound a captured sub-item.
   *
   * <p>Implemented <em>iteratively</em> with an explicit work-stack (CBOR-DEPTH): a recursive skip
   * blew the JVM stack on a hostile deeply-nested structure — a {@link StackOverflowError} that, as
   * an {@link Error}, escaped the {@code catch (RuntimeException)} guards in the follower/server
   * loops and could kill the node. The work-stack lives on the heap and is bounded by the input
   * size, so any structure that fits in a tx/block decodes without exhausting the JVM stack.
   *
   * <p>Throws {@link CborUnderflowException} on a truncated item, or {@link CborException} on a
   * malformed item (reserved major-7 info, over-range count). Well-formed indefinite strings are
   * accepted here (use {@link #skipValueDefiniteStrings()} to reject them).
   */
  public void skipValue() {
    skipValue0(false);
  }

  /** Whether the next byte opens an indefinite-length string (0x5F or 0x7F); consumes nothing. */
  boolean atIndefiniteStringHead() {
    if (pos >= limit) {
      return false;
    }
    int b = src.get(ValueLayout.JAVA_BYTE, pos) & 0xFF;
    return b == 0x5F || b == 0x7F;
  }

  /**
   * Consume exactly one Plutus {@code Data} value as upstream's decoder reads it ({@link
   * PlutusDataGrammar}), in place, refusing a violation with a {@link CborException}. Package
   * private: {@link TxPartGrammar} is the one caller.
   */
  void skipPlutusData() {
    pos = PlutusDataGrammar.end(src, pos, limit);
  }

  /**
   * {@link #skipValue()}, refusing an indefinite-length byte or text string anywhere in the item
   * with a {@link CborException}. This is what cardano-ledger-binary's {@code decodeBytes}, {@code
   * decodeByteArray} and {@code decodeString} do below decoder version 12 ({@code
   * Decoding/Decoder.hs:358-363, :1379-1384, :1555-1560} at {@code a8202cd7f3}). It is the one
   * primitive for a typed string position; {@link TxPartGrammar} calls it for every transaction
   * position below that version. A distinct name, not an overload of {@code skipValue}: an overload
   * makes the method reference {@code exact::skipValue} in {@code CborSkipTest} ambiguous.
   */
  public void skipValueDefiniteStrings() {
    skipValue0(true);
  }

  /** The refusal of an indefinite-length string where the decoder reads a definite one. */
  private static CborException indefiniteStringRefused(int major) {
    String kind = major == 2 ? "byte" : "text";
    return new CborException(
        "indefinite-length " + kind + " string must be a definite " + kind + " string");
  }

  /**
   * {@link #readByteString()}, refusing the indefinite-length form with a {@link CborException}:
   * the read counterpart of {@link #skipValueDefiniteStrings()}, for a typed byte-string position
   * below decoder version 12 ({@code decodeBytes}, {@code Decoding/Decoder.hs:358-363} at {@code
   * a8202cd7f3}). {@link #readByteString()} itself stays lenient.
   */
  public MemorySegment readByteStringDefinite() {
    if (atIndefiniteString(2)) {
      throw indefiniteStringRefused(2);
    }
    return readByteString();
  }

  /**
   * The shared loop of {@link #skipValue()} and {@link #skipValueDefiniteStrings()}; {@code
   * definiteStringsOnly} refuses the indefinite string form.
   */
  private void skipValue0(boolean definiteStringsOnly) {
    // One slot per byte still in the reader. An empty window is already end of input.
    long remaining = limit - pos;
    if (remaining <= 0) {
      skipStackHighWater = 0;
      skipStackCapacity = 0;
      throw new CborUnderflowException("unexpected end of CBOR input");
    }
    // Scalar fast path: a tag-wrapped atomic scalar (major 0/1, definite-length 2/3, 7) never
    // needs the work stack. Unwrap leading tags with the same reads — and hence the same
    // errors — the container loop below performs; a container (major 4/5, or an
    // indefinite-length 2/3) rewinds and takes the general loop over the whole item.
    long itemStart = pos;
    int head = readRawByte() & 0xFF;
    while ((head >>> 5) == 6) {
      readArgument(head & 0x1F); // the tag number itself is skipped, exactly as below
      head = readRawByte() & 0xFF;
    }
    int headMajor = head >>> 5;
    int headAi = head & 0x1F;
    if (headMajor == 0 || headMajor == 1) {
      readArgument(headAi); // integer: consume its argument bytes, no children
      skipStackHighWater = 0;
      skipStackCapacity = 0;
      return;
    }
    if ((headMajor == 2 || headMajor == 3) && headAi != 31) {
      advance(readArgument(headAi));
      skipStackHighWater = 0;
      skipStackCapacity = 0;
      return;
    }
    if (headMajor == 7) { // simple value / float
      switch (headAi) {
        case 24 -> {
          // A simple value in the following byte; RFC 8949 §3.3 requires values 0..31 to use
          // the single initial byte, so 0xF8 followed by a byte < 32 is non-canonical (CBOR-6).
          int simple = readRawByte() & 0xFF;
          if (simple < 32) {
            throw new CborException("non-canonical simple value " + simple + " (0xF8 prefix)");
          }
        }
        case 25 -> advance(2);
        case 26 -> advance(4);
        case 27 -> advance(8);
        case 28, 29, 30 ->
            throw new CborException(
                "reserved additional information " + headAi + " in major type 7");
        case 31 ->
            throw new CborException("unexpected break (0xFF) outside an indefinite-length item");
        default -> {
          /* ai < 24: false/true/null/undefined/simple value — no further bytes */
        }
      }
      skipStackHighWater = 0;
      skipStackCapacity = 0;
      return;
    }
    if ((headMajor == 2 || headMajor == 3) && definiteStringsOnly) {
      throw indefiniteStringRefused(headMajor);
    }
    // A container, or an indefinite-length string in the lenient mode: rewind over the unwrapped
    // tags and run the general iterative loop over the whole item.
    pos = itemStart;
    int budget = remaining > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) remaining;
    // counts[i] = items still to consume at level i; isMap[i] marks a map level (two items — key
    // then value — per remaining pair). counts[i] == -1 means an indefinite-length container,
    // terminated by a break (0xFF), which for a map may appear only at a key position.
    SkipStack stack = skipStack;
    if (stack == null || stack.budget < budget) {
      stack = new SkipStack(budget);
      skipStack = stack;
    } else {
      stack.reset();
    }
    try {
      stack.push(1, false); // a single top-level item to skip
      while (stack.sp > 0) {
        int top = stack.sp - 1;
        if (stack.counts[top] == 0) {
          stack.sp--; // definite container exhausted
          continue;
        }
        if (stack.counts[top] < 0) {
          // Indefinite container: a break here ends it (for a map, this is a key position).
          if (tryReadBreak()) {
            stack.sp--;
            continue;
          }
        } else {
          stack.counts[top]--; // one item (or, for a map, one pair) of a definite container
        }
        if (stack.isMap[top]) {
          // Read the value AFTER the key's whole subtree: push the value frame now, then read the
          // key below; the key's children stack on top of the value, so they are consumed first.
          stack.push(1, false);
        }
        // Read exactly one item header, pushing a child frame for a non-empty container.
        int initial = readRawByte() & 0xFF;
        int major = initial >>> 5;
        int ai = initial & 0x1F;
        switch (major) {
          case 0, 1 -> readArgument(ai); // integer: consume its argument bytes, no children
          case 2, 3 -> { // byte / text string
            if (ai == 31 && definiteStringsOnly) {
              throw indefiniteStringRefused(major);
            }
            if (ai == 31) {
              // Indefinite-length string: skip its definite-length chunks up to the break. Cardano
              // emits these on-chain (Preview slot 114401367), so skipValue must match the read
              // path and accept them (CBOR-5 reversed; Regression_cbor_indefinite_length_strings).
              skipIndefiniteString(major);
            } else {
              advance(readArgument(ai));
            }
          }
          case 6 -> { // tag: exactly one tagged item follows
            readArgument(ai);
            stack.push(1, false);
          }
          case 4 -> { // array
            if (ai == 31) {
              stack.push(-1, false); // indefinite
            } else {
              long n = readArgument(ai);
              if (n < 0) { // high bit set: a count ≥ 2^63 — reject (CBOR-2)
                throw new CborException("array count exceeds the supported range");
              }
              if (n > 0) {
                stack.push(n, false);
              }
            }
          }
          case 5 -> { // map
            if (ai == 31) {
              stack.push(-1, true); // indefinite
            } else {
              long n = readArgument(ai);
              if (n < 0) { // high bit set: a pair count ≥ 2^63 — reject (CBOR-4)
                throw new CborException("map count exceeds the supported range");
              }
              if (n > 0) {
                stack.push(n, true); // n pairs (key+value handled by the isMap branch above)
              }
            }
          }
          case 7 -> { // simple value / float
            switch (ai) {
              case 24 -> {
                // A simple value in the following byte; RFC 8949 §3.3 requires values 0..31 to use
                // the single initial byte, so 0xF8 followed by a byte < 32 is non-canonical
                // (CBOR-6).
                int simple = readRawByte() & 0xFF;
                if (simple < 32) {
                  throw new CborException(
                      "non-canonical simple value " + simple + " (0xF8 prefix)");
                }
              }
              case 25 -> advance(2);
              case 26 -> advance(4);
              case 27 -> advance(8);
              case 28, 29, 30 ->
                  throw new CborException(
                      "reserved additional information " + ai + " in major type 7");
              case 31 ->
                  throw new CborException(
                      "unexpected break (0xFF) outside an indefinite-length item");
              default -> {
                /* ai < 24: false/true/null/undefined/simple value — no further bytes */
              }
            }
          }
          default -> throw new CborException("invalid CBOR major type " + major);
        }
      }
    } finally {
      skipStackHighWater = stack.highWater;
      skipStackCapacity = stack.counts.length;
    }
  }

  /**
   * Frames for {@link #skipValue()}. Grows by doubling up to {@code budget} slots and refuses a
   * further push: that frame would outnumber the bytes the peer sent.
   */
  private static final class SkipStack {
    private long[] counts;
    private boolean[] isMap;
    private int sp;
    private final int budget;
    private int highWater;

    SkipStack(int budget) {
      this.budget = budget;
      int initial = Math.min(INITIAL_SKIP_STACK, budget);
      counts = new long[initial];
      isMap = new boolean[initial];
    }

    /** Reuse the stack for another item: drop every frame and forget the previous peak. */
    void reset() {
      sp = 0;
      highWater = 0;
    }

    void push(long count, boolean map) {
      if (sp >= budget) {
        throw new CborUnderflowException("unexpected end of CBOR input");
      }
      if (sp == counts.length) {
        int grown = counts.length << 1;
        if (grown < 0 || grown > budget) {
          grown = budget;
        }
        counts = Arrays.copyOf(counts, grown);
        isMap = Arrays.copyOf(isMap, grown);
      }
      counts[sp] = count;
      isMap[sp] = map;
      sp++;
      if (sp > highWater) {
        highWater = sp;
      }
    }
  }

  /**
   * Return the raw bytes of the next complete item as a zero-copy slice, leaving the cursor just
   * past it. Useful for capturing a sub-item (e.g. a header) verbatim without committing to its
   * internal shape.
   */
  public MemorySegment readRawItem() {
    long start = pos;
    skipValue();
    return src.asSlice(start, pos - start);
  }

  // ----- internals -----

  /**
   * Read the chunks of an indefinite-length string (major {@code 2} = byte, {@code 3} = text) up to
   * the {@code 0xFF} break, returning their concatenation. The {@code 0x5F}/{@code 0x7F} initial
   * byte must already be consumed. Per RFC 8949 §3.2.3 every chunk must itself be a
   * <em>definite</em>-length string of the same major type — a chunk of a different major type, or
   * an indefinite chunk, is rejected. {@code skipValue} uses {@link #skipIndefiniteString} instead
   * and allocates nothing (indefinite-length strings are rare on-chain, and the verbatim bytes are
   * still captured by {@link #readRawItem} for hashing). Throws {@link CborUnderflowException} on a
   * truncated string (no terminating break).
   */
  private byte[] readIndefiniteString(int major) {
    // Growable buffer fed chunk-by-chunk via MemorySegment.copy: no per-chunk byte[] allocation.
    final byte[][] buf = new byte[][] {new byte[64]};
    final int[] len = new int[1];
    forEachIndefiniteChunk(
        major,
        chunk -> {
          long n = chunk.byteSize();
          if (n == 0) {
            return;
          }
          long need = (long) len[0] + n;
          if (need > Integer.MAX_VALUE) {
            throw new CborException("indefinite-length string exceeds the supported range");
          }
          if (need > buf[0].length) {
            // Double in long arithmetic, then cap before narrowing to an array length.
            long cap = Math.min(Integer.MAX_VALUE, Math.max(need, (long) buf[0].length * 2));
            buf[0] = Arrays.copyOf(buf[0], (int) cap);
          }
          MemorySegment.copy(chunk, ValueLayout.JAVA_BYTE, 0, buf[0], len[0], (int) n);
          len[0] += (int) n;
        });
    return Arrays.copyOf(buf[0], len[0]);
  }

  /**
   * Skip the chunks of an indefinite-length string (major {@code 2} = byte, {@code 3} = text) up to
   * the {@code 0xFF} break, without allocating or copying: {@link #skipValue} uses this instead of
   * {@link #readIndefiniteString}. The {@code 0x5F}/{@code 0x7F} initial byte must already be
   * consumed. Every chunk must itself be a <em>definite</em>-length string of the same major type —
   * a chunk of a different major type, or an indefinite chunk, is rejected exactly as the read path
   * rejects it. Throws {@link CborUnderflowException} on a truncated string (no terminating break).
   */
  private void skipIndefiniteString(int major) {
    while (true) {
      int b = readRawByte() & 0xFF;
      if (b == 0xFF) {
        return; // the break terminates the indefinite-length string
      }
      if ((b >>> 5) != major || (b & 0x1F) == 31) {
        throw new CborException(
            "indefinite-length string chunk must be a definite-length string of major type "
                + major);
      }
      advance(readArgument(b & 0x1F));
    }
  }

  /**
   * Read an indefinite-length <b>text</b> string, validating the UTF-8 of <em>each chunk on its
   * own</em> and concatenating the decoded pieces.
   *
   * <p>This is what upstream does, not a stricter reading of RFC 8949 §3.2.3. Cardano's only
   * indefinite-text consumer is the transaction-metadata decoder, and it decodes chunk by chunk —
   * cardano-ledger {@code libs/cardano-ledger-core/src/Cardano/Ledger/Metadata.hs} at
   * 9edd1c664054803348e5f9edfa13529e4e844284:
   *
   * <pre>
   *   decodeStringIndefLen acc = do
   *     stop &lt;- decodeBreakOr
   *     if stop then return $! T.concat (reverse acc)
   *             else do !str &lt;- decodeString
   *                     decodeStringIndefLen (str : acc)
   * </pre>
   *
   * <p>Every chunk goes through cborg's {@code decodeString}, i.e. {@code T.decodeUtf8'} per chunk,
   * so a multi-byte character split across a chunk boundary fails the whole decode upstream. bean
   * used to validate the concatenation instead and accept such a split — an <b>accept-invalid</b>
   * divergence (bean's mempool would admit, and a forge would pack, a transaction the network
   * rejects), not the reject-valid direction the CBOR-5 leniency guards against. Every chunk that
   * is individually valid UTF-8 still decodes exactly as before: the per-chunk texts concatenate to
   * the same string, and the RFC's own encoder contract produces nothing else.
   *
   * <p>Note this only tightens <em>text</em>. Indefinite <em>byte</em> strings keep concatenating
   * verbatim ({@code decodeBytesIndefLen} does the same upstream), and {@link #skipValue()} still
   * passes over text without validating it at all.
   */
  private String readIndefiniteText() {
    StringBuilder out = new StringBuilder();
    forEachIndefiniteChunk(3, chunk -> out.append(decodeUtf8(chunk)));
    return out.toString();
  }

  /** Receives each definite-length chunk of an indefinite-length string, in order. */
  @FunctionalInterface
  private interface ChunkSink {
    void accept(MemorySegment chunk);
  }

  /**
   * Feed every definite-length chunk of an indefinite-length string of {@code major} to {@code
   * sink} up to the {@code 0xFF} break. The initial {@code 0x5F}/{@code 0x7F} must already be
   * consumed.
   */
  private void forEachIndefiniteChunk(int major, ChunkSink sink) {
    while (true) {
      int b = readRawByte() & 0xFF;
      if (b == 0xFF) {
        return; // the break terminates the indefinite-length string
      }
      if ((b >>> 5) != major || (b & 0x1F) == 31) {
        throw new CborException(
            "indefinite-length string chunk must be a definite-length string of major type "
                + major);
      }
      long len = readArgument(b & 0x1F);
      long start = pos;
      advance(len);
      sink.accept(src.asSlice(start, len));
    }
  }

  private long readContainerHeader(int expectedMajor) {
    int initial = readRawByte() & 0xFF;
    int major = initial >>> 5;
    if (major != expectedMajor) {
      throw new CborException(
          "expected major type " + expectedMajor + " but found major type " + major);
    }
    int ai = initial & 0x1F;
    if (ai == 31) {
      return -1L; // indefinite length
    }
    long n = readArgument(ai);
    // A definite count with the high bit set (≥ 2^63) decodes to a negative long that collides with
    // the indefinite sentinel (-1) and is in any case absurd; reject it so callers' `== -1`
    // indefinite test is unambiguous (CBOR-2).
    if (n < 0) {
      throw new CborException("container count exceeds the supported range");
    }
    return n;
  }

  private long readLength(int expectedMajor) {
    int initial = readRawByte() & 0xFF;
    int major = initial >>> 5;
    if (major != expectedMajor) {
      throw new CborException(
          "expected major type " + expectedMajor + " but found major type " + major);
    }
    int ai = initial & 0x1F;
    return readArgument(ai);
  }

  /**
   * Decode the argument indicated by an initial byte's 5-bit additional info. Returned as a raw
   * 64-bit value (callers that need unsigned semantics use {@link Long#compareUnsigned}).
   *
   * <p><b>Decoding is lenient about minimal-length form.</b> A non-canonical integer — one carried
   * in a wider argument than necessary, e.g. the 16-bit value 1234 as the 4-byte {@code 1a 00 00 04
   * d2} instead of the 2-byte {@code 19 04 d2} — is accepted and decoded to its value, matching the
   * Cardano wire decoder (Haskell {@code cborg} does not reject non-minimal integers, and such
   * encodings appear on-chain — see PreProd slot 125238426). {@link CborWriter} still
   * <em>encodes</em> canonically; only decoding is lenient, and bean never hashes a re-encoding
   * (CBOR-in-CBOR tag 24 preserves the original bytes), so leniency here cannot affect any computed
   * hash. Rationale + the strict-mode trade-off: {@code
   * lode/research/cbor/non-canonical-integer-leniency.md}.
   *
   * <p>Genuinely ill-formed argument shapes are still rejected: reserved additional info {@code
   * 28..30} and the indefinite marker {@code 31} (handled by callers where a definite argument is
   * required) are not merely non-canonical.
   */
  private long readArgument(int additionalInfo) {
    if (additionalInfo < 24) {
      return additionalInfo;
    }
    return switch (additionalInfo) {
      case 24 -> readRawByte() & 0xFFL;
      case 25 -> readBytesBigEndian(2);
      case 26 -> readBytesBigEndian(4);
      case 27 -> readBytesBigEndian(8);
      case 31 ->
          throw new CborException(
              "indefinite-length marker (0x1f) is not a valid argument for this item");
      default -> throw new CborException("reserved additional information " + additionalInfo);
    };
  }

  private byte readRawByte() {
    if (pos >= limit) {
      throw new CborUnderflowException("unexpected end of CBOR input");
    }
    return src.get(ValueLayout.JAVA_BYTE, pos++);
  }

  private static final ValueLayout.OfShort SHORT_BE =
      ValueLayout.JAVA_SHORT_UNALIGNED.withOrder(java.nio.ByteOrder.BIG_ENDIAN);
  private static final ValueLayout.OfInt INT_BE =
      ValueLayout.JAVA_INT_UNALIGNED.withOrder(java.nio.ByteOrder.BIG_ENDIAN);
  private static final ValueLayout.OfLong LONG_BE =
      ValueLayout.JAVA_LONG_UNALIGNED.withOrder(java.nio.ByteOrder.BIG_ENDIAN);

  private long readBytesBigEndian(int n) {
    if (pos + n > limit) {
      throw new CborUnderflowException("unexpected end of CBOR input: need " + n + " more byte(s)");
    }
    long p = pos;
    pos = p + n;
    return switch (n) {
      case 2 -> src.get(SHORT_BE, p) & 0xFFFFL;
      case 4 -> src.get(INT_BE, p) & 0xFFFF_FFFFL;
      case 8 -> src.get(LONG_BE, p);
      default -> {
        long v = 0;
        for (int i = 0; i < n; i++) {
          v = (v << 8) | (src.get(ValueLayout.JAVA_BYTE, p + i) & 0xFFL);
        }
        yield v;
      }
    };
  }

  private void advance(long n) {
    // `limit - pos` is non-negative (invariant), so this cannot overflow — unlike `pos + n` for a
    // hostile near-Long.MAX_VALUE declared length.
    if (n < 0 || n > limit - pos) {
      throw new CborUnderflowException(
          "unexpected end of CBOR input: declared length exceeds remaining bytes");
    }
    pos += n;
  }
}
