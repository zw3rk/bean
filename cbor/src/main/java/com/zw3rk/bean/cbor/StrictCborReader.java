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
import java.math.BigInteger;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * A strict-decode facade over a {@link CborReader}. It adds the trust-boundary checks a
 * <em>consensus</em> decoder needs — validated integer domains, exact array arity, keyed-map
 * grammar (duplicate/required/unknown keys), per-field non-empty validation and complete input
 * consumption — on top of the lenient {@link CborReader} that every codec already uses.
 *
 * <p><b>Why a separate facade.</b> {@link CborReader} is deliberately <em>lenient</em>: it accepts
 * the non-minimal integers, indefinite-length strings and other shapes the Cardano wire (Haskell
 * {@code cborg}) emits, because a chain-following decoder must decode whatever the network
 * produces. The strict checks here are the opposite discipline — they reject anything outside a
 * declared domain — so they are <em>opt-in</em>: a decoder reaches for {@code StrictCborReader}
 * exactly where the grammar is fixed and an out-of-domain value must be a decode failure, not a
 * silently-narrowed or defaulted value. {@code CborReader}'s behaviour is unchanged; this class
 * composes it, never subclasses it (it is {@code final}).
 *
 * <p><b>The over-narrowing class of bug this closes.</b> Several consensus-decode findings share
 * one root: a value in a wide CBOR domain is narrowed (an unsigned 64-bit read cast to {@code int},
 * a large uint whose low bits alias a small discriminant, an ExUnits field summed into a {@code
 * long} that overflows) <em>before</em> its domain is established. Every reader here validates the
 * <em>full</em> decoded argument against its declared range before returning, using {@link
 * Long#compareUnsigned} / {@link BigInteger} so a value ≥ 2<sup>63</sup> can never masquerade as a
 * small in-range number.
 *
 * <p>This is the {@code StrictCbor} library the ledger-conway strict decoders (review workstream
 * B1–B6, keystone G2) consume in place of the hand-rolled definite/indefinite iterators and the
 * unchecked {@code readUInt}-into-{@code long} casts. See {@code
 * lode/handoff/2026-07-15-remediation-implementation-handoff.md}.
 */
public final class StrictCborReader {

  private final CborReader reader;

  /** Wrap an existing {@link CborReader}; strict reads advance the same shared cursor. */
  public StrictCborReader(CborReader reader) {
    this.reader = reader;
  }

  /** Strict reader over the whole segment. */
  public StrictCborReader(MemorySegment src) {
    this(new CborReader(src));
  }

  /** Strict reader over {@code [offset, limit)} of the segment. */
  public StrictCborReader(MemorySegment src, long offset, long limit) {
    this(new CborReader(src, offset, limit));
  }

  /** The underlying lenient reader, for value reads with no strict domain of their own. */
  public CborReader reader() {
    return reader;
  }

  // ────────────────────────── checked integer-domain readers ──────────────────────────

  /**
   * Read a {@code uint .size 2} (0 .. 65535). Rejects any major-0 value whose <em>full</em> 64-bit
   * argument exceeds 65535 — including a large uint whose low 16 bits would alias an in-range
   * value. Throws {@link CborException} on a wrong major type or an out-of-domain value.
   *
   * <p>Use it only where a CDDL rule genuinely says {@code .size 2}: a relay port, and also a
   * transaction-input index. At bean's pin {@code newtype TxIx = TxIx Word16} at every decoder
   * version ({@code BaseTypes.hs:925-928}, {@code TxIn.hs:126-131}, cardano-ledger {@code
   * a8202cd7f3}; the {@code Word16} switch is upstream commit {@code f25728ecfd}). An earlier
   * record that the index is a {@code Word64} matches only code from before that commit.
   */
  public int readUInt16Exact() {
    long v = reader.readUInt();
    if (Long.compareUnsigned(v, 0xFFFFL) > 0) {
      throw outOfDomain("uint16", v);
    }
    return (int) v;
  }

  /**
   * Read a {@code uint .size 4} (0 .. 2<sup>32</sup>-1). Returned as a {@code long} (the value
   * fits). Rejects a full argument above 2<sup>32</sup>-1, so a wider uint cannot alias a smaller
   * one.
   */
  public long readUInt32Exact() {
    long v = reader.readUInt();
    if (Long.compareUnsigned(v, 0xFFFFFFFFL) > 0) {
      throw outOfDomain("uint32", v);
    }
    return v;
  }

  /**
   * Read a typed byte string at {@code decoderVersion}: definite only below {@link
   * TxPartGrammar#RECORD_FIELDS_INSIDE_VERSION} (12), definite or chunked from 12 unless
   * cardano-ledger #6326 is armed ({@link TxPartGrammar#refusesChunkedStrings}) — {@code
   * decodeBytes} ({@code Decoding/Decoder.hs:358-363} at {@code a8202cd7f3}). The same gate {@link
   * TxPartGrammar} applies to a transaction part, through {@link
   * CborReader#readByteStringDefinite()}.
   */
  public byte[] readBytes(int decoderVersion) {
    return CborSegments.bytes(
        TxPartGrammar.refusesChunkedStrings(decoderVersion)
            ? reader.readByteStringDefinite()
            : reader.readByteString());
  }

  /**
   * {@link #readBytes(int)} of exactly {@code size} bytes ({@code decodeFixedSized}, {@code
   * Cardano/Binary/FixedSizeCodec.hs:31-52} at cardano-base {@code 242f1ebde}). The size is checked
   * after a chunked string is joined.
   *
   * @param what the field name, for the error message
   */
  public byte[] readFixedBytes(int size, int decoderVersion, String what) {
    byte[] b = readBytes(decoderVersion);
    if (b.length != size) {
      throw new CborException(what + " must be " + size + " bytes, got " + b.length);
    }
    return b;
  }

  /**
   * Read an unsigned 32-bit integer (Word32, 0 .. 2<sup>32</sup>-1) and return its 32-bit bits as
   * an {@code int}. Rejects any value whose full 64-bit argument exceeds 2<sup>32</sup>-1 (the
   * alias-a-Word32-from-a-uint's-low-bits class) before narrowing.
   */
  public int readWord32() {
    return (int) readUInt32Exact();
  }

  /**
   * Read an unsigned integer that must fit a signed 63-bit range (0 .. 2<sup>63</sup>-1) — the
   * domain of a field consumed as a signed {@code long} where a value ≥ 2<sup>63</sup> would wrap
   * to a negative number (e.g. a validity-interval slot, an ExUnits component before summing).
   * Rejects exactly the values {@link CborReader#readUInt()} would return as negative longs.
   */
  public long readUInt63() {
    long v = reader.readUInt();
    if (v < 0) { // high bit set ⇒ value ≥ 2^63
      throw outOfDomain("uint63", v);
    }
    return v;
  }

  /**
   * Read the mint quantity domain {@code nonZeroInt64}: a signed integer in [-2<sup>63</sup>,
   * 2<sup>63</sup>-1] that is <em>not</em> zero. A mint entry of zero is rejected (cardano-ledger's
   * {@code nonZeroInt64}), as is any magnitude outside the signed 64-bit range (major-0 ≥
   * 2<sup>63</sup>, or major-1 &lt; -2<sup>63</sup>). Throws {@link CborException} otherwise. This
   * is the mint-domain reader for review finding DEEP LED-4.
   */
  public long readNonZeroInt64() {
    long v = reader.readInt(); // rejects a magnitude outside the signed 64-bit range
    if (v == 0) {
      throw new CborException("expected nonZeroInt64 (mint quantity) but found 0");
    }
    return v;
  }

  /**
   * Read the {@code positive_coin} domain (1 .. 2<sup>64</sup>-1) and return its raw unsigned
   * 64-bit bits. A value of zero is rejected (the coin/donation fields are {@code positive_coin},
   * not plain {@code coin}). The return is the full unsigned range, so a value ≥ 2<sup>63</sup>
   * appears as a negative {@code long}; treat it as unsigned ({@link Long#toUnsignedString}, {@link
   * Long#compareUnsigned}) or use {@link #readPositiveCoinBig()} where a non-wrapping
   * representation is needed for value conservation.
   */
  public long readPositiveCoin() {
    long v = reader.readUInt();
    if (v == 0) {
      throw new CborException("expected positive_coin (≥ 1) but found 0");
    }
    return v;
  }

  /**
   * As {@link #readPositiveCoin()} but returns an exact {@link BigInteger} across the full unsigned
   * 64-bit range (1 .. 2<sup>64</sup>-1). Prefer this on the value-conservation path, where summing
   * coins as signed {@code long}s could wrap a value ≥ 2<sup>63</sup> and silently corrupt the
   * total.
   */
  public BigInteger readPositiveCoinBig() {
    BigInteger v = reader.readBigInteger();
    if (v.signum() <= 0) {
      throw new CborException("expected positive_coin (≥ 1) but found " + v);
    }
    if (v.bitLength() > 64) {
      throw new CborException("positive_coin exceeds the unsigned 64-bit range: " + v);
    }
    return v;
  }

  /**
   * Read a small unsigned discriminant (a type tag / enum) and require it in {@code [0, max]}. The
   * full 64-bit argument is validated <em>before</em> narrowing to {@code int}, so a large uint
   * whose low bits alias an in-range discriminant (the alias-a-tag-from-a-uint's-low-bits class) is
   * rejected. {@code max} must be non-negative. Throws {@link CborException} on a wrong major type
   * or an out-of-domain value.
   */
  public int readSmallTag(int max) {
    if (max < 0) {
      throw new IllegalArgumentException("max discriminant must be non-negative, got " + max);
    }
    long v = reader.readUInt();
    if (Long.compareUnsigned(v, max) > 0) {
      throw new CborException(
          "discriminant " + Long.toUnsignedString(v) + " exceeds the allowed maximum " + max);
    }
    return (int) v;
  }

  // ────────────────────────── exact / bounded array arity ──────────────────────────

  /**
   * Require a definite-length array of exactly {@code expected} elements, leaving the cursor at the
   * first element. Rejects an indefinite-length array (even one that happens to carry {@code
   * expected} elements) and a wrong element count. Use for a fixed-shape record such as the
   * standalone transaction envelope (CBOR-05).
   */
  public void readArrayHeaderExact(long expected) {
    long n = reader.readArrayHeader();
    if (n < 0) {
      throw new CborException(
          "expected a definite-length array of "
              + expected
              + " element(s) but found an indefinite-length array");
    }
    if (n != expected) {
      throw new CborException("expected an array of " + expected + " element(s) but found " + n);
    }
  }

  /**
   * Require a definite-length array and return its element count. Rejects an indefinite-length
   * array.
   */
  public long readDefiniteArrayHeader() {
    long n = reader.readArrayHeader();
    if (n < 0) {
      throw new CborException(
          "expected a definite-length array but found an indefinite-length array");
    }
    return n;
  }

  /**
   * Require a definite-length array whose element count is in {@code [minInclusive, maxInclusive]},
   * and return it. Rejects an indefinite-length array and an out-of-range count. Use for a variadic
   * fixed-shape record such as the transaction envelope arity {@code n ∈ {3,4}} (CBOR-05).
   */
  public long readDefiniteArrayHeader(long minInclusive, long maxInclusive) {
    long n = readDefiniteArrayHeader();
    if (n < minInclusive || n > maxInclusive) {
      throw new CborException(
          "expected an array of "
              + minInclusive
              + ".."
              + maxInclusive
              + " element(s) but found "
              + n);
    }
    return n;
  }

  /**
   * Require a non-empty array (definite or indefinite) and return its header value: the element
   * count for a definite array, or {@code -1} for an indefinite one. Rejects an empty array in
   * either form — a definite count of 0, or an indefinite array whose first item is the break. Use
   * for the Conway fields whose grammar is a non-empty set/list (certificates, withdrawals, mint,
   * required signers, collateral, …), which must never be present-but-empty.
   */
  public long readNonEmptyArrayHeader() {
    long n = reader.readArrayHeader();
    if (n == 0) {
      throw new CborException("expected a non-empty array but found an empty one");
    }
    if (n < 0 && reader.atBreak()) {
      throw new CborException(
          "expected a non-empty indefinite-length array but found an immediate break");
    }
    return n;
  }

  /**
   * Read a definite-length array of exactly {@code expected} elements and invoke {@code element}
   * once per element, positioned at each. Guarantees the number of consumed elements equals the
   * declared header by construction. Rejects an indefinite-length array and a wrong count.
   */
  public void readArray(long expected, Runnable element) {
    readArrayHeaderExact(expected);
    for (long i = 0; i < expected; i++) {
      element.run();
    }
  }

  /**
   * Open a fixed-arity record the way cardano-ledger's {@code decodeRecordNamed} does: a
   * definite-length array of exactly {@code expected} elements, <em>or</em> an indefinite-length
   * one, whose count the caller proves by reading its elements and then calling {@link
   * #readRecordEnd}. Returns {@code true} for the indefinite form.
   *
   * <p>This is deliberately more lenient than {@link #readArrayHeaderExact}: {@code
   * decodeRecordNamed} (via {@code decodeListLikeT}) accepts the indefinite form, so a decoder
   * mirroring it must too, or it refuses bytes the node accepts.
   */
  public boolean readRecordHeader(long expected) {
    long n = reader.readArrayHeader();
    if (n >= 0 && n != expected) {
      throw new CborException("expected a record of " + expected + " element(s) but found " + n);
    }
    return n < 0;
  }

  /**
   * Close a record opened by {@link #readRecordHeader}: for the indefinite form, require the break
   * immediately (upstream's {@code "Excess terms in array"}); a definite record needs nothing more.
   */
  public void readRecordEnd(boolean indefinite) {
    if (indefinite && !reader.tryReadBreak()) {
      throw new CborException("excess terms in an indefinite-length record");
    }
  }

  // ──────────────────── generic iteration (definite or indefinite) ────────────────────

  /**
   * Iterate a CBOR array — definite- or indefinite-length — invoking {@code item} once positioned
   * at each element. This is the single implementation of the "definite count vs read-until-break"
   * dance every Cardano decoder needs, because the wire carries both forms for the same rule
   * (Haskell {@code cborg} emits the indefinite form wherever its encoder streamed the list).
   *
   * <p>It takes a {@link CborReader} rather than a {@code StrictCborReader} because the combinator
   * is about the container shape alone: each element reader decides for itself whether its values
   * need the strict domain checks above. Hand-rolled copies of this loop are what let a set-tag or
   * duplicate-key policy drift between two decoders of the same wire rule (finding F6; the
   * governance copy that swallowed any set tag was BEAN-AR2-23).
   */
  public static void forEachItem(CborReader r, Runnable item) {
    long n = r.readArrayHeader();
    long i = 0;
    while (n < 0 ? !r.tryReadBreak() : i < n) {
      i++;
      item.run();
    }
  }

  /**
   * Iterate a CBOR map — definite- or indefinite-length — invoking {@code entry} once per entry,
   * positioned at the <em>key</em>; the handler reads both the key and the value. Use it where the
   * key has no fixed domain, or is decoded as part of the value. Where the key does have a domain,
   * prefer {@link #forEachKeyedEntry} / {@link #forEachByteKey}, which additionally apply a {@link
   * DuplicateKeyPolicy}.
   */
  public static void forEachMapEntry(CborReader r, Runnable entry) {
    iterateMap(r, false, entry);
  }

  /**
   * Iterate a keyed CBOR map under one {@link DuplicateKeyPolicy}: {@code readKey} decodes each key
   * (and so defines its domain), a repeat fails with {@code onDuplicate}'s exception under {@link
   * DuplicateKeyPolicy#REJECT}, and {@code value} then runs positioned at the value. One seen-set,
   * one loop, one policy enum — the three things the hand-rolled keyed-map copies each got slightly
   * differently.
   *
   * <p>The key type is the caller's because duplicate detection is <em>content</em> equality: a
   * byte-string key has to be wrapped ({@link #forEachByteKey} uses {@link ByteBuffer}) rather than
   * compared by array identity. The exception <em>factory</em> is the caller's for a related
   * reason: which {@code catch} sees a malformed-input signal is part of a decoder's contract with
   * its callers (bean's ledger decoders signal with {@link IllegalStateException}, this package
   * with {@link CborException}), and a shared combinator must not silently retype it.
   */
  public static <K> void forEachKeyedEntry(
      CborReader r,
      Supplier<K> readKey,
      DuplicateKeyPolicy policy,
      Function<K, RuntimeException> onDuplicate,
      Consumer<K> value) {
    Set<K> seen = policy == DuplicateKeyPolicy.REJECT ? new HashSet<>() : null;
    iterateMap(
        r,
        false,
        () -> {
          K key = readKey.get();
          if (seen != null && !seen.add(key)) {
            throw onDuplicate.apply(key);
          }
          value.accept(key);
        });
  }

  /**
   * Primitive-{@code int}-keyed variant of {@link #forEachKeyedEntry}: keys in {@code 0..63} are
   * tracked in a 64-bit {@code seenLow} bitmask (no boxing, no set allocation on the hot path); a
   * {@code HashSet<Integer>} is allocated lazily only if a key {@code < 0} or {@code >= 64} ever
   * appears. Duplicate semantics are otherwise identical.
   */
  public static void forEachIntKeyedEntry(
      CborReader r,
      java.util.function.IntSupplier readKey,
      DuplicateKeyPolicy policy,
      java.util.function.IntFunction<? extends RuntimeException> onDuplicate,
      java.util.function.IntConsumer value) {
    Objects.requireNonNull(readKey, "readKey");
    Objects.requireNonNull(policy, "policy");
    Objects.requireNonNull(onDuplicate, "onDuplicate");
    Objects.requireNonNull(value, "value");
    long seenLow = 0L;
    Set<Integer> seenOverflow = null;
    long n = r.readMapHeader();
    long i = 0;
    while (n < 0 ? !r.tryReadBreak() : i < n) {
      i++;
      int key = readKey.getAsInt();
      if (policy == DuplicateKeyPolicy.REJECT) {
        if (key >= 0 && key < 64) {
          long bit = 1L << key;
          if ((seenLow & bit) != 0L) {
            throw onDuplicate.apply(key);
          }
          seenLow |= bit;
        } else {
          if (seenOverflow == null) {
            seenOverflow = new HashSet<>();
          }
          if (!seenOverflow.add(key)) {
            throw onDuplicate.apply(key);
          }
        }
      }
      value.accept(key);
    }
  }

  /**
   * Read a map header — rejecting the indefinite form when {@code requireDefinite} — then run
   * {@code entry} once per entry, positioned at its key. The one loop every map combinator here
   * shares, {@link IntKeyedMapDecoder} included.
   */
  private static void iterateMap(CborReader r, boolean requireDefinite, Runnable entry) {
    long n = r.readMapHeader();
    if (n < 0 && requireDefinite) {
      throw new CborException("expected a definite-length map but found an indefinite-length map");
    }
    long i = 0;
    while (n < 0 ? !r.tryReadBreak() : i < n) {
      i++;
      entry.run();
    }
  }

  // ────────────────────────── strict keyed maps (int keys) ──────────────────────────

  /** Handler invoked positioned at a map value; reads (and validates) that value. */
  @FunctionalInterface
  public interface FieldHandler {
    void read(StrictCborReader r);
  }

  /** Handler for a byte-string-keyed map entry; receives a defensive copy of the key. */
  @FunctionalInterface
  public interface ByteKeyHandler {
    void read(StrictCborReader r, byte[] key);
  }

  /** Policy for a repeated map key. */
  public enum DuplicateKeyPolicy {
    /** Reject a key seen more than once (the keyed-map / {@code SparseKeyed} grammar). */
    REJECT,
    /** Permit repeats (a plain value map the node folds, e.g. a multiasset asset map). */
    ALLOW
  }

  /** Policy for a map key with no registered field handler. */
  public enum UnknownKeyPolicy {
    /** Reject any key not declared in the schema (a closed grammar). */
    REJECT,
    /** Skip the whole value of an unknown key and continue (a forward-compatible grammar). */
    SKIP
  }

  /** Begin a strict decode of an integer-keyed map (e.g. a {@code transaction_body}). */
  public IntKeyedMapDecoder intKeyedMap() {
    return new IntKeyedMapDecoder(this);
  }

  /**
   * A table-driven strict decoder for an integer-keyed CBOR map. Register optional/required field
   * handlers per key, choose an unknown-key and duplicate-key policy, then {@link #decode()}:
   *
   * <ul>
   *   <li>reads the map header (definite or indefinite; {@link #requireDefinite()} to reject
   *       indefinite);
   *   <li>rejects a duplicate key (default) unless {@link DuplicateKeyPolicy#ALLOW};
   *   <li>routes each key to its handler, or applies the {@link UnknownKeyPolicy} for an
   *       unregistered key (default {@link UnknownKeyPolicy#REJECT});
   *   <li>after the map, asserts every {@code required} key was present.
   * </ul>
   *
   * This is the one place the {@code transaction_body} / {@code witness_set} keyed-map grammar
   * (seen-key tracking + required-field presence + unknown-key policy) is implemented, replacing
   * the hand-rolled copies that diverged in security-relevant ways.
   */
  public static final class IntKeyedMapDecoder {
    private final StrictCborReader owner;
    // Primitive fast path for keys 0..63: a handler array and a required bitmask, so the common
    // small-key schema pays no boxing or map hashing. Keys outside that range (negative or >= 64)
    // spill into lazily-allocated overflow collections.
    private final FieldHandler[] fastHandlers = new FieldHandler[64];
    private long requiredMask = 0L;
    private Map<Integer, FieldHandler> overflowHandlers;
    private Set<Integer> overflowRequired;
    private UnknownKeyPolicy unknownKeys = UnknownKeyPolicy.REJECT;
    private DuplicateKeyPolicy duplicateKeys = DuplicateKeyPolicy.REJECT;
    private boolean requireDefinite = false;

    private IntKeyedMapDecoder(StrictCborReader owner) {
      this.owner = owner;
    }

    /** Register an optional field handler for {@code key}. */
    public IntKeyedMapDecoder field(int key, FieldHandler handler) {
      if (key >= 0 && key < 64) {
        fastHandlers[key] = handler;
      } else {
        if (overflowHandlers == null) {
          overflowHandlers = new LinkedHashMap<>();
        }
        overflowHandlers.put(key, handler);
      }
      return this;
    }

    /**
     * Register a required field handler for {@code key}; {@link #decode()} fails if it is absent.
     */
    public IntKeyedMapDecoder required(int key, FieldHandler handler) {
      field(key, handler);
      if (key >= 0 && key < 64) {
        requiredMask |= (1L << key);
      } else {
        if (overflowRequired == null) {
          overflowRequired = new HashSet<>();
        }
        overflowRequired.add(key);
      }
      return this;
    }

    /**
     * Set the policy for a key with no registered handler (default {@link
     * UnknownKeyPolicy#REJECT}).
     */
    public IntKeyedMapDecoder unknownKeys(UnknownKeyPolicy policy) {
      this.unknownKeys = policy;
      return this;
    }

    /** Set the policy for a repeated key (default {@link DuplicateKeyPolicy#REJECT}). */
    public IntKeyedMapDecoder duplicateKeys(DuplicateKeyPolicy policy) {
      this.duplicateKeys = policy;
      return this;
    }

    /** Reject an indefinite-length map (by default both forms are accepted, matching the node). */
    public IntKeyedMapDecoder requireDefinite() {
      this.requireDefinite = true;
      return this;
    }

    /** Decode the map per the registered schema and policies. */
    public void decode() {
      CborReader r = owner.reader;
      // `seenMask`/`overflowSeen` do double duty here — the duplicate-key policy *and* the
      // required-key presence check — so this decoder keeps its own sets rather than going through
      // forEachKeyedEntry. The header/definite/indefinite loop is inlined (not routed through the
      // shared `iterateMap` + capturing lambda) so the hot path allocates nothing: no holder
      // arrays, no lambda, and the overflow set only when a key outside 0..63 ever appears.
      long seenMask = 0L;
      Set<Integer> overflowSeen = null;
      long n = r.readMapHeader();
      if (n < 0 && requireDefinite) {
        throw new CborException(
            "expected a definite-length map but found an indefinite-length map");
      }
      long i = 0;
      while (n < 0 ? !r.tryReadBreak() : i < n) {
        i++;
        // Keys are read strictly: a small unsigned discriminant, full-argument validated. A
        // duplicate is caught regardless of whether a handler is registered for the key.
        int key = owner.readSmallTag(Integer.MAX_VALUE);
        final FieldHandler handler;
        if (key >= 0 && key < 64) {
          long bit = 1L << key;
          if ((seenMask & bit) != 0L && duplicateKeys == DuplicateKeyPolicy.REJECT) {
            throw new CborException("duplicate key " + key + " in a keyed map");
          }
          seenMask |= bit;
          handler = fastHandlers[key];
        } else {
          if (overflowSeen == null) {
            overflowSeen = new HashSet<>();
          }
          if (!overflowSeen.add(key) && duplicateKeys == DuplicateKeyPolicy.REJECT) {
            throw new CborException("duplicate key " + key + " in a keyed map");
          }
          handler = overflowHandlers != null ? overflowHandlers.get(key) : null;
        }
        if (handler != null) {
          handler.read(owner);
        } else if (unknownKeys == UnknownKeyPolicy.SKIP) {
          r.skipValue(); // discard the whole value subtree of the unknown key
        } else {
          throw new CborException("unknown key " + key + " in a keyed map");
        }
      }
      long missingMask = requiredMask & ~seenMask;
      boolean missingOverflow =
          overflowRequired != null
              && (overflowSeen == null || !overflowSeen.containsAll(overflowRequired));
      if (missingMask != 0L || missingOverflow) {
        // Fast-path keys report in ascending order; any missing overflow keys follow.
        List<Integer> missing = new ArrayList<>();
        while (missingMask != 0L) {
          int k = Long.numberOfTrailingZeros(missingMask);
          missing.add(k);
          missingMask &= missingMask - 1;
        }
        if (missingOverflow) {
          for (int k : overflowRequired) {
            if (overflowSeen == null || !overflowSeen.contains(k)) {
              missing.add(k);
            }
          }
        }
        throw new CborException("missing required key(s) " + missing + " in a keyed map");
      }
    }
  }

  // ────────────────────────── strict keyed maps (byte-string keys) ──────────────────────────

  /**
   * Iterate a byte-string-keyed map (definite or indefinite), invoking {@code handler} with a
   * defensive copy of each key positioned at its value. With {@link DuplicateKeyPolicy#REJECT} a
   * repeated key is rejected (content equality, not reference); with {@link
   * DuplicateKeyPolicy#ALLOW} repeats are permitted (the node folds some value maps rather than
   * rejecting — the choice is the caller's, validated against the oracle). Use for multiasset
   * policy-id / asset-name maps.
   */
  public void forEachByteKey(DuplicateKeyPolicy policy, ByteKeyHandler handler) {
    forEachByteKey(reader, policy, key -> handler.read(this, key));
  }

  /**
   * {@link #forEachByteKey(DuplicateKeyPolicy, ByteKeyHandler)} over a bare {@link CborReader}, for
   * the decoders that hold one directly (a multiasset policy-id / asset-name map).
   */
  public static void forEachByteKey(
      CborReader r, DuplicateKeyPolicy policy, Consumer<byte[]> handler) {
    if (policy == DuplicateKeyPolicy.ALLOW) {
      iterateMap(r, false, () -> handler.accept(CborSegments.bytes(r.readByteString())));
      return;
    }
    forEachKeyedEntry(
        r,
        () -> ByteBuffer.wrap(CborSegments.bytes(r.readByteString())),
        policy,
        key ->
            new CborException(
                "duplicate byte-string key 0x"
                    + HexFormat.of().formatHex(key.array())
                    + " in a keyed map"),
        key -> handler.accept(key.array()));
  }

  // ────────────────────────── complete consumption ──────────────────────────

  /** Whether the cursor has consumed the entire input (no trailing bytes remain). */
  public boolean isFullyConsumed() {
    return !reader.hasRemaining();
  }

  /**
   * Assert the decode consumed exactly its input — no trailing bytes. Use after decoding a
   * self-delimited envelope (a standalone transaction, a block) so extra bytes past the declared
   * structure are a decode failure rather than silently ignored (CBOR-05). Throws {@link
   * CborException} if any bytes remain.
   */
  public void requireFullyConsumed() {
    if (reader.hasRemaining()) {
      throw new CborException(
          "trailing bytes after the decoded item at offset " + reader.position());
    }
  }

  // ────────────────────────── lenient-read delegation (ergonomic facade)
  // ──────────────────────────

  /**
   * @see CborReader#position()
   */
  public long position() {
    return reader.position();
  }

  /**
   * @see CborReader#hasRemaining()
   */
  public boolean hasRemaining() {
    return reader.hasRemaining();
  }

  /**
   * @see CborReader#peekMajorType()
   */
  public int peekMajorType() {
    return reader.peekMajorType();
  }

  /**
   * @see CborReader#readUInt()
   */
  public long readUInt() {
    return reader.readUInt();
  }

  /**
   * @see CborReader#readInt()
   */
  public long readInt() {
    return reader.readInt();
  }

  /**
   * @see CborReader#readBigInteger()
   */
  public BigInteger readBigInteger() {
    return reader.readBigInteger();
  }

  /**
   * @see CborReader#readByteString()
   */
  public MemorySegment readByteString() {
    return reader.readByteString();
  }

  /** A defensive {@code byte[]} copy of the next byte string. @see CborReader#readByteString() */
  public byte[] readByteStringBytes() {
    return CborSegments.bytes(reader.readByteString());
  }

  /**
   * @see CborReader#readTextString()
   */
  public String readTextString() {
    return reader.readTextString();
  }

  /**
   * @see CborReader#readBool()
   */
  public boolean readBool() {
    return reader.readBool();
  }

  /**
   * @see CborReader#readNull()
   */
  public void readNull() {
    reader.readNull();
  }

  /**
   * @see CborReader#readTag()
   */
  public long readTag() {
    return reader.readTag();
  }

  /**
   * @see CborReader#readArrayHeader()
   */
  public long readArrayHeader() {
    return reader.readArrayHeader();
  }

  /**
   * @see CborReader#readMapHeader()
   */
  public long readMapHeader() {
    return reader.readMapHeader();
  }

  /**
   * @see CborReader#tryReadBreak()
   */
  public boolean tryReadBreak() {
    return reader.tryReadBreak();
  }

  /**
   * @see CborReader#atBreak()
   */
  public boolean atBreak() {
    return reader.atBreak();
  }

  /**
   * @see CborReader#skipValue()
   */
  public void skipValue() {
    reader.skipValue();
  }

  /**
   * @see CborReader#readRawItem()
   */
  public MemorySegment readRawItem() {
    return reader.readRawItem();
  }

  /**
   * @see CborReader#readCborInCbor()
   */
  public MemorySegment readCborInCbor() {
    return reader.readCborInCbor();
  }

  /**
   * @see CborReader#copyBytes(long, long)
   */
  public byte[] copyBytes(long start, long end) {
    return reader.copyBytes(start, end);
  }

  private static CborException outOfDomain(String domain, long raw) {
    return new CborException(
        "unsigned integer " + Long.toUnsignedString(raw) + " is out of the " + domain + " domain");
  }
}
