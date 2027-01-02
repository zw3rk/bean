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

import com.zw3rk.bean.cbor.CborWriter;
import java.io.ByteArrayOutputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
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
 *
 * <p><b>Relationship to the {@code :cbor} module (DRY-13).</b> This is <em>not</em> a duplicate of
 * {@code CborReader}/{@code CborWriter}: the two implement deliberately different CBOR profiles.
 * {@code :cbor} is the Cardano-ledger wire profile (canonical encode, width-lenient decode,
 * fail-loud truncation, CBOR-6 canonical-simple rejection, iterative skip bounded by the remaining
 * input length, {@code CborException} taxonomy); this class is the Plutus-{@code Data} cborg-plain
 * profile pinned to {@code PlutusCore.Data} at plutus rev {@code 252301cbb7} (truncation-lenient
 * structural skip with the {@link #MAX_DATA_DEPTH} recursive cap, Constr tags 121/1280/102, 64-byte
 * bytestring chunking, indefinite non-empty arrays, {@code IllegalArgumentException} contract
 * pinned by the AR2-24/AR42/C1 regressions). Only where the profiles provably coincide is code
 * shared: in-range (±2^64) integer heads encode identically to the ledger profile (byte-equivalence
 * proven by BuiltinCborCrossCodecTest). Beyond that the profiles diverge by design — chunked Plutus
 * magnitudes here, one definite bignum string there. Do not "unify" the rest — the differences are
 * the point.
 */
final class BuiltinCbor {

  private BuiltinCbor() {}

  private static final BigInteger SEVEN = BigInteger.valueOf(7);
  private static final BigInteger ONE_TWENTY_EIGHT = BigInteger.valueOf(128);

  // HC9: no encoded-size ceiling. Container builtins build structure-sharing nodes (DataNodes) and
  // never encode; an encoding is produced only where bytes are the result, after a
  // size-proportional charge, so the budget bounds it exactly as upstream's does. The former
  // 2 MiB ceiling rejected budget-legal scripts upstream runs.

  private static int addExactCek(int a, int b, String what) {
    try {
      return Math.addExact(a, b);
    } catch (ArithmeticException e) {
      throw new CekMachine.CekException(what + ": encoded Data size overflows a 32-bit length");
    }
  }

  /**
   * Generous {@code Data} nesting backstop. Deep walkers hop to a large stack (DeepStack) past
   * {@link DeepStack#DEEP_HOP_DEPTH}, so realistic-deep Data (a ~8 000-deep redeemer) is handled
   * like cardano-node; this cap only fails closed on a truly-pathological depth, keeping the worker
   * stack from overflowing (U-2).
   */
  static final int MAX_DATA_DEPTH = 100_000;

  private static final int CACHE_MASK = 4095;

  /**
   * Wave 9 Phase 1 instrumentation gate: when {@code -Dcardano.bean.uplc.profile=true}, the cache
   * and copy hooks below record into the thread-confined {@link UplcProfile} window collector.
   * Absent, the JIT eliminates every hook. Production caches are never cleared or bypassed for
   * measurement.
   */
  private static final boolean PROFILE = UplcProfile.ENABLED;

  private record SizeEntry(byte[] key, long size) {}

  private record DecodeEntry(byte[] key, UplcAst.Const decoded, boolean exact) {
    DecodeEntry(byte[] key, UplcAst.Const decoded) {
      this(key, decoded, false);
    }
  }

  /**
   * HC26: the caches below are static and keyed by the {@code Data}'s own array, so an entry keeps
   * that array and its decoded value reachable after the evaluation ends (upstream's {@code Data}
   * dies with it). The decoding builtins are constant-cost and a script can produce large encodings
   * to decode, so unbounded admission let one script pin 4,096 megabyte arrays per cache. Every
   * admitted entry is therefore charged its approximate retained weight (twice the key's encoding,
   * for the key and the decoded copy, plus {@link #CACHED_ELEMENT_BYTES} per decoded container
   * element); once the weight admitted into the active epoch exceeds {@link #CACHED_WEIGHT_BUDGET}
   * the epoch is replaced by a fresh one, so the caches together never keep more than about that
   * much reachable. A single entry above {@link #MAX_CACHED_ENTRY_WEIGHT} is not cached. The caches
   * are transparent (a miss decodes or measures the identical value), so replacing the epoch
   * changes no result. A per-entry size cap alone was measured to cost 4-5x on real scripts that
   * re-destructure a large {@code ScriptContext}; the budget keeps their hits.
   */
  static final long CACHED_WEIGHT_BUDGET = 64L << 20;

  /** The largest single cache entry admitted, in the same approximate retained bytes. */
  static final long MAX_CACHED_ENTRY_WEIGHT = 4L << 20;

  /** Approximate retained bytes per decoded container element (wrapper, array, list slot). */
  private static final int CACHED_ELEMENT_BYTES = 48;

  /**
   * One generation of the three static caches. The triple of arrays and their admitted weight
   * always move together: lookups snapshot the reference once, so a lookup never observes a mixture
   * of two generations, and every admitted entry is stored into the exact epoch its weight was
   * charged against.
   */
  private static final class CacheEpoch {
    final SizeEntry[] size = new SizeEntry[CACHE_MASK + 1];
    final DecodeEntry[] decode = new DecodeEntry[CACHE_MASK + 1];
    final DecodeEntry[] leaf = new DecodeEntry[CACHE_MASK + 1];
    final java.util.concurrent.atomic.AtomicLong weight;

    CacheEpoch(long initialWeight) {
      this.weight = new java.util.concurrent.atomic.AtomicLong(initialWeight);
    }
  }

  /**
   * The active cache generation. Hot-path lookups read this reference once into a local; when the
   * admitted weight spends the budget, the charging thread installs a fresh epoch, so the old
   * arrays (and their retained weight) become unreachable atomically — no torn clears across the
   * three arrays and no post-clear uncharged resurrection.
   */
  private static final java.util.concurrent.atomic.AtomicReference<CacheEpoch> CACHE =
      new java.util.concurrent.atomic.AtomicReference<>(new CacheEpoch(0L));

  /**
   * Charge an entry keyed by {@code cbor} with {@code elements} decoded children against the active
   * epoch's budget, replacing the epoch when the budget is spent. Returns the epoch that accepted
   * and was charged the entry's weight — the caller must store into that epoch, not re-read {@link
   * #CACHE} — or {@code null} when the entry is too large to cache at all.
   */
  private static CacheEpoch admits(byte[] cbor, int elements) {
    long weight = 2L * cbor.length + (long) elements * CACHED_ELEMENT_BYTES;
    if (weight > MAX_CACHED_ENTRY_WEIGHT) {
      return null;
    }
    for (; ; ) {
      CacheEpoch epoch = CACHE.get();
      if (epoch.weight.addAndGet(weight) <= CACHED_WEIGHT_BUDGET) {
        return epoch;
      }
      // The budget is spent: install a fresh epoch already pre-charged with the triggering
      // entry's weight before publication. The discarded epoch keeps whatever this thread just
      // added, which is harmless — it is unreachable now. A thread that loses the CAS retries
      // and charges against the winning epoch instead.
      CacheEpoch fresh = new CacheEpoch(weight);
      if (CACHE.compareAndSet(epoch, fresh)) {
        return fresh;
      }
    }
  }

  /** Test hook: the weight admitted into the active epoch. */
  static long cachedWeight() {
    return CACHE.get().weight.get();
  }

  /** The decoded children a container cache entry keeps: a list's, or a constr's field list. */
  private static int decodedElements(UplcAst.Const decoded) {
    if (decoded instanceof UplcAst.Const.ProtoList list) {
      return list.elements().size();
    }
    if (decoded instanceof UplcAst.Const.ProtoPair(var tag, UplcAst.Const.ProtoList fields)) {
      return fields.elements().size();
    }
    return 0;
  }

  private static int cacheSlot(byte[] cbor) {
    int h = System.identityHashCode(cbor);
    return (h ^ (h >>> 12)) & CACHE_MASK;
  }

  private static UplcAst.Const lookupContainerCache(byte[] cbor, int slot, int op) {
    DecodeEntry[] decode = CACHE.get().decode;
    DecodeEntry e0 = decode[slot];
    if (e0 != null && e0.key == cbor) {
      if (PROFILE) {
        UplcProfile.containerPrimaryHit(op);
      }
      return e0.decoded;
    }
    DecodeEntry e1 = decode[(slot + 1) & CACHE_MASK];
    if (e1 != null && e1.key == cbor) {
      if (PROFILE) {
        UplcProfile.containerSecondaryHit(op);
      }
      return e1.decoded;
    }
    if (PROFILE) {
      UplcProfile.containerMiss(op);
    }
    return null;
  }

  private static void storeContainerCache(byte[] cbor, int slot, UplcAst.Const decoded) {
    storeContainerCache(cbor, slot, decoded, false);
  }

  private static void storeContainerCache(
      byte[] cbor, int slot, UplcAst.Const decoded, boolean exact) {
    CacheEpoch epoch = admits(cbor, decodedElements(decoded));
    if (epoch == null) {
      return;
    }
    DecodeEntry e0 = epoch.decode[slot];
    if (PROFILE) {
      UplcProfile.containerStored(e0 != null && e0.key != cbor);
    }
    if (e0 != null && e0.key != cbor) {
      epoch.decode[(slot + 1) & CACHE_MASK] = e0;
    }
    epoch.decode[slot] = new DecodeEntry(cbor, decoded, exact);
  }

  static void seedLeafCache(byte[] cbor, UplcAst.Const leaf, long sizeWords) {
    if (walkNodes == null && cbor.length > 0) {
      CacheEpoch epoch = admits(cbor, 0);
      if (epoch == null) {
        return;
      }
      int slot = cacheSlot(cbor);
      epoch.leaf[slot] = new DecodeEntry(cbor, leaf, (cbor[0] & 0xFF) != 0xFF);
      epoch.size[slot] = new SizeEntry(cbor, sizeWords);
      if (PROFILE) {
        UplcProfile.leafSeeded();
        UplcProfile.sizeSeeded();
      }
    }
  }

  // ===========================================================================
  // CBOR encoding helpers (minimal, sufficient for Plutus Core Data)
  // ===========================================================================

  /**
   * Encodes a BigInteger as a CBOR integer: uint/nint heads up to ±2^64 with minimal widths; beyond
   * that the magnitude uses the Plutus chunked profile (one definite string up to 64 bytes,
   * otherwise an indefinite string of 64-byte chunks — Note [Evading the 64-byte limit]), never the
   * ledger codec's single definite bignum string. DRY-13: inside ±2^64 this coincides with the
   * ledger wire profile, and BuiltinCborCrossCodecTest guards that coincidence there.
   */
  static byte[] encodeCborInteger(BigInteger n) {
    // All 64-bit uint/nint values encode into one exact-sized array (the unsigned-64 comparisons
    // in encodeCborHeader/headerSize keep 2^63..2^64-1 minimal-width).
    if (n.signum() >= 0) {
      if (n.bitLength() <= 64) {
        long u = n.longValue();
        byte[] out = new byte[headerSize(u)];
        encodeCborHeader(out, 0, 0, u);
        return out;
      }
    } else if (n.bitLength() <= 63) {
      long u = -1L - n.longValue();
      byte[] out = new byte[headerSize(u)];
      encodeCborHeader(out, 0, 1, u);
      return out;
    } else if (n.compareTo(WORD64_MIN) >= 0) {
      long u = n.not().longValue();
      byte[] out = new byte[headerSize(u)];
      encodeCborHeader(out, 0, 1, u);
      return out;
    }
    // Wide arm: the chunked Plutus profile (encodePlutusInteger's wide arm, inlined) — a definite
    // bignum limb wider than 64 bytes would fail flat-decode validation of the encoded Data.
    if (n.signum() >= 0) {
      return prefix((byte) 0xC2, canonicalBytes(unsignedMagnitude(n)));
    }
    return prefix((byte) 0xC3, canonicalBytes(unsignedMagnitude(n.not())));
  }

  /**
   * AD173: the index of a tag-102 {@code Constr} as upstream writes it, {@code CBOR.encodeInteger
   * i} ({@code Data.hs:151-160}): an ordinary head inside the 64-bit range, otherwise tag 2/3 over
   * ONE definite magnitude string of any length — cborg does not chunk it (chunking is {@code
   * encodeInteger}'s {@code I} profile, {@link #encodeCborInteger}). Only a magnitude over 64 bytes
   * differs, and it matches {@link #writeCborIntegerInto}, the canonical side.
   */
  static byte[] encodeConstrIndex(BigInteger tag) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    writeCborIntegerInto(tag, out);
    return out.toByteArray();
  }

  /** {@code 2^64}, hoisted: the bignum boundary probed on every wide integer. */
  private static final BigInteger TWO_POW_64 = BigInteger.ONE.shiftLeft(64);

  /** {@code 2^64 - 1}. Integers in {@code [-2^64, 2^64 - 1]} use an ordinary CBOR head. */
  private static final BigInteger WORD64_MAX = TWO_POW_64.subtract(BigInteger.ONE);

  /** {@code -2^64}, which is {@code -1 - (2^64 - 1)}. */
  private static final BigInteger WORD64_MIN = WORD64_MAX.negate().subtract(BigInteger.ONE);

  /**
   * Plutus {@code encodeInteger} ({@code PlutusCore.Data}). A value inside the {@code Word64} range
   * is an ordinary CBOR integer. Outside it, the magnitude is a byte string via {@code encodeBs}:
   * one definite string up to 64 bytes, otherwise an indefinite string of 64-byte chunks. The
   * ledger {@link CborWriter#writeInteger} emits one definite bignum and must not be used here — a
   * wide magnitude is a different profile (Note [Evading the 64-byte limit]).
   */
  private static byte[] encodePlutusInteger(BigInteger i) {
    if (i.compareTo(WORD64_MIN) >= 0 && i.compareTo(WORD64_MAX) <= 0) {
      return encodeCborInteger(i);
    }
    if (i.signum() >= 0) {
      return prefix((byte) 0xC2, canonicalBytes(unsignedMagnitude(i)));
    }
    return prefix((byte) 0xC3, canonicalBytes(unsignedMagnitude(i.not())));
  }

  /**
   * A CBOR major-type head for the unsigned 64-bit argument {@code u}, written directly into {@code
   * out} — {@link CborWriter}'s head encoding without a writer allocation.
   */
  private static void writeMajorHead(ByteArrayOutputStream out, int major, long u) {
    int hi = major << 5;
    if (Long.compareUnsigned(u, 24L) < 0) {
      out.write(hi | (int) u);
    } else if (Long.compareUnsigned(u, 0xFFL) <= 0) {
      out.write(hi | 24);
      out.write((int) u);
    } else if (Long.compareUnsigned(u, 0xFFFFL) <= 0) {
      out.write(hi | 25);
      out.write((int) (u >> 8));
      out.write((int) u);
    } else if (Long.compareUnsigned(u, 0xFFFFFFFFL) <= 0) {
      out.write(hi | 26);
      out.write((int) (u >> 24));
      out.write((int) (u >> 16));
      out.write((int) (u >> 8));
      out.write((int) u);
    } else {
      out.write(hi | 27);
      out.write((int) (u >> 56));
      out.write((int) (u >> 48));
      out.write((int) (u >> 40));
      out.write((int) (u >> 32));
      out.write((int) (u >> 24));
      out.write((int) (u >> 16));
      out.write((int) (u >> 8));
      out.write((int) u);
    }
  }

  /**
   * {@link #encodeCborInteger} writing directly into {@code out}: the same uint/nint heads up to
   * ±2^64 and the same tag-2/3 minimal definite magnitude beyond, with no {@link CborWriter} or
   * intermediate array.
   */
  private static void writeCborIntegerInto(BigInteger n, ByteArrayOutputStream out) {
    if (n.signum() >= 0) {
      if (n.bitLength() <= 64) { // fits in an unsigned 64-bit argument
        writeMajorHead(out, 0, n.longValue());
      } else {
        writeMajorHead(out, 6, 2);
        byte[] mag = unsignedMagnitude(n);
        writeMajorHead(out, 2, mag.length);
        out.writeBytes(mag);
      }
    } else {
      // A value in [-2^63, -1] needs no BigInteger arithmetic: -1 - n fits a signed long.
      if (n.bitLength() <= 63) {
        writeMajorHead(out, 1, -1L - n.longValue());
        return;
      }
      BigInteger m = n.not(); // -1 - n = |n| - 1, >= 0
      if (m.bitLength() <= 64) {
        writeMajorHead(out, 1, m.longValue());
      } else {
        writeMajorHead(out, 6, 3);
        byte[] mag = unsignedMagnitude(m);
        writeMajorHead(out, 2, mag.length);
        out.writeBytes(mag);
      }
    }
  }

  /**
   * {@link #encodePlutusInteger} writing directly into {@code out}: an ordinary CBOR integer inside
   * the {@code Word64} range, otherwise tag 2/3 around the same chunked magnitude {@link
   * #canonicalBytesInto} produces.
   */
  private static void writePlutusIntegerInto(BigInteger i, ByteArrayOutputStream out) {
    if (i.compareTo(WORD64_MIN) >= 0 && i.compareTo(WORD64_MAX) <= 0) {
      writeCborIntegerInto(i, out);
      return;
    }
    if (i.signum() >= 0) {
      out.write(0xC2);
      canonicalBytesInto(unsignedMagnitude(i), out);
      return;
    }
    out.write(0xC3);
    canonicalBytesInto(unsignedMagnitude(i.not()), out);
  }

  /**
   * Minimal unsigned big-endian magnitude. Zero is a single {@code 0} byte, matching {@code
   * integerToBytes}.
   */
  private static byte[] unsignedMagnitude(BigInteger n) {
    if (n.signum() == 0) {
      return new byte[] {0};
    }
    byte[] raw = n.toByteArray();
    if (raw.length > 1 && raw[0] == 0) {
      return Arrays.copyOfRange(raw, 1, raw.length);
    }
    return raw;
  }

  private static byte[] prefix(byte head, byte[] rest) {
    byte[] out = new byte[1 + rest.length];
    out[0] = head;
    System.arraycopy(rest, 0, out, 1, rest.length);
    return out;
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
    if (Long.compareUnsigned(value, 24L) < 0) {
      buf[pos] = (byte) ((majorType << 5) | (int) value);
      return pos + 1;
    } else if (Long.compareUnsigned(value, 0xFFL) <= 0) {
      buf[pos] = (byte) ((majorType << 5) | 24);
      buf[pos + 1] = (byte) value;
      return pos + 2;
    } else if (Long.compareUnsigned(value, 0xFFFFL) <= 0) {
      buf[pos] = (byte) ((majorType << 5) | 25);
      buf[pos + 1] = (byte) (value >> 8);
      buf[pos + 2] = (byte) value;
      return pos + 3;
    } else if (Long.compareUnsigned(value, 0xFFFFFFFFL) <= 0) {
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
    if (Long.compareUnsigned(len, 24L) < 0) return 1;
    if (Long.compareUnsigned(len, 0xFFL) <= 0) return 2;
    if (Long.compareUnsigned(len, 0xFFFFL) <= 0) return 3;
    if (Long.compareUnsigned(len, 0xFFFFFFFFL) <= 0) return 5;
    return 9;
  }

  /**
   * The encoding of a {@code Data} node (HC9): exactly the bytes the container builtin produced
   * when it encoded eagerly, over the children's own encodings.
   */
  static byte[] encodeNode(UplcAst.Const.DataValue node) {
    // One pass into one exactly-sized buffer (F1): the length of every node is measured once
    // (memoized as a long, so a shared sub-term is measured once), then the tree is written
    // straight into the buffer; no intermediate level's encoding is allocated or retained.
    long len = nodeEncodedLength(node, 0);
    if (len > Integer.MAX_VALUE - 8) {
      throw new CekMachine.CekException("encoded Data size overflows a 32-bit length");
    }
    byte[] out = new byte[(int) len];
    int end = writeNode(node, out, 0, 0);
    if (end != out.length) {
      throw new IllegalStateException("Data node encoding length mismatch: " + end + " != " + len);
    }
    return out;
  }

  /** The length of {@link #encodeNode}'s output for {@code node}, measured without encoding. */
  static long encodedLength(UplcAst.Const.DataValue node) {
    return nodeEncodedLength(node, 0);
  }

  /** The length of a byte-backed child's first item, as the eager builders copied it. */
  private static int childItemLength(byte[] cbor) {
    return isKnownExactItem(cbor) ? cbor.length : firstItemLength(cbor, new int[1]);
  }

  private static long nodeEncodedLength(UplcAst.Const.DataValue node, int depth) {
    long memo = node.encodedLengthMemo();
    if (memo >= 0) {
      return memo;
    }
    if (depth > MAX_DATA_DEPTH) {
      throw new CekMachine.CekException("Data nesting exceeds " + MAX_DATA_DEPTH);
    }
    if (depth == DeepStack.DEEP_HOP_DEPTH && !DeepStack.onDeepStackThread()) {
      return DeepStack.run("uplc-deep-data", () -> nodeEncodedLength(node, depth));
    }
    List<UplcAst.Const> kids = DataNodes.spine(node.children().elements());
    int n = kids.size();
    long len =
        switch (node.kind()) {
          case UplcAst.Const.DataValue.CONSTR -> constrHeadLength(node.tag()) + headerSize(n);
          case UplcAst.Const.DataValue.MAP -> headerSize(n);
          default -> 2; // 0x9f ... 0xff
        };
    for (UplcAst.Const c : kids) {
      if (c instanceof UplcAst.Const.ProtoPair(var k, var v)) {
        len = satAddLength(len, itemLength((UplcAst.Const.DataValue) k, depth));
        len = satAddLength(len, itemLength((UplcAst.Const.DataValue) v, depth));
      } else {
        len = satAddLength(len, itemLength((UplcAst.Const.DataValue) c, depth));
      }
    }
    node.setEncodedLengthMemo(len);
    return len;
  }

  private static long itemLength(UplcAst.Const.DataValue d, int depth) {
    return d.isNode() ? nodeEncodedLength(d, depth + 1) : childItemLength(d.cbor());
  }

  private static long satAddLength(long a, long b) {
    long r = a + b;
    return r < 0 ? Long.MAX_VALUE : r;
  }

  /** The bytes before a Constr's field array header, as {@link #encodeCborConstr} writes them. */
  private static int constrHeadLength(BigInteger tag) {
    if (tag.signum() >= 0 && tag.compareTo(SEVEN) < 0) {
      return 2;
    }
    if (tag.signum() >= 0 && tag.compareTo(ONE_TWENTY_EIGHT) < 0) {
      return 3;
    }
    return 3 + encodeConstrIndex(tag).length;
  }

  private static int writeNode(UplcAst.Const.DataValue node, byte[] out, int pos, int depth) {
    if (depth == DeepStack.DEEP_HOP_DEPTH && !DeepStack.onDeepStackThread()) {
      int startPos = pos;
      return DeepStack.run("uplc-deep-data", () -> writeNode(node, out, startPos, depth));
    }
    List<UplcAst.Const> kids = DataNodes.spine(node.children().elements());
    int n = kids.size();
    switch (node.kind()) {
      case UplcAst.Const.DataValue.CONSTR -> {
        BigInteger tag = node.tag();
        if (tag.signum() >= 0 && tag.compareTo(SEVEN) < 0) {
          out[pos++] = (byte) 0xD8;
          out[pos++] = (byte) (121 + tag.intValueExact());
        } else if (tag.signum() >= 0 && tag.compareTo(ONE_TWENTY_EIGHT) < 0) {
          int ct = 1280 + (tag.intValueExact() - 7);
          out[pos++] = (byte) 0xD9;
          out[pos++] = (byte) (ct >> 8);
          out[pos++] = (byte) ct;
        } else {
          out[pos++] = (byte) 0xD8;
          out[pos++] = (byte) 102;
          out[pos++] = (byte) 0x82;
          byte[] t = encodeConstrIndex(tag);
          System.arraycopy(t, 0, out, pos, t.length);
          pos += t.length;
        }
        pos = encodeCborHeader(out, pos, 4, n);
      }
      case UplcAst.Const.DataValue.MAP -> pos = encodeCborHeader(out, pos, 5, n);
      default -> out[pos++] = (byte) 0x9f;
    }
    for (UplcAst.Const c : kids) {
      if (c instanceof UplcAst.Const.ProtoPair(var k, var v)) {
        pos = writeItem((UplcAst.Const.DataValue) k, out, pos, depth);
        pos = writeItem((UplcAst.Const.DataValue) v, out, pos, depth);
      } else {
        pos = writeItem((UplcAst.Const.DataValue) c, out, pos, depth);
      }
    }
    if (node.kind() == UplcAst.Const.DataValue.LIST) {
      out[pos++] = (byte) 0xff;
    }
    return pos;
  }

  private static int writeItem(UplcAst.Const.DataValue d, byte[] out, int pos, int depth) {
    if (d.isNode()) {
      return writeNode(d, out, pos, depth + 1);
    }
    byte[] b = d.cbor();
    int len = childItemLength(b);
    System.arraycopy(b, 0, out, pos, len);
    return pos + len;
  }

  /**
   * {@code serialiseData} of a node (F1): the canonical encoding written straight from the tree in
   * one pass, byte-identical to {@code canonicalizeData(encodeNode(node))} — a byte-backed child is
   * canonicalized from its first item exactly as the walk over the encoding would — without the
   * intermediate encoding.
   */
  static byte[] serialiseNode(UplcAst.Const.DataValue node) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(64);
    serialiseNodeInto(node, 0, out);
    return out.toByteArray();
  }

  private static void serialiseNodeInto(
      UplcAst.Const.DataValue d, int depth, ByteArrayOutputStream out) {
    if (depth > MAX_DATA_DEPTH) {
      throw new CekMachine.CekException("serialiseData: Data nesting exceeds " + MAX_DATA_DEPTH);
    }
    if (depth == DeepStack.DEEP_HOP_DEPTH && !DeepStack.onDeepStackThread()) {
      DeepStack.run(
          "uplc-deep-data",
          () -> {
            serialiseNodeInto(d, depth, out);
            return null;
          });
      return;
    }
    if (!d.isNode()) {
      int[] p = {0, 0};
      canonicalizeAt(d.cbor(), p, depth, out);
      return;
    }
    List<UplcAst.Const> kids = DataNodes.spine(d.children().elements());
    switch (d.kind()) {
      case UplcAst.Const.DataValue.MAP -> {
        writeMapHead(out, kids.size());
        for (UplcAst.Const c : kids) {
          var pair = (UplcAst.Const.ProtoPair) c;
          serialiseNodeInto((UplcAst.Const.DataValue) pair.fst(), depth + 1, out);
          serialiseNodeInto((UplcAst.Const.DataValue) pair.snd(), depth + 1, out);
        }
      }
      case UplcAst.Const.DataValue.CONSTR -> {
        writeConstrHead(d.tag(), out);
        serialiseNodeItems(kids, depth, out);
      }
      default -> serialiseNodeItems(kids, depth, out);
    }
  }

  private static void serialiseNodeItems(
      List<UplcAst.Const> kids, int depth, ByteArrayOutputStream out) {
    if (kids.isEmpty()) {
      out.write(0x80);
      return;
    }
    out.write(0x9f);
    for (UplcAst.Const c : kids) {
      serialiseNodeInto((UplcAst.Const.DataValue) c, depth + 1, out);
    }
    out.write(0xff);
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

    // Calculate total size with checked arithmetic: an unchecked `+=` wraps negative at 31
    // doublings and a bare `new byte[total]` exhausts the heap at 24 doublings, both for
    // constant-cost builtins. Fail the script instead.
    // The first-item lengths are measured once here and reused by the copy below, so the second
    // pass never calls firstItemLength a second time.
    List<UplcAst.Const> elems = args.elements();
    int n = elems.size();
    int[] argLens = null;
    int argsCborLen = 0;
    // Lazily allocated measuring cursor (firstItemLength resets it per item).
    int[] measure = null;
    boolean allExact = true;
    List<UplcAst.Const> cur = elems;
    int i = 0;
    while (cur instanceof Builtins.ConsList cl) {
      byte[] elemCbor = ((UplcAst.Const.DataValue) cl.headVal()).cbor();
      int len;
      if (isKnownExactItem(elemCbor)) {
        len = elemCbor.length;
      } else {
        if (measure == null) {
          measure = new int[1];
        }
        len = firstItemLength(elemCbor, measure);
        if (measure[0] != elemCbor.length || (elemCbor[0] & 0xFF) == 0xFF) {
          allExact = false;
        }
        if (len != elemCbor.length && argLens == null) {
          argLens = backfillExactLengths(elems, n, i);
        }
      }
      if (argLens != null) {
        argLens[i] = len;
      }
      argsCborLen = addExactCek(argsCborLen, len, "constrData");
      i++;
      cur = cl.tailList();
    }
    for (int k = 0, m = cur.size(); k < m; k++, i++) {
      byte[] elemCbor = ((UplcAst.Const.DataValue) cur.get(k)).cbor();
      int len;
      if (isKnownExactItem(elemCbor)) {
        len = elemCbor.length;
      } else {
        if (measure == null) {
          measure = new int[1];
        }
        len = firstItemLength(elemCbor, measure);
        if (measure[0] != elemCbor.length || (elemCbor[0] & 0xFF) == 0xFF) {
          allExact = false;
        }
        if (len != elemCbor.length && argLens == null) {
          argLens = backfillExactLengths(elems, n, i);
        }
      }
      if (argLens != null) {
        argLens[i] = len;
      }
      argsCborLen = addExactCek(argsCborLen, len, "constrData");
    }

    if (tag.signum() >= 0 && tag.compareTo(SEVEN) < 0) {
      // Compact: tag 121+t, then array of args. 0 <= t < 7, so the int cast is safe.
      int t = tag.intValueExact();
      int arrayHeaderSize = headerSize(args.elements().size());
      int totalLen = addExactCek(2 + arrayHeaderSize, argsCborLen, "constrData");
      byte[] cbor = new byte[totalLen];
      int pos = 0;
      cbor[pos++] = (byte) 0xD8; // CBOR tag (1-byte argument)
      cbor[pos++] = (byte) (121 + t); // tag 121+n
      pos = encodeCborHeader(cbor, pos, 4, args.elements().size()); // array
      copyDataCbor(cbor, pos, args, argLens);
      if (allExact && walkNodes == null && tag.signum() >= 0 && tag.bitLength() <= 64) {
        seedConstrCache(cbor, tag, args);
      }
      return cbor;
    } else if (tag.signum() >= 0 && tag.compareTo(ONE_TWENTY_EIGHT) < 0) {
      // Alternative: tag 1280+(t-7) as 2-byte tag (0xD9). 7 <= t < 128, so the int cast is safe.
      int t = tag.intValueExact();
      int cborTag = 1280 + (t - 7);
      int arrayHeaderSize = headerSize(args.elements().size());
      int totalLen = addExactCek(3 + arrayHeaderSize, argsCborLen, "constrData");
      byte[] cbor = new byte[totalLen];
      int pos = 0;
      cbor[pos++] = (byte) 0xD9; // CBOR tag (2-byte argument)
      cbor[pos++] = (byte) (cborTag >> 8);
      cbor[pos++] = (byte) cborTag;
      pos = encodeCborHeader(cbor, pos, 4, args.elements().size());
      copyDataCbor(cbor, pos, args, argLens);
      if (allExact && walkNodes == null && tag.signum() >= 0 && tag.bitLength() <= 64) {
        seedConstrCache(cbor, tag, args);
      }
      return cbor;
    } else {
      // General: tag 102, then array of [tag, args]
      byte[] tagCbor = encodeConstrIndex(tag);
      int arrayOf2HeaderSize = 1; // 0x82
      int argsArrayHeaderSize = headerSize(args.elements().size());
      int totalLen =
          addExactCek(
              addExactCek(
                  addExactCek(2 + arrayOf2HeaderSize, tagCbor.length, "constrData"),
                  argsArrayHeaderSize,
                  "constrData"),
              argsCborLen,
              "constrData");
      byte[] cbor = new byte[totalLen];
      int pos = 0;
      cbor[pos++] = (byte) 0xD8; // CBOR tag
      cbor[pos++] = (byte) 102; // tag 102
      cbor[pos++] = (byte) 0x82; // array of 2
      System.arraycopy(tagCbor, 0, cbor, pos, tagCbor.length);
      pos += tagCbor.length;
      pos = encodeCborHeader(cbor, pos, 4, args.elements().size());
      copyDataCbor(cbor, pos, args, argLens);
      if (allExact && walkNodes == null && tag.signum() >= 0 && tag.bitLength() <= 64) {
        seedConstrCache(cbor, tag, args);
      }
      return cbor;
    }
  }

  private static void seedConstrCache(byte[] cbor, BigInteger tag, UplcAst.Const.ProtoList args) {
    // Large encodings are never re-decoded whole; keep them out of the container cache.
    if (cbor.length > 4096) {
      return;
    }
    UplcAst.Const.ProtoList cachedFields =
        args.elements().isEmpty()
            ? BuiltinData.NIL_DATA
            : new UplcAst.Const.ProtoList(
                UplcAst.Type.DATA, Builtins.DroppedHeadList.wrapRoot(args.elements()));
    storeContainerCache(
        cbor,
        cacheSlot(cbor),
        new UplcAst.Const.ProtoPair(UplcAst.Const.IntegerValue.of(tag), cachedFields),
        true);
  }

  /**
   * PLT31-1: the byte length of the first CBOR {@code Data} item in {@code cbor}. The Flat {@code
   * con data} decoder tolerates trailing bytes after the first valid item (matching {@code
   * FlatViaSerialise} / {@code Codec.Serialise.deserialiseOrFail}), so a decoded {@code DataValue}
   * may carry a trailing tail. Only the first item is the value's encoding; copying the whole array
   * into a constructed {@code Constr}, {@code Map} or {@code List} would splice the tail in as
   * extra elements. Falls back to {@code cbor.length} when the cursor does not advance or when the
   * item does not decode (preserving the previous verbatim behaviour for malformed input).
   */
  static int firstItemLength(byte[] cbor) {
    return firstItemLength(cbor, new int[1]);
  }

  /**
   * As {@link #firstItemLength(byte[])}, measuring into the caller's {@code pos} cursor (reset to
   * zero first) instead of allocating one per item: the encode passes above reuse a single cursor
   * for every element.
   */
  private static int firstItemLength(byte[] cbor, int[] pos) {
    pos[0] = 0;
    try {
      skipCborValue(cbor, pos);
    } catch (RuntimeException malformed) {
      pos[0] = -1;
      return cbor.length;
    }
    if (pos[0] <= 0 || pos[0] > cbor.length) {
      pos[0] = -1;
      return cbor.length;
    }
    return pos[0];
  }

  private static int[] backfillExactLengths(List<UplcAst.Const> elems, int n, int count) {
    int[] lens = new int[n];
    List<UplcAst.Const> cur = elems;
    int j = 0;
    while (cur instanceof Builtins.ConsList cl && j < count) {
      lens[j++] = ((UplcAst.Const.DataValue) cl.headVal()).cbor().length;
      cur = cl.tailList();
    }
    for (int k = 0; j < count; k++, j++) {
      lens[j] = ((UplcAst.Const.DataValue) cur.get(k)).cbor().length;
    }
    return lens;
  }

  private static boolean isKnownExactItem(byte[] cbor) {
    int len = cbor.length;
    if (len == 0) {
      return false;
    }
    int b0 = cbor[0] & 0xFF;
    if (b0 == 0xFF) {
      return false;
    }
    // Fast O(1) header check for 1-byte ints, 2-byte ints, short/1-byte-len bytestrings, and empty
    // Constr 0..6:
    if ((b0 & 0xDF) < 0x18) {
      return len == 1;
    }
    if (b0 == 0x18 || b0 == 0x38) {
      return len == 2;
    }
    if (b0 >= 0x40 && b0 < 0x58) {
      return len == 1 + (b0 & 0x1F);
    }
    if (b0 == 0x58 && len >= 2) {
      return len == 2 + (cbor[1] & 0xFF);
    }
    if (walkNodes == null) {
      int slot = cacheSlot(cbor);
      CacheEpoch epoch = CACHE.get();
      DecodeEntry le = epoch.leaf[slot];
      if (le != null && le.key == cbor && le.exact) {
        return true;
      }
      DecodeEntry ce0 = epoch.decode[slot];
      if (ce0 != null && ce0.key == cbor && ce0.exact) {
        return true;
      }
      DecodeEntry ce1 = epoch.decode[(slot + 1) & CACHE_MASK];
      if (ce1 != null && ce1.key == cbor && ce1.exact) {
        return true;
      }
    }
    return false;
  }

  private static void copyDataCbor(byte[] buf, int pos, UplcAst.Const.ProtoList args, int[] lens) {
    List<UplcAst.Const> elems = args.elements();
    if (lens == null) {
      List<UplcAst.Const> cur = elems;
      while (cur instanceof Builtins.ConsList cl) {
        byte[] elemCbor = ((UplcAst.Const.DataValue) cl.headVal()).cbor();
        System.arraycopy(elemCbor, 0, buf, pos, elemCbor.length);
        pos += elemCbor.length;
        cur = cl.tailList();
      }
      for (int k = 0, m = cur.size(); k < m; k++) {
        byte[] elemCbor = ((UplcAst.Const.DataValue) cur.get(k)).cbor();
        System.arraycopy(elemCbor, 0, buf, pos, elemCbor.length);
        pos += elemCbor.length;
      }
      return;
    }
    List<UplcAst.Const> cur = elems;
    int i = 0;
    while (cur instanceof Builtins.ConsList cl) {
      byte[] elemCbor = ((UplcAst.Const.DataValue) cl.headVal()).cbor();
      int len = lens[i++];
      System.arraycopy(elemCbor, 0, buf, pos, len);
      pos += len;
      cur = cl.tailList();
    }
    for (int k = 0, m = cur.size(); k < m; k++) {
      byte[] elemCbor = ((UplcAst.Const.DataValue) cur.get(k)).cbor();
      int len = lens[i++];
      System.arraycopy(elemCbor, 0, buf, pos, len);
      pos += len;
    }
  }

  static byte[] encodeCborMap(List<UplcAst.Const.ProtoPair> pairs) {
    // Map is CBOR major type 5. The first-item lengths are measured once here and reused by the
    // copy below, so the second pass never calls firstItemLength a second time.
    int[] keyLens = new int[pairs.size()];
    int[] valLens = new int[pairs.size()];
    int totalLen = 0;
    int pairIdx = 0;
    // One measuring cursor for every key and value (firstItemLength resets it per item).
    int[] pos = new int[1];
    for (var pair : pairs) {
      int keyLen = firstItemLength(((UplcAst.Const.DataValue) pair.fst()).cbor(), pos);
      int valLen = firstItemLength(((UplcAst.Const.DataValue) pair.snd()).cbor(), pos);
      keyLens[pairIdx] = keyLen;
      valLens[pairIdx] = valLen;
      pairIdx++;
      totalLen = addExactCek(totalLen, keyLen, "mapData");
      totalLen = addExactCek(totalLen, valLen, "mapData");
    }
    int headerSz = headerSize(pairs.size());
    totalLen = addExactCek(headerSz, totalLen, "mapData");
    byte[] cbor = new byte[totalLen];
    int dst = encodeCborHeader(cbor, 0, 5, pairs.size());
    int copyIdx = 0;
    for (var pair : pairs) {
      byte[] keyCbor = ((UplcAst.Const.DataValue) pair.fst()).cbor();
      byte[] valCbor = ((UplcAst.Const.DataValue) pair.snd()).cbor();
      int keyLen = keyLens[copyIdx];
      int valLen = valLens[copyIdx];
      copyIdx++;
      System.arraycopy(keyCbor, 0, cbor, dst, keyLen);
      dst += keyLen;
      System.arraycopy(valCbor, 0, cbor, dst, valLen);
      dst += valLen;
    }
    return cbor;
  }

  /**
   * As {@link #encodeCborMap(List)}, over a validated {@code [(Data, Data)]} {@link
   * UplcAst.Const.ProtoList}: {@code mapData} validates the elements and hands the list over
   * instead of copying them into a pair list first. Every element must be a {@code ProtoPair} of
   * {@code DataValue}s (the caller validated that); the cast reads them in place.
   */
  static byte[] encodeCborMap(UplcAst.Const.ProtoList list) {
    // Map is CBOR major type 5. The first-item lengths are measured once here and reused by the
    // copy below, so the second pass never calls firstItemLength a second time.
    List<UplcAst.Const> elements = list.elements();
    int[] keyLens = new int[elements.size()];
    int[] valLens = new int[elements.size()];
    int totalLen = 0;
    int pairIdx = 0;
    // One measuring cursor for every key and value (firstItemLength resets it per item).
    int[] pos = new int[1];
    boolean allExact = true;
    for (var elem : elements) {
      var pair = (UplcAst.Const.ProtoPair) elem;
      byte[] keyCbor = ((UplcAst.Const.DataValue) pair.fst()).cbor();
      byte[] valCbor = ((UplcAst.Const.DataValue) pair.snd()).cbor();
      int keyLen = firstItemLength(keyCbor, pos);
      if (pos[0] != keyCbor.length || (keyCbor[0] & 0xFF) == 0xFF) {
        allExact = false;
      }
      int valLen = firstItemLength(valCbor, pos);
      if (pos[0] != valCbor.length || (valCbor[0] & 0xFF) == 0xFF) {
        allExact = false;
      }
      keyLens[pairIdx] = keyLen;
      valLens[pairIdx] = valLen;
      pairIdx++;
      totalLen = addExactCek(totalLen, keyLen, "mapData");
      totalLen = addExactCek(totalLen, valLen, "mapData");
    }
    int headerSz = headerSize(elements.size());
    totalLen = addExactCek(headerSz, totalLen, "mapData");
    byte[] cbor = new byte[totalLen];
    int dst = encodeCborHeader(cbor, 0, 5, elements.size());
    int copyIdx = 0;
    for (var elem : elements) {
      var pair = (UplcAst.Const.ProtoPair) elem;
      byte[] keyCbor = ((UplcAst.Const.DataValue) pair.fst()).cbor();
      byte[] valCbor = ((UplcAst.Const.DataValue) pair.snd()).cbor();
      int keyLen = keyLens[copyIdx];
      int valLen = valLens[copyIdx];
      copyIdx++;
      System.arraycopy(keyCbor, 0, cbor, dst, keyLen);
      dst += keyLen;
      System.arraycopy(valCbor, 0, cbor, dst, valLen);
      dst += valLen;
    }
    if (allExact && walkNodes == null && cbor.length <= 4096) {
      UplcAst.Const.ProtoList cachedMap =
          elements.isEmpty()
              ? BuiltinData.NIL_PAIR_DATA
              : new UplcAst.Const.ProtoList(
                  BuiltinData.PAIR_OF_DATA, Builtins.DroppedHeadList.wrapRoot(elements));
      storeContainerCache(cbor, cacheSlot(cbor), cachedMap, true);
    }
    return cbor;
  }

  static byte[] encodeCborList(UplcAst.Const.ProtoList list) {
    // List data uses indefinite-length array: 0x9f ... 0xff. The first-item lengths are measured
    // once here and reused by the copy below, so the second pass never calls firstItemLength a
    // second time.
    List<UplcAst.Const> elems = list.elements();
    int n = elems.size();
    int[] elemLens = null;
    int totalLen = 0;
    // Lazily allocated measuring cursor (firstItemLength resets it per item).
    int[] pos = null;
    boolean allExact = true;
    List<UplcAst.Const> cur = elems;
    int i = 0;
    while (cur instanceof Builtins.ConsList cl) {
      byte[] elemCbor = ((UplcAst.Const.DataValue) cl.headVal()).cbor();
      int len;
      if (isKnownExactItem(elemCbor)) {
        len = elemCbor.length;
      } else {
        if (pos == null) {
          pos = new int[1];
        }
        len = firstItemLength(elemCbor, pos);
        if (pos[0] != elemCbor.length || (elemCbor[0] & 0xFF) == 0xFF) {
          allExact = false;
        }
        if (len != elemCbor.length && elemLens == null) {
          elemLens = backfillExactLengths(elems, n, i);
        }
      }
      if (elemLens != null) {
        elemLens[i] = len;
      }
      totalLen = addExactCek(totalLen, len, "listData");
      i++;
      cur = cl.tailList();
    }
    for (int k = 0, m = cur.size(); k < m; k++, i++) {
      byte[] elemCbor = ((UplcAst.Const.DataValue) cur.get(k)).cbor();
      int len;
      if (isKnownExactItem(elemCbor)) {
        len = elemCbor.length;
      } else {
        if (pos == null) {
          pos = new int[1];
        }
        len = firstItemLength(elemCbor, pos);
        if (pos[0] != elemCbor.length || (elemCbor[0] & 0xFF) == 0xFF) {
          allExact = false;
        }
        if (len != elemCbor.length && elemLens == null) {
          elemLens = backfillExactLengths(elems, n, i);
        }
      }
      if (elemLens != null) {
        elemLens[i] = len;
      }
      totalLen = addExactCek(totalLen, len, "listData");
    }
    totalLen = addExactCek(totalLen, 2, "listData"); // 0x9f + items + 0xff
    byte[] cbor = new byte[totalLen];
    int dst = 0;
    cbor[dst++] = (byte) 0x9f; // indefinite array
    if (elemLens == null) {
      cur = elems;
      while (cur instanceof Builtins.ConsList cl) {
        byte[] elemCbor = ((UplcAst.Const.DataValue) cl.headVal()).cbor();
        System.arraycopy(elemCbor, 0, cbor, dst, elemCbor.length);
        dst += elemCbor.length;
        cur = cl.tailList();
      }
      for (int k = 0, m = cur.size(); k < m; k++) {
        byte[] elemCbor = ((UplcAst.Const.DataValue) cur.get(k)).cbor();
        System.arraycopy(elemCbor, 0, cbor, dst, elemCbor.length);
        dst += elemCbor.length;
      }
    } else {
      cur = elems;
      i = 0;
      while (cur instanceof Builtins.ConsList cl) {
        byte[] elemCbor = ((UplcAst.Const.DataValue) cl.headVal()).cbor();
        int elemLen = elemLens[i++];
        System.arraycopy(elemCbor, 0, cbor, dst, elemLen);
        dst += elemLen;
        cur = cl.tailList();
      }
      for (int k = 0, m = cur.size(); k < m; k++) {
        byte[] elemCbor = ((UplcAst.Const.DataValue) cur.get(k)).cbor();
        int elemLen = elemLens[i++];
        System.arraycopy(elemCbor, 0, cbor, dst, elemLen);
        dst += elemLen;
      }
    }
    cbor[dst] = (byte) 0xff; // break
    if (allExact && walkNodes == null && cbor.length <= 4096) {
      UplcAst.Const.ProtoList cachedList =
          list.elements().isEmpty()
              ? BuiltinData.NIL_DATA
              : new UplcAst.Const.ProtoList(
                  UplcAst.Type.DATA, Builtins.DroppedHeadList.wrapRoot(list.elements()));
      storeContainerCache(cbor, cacheSlot(cbor), cachedList, true);
    }
    return cbor;
  }

  // ===========================================================================
  // CBOR decoding helpers
  // ===========================================================================

  static BigInteger decodeCborInteger(byte[] cbor) {
    if (cbor.length == 0) {
      throw new IllegalArgumentException("empty CBOR data for integer");
    }
    int initial = cbor[0] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;
    if (majorType == 0) {
      long v = decodeCborLengthAt(cbor, 1, additional);
      if (additional == 27 && v < 0) {
        return BigInteger.valueOf(v).add(TWO_POW_64);
      }
      return BigInteger.valueOf(v);
    }
    if (majorType == 1) {
      long v = decodeCborLengthAt(cbor, 1, additional);
      if (v >= 0) {
        return BigInteger.valueOf(-1L - v);
      }
      return BigInteger.valueOf(v).add(TWO_POW_64).not();
    }
    return decodeCborInteger(cbor, new int[] {0});
  }

  private static UplcAst.Const.IntegerValue decodeCborIntegerValueFast(byte[] cbor) {
    if (cbor.length == 0) {
      throw new IllegalArgumentException("empty CBOR data for integer");
    }
    int initial = cbor[0] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;
    if (majorType == 0) {
      long v = decodeCborLengthAt(cbor, 1, additional);
      if (additional == 27 && v < 0) {
        return UplcAst.Const.IntegerValue.of(BigInteger.valueOf(v).add(TWO_POW_64));
      }
      return UplcAst.Const.IntegerValue.of(v);
    }
    if (majorType == 1) {
      long v = decodeCborLengthAt(cbor, 1, additional);
      if (v >= 0) {
        return UplcAst.Const.IntegerValue.of(-1L - v);
      }
      return UplcAst.Const.IntegerValue.of(BigInteger.valueOf(v).add(TWO_POW_64).not());
    }
    return UplcAst.Const.IntegerValue.of(decodeCborInteger(cbor, new int[] {0}));
  }

  static BigInteger decodeCborInteger(byte[] cbor, int[] posRef) {
    if (posRef[0] >= cbor.length) {
      throw new IllegalArgumentException("empty CBOR data for integer");
    }
    int pos = posRef[0];
    int initial = cbor[pos] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;
    posRef[0] = pos + 1;

    if (majorType == 0) {
      // Positive integer
      return decodeCborUintValue(cbor, posRef, additional);
    } else if (majorType == 1) {
      // Negative integer: -1 - n. The definite widths below 8 bytes always yield a
      // non-negative long, so the common case needs no BigInteger arithmetic.
      long v = decodeCborLength(cbor, posRef, additional);
      if (v >= 0) {
        return BigInteger.valueOf(-1L - v);
      }
      // An 8-byte width with the high bit set: the true magnitude is v + 2^64.
      // .not() is -x - 1 without the intermediate negation object.
      return BigInteger.valueOf(v).add(TWO_POW_64).not();
    } else if (majorType == 6 && (additional == 2 || additional == 3)) {
      // Tagged bignum: tag 2 = positive, tag 3 = negative. The 1-byte tag
      // (0xC2/0xC3) is followed by the magnitude byte string — skip the tag.
      posRef[0] = pos + 1;
      byte[] bytes = decodeCborByteString(cbor, posRef);
      BigInteger n = new BigInteger(1, bytes); // unsigned
      if (additional == 3) {
        // Negative bignum: tag 3 means -(n+1)
        n = n.not();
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
  /**
   * Value-only definite-length read at the absolute position {@code pos} (positioned just past the
   * initial byte) given that byte's {@code additional} bits — the same unroll as {@link
   * #decodeCborLength} but without a {@code posRef} allocation or cursor advance, for callers that
   * only need the value (tag reads in {@code classifyAt}, map-header iteration).
   */
  private static long decodeCborLengthAt(byte[] data, int pos, int additional) {
    if (additional < 24) {
      return additional;
    } else if (additional == 24 && pos < data.length) {
      return data[pos] & 0xFF;
    } else if (additional == 25 && pos + 1 < data.length) {
      return ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
    } else if (additional == 26 && pos + 3 < data.length) {
      return ((long) (data[pos] & 0xFF) << 24)
          | ((long) (data[pos + 1] & 0xFF) << 16)
          | ((long) (data[pos + 2] & 0xFF) << 8)
          | (data[pos + 3] & 0xFF);
    } else if (additional == 27 && pos + 7 < data.length) {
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

  private static long decodeCborLength(byte[] data, int[] posRef, int additional) {
    // Single unroll (shared with decodeCborLengthAt): the value read is identical, and the cursor
    // advances by the width sizeOfAdditional reports. Out-of-range widths throw inside
    // decodeCborLengthAt with the same message as before.
    int pos = posRef[0];
    long value = decodeCborLengthAt(data, pos, additional);
    posRef[0] = pos + sizeOfAdditional(additional);
    return value;
  }

  private static BigInteger decodeCborUintValue(byte[] cbor, int[] posRef, int additional) {
    long v = decodeCborLength(cbor, posRef, additional);
    // additional==27 may carry an unsigned 64-bit value that overflowed signed long: correct it.
    if (additional == 27 && v < 0) {
      return BigInteger.valueOf(v).add(TWO_POW_64);
    }
    return BigInteger.valueOf(v);
  }

  static byte[] decodeCborByteString(byte[] cbor) {
    if (cbor.length == 0) {
      throw new IllegalArgumentException("empty CBOR data for bytestring");
    }
    int initial = cbor[0] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;
    if (majorType == 2 && additional != 31) {
      long len = decodeCborLengthAt(cbor, 1, additional);
      int pos = 1 + sizeOfAdditional(additional);
      if (len < 0 || Long.compareUnsigned(len, cbor.length - pos) > 0) {
        throw new IllegalArgumentException("CBOR bytestring length out of bounds: " + len);
      }
      byte[] result = new byte[(int) len];
      if (len > 0) {
        System.arraycopy(cbor, pos, result, 0, (int) len);
      }
      return result;
    }
    return decodeCborByteString(cbor, new int[] {0});
  }

  static byte[] decodeCborByteString(byte[] cbor, int[] posRef) {
    return decodeCborByteString(cbor, posRef, 0);
  }

  /**
   * Decode a CBOR integer directly into an {@link UplcAst.Const.IntegerValue}, consulting the
   * active epoch's leaf array when the cost walk is off. A hit requires the exact result type, so
   * the same array decoded as any other constructor still misses and fails with its own error.
   */
  static UplcAst.Const.IntegerValue decodeCborIntegerConst(byte[] cbor) {
    if (walkNodes == null && cbor.length > 0) {
      if (PROFILE) {
        UplcProfile.leafReq(0);
      }
      int slot = cacheSlot(cbor);
      DecodeEntry e = CACHE.get().leaf[slot];
      if (e != null && e.key == cbor && e.decoded instanceof UplcAst.Const.IntegerValue cached) {
        if (PROFILE) {
          UplcProfile.leafHit(0);
        }
        return cached;
      }
      if (PROFILE) {
        UplcProfile.leafMiss(0);
      }
      UplcAst.Const.IntegerValue v = decodeCborIntegerValueFast(cbor);
      CacheEpoch epoch = admits(cbor, 0);
      if (epoch != null) {
        epoch.leaf[slot] = new DecodeEntry(cbor, v);
      }
      if (PROFILE) {
        UplcProfile.leafStore(0);
      }
      return v;
    }
    return decodeCborIntegerValueFast(cbor);
  }

  /**
   * Decode a CBOR byte string directly into an {@link UplcAst.Const.ByteStringValue}, consulting
   * the active epoch's leaf array when the cost walk is off. A hit requires the exact result type,
   * so the same array decoded as any other constructor still misses and fails with its own error.
   */
  static UplcAst.Const.ByteStringValue decodeCborByteStringConst(byte[] cbor) {
    if (walkNodes == null && cbor.length > 0) {
      if (PROFILE) {
        UplcProfile.leafReq(1);
      }
      int slot = cacheSlot(cbor);
      DecodeEntry e = CACHE.get().leaf[slot];
      if (e != null && e.key == cbor && e.decoded instanceof UplcAst.Const.ByteStringValue cached) {
        if (PROFILE) {
          UplcProfile.leafHit(1);
        }
        return cached;
      }
      if (PROFILE) {
        UplcProfile.leafMiss(1);
      }
      UplcAst.Const.ByteStringValue v =
          UplcAst.Const.ByteStringValue.fromOwnedBytes(decodeCborByteString(cbor));
      CacheEpoch epoch = admits(cbor, 0);
      if (epoch != null) {
        epoch.leaf[slot] = new DecodeEntry(cbor, v);
      }
      if (PROFILE) {
        UplcProfile.leafStore(1);
      }
      return v;
    }
    return UplcAst.Const.ByteStringValue.fromOwnedBytes(decodeCborByteString(cbor));
  }

  private static byte[] decodeCborByteString(byte[] cbor, int[] posRef, int depth) {
    // PLT-8: bound the chunk-nesting depth — every nested indefinite chunk recurses.
    if (depth > MAX_DATA_DEPTH) {
      throw new IllegalArgumentException("CBOR bytestring nesting exceeds " + MAX_DATA_DEPTH);
    }
    int pos = posRef[0];
    if (pos >= cbor.length) {
      throw new IllegalArgumentException("truncated CBOR bytestring header");
    }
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
      // Two passes: first walk the chunks validating headers and bounds while measuring the
      // total, then allocate exactly once and copy — no growable buffer plus copy.
      long total = 0;
      boolean sawBreak = false;
      int p = pos;
      while (p < cbor.length) {
        if ((cbor[p] & 0xFF) == 0xFF) {
          sawBreak = true;
          p++; // consume the break
          break;
        }
        // PLT-8: chunks must be definite-length (RFC 8949): a nested indefinite
        // header (0x5F) is malformed, not a deeper level to recurse into.
        if ((cbor[p] & 0x1F) == 31) {
          throw new IllegalArgumentException(
              "nested indefinite-length byte-string chunk at offset " + p);
        }
        // Each chunk is definite: decode its header inline (the same header, length and bounds
        // checks the recursive call performed — same messages, same order).
        if (depth + 1 > MAX_DATA_DEPTH) {
          throw new IllegalArgumentException("CBOR bytestring nesting exceeds " + MAX_DATA_DEPTH);
        }
        int chunkInitial = cbor[p] & 0xFF;
        int chunkMajor = chunkInitial >> 5;
        int chunkAdditional = chunkInitial & 0x1F;
        if (chunkMajor != 2) {
          throw new IllegalArgumentException(
              "expected CBOR bytestring (major type 2), got " + chunkMajor);
        }
        long chunkLen = decodeCborLengthAt(cbor, p + 1, chunkAdditional);
        int chunkPos = p + 1 + sizeOfAdditional(chunkAdditional);
        if (chunkLen < 0 || Long.compareUnsigned(chunkLen, cbor.length - chunkPos) > 0) {
          throw new IllegalArgumentException("CBOR bytestring length out of bounds: " + chunkLen);
        }
        total += chunkLen;
        p = chunkPos + (int) chunkLen;
      }
      // PLT-8: running out of bytes without the break is truncated CBOR, not a
      // complete string: fail closed instead of returning the partial bytes.
      if (!sawBreak) {
        throw new IllegalArgumentException(
            "indefinite-length byte string is not terminated by a break");
      }
      byte[] out = total == 0 ? new byte[0] : new byte[(int) total];
      int dest = 0;
      while (pos < cbor.length) {
        if ((cbor[pos] & 0xFF) == 0xFF) {
          pos++; // consume the break
          break;
        }
        int chunkAdditional = (cbor[pos] & 0xFF) & 0x1F;
        long chunkLen = decodeCborLengthAt(cbor, pos + 1, chunkAdditional);
        int chunkPos = pos + 1 + sizeOfAdditional(chunkAdditional);
        System.arraycopy(cbor, chunkPos, out, dest, (int) chunkLen);
        dest += (int) chunkLen;
        pos = chunkPos + (int) chunkLen;
      }
      posRef[0] = pos;
      return out;
    }

    posRef[0] = pos;
    long len = decodeCborLength(cbor, posRef, additional);
    pos = posRef[0];

    // The CBOR length is UNSIGNED-64. decodeCborLength returns it as a signed long, so a header
    // with
    // the high bit set (e.g. 0x5b 80 00 00 00 7f ff ff ff) yields a negative `len`; the old guard
    // `pos + len > cbor.length` then underflowed and passed, and `new byte[(int) len]` allocated
    // the
    // low 32 bits (~2 GB) → OutOfMemoryError. Reject before allocating: a negative (i.e. ≥2^63)
    // length
    // and any length exceeding the remaining bytes. (C1 / DOS-01; mirrors CborReader's bounds
    // check.)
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

  /**
   * Validate and advance over a CBOR byte string — definite or chunked — returning its total
   * payload length without allocating it: the measuring twin of {@link
   * #decodeCborByteString(byte[], int[], int)}, with its identical depth, header, bounds, and chunk
   * checks and messages. The one-pass node-count/size walks only need the length, never the bytes.
   */
  private static int skipAndMeasureCborByteString(byte[] cbor, int[] posRef, int depth) {
    // PLT-8: bound the chunk-nesting depth — every nested indefinite chunk recurses.
    if (depth > MAX_DATA_DEPTH) {
      throw new IllegalArgumentException("CBOR bytestring nesting exceeds " + MAX_DATA_DEPTH);
    }
    int pos = posRef[0];
    if (pos >= cbor.length) {
      throw new IllegalArgumentException("truncated CBOR bytestring header");
    }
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
      // by a break (0xFF). Only the summed length is kept, never the bytes.
      long total = 0;
      boolean sawBreak = false;
      // One reusable cursor for the definite-chunk measurements below (no per-chunk allocation).
      int[] chunkRef = {0};
      while (pos < cbor.length) {
        if ((cbor[pos] & 0xFF) == 0xFF) {
          sawBreak = true;
          pos++; // consume the break
          break;
        }
        // PLT-8: chunks must be definite-length (RFC 8949): a nested indefinite
        // header (0x5F) is malformed, not a deeper level to recurse into.
        if ((cbor[pos] & 0x1F) == 31) {
          throw new IllegalArgumentException(
              "nested indefinite-length byte-string chunk at offset " + pos);
        }
        chunkRef[0] = pos;
        total += skipAndMeasureCborByteString(cbor, chunkRef, depth + 1); // each chunk is definite
        pos = chunkRef[0];
      }
      // PLT-8: running out of bytes without the break is truncated CBOR, not a
      // complete string: fail closed instead of returning the partial length.
      if (!sawBreak) {
        throw new IllegalArgumentException(
            "indefinite-length byte string is not terminated by a break");
      }
      posRef[0] = pos;
      return (int) total;
    }

    long len = decodeCborLengthAt(cbor, pos, additional);
    pos += sizeOfAdditional(additional);

    // Same unsigned-64 bounds discipline as the decoder (C1 / DOS-01): a negative (i.e. ≥2^63)
    // length and any length exceeding the remaining bytes fail before advancing.
    if (len < 0 || Long.compareUnsigned(len, cbor.length - pos) > 0) {
      throw new IllegalArgumentException("CBOR bytestring length out of bounds: " + len);
    }

    posRef[0] = pos + (int) len;
    return (int) len;
  }

  static UplcAst.Const.ProtoPair decodeCborConstr(byte[] cbor) {
    if (cbor.length == 0) {
      throw new IllegalArgumentException("unConstrData: empty data");
    }
    int slot = -1;
    if (walkNodes == null) {
      if (PROFILE) {
        UplcProfile.containerReq(UplcProfile.CBOR_UNCONSTR);
      }
      slot = cacheSlot(cbor);
      UplcAst.Const cached = lookupContainerCache(cbor, slot, UplcProfile.CBOR_UNCONSTR);
      if (cached != null) {
        if (cached instanceof UplcAst.Const.ProtoPair pair) {
          return pair;
        }
        if (PROFILE) {
          UplcProfile.containerTypeReject(UplcProfile.CBOR_UNCONSTR);
        }
      }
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
    try {
      tag = decodeCborLengthAt(cbor, pos, additional);
      pos += sizeOfAdditional(additional);
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("unConstrData: invalid tag encoding");
    }

    // The Plutus Data Constr index is an arbitrary-precision Integer (the node keeps it unbounded),
    // so it must stay a BigInteger end-to-end. The general (tag-102) form can carry an index up to
    // (and past) maxBound Word64 = 2^64-1; routing it through a signed Java long truncated 2^64-1
    // to -1, so a validator that re-serialised such a Constr (then hashed/equalsData'd it) diverged
    // from the node and hit `error`. See Regression_unconstrdata_word64_tag.
    BigInteger constructorTag;
    int argsStart;
    boolean wrapperIndefinite = false;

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
      int[] posRef = new int[] {pos};
      wrapperIndefinite = openConstrPair(cbor, posRef);

      // Decode constructor tag — keep the full BigInteger (no long truncation).
      constructorTag = decodeCborInteger(cbor, posRef);
      argsStart = posRef[0];
    } else {
      throw new IllegalArgumentException("unConstrData: not a constructor (tag " + tag + ")");
    }

    // Decode the list of arguments
    int[] end = {argsStart};
    List<UplcAst.Const> args = decodeCborArrayElements(cbor, end, UplcProfile.CBOR_UNCONSTR);

    if (wrapperIndefinite) {
      // decodeConstrExtended: an indefinite [i, args] wrapper must close right after the args.
      closeConstrPair(cbor, end, true);
    }

    UplcAst.Const.ProtoList fields =
        args.isEmpty()
            ? BuiltinData.NIL_DATA
            : new UplcAst.Const.ProtoList(
                UplcAst.Type.DATA, Builtins.DroppedHeadList.wrapRoot(args));
    UplcAst.Const.ProtoPair result =
        new UplcAst.Const.ProtoPair(UplcAst.Const.IntegerValue.of(constructorTag), fields);
    if (slot >= 0) {
      storeContainerCache(cbor, slot, result, end[0] == cbor.length && (cbor[0] & 0xFF) != 0xFF);
    }
    return result;
  }

  /**
   * Read a CBOR map header at {@code posRef[0]}, advancing past it. Returns the definite pair
   * count, or {@code -1} for an indefinite-length map (terminated by a {@code 0xFF} break, which
   * {@link #hasNextCborMapEntry} consumes). Error shape and messages match {@link #decodeCborMap}
   * so cursor decodes fail exactly where the slice decode did — without slicing every key/value
   * into its own array first.
   */
  static long decodeCborMapHeader(byte[] cbor, int[] posRef) {
    int pos = posRef[0];
    if (pos >= cbor.length) {
      throw new IllegalArgumentException("unMapData: empty data");
    }
    int initial = cbor[pos++] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;
    if (majorType != 5) {
      throw new IllegalArgumentException(
          "unMapData: expected map (major type 5), got " + majorType);
    }
    if (additional == 31) {
      posRef[0] = pos;
      return -1L; // indefinite map — sentinel, terminated by a break
    }
    int[] lenRef = {pos};
    long numPairs = decodeCborLength(cbor, lenRef, additional);
    // AR2-24: >= 2^63 pairs wraps negative as a long, which would make the entry loop run zero
    // times and return an EMPTY map — the same silent-truncation guard decodeCborMap carries.
    if (numPairs < 0) {
      throw new IllegalArgumentException("unMapData: map length exceeds the signed 64-bit bound");
    }
    posRef[0] = lenRef[0];
    return numPairs;
  }

  /**
   * Whether another entry follows in the map opened by {@link #decodeCborMapHeader}: for a definite
   * map, whether {@code index} is below the count (failing closed on truncated input exactly as the
   * slice decode did); for an indefinite map ({@code numPairs < 0}), consuming a terminating break
   * and returning {@code false}, or failing closed when the input ends first.
   */
  static boolean hasNextCborMapEntry(byte[] cbor, int[] posRef, long numPairs, long index) {
    int pos = posRef[0];
    if (numPairs < 0) {
      if (pos >= cbor.length) {
        throw new IllegalArgumentException(
            "unMapData: indefinite-length map is not terminated by a break");
      }
      if ((cbor[pos] & 0xFF) == 0xFF) {
        posRef[0] = pos + 1;
        return false;
      }
      return true;
    }
    if (index >= numPairs) {
      return false;
    }
    if (pos >= cbor.length) {
      throw new IllegalArgumentException(
          "unMapData: map claims " + numPairs + " pairs but the data ends after " + index);
    }
    return true;
  }

  static UplcAst.Const.ProtoList decodeCborMap(byte[] cbor) {
    if (cbor.length == 0) {
      throw new IllegalArgumentException("unMapData: empty data");
    }
    int slot = -1;
    if (walkNodes == null) {
      if (PROFILE) {
        UplcProfile.containerReq(UplcProfile.CBOR_UNMAP);
      }
      slot = cacheSlot(cbor);
      UplcAst.Const cached = lookupContainerCache(cbor, slot, UplcProfile.CBOR_UNMAP);
      if (cached != null) {
        if (cached instanceof UplcAst.Const.ProtoList list
            && list.elementType() == BuiltinData.PAIR_OF_DATA) {
          return list;
        }
        if (PROFILE) {
          UplcProfile.containerTypeReject(UplcProfile.CBOR_UNMAP);
        }
      }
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

    List<UplcAst.Const> pairList =
        new ArrayList<>(
            additional == 31 ? 16 : (int) Math.min(numPairs, Math.max(0, cbor.length - pos) / 2));
    boolean sawBreak = false;
    boolean fastSkip = walkNodes == null;
    int[] posRef = fastSkip ? null : new int[1];
    int limit = cbor.length;
    for (long i = 0; i < numPairs; i++) {
      // AR2-24: running out of input mid-map is a DECODE FAILURE, not a short map. Upstream reads a
      // definite-length map with `decodeSequenceLenN … n decodePair`
      // (IntersectMBO/plutus@252301cbb76fab8b764f26338e9c0682275b05a4,
      // plutus-core/plutus-core/src/PlutusCore/Data.hs:277-283), which runs the pair decoder
      // exactly n times and fails on end-of-input; the indefinite form uses
      // `decodeSequenceLenIndef`, which requires the break. bean's loop carried
      // `&& pos < cbor.length`, so a map header promising N pairs over truncated bytes silently
      // yielded fewer — the same silent-truncation class the array path closed under -42.
      if (pos >= limit) {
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
      if (fastSkip) {
        pos = skipChildFast(cbor, pos, 0, limit);
      } else {
        posRef[0] = pos;
        skipCborValue(cbor, posRef, 0);
        pos = posRef[0];
      }
      int keyEnd = pos;
      byte[] keyCbor = java.util.Arrays.copyOfRange(cbor, keyStart, keyEnd);
      if (PROFILE) {
        UplcProfile.containerChildBytes(UplcProfile.CBOR_UNMAP, keyCbor.length);
      }

      // Read value
      int valStart = pos;
      if (fastSkip) {
        pos = skipChildFast(cbor, pos, 0, limit);
      } else {
        posRef[0] = pos;
        skipCborValue(cbor, posRef, 0);
        pos = posRef[0];
      }
      int valEnd = pos;
      byte[] valCbor = java.util.Arrays.copyOfRange(cbor, valStart, valEnd);
      if (PROFILE) {
        UplcProfile.containerChildBytes(UplcProfile.CBOR_UNMAP, valCbor.length);
      }

      // keyCbor/valCbor are fresh copyOfRange slices: adopt them instead of cloning again.
      pairList.add(
          new UplcAst.Const.ProtoPair(
              UplcAst.Const.DataValue.fromOwnedBytes(keyCbor),
              UplcAst.Const.DataValue.fromOwnedBytes(valCbor)));
    }
    if (additional == 31 && !sawBreak) {
      throw new IllegalArgumentException(
          "unMapData: indefinite-length map is not terminated by a break");
    }

    UplcAst.Const.ProtoList mapResult =
        pairList.isEmpty()
            ? BuiltinData.NIL_PAIR_DATA
            : new UplcAst.Const.ProtoList(
                BuiltinData.PAIR_OF_DATA, Builtins.DroppedHeadList.wrapRoot(pairList));
    if (slot >= 0) {
      storeContainerCache(cbor, slot, mapResult, pos == cbor.length && (cbor[0] & 0xFF) != 0xFF);
    }
    return mapResult;
  }

  static UplcAst.Const.ProtoList decodeCborList(byte[] cbor) {
    // Profiled runs delegate to the cold twin below so this hot method stays under C2's
    // FreqInlineSize. The guard sits before the body: even the Wave-8 317B body would cross
    // 325B with the guard alone, so the conditional store below is also factored out.
    if (PROFILE) {
      return decodeCborListProfiled(cbor);
    }
    if (cbor.length == 0) {
      throw new IllegalArgumentException("unListData: empty data");
    }
    int slot = -1;
    if (walkNodes == null) {
      slot = cacheSlot(cbor);
      UplcAst.Const cached = lookupContainerCache(cbor, slot, UplcProfile.CBOR_UNLIST);
      if (cached != null) {
        if (cached instanceof UplcAst.Const.ProtoList list
            && list.elementType() == UplcAst.Type.DATA) {
          return list;
        }
      }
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
      int limit = cbor.length;
      if (walkNodes == null) {
        while (pos < limit && (cbor[pos] & 0xFF) != 0xFF) {
          int itemStart = pos;
          pos = skipChildFast(cbor, pos, 0, limit);
          byte[] itemCbor = java.util.Arrays.copyOfRange(cbor, itemStart, pos);
          elements.add(UplcAst.Const.DataValue.fromOwnedBytes(itemCbor));
        }
      } else {
        int[] posRef = new int[1];
        while (pos < limit && (cbor[pos] & 0xFF) != 0xFF) {
          int itemStart = pos;
          posRef[0] = pos;
          skipCborValue(cbor, posRef, 0);
          pos = posRef[0];
          byte[] itemCbor = java.util.Arrays.copyOfRange(cbor, itemStart, pos);
          elements.add(UplcAst.Const.DataValue.fromOwnedBytes(itemCbor));
        }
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
      int[] arrRef = new int[] {0};
      elements = decodeCborArrayElements(cbor, arrRef, UplcProfile.CBOR_UNLIST);
      pos = arrRef[0];
    }

    UplcAst.Const.ProtoList listResult =
        elements.isEmpty()
            ? BuiltinData.NIL_DATA
            : new UplcAst.Const.ProtoList(
                UplcAst.Type.DATA, Builtins.DroppedHeadList.wrapRoot(elements));
    storeCborListResult(cbor, slot, listResult, pos);
    return listResult;
  }

  /**
   * Conditional container-cache store shared by the hot and profiled list paths: a tiny method C2
   * inlines everywhere, keeping the hot {@link #decodeCborList} body under FreqInlineSize.
   */
  private static void storeCborListResult(
      byte[] cbor, int slot, UplcAst.Const.ProtoList listResult, int pos) {
    if (slot >= 0) {
      storeContainerCache(cbor, slot, listResult, pos == cbor.length && (cbor[0] & 0xFF) != 0xFF);
    }
  }

  /**
   * Cold profiled twin of {@link #decodeCborList}: the same validation, charging and cache
   * behaviour with container request/reject/child-bytes attribution. Never on the hot path.
   */
  private static UplcAst.Const.ProtoList decodeCborListProfiled(byte[] cbor) {
    if (cbor.length == 0) {
      throw new IllegalArgumentException("unListData: empty data");
    }
    int slot = -1;
    if (walkNodes == null) {
      UplcProfile.containerReq(UplcProfile.CBOR_UNLIST);
      slot = cacheSlot(cbor);
      UplcAst.Const cached = lookupContainerCache(cbor, slot, UplcProfile.CBOR_UNLIST);
      if (cached != null) {
        if (cached instanceof UplcAst.Const.ProtoList list
            && list.elementType() == UplcAst.Type.DATA) {
          return list;
        }
        UplcProfile.containerTypeReject(UplcProfile.CBOR_UNLIST);
      }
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
      int[] posRef = new int[1];
      while (pos < cbor.length && (cbor[pos] & 0xFF) != 0xFF) {
        int itemStart = pos;
        posRef[0] = pos;
        skipCborValue(cbor, posRef);
        pos = posRef[0];
        byte[] itemCbor = java.util.Arrays.copyOfRange(cbor, itemStart, pos);
        UplcProfile.containerChildBytes(UplcProfile.CBOR_UNLIST, itemCbor.length);
        // itemCbor is a fresh copyOfRange slice: adopt it instead of cloning again.
        elements.add(UplcAst.Const.DataValue.fromOwnedBytes(itemCbor));
      }
      // AR2-24: the break is MANDATORY (see the hot path above for the full reference).
      if (pos >= cbor.length || (cbor[pos] & 0xFF) != 0xFF) {
        throw new IllegalArgumentException(
            "unListData: indefinite-length array is not terminated by a break");
      }
      pos++; // skip break
    } else {
      // decodeCborArrayElements re-reads the array header itself, so pass its
      // position (0), not the position past it.
      int[] arrRef = new int[] {0};
      elements = decodeCborArrayElements(cbor, arrRef, UplcProfile.CBOR_UNLIST);
      pos = arrRef[0];
    }

    UplcAst.Const.ProtoList listResult =
        elements.isEmpty()
            ? BuiltinData.NIL_DATA
            : new UplcAst.Const.ProtoList(
                UplcAst.Type.DATA, Builtins.DroppedHeadList.wrapRoot(elements));
    storeCborListResult(cbor, slot, listResult, pos);
    return listResult;
  }

  private static List<UplcAst.Const> decodeCborArrayElements(byte[] cbor, int pos, int op) {
    return decodeCborArrayElements(cbor, new int[] {pos}, op);
  }

  private static List<UplcAst.Const> decodeCborArrayElements(byte[] cbor, int[] posRef, int op) {
    int pos = posRef[0];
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
      int limit = cbor.length;
      boolean fastSkip = walkNodes == null;
      while (pos < limit && (cbor[pos] & 0xFF) != 0xFF) {
        int itemStart = pos;
        if (fastSkip) {
          pos = skipChildFast(cbor, pos, 0, limit);
        } else {
          posRef[0] = pos;
          skipCborValue(cbor, posRef, 0);
          pos = posRef[0];
        }
        byte[] itemCbor = java.util.Arrays.copyOfRange(cbor, itemStart, pos);
        if (PROFILE) {
          UplcProfile.containerChildBytes(op, itemCbor.length);
        }
        elems.add(UplcAst.Const.DataValue.fromOwnedBytes(itemCbor));
      }
      // AR2-24: the break is mandatory — see decodeCborList.
      if (pos >= cbor.length || (cbor[pos] & 0xFF) != 0xFF) {
        throw new IllegalArgumentException(
            "indefinite-length CBOR array is not terminated by a break");
      }
      pos++; // consume the array's closing break, matching skipCborValue
      posRef[0] = pos;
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
      // CBOR.decodeInteger — the PLAIN cborg decoders. There is no decodeCanonical* anywhere in
      // that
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

    List<UplcAst.Const> elems =
        new ArrayList<>((int) Math.min(numElements, Math.max(0, cbor.length - pos)));
    int limit = cbor.length;
    boolean fastSkip = walkNodes == null;
    for (long i = 0; i < numElements; i++) {
      if (pos >= limit) {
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
      int itemStart = pos;
      if (fastSkip) {
        pos = skipChildFast(cbor, pos, 0, limit);
      } else {
        posRef[0] = pos;
        skipCborValue(cbor, posRef, 0);
        pos = posRef[0];
      }
      byte[] itemCbor = java.util.Arrays.copyOfRange(cbor, itemStart, pos);
      if (PROFILE) {
        UplcProfile.containerChildBytes(op, itemCbor.length);
      }
      elems.add(UplcAst.Const.DataValue.fromOwnedBytes(itemCbor));
    }
    posRef[0] = pos;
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
    return classifyAt(cbor, 0);
  }

  /** {@link #classifyData} for the item at {@code pos} of {@code cbor} (P-EQ's one-pass walks). */
  private static int classifyAt(byte[] cbor, int pos) {
    if (pos >= cbor.length) {
      throw new CekMachine.CekException("classifyData: truncated Data");
    }
    int initial = cbor[pos] & 0xFF;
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
          tag = decodeCborLengthAt(cbor, pos + 1, additional);
        } catch (RuntimeException e) {
          throw new CekMachine.CekException(
              "classifyData: truncated/unrecognised CBOR tag encoding is not a valid Data shape");
        }
        // An 8-byte tag in [2^63, 2^64) comes back as a negative long. No such tag is a Data tag,
        // so it falls through to the "not a valid Data Constr/bignum tag" verdict below — which is
        // exactly upstream's `fail ("Unrecognized tag " ++ show t)`.
        // Only the exact one-byte header 0xC2/0xC3 is a bignum (cborg TypeInteger); a wide tag 2/3
        // is TypeTag, rejected by upstream's decodeConstr as "Unrecognized tag" (Data.hs:244-256).
        if (additional < 24 && (tag == 2 || tag == 3)) {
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
    if (walkNodes == null) {
      posRef[0] = skipValueFast(data, posRef[0], 0);
      return;
    }
    skipCborValue(data, posRef, 0);
  }

  private static int skipChildFast(byte[] data, int pos, int childDepth, int limit) {
    if (childDepth <= MAX_DATA_DEPTH && pos < limit) {
      int initial = data[pos] & 0xFF;
      if ((initial & 0xDF) < 0x18 || initial == 0x80 || initial == 0xa0) {
        return pos + 1;
      }
      if ((initial == 0x18 || initial == 0x38) && pos + 1 < limit) {
        return pos + 2;
      }
      if ((initial == 0x19 || initial == 0x39) && pos + 2 < limit) {
        return pos + 3;
      }
      if ((initial == 0x1a || initial == 0x3a) && pos + 4 < limit) {
        return pos + 5;
      }
      if ((initial == 0x1b || initial == 0x3b) && pos + 8 < limit) {
        return pos + 9;
      }
      if (initial >= 0x40 && initial < 0x58) {
        int end = pos + 1 + (initial & 0x1F);
        if (end <= limit) {
          return end;
        }
      } else if (initial == 0x58 && pos + 1 < limit) {
        int end = pos + 2 + (data[pos + 1] & 0xFF);
        if (end <= limit) {
          return end;
        }
      } else if (initial == 0xd8 && childDepth + 1 <= MAX_DATA_DEPTH && pos + 1 < limit) {
        return skipValueFast(data, pos + 2, childDepth + 1);
      }
    }
    return skipValueFast(data, pos, childDepth);
  }

  /**
   * HC37: a chunk of an indefinite-length byte string must itself be a DEFINITE byte string (RFC
   * 8949 §3.2.3) — the rule {@link #decodeCborByteString(byte[], int[], int)} (PLT-8) and cborg
   * apply. Without it the skipper accepted a nested indefinite chunk or a chunk of another major
   * type, so a container split around a leaf that {@code unBData} refuses.
   */
  private static void requireDefiniteByteStringChunk(byte[] data, int pos) {
    int chunk = data[pos] & 0xFF;
    if ((chunk >> 5) != 2 || (chunk & 0x1F) == 31) {
      throw new IllegalArgumentException(
          "skipCborValue: indefinite byte-string chunk at offset "
              + pos
              + " is not a definite byte string");
    }
  }

  private static int skipValueFast(byte[] data, int pos, int depth) {
    if (depth > MAX_DATA_DEPTH) {
      throw new CekMachine.CekException("skipCborValue: CBOR nesting exceeds " + MAX_DATA_DEPTH);
    }
    if (depth == DeepStack.DEEP_HOP_DEPTH && !DeepStack.onDeepStackThread()) {
      int startPos = pos;
      return DeepStack.run("uplc-deep-data", () -> skipValueFast(data, startPos, depth));
    }
    int limit = data.length;
    if (pos >= limit) {
      return pos;
    }
    int initial = data[pos++] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;
    if (majorType == 3 || majorType == 7) {
      throw new IllegalArgumentException(
          "skipCborValue: CBOR major type " + majorType + " is not a Plutus Data shape");
    }
    if (additional >= 28 && additional <= 30) {
      throw new IllegalArgumentException(
          "skipCborValue: reserved CBOR additional info " + additional);
    }
    if (additional == 31 && (majorType == 0 || majorType == 1 || majorType == 6)) {
      throw new IllegalArgumentException(
          "skipCborValue: indefinite length not allowed for major type " + majorType);
    }
    switch (majorType) {
      case 0, 1 -> {
        readCborLength(data, pos, additional);
        int end = pos + sizeOfAdditional(additional);
        if (end > limit) {
          throw new IllegalArgumentException("skipCborValue: cursor past end of data");
        }
        return end;
      }
      case 2 -> {
        if (additional == 31) {
          while (pos < limit && (data[pos] & 0xFF) != 0xFF) {
            requireDefiniteByteStringChunk(data, pos);
            pos = skipValueFast(data, pos, depth + 1);
          }
          if (pos >= limit) {
            throw new IllegalArgumentException("skipCborValue: truncated indefinite-length string");
          }
          return pos + 1;
        }
        long len = readCborLength(data, pos, additional);
        int bodyPos = pos + sizeOfAdditional(additional);
        if (bodyPos > limit) {
          throw new IllegalArgumentException("skipCborValue: truncated string header");
        }
        if (len < 0 || len > limit - bodyPos) {
          throw new IllegalArgumentException("skipCborValue: string length out of bounds: " + len);
        }
        return bodyPos + (int) len;
      }
      case 4 -> {
        int childDepth = depth + 1;
        if (additional == 31) {
          while (pos < limit && (data[pos] & 0xFF) != 0xFF) {
            pos = skipChildFast(data, pos, childDepth, limit);
          }
          if (pos >= limit) {
            throw new IllegalArgumentException("skipCborValue: truncated indefinite-length array");
          }
          return pos + 1;
        }
        long len = readCborLength(data, pos, additional);
        pos += sizeOfAdditional(additional);
        if (len < 0 || len > limit - pos) {
          throw new IllegalArgumentException("CBOR array length out of bounds: " + len);
        }
        for (long i = 0; i < len; i++) {
          if (pos >= limit) {
            throw new IllegalArgumentException("skipCborValue: truncated definite array");
          }
          pos = skipChildFast(data, pos, childDepth, limit);
        }
        return pos;
      }
      case 5 -> {
        int childDepth = depth + 1;
        if (additional == 31) {
          while (pos < limit && (data[pos] & 0xFF) != 0xFF) {
            pos = skipChildFast(data, pos, childDepth, limit);
            pos = skipChildFast(data, pos, childDepth, limit);
          }
          if (pos >= limit) {
            throw new IllegalArgumentException("skipCborValue: truncated indefinite-length map");
          }
          return pos + 1;
        }
        long len = readCborLength(data, pos, additional);
        pos += sizeOfAdditional(additional);
        if (len < 0 || len > limit - pos) {
          throw new IllegalArgumentException("CBOR map length out of bounds: " + len);
        }
        for (long i = 0; i < len; i++) {
          if (pos >= limit) {
            throw new IllegalArgumentException("skipCborValue: truncated definite map");
          }
          pos = skipChildFast(data, pos, childDepth, limit);
          if (pos >= limit) {
            throw new IllegalArgumentException("skipCborValue: truncated definite map");
          }
          pos = skipChildFast(data, pos, childDepth, limit);
        }
        return pos;
      }
      case 6 -> {
        readCborLength(data, pos, additional);
        pos += sizeOfAdditional(additional);
        return skipValueFast(data, pos, depth + 1);
      }
      default ->
          throw new IllegalArgumentException(
              "skipCborValue: CBOR major type " + majorType + " is not a Plutus Data shape");
    }
  }

  private static void skipCborValue(byte[] data, int[] posRef, int depth) {
    if (depth == DeepStack.DEEP_HOP_DEPTH && !DeepStack.onDeepStackThread()) {
      DeepStack.run(
          "uplc-deep-data",
          () -> {
            skipCborValue(data, posRef, depth);
            return null;
          });
      return;
    }
    noteWalkNode();
    // F6: explicit nesting cap, for parity with equalsData/serialiseData (both MAX_DATA_DEPTH).
    // Not wire-reachable today (this runs only inside budget-gated CEK eval, hopping to a
    // DeepStack worker past DEEP_HOP_DEPTH, over a Data buffer bounded by maxTxSize), but a
    // counter is cheaper than relying on the stack.
    if (depth > MAX_DATA_DEPTH) {
      throw new CekMachine.CekException("skipCborValue: CBOR nesting exceeds " + MAX_DATA_DEPTH);
    }
    int pos = posRef[0];
    if (pos >= data.length) return;

    int initial = data[pos++] & 0xFF;
    int majorType = initial >> 5;
    int additional = initial & 0x1F;
    if (majorType == 3 || majorType == 7) {
      throw new IllegalArgumentException(
          "skipCborValue: CBOR major type " + majorType + " is not a Plutus Data shape");
    }
    if (additional >= 28 && additional <= 30) {
      throw new IllegalArgumentException(
          "skipCborValue: reserved CBOR additional info " + additional);
    }
    if (additional == 31 && (majorType == 0 || majorType == 1 || majorType == 6)) {
      throw new IllegalArgumentException(
          "skipCborValue: indefinite length not allowed for major type " + majorType);
    }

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
            requireDefiniteByteStringChunk(data, pos);
            posRef[0] = pos;
            skipCborValue(data, posRef, depth + 1);
            pos = posRef[0];
          }
          // PLT-7: an indefinite string that ends without its break is truncated CBOR,
          // not an empty tail: fail closed instead of silently stopping.
          if (pos >= data.length) {
            throw new IllegalArgumentException("skipCborValue: truncated indefinite-length string");
          }
          pos++; // skip break
          posRef[0] = pos;
        } else {
          // PLT-7: the 64-bit length is attacker-controlled: reject a short header, a
          // negative (>= 2^63) length, and any length past the end of the buffer, instead
          // of narrowing to int and pointing past (or before) the data.
          if (pos + sizeOfAdditional(additional) > data.length) {
            throw new IllegalArgumentException("skipCborValue: truncated string header");
          }
          if (len < 0 || len > data.length - posHeaderEnd(pos, additional)) {
            throw new IllegalArgumentException(
                "skipCborValue: string length out of bounds: " + len);
          }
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
          // PLT-7: a missing break is truncated CBOR, not a complete array.
          if (pos >= data.length) {
            throw new IllegalArgumentException("skipCborValue: truncated indefinite-length array");
          }
          pos++; // skip break
          posRef[0] = pos;
        } else {
          if (len < 0 || len > data.length - pos) {
            throw new IllegalArgumentException("CBOR array length out of bounds: " + len);
          }
          posRef[0] = pos;
          for (long i = 0; i < len; i++) {
            // PLT-7: running out of bytes mid-array is truncated CBOR, not a short
            // array: fail closed instead of silently stopping (AR2-24 pattern).
            if (posRef[0] >= data.length) {
              throw new IllegalArgumentException("skipCborValue: truncated definite array");
            }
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
          // PLT-7: a missing break is truncated CBOR, not a complete map.
          if (pos >= data.length) {
            throw new IllegalArgumentException("skipCborValue: truncated indefinite-length map");
          }
          pos++; // skip break
          posRef[0] = pos;
        } else {
          if (len < 0 || len > data.length - pos) {
            throw new IllegalArgumentException("CBOR map length out of bounds: " + len);
          }
          posRef[0] = pos;
          for (long i = 0; i < len; i++) {
            // PLT-7: running out of bytes mid-map is truncated CBOR, not a short map.
            if (posRef[0] >= data.length) {
              throw new IllegalArgumentException("skipCborValue: truncated definite map");
            }
            skipCborValue(data, posRef, depth + 1); // key
            if (posRef[0] >= data.length) {
              throw new IllegalArgumentException("skipCborValue: truncated definite map");
            }
            skipCborValue(data, posRef, depth + 1); // value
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
          // half-precision float (2 bytes follow the one-byte header, not a length).
          // (The old posHeaderEnd + 2 overshot by the phantom length bytes even on valid
          // input; the PLT-7 backstop below now rejects the overshoot.)
          posRef[0] = pos + 2;
        } else if (additional == 26) {
          // single-precision float (4 bytes follow the one-byte header).
          posRef[0] = pos + 4;
        } else if (additional == 27) {
          // double-precision float (8 bytes follow the one-byte header).
          posRef[0] = pos + 8;
        } else if (additional == 31) {
          // break
          posRef[0] = posHeaderEnd(pos, additional);
        } else {
          // other (unassigned)
          posRef[0] = posHeaderEnd(pos, additional);
        }
      }
    }
    // PLT-7 backstop: no branch may leave the cursor past the end of the buffer (a
    // truncated header or float tail overshoots its bytes); valid CBOR never does.
    if (posRef[0] > data.length) {
      throw new IllegalArgumentException("skipCborValue: cursor past end of data");
    }
  }

  private static long readCborLength(byte[] data, int pos, int additional) {
    if (additional < 24) return additional;
    if (additional == 24) {
      if (pos >= data.length) {
        throw new IllegalArgumentException("skipCborValue: truncated 1-byte length header");
      }
      return data[pos] & 0xFF;
    }
    if (additional == 25) {
      if (pos + 1 >= data.length) {
        throw new IllegalArgumentException("skipCborValue: truncated 2-byte length header");
      }
      return ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
    }
    if (additional == 26) {
      if (pos + 3 >= data.length) {
        throw new IllegalArgumentException("skipCborValue: truncated 4-byte length header");
      }
      return ((long) (data[pos] & 0xFF) << 24)
          | ((long) (data[pos + 1] & 0xFF) << 16)
          | ((long) (data[pos + 2] & 0xFF) << 8)
          | (data[pos + 3] & 0xFF);
    }
    if (additional == 27) {
      if (pos + 7 >= data.length) {
        throw new IllegalArgumentException("skipCborValue: truncated 8-byte length header");
      }
      return ((long) (data[pos] & 0xFF) << 56)
          | ((long) (data[pos + 1] & 0xFF) << 48)
          | ((long) (data[pos + 2] & 0xFF) << 40)
          | ((long) (data[pos + 3] & 0xFF) << 32)
          | ((long) (data[pos + 4] & 0xFF) << 24)
          | ((long) (data[pos + 5] & 0xFF) << 16)
          | ((long) (data[pos + 6] & 0xFF) << 8)
          | (data[pos + 7] & 0xFF);
    }
    return additional; // 31 (indefinite for majors 2..5, break for major 7)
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
  // P-EQ: single-pass Data walks
  // ===========================================================================
  //
  // The per-node decoders above copy every child into its own byte[] (and find its end by
  // skipCborValue, which walks the child's whole subtree). A recursive measure or comparison built
  // on them re-reads each byte once per enclosing level: O(bytes x depth). Measured on a 16 KB
  // nested list (EqualsDataScalingMeasurement): 0.83 s for the dataSize charge and 0.82 s for the
  // comparison, per equalsData call, scaling x4 per doubling. The walks below read each byte once,
  // advancing one cursor, and apply the same per-node rules as the decoders they replace:
  // classifyData's shapes, decodeCborInteger / decodeCborByteString for leaves, a mandatory break
  // for indefinite lists and maps, the length and truncation checks of decodeCborArrayElements and
  // decodeCborMap, and the Constr tag ranges and tag-102 [index, fields] form of decodeCborConstr.

  /**
   * P-EQ linearity seam. Production leaves this null: the only cost is a null check per node
   * entered. A test installs a one-element array on the walk thread; each entry to the one-pass
   * size and equality walks, and each entry to {@link #skipCborValue}, adds one. Re-decoding a
   * child walks that subtree again through {@code skipCborValue}, so the count is quadratic in
   * depth. The one-pass walks enter once per node.
   */
  static long[] walkNodes;

  private static void noteWalkNode() {
    long[] c = walkNodes;
    if (c != null) {
      c[0]++;
    }
  }

  private static final byte FRAME_ARRAY = 0;
  private static final byte FRAME_CONSTR_INDEF_WRAPPER = 1;
  private static final byte FRAME_MAP = 2;
  private static final byte FRAME_MAP_VALUE = 3;

  /**
   * {@link ExMemory#dataNodeCount} in one iterative pass: 1 per {@code Data} node, using an
   * explicit primitive stack bounded by {@link #MAX_DATA_DEPTH}.
   */
  static long dataNodeCountOnePass(byte[] b) {
    int[] p = {0, 0};
    long[] rem = new long[32];
    byte[] frameKind = new byte[32];
    int sp = -1;
    int depth = 0;
    long nodes = 0;

    while (true) {
      if (depth > MAX_DATA_DEPTH) {
        throw new CekMachine.CekException("dataNodeCount: Data nesting exceeds " + MAX_DATA_DEPTH);
      }
      noteWalkNode();
      int kind = classifyAt(b, p[0]);
      nodes++;
      switch (kind) {
        case 4 -> decodeCborInteger(b, p);
        case 5 -> skipAndMeasureCborByteString(b, p, 0);
        case 1 -> {
          p[1] = 0;
          constrIndexAt(b, p);
          long count = openArray(b, p);
          sp = depth;
          if (sp >= rem.length) {
            int nextCap = Math.min(MAX_DATA_DEPTH + 1, rem.length * 2);
            rem = Arrays.copyOf(rem, nextCap);
            frameKind = Arrays.copyOf(frameKind, nextCap);
          }
          rem[sp] = count;
          frameKind[sp] = p[1] != 0 ? FRAME_CONSTR_INDEF_WRAPPER : FRAME_ARRAY;
        }
        case 3 -> {
          long count = openArray(b, p);
          sp = depth;
          if (sp >= rem.length) {
            int nextCap = Math.min(MAX_DATA_DEPTH + 1, rem.length * 2);
            rem = Arrays.copyOf(rem, nextCap);
            frameKind = Arrays.copyOf(frameKind, nextCap);
          }
          rem[sp] = count;
          frameKind[sp] = FRAME_ARRAY;
        }
        case 2 -> {
          long count = openMap(b, p);
          sp = depth;
          if (sp >= rem.length) {
            int nextCap = Math.min(MAX_DATA_DEPTH + 1, rem.length * 2);
            rem = Arrays.copyOf(rem, nextCap);
            frameKind = Arrays.copyOf(frameKind, nextCap);
          }
          rem[sp] = count;
          frameKind[sp] = FRAME_MAP;
        }
        default -> {}
      }

      boolean nextChild = false;
      while (sp >= 0) {
        byte fk = frameKind[sp];
        if (fk == FRAME_MAP_VALUE) {
          frameKind[sp] = FRAME_MAP;
          depth = sp + 1;
          nextChild = true;
          break;
        }
        long r = rem[sp];
        if (r < 0) {
          if (p[0] >= b.length) {
            throw new IllegalArgumentException("indefinite-length CBOR sequence is not terminated");
          }
          if ((b[p[0]] & 0xFF) == 0xFF) {
            p[0]++;
            if (fk == FRAME_CONSTR_INDEF_WRAPPER) {
              closeConstrPair(b, p, true);
            }
            sp--;
            continue;
          }
        } else if (r == 0) {
          if (fk == FRAME_CONSTR_INDEF_WRAPPER) {
            closeConstrPair(b, p, true);
          }
          sp--;
          continue;
        } else {
          if (p[0] >= b.length) {
            throw new IllegalArgumentException(
                "CBOR sequence claims more items than the data holds");
          }
          rem[sp] = r - 1;
        }
        if (fk == FRAME_MAP) {
          frameKind[sp] = FRAME_MAP_VALUE;
        }
        depth = sp + 1;
        nextChild = true;
        break;
      }
      if (!nextChild) {
        return nodes;
      }
    }
  }

  /** {@link ExMemory#dataSize} in one pass: 4 per node plus each leaf's words. */
  static long dataSizeOnePass(byte[] cbor) {
    if (walkNodes == null) {
      if (PROFILE) {
        UplcProfile.sizeReq();
      }
      int slot = cacheSlot(cbor);
      SizeEntry e = CACHE.get().size[slot];
      if (e != null && e.key == cbor) {
        if (PROFILE) {
          UplcProfile.sizeHit();
        }
        return e.size;
      }
      if (PROFILE) {
        UplcProfile.sizeMiss();
      }
      long size = sizeAt(cbor, new int[2], 0);
      CacheEpoch epoch = admits(cbor, 0);
      if (epoch != null) {
        epoch.size[slot] = new SizeEntry(cbor, size);
      }
      if (PROFILE) {
        UplcProfile.sizeStore();
      }
      return size;
    }
    return sizeAt(cbor, new int[2], 0);
  }

  private static long sizeAt(byte[] b, int[] p, int depth) {
    if (depth > MAX_DATA_DEPTH) {
      throw new CekMachine.CekException("dataSize: Data nesting exceeds " + MAX_DATA_DEPTH);
    }
    if (depth == DeepStack.DEEP_HOP_DEPTH && !DeepStack.onDeepStackThread()) {
      return DeepStack.run("uplc-deep-data", () -> sizeAt(b, p, depth));
    }
    noteWalkNode();
    return switch (classifyAt(b, p[0])) {
      case 4 -> 4 + ExMemory.memInteger(decodeCborInteger(b, p)); // I
      case 5 -> 4 + ExMemory.byteStringWords(skipAndMeasureCborByteString(b, p, 0)); // B
      case 1 -> { // Constr: the tag is not a node
        p[1] = 0;
        constrIndexAt(b, p);
        boolean wrapper = p[1] != 0;
        long fields = 4 + sizeOfItems(b, p, openArray(b, p), false, depth);
        closeConstrPair(b, p, wrapper);
        yield fields;
      }
      case 3 -> 4 + sizeOfItems(b, p, openArray(b, p), false, depth); // List
      case 2 -> 4 + sizeOfItems(b, p, openMap(b, p), true, depth); // Map: key + value per entry
      default -> 4; // unreachable: classifyAt returns 1..5 or throws
    };
  }

  private static long sizeOfItems(byte[] b, int[] p, long count, boolean pairs, int depth) {
    long s = 0;
    for (long rem = count; hasNextItem(b, p, rem); rem--) {
      s += sizeAt(b, p, depth + 1);
      if (pairs) {
        s += sizeAt(b, p, depth + 1);
      }
    }
    return s;
  }

  /** Structural {@code Data} equality (derived {@code Eq Data}) in one lockstep pass. */
  static boolean dataEqualsOnePass(byte[] a, byte[] b) {
    if (walkNodes == null && a == b) {
      SizeEntry e = CACHE.get().size[cacheSlot(a)];
      if (e != null && e.key == a) {
        return true;
      }
    }
    return equalAt(a, new int[2], b, new int[2], 0);
  }

  /**
   * In-place equality of two <em>definite-length</em> CBOR byte strings: each side's length is
   * decoded and bounds-validated left-then-right with the exact checks and messages of {@link
   * #decodeCborByteString}'s definite path, the cursors are advanced past the payloads, and the
   * slices are compared without allocating either copy.
   */
  private static boolean equalDefiniteByteStrings(byte[] a, int[] pa, byte[] b, int[] pb) {
    int additionalA = a[pa[0]] & 0x1F;
    pa[0]++;
    long lenA = decodeCborLength(a, pa, additionalA);
    int posA = pa[0];
    if (lenA < 0 || Long.compareUnsigned(lenA, a.length - posA) > 0) {
      throw new IllegalArgumentException("CBOR bytestring length out of bounds: " + lenA);
    }
    pa[0] = posA + (int) lenA;
    int additionalB = b[pb[0]] & 0x1F;
    pb[0]++;
    long lenB = decodeCborLength(b, pb, additionalB);
    int posB = pb[0];
    if (lenB < 0 || Long.compareUnsigned(lenB, b.length - posB) > 0) {
      throw new IllegalArgumentException("CBOR bytestring length out of bounds: " + lenB);
    }
    pb[0] = posB + (int) lenB;
    return Arrays.equals(a, posA, posA + (int) lenA, b, posB, posB + (int) lenB);
  }

  private static boolean equalAt(byte[] a, int[] pa, byte[] b, int[] pb, int depth) {
    if (depth > MAX_DATA_DEPTH) {
      throw new CekMachine.CekException("equalsData: Data nesting exceeds " + MAX_DATA_DEPTH);
    }
    if (depth == DeepStack.DEEP_HOP_DEPTH && !DeepStack.onDeepStackThread()) {
      return DeepStack.run("uplc-deep-data", () -> equalAt(a, pa, b, pb, depth));
    }
    noteWalkNode();
    int kind = classifyAt(a, pa[0]);
    if (kind != classifyAt(b, pb[0])) {
      return false;
    }
    return switch (kind) {
      case 4 -> decodeCborInteger(a, pa).equals(decodeCborInteger(b, pb));
      case 5 -> {
        // Both sides are byte strings (major type 2, established by classifyAt). When both are
        // definite-length, compare the payload slices in place — no per-side copy. Either side
        // indefinite falls back to the decoding comparison, exactly as before.
        if ((a[pa[0]] & 0x1F) != 31 && (b[pb[0]] & 0x1F) != 31) {
          yield equalDefiniteByteStrings(a, pa, b, pb);
        }
        yield Arrays.equals(decodeCborByteString(a, pa), decodeCborByteString(b, pb));
      }
      case 1 -> {
        pa[1] = 0;
        BigInteger ia = constrIndexAt(a, pa);
        boolean wa = pa[1] != 0;
        pb[1] = 0;
        BigInteger ib = constrIndexAt(b, pb);
        boolean wb = pb[1] != 0;
        if (!ia.equals(ib)) {
          yield false;
        }
        if (!itemsEqual(a, pa, openArray(a, pa), b, pb, openArray(b, pb), false, depth)) {
          yield false;
        }
        closeConstrPair(a, pa, wa);
        closeConstrPair(b, pb, wb);
        yield true;
      }
      case 3 -> itemsEqual(a, pa, openArray(a, pa), b, pb, openArray(b, pb), false, depth);
      case 2 -> itemsEqual(a, pa, openMap(a, pa), b, pb, openMap(b, pb), true, depth);
      default -> false; // unreachable: classifyAt returns 1..5 or throws
    };
  }

  /** Positional equality of two item sequences; unequal lengths are unequal. */
  private static boolean itemsEqual(
      byte[] a, int[] pa, long countA, byte[] b, int[] pb, long countB, boolean pairs, int depth) {
    long remA = countA;
    long remB = countB;
    while (true) {
      boolean hasA = hasNextItem(a, pa, remA);
      boolean hasB = hasNextItem(b, pb, remB);
      if (hasA != hasB) {
        return false;
      }
      if (!hasA) {
        return true;
      }
      remA--;
      remB--;
      if (!equalAt(a, pa, b, pb, depth + 1)) {
        return false;
      }
      if (pairs && !equalAt(a, pa, b, pb, depth + 1)) {
        return false;
      }
    }
  }

  /**
   * Read a Constr head at {@code p} (tag 121..127, 1280..1400, or 102 {@code [index, ...}) and
   * return its index, leaving {@code p[0]} at the field array — {@link #decodeCborConstr}'s rules.
   * {@code p[1]} is set to 1 when a tag-102 {@code [index, fields]} wrapper is indefinite (left 0
   * otherwise, which the caller ensures on entry): the caller must capture it into a local {@code
   * boolean} before recursing into the children (which reuse the same cursor) and {@link
   * #closeConstrPair} after the fields.
   */
  private static BigInteger constrIndexAt(byte[] b, int[] p) {
    int additional = b[p[0]] & 0x1F;
    p[0]++;
    long tag;
    try {
      tag = decodeCborLength(b, p, additional);
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("unConstrData: invalid tag encoding");
    }
    if (tag >= 121 && tag <= 127) {
      return BigInteger.valueOf(tag - 121);
    }
    if (tag >= 1280 && tag <= 1400) {
      return BigInteger.valueOf(tag - 1280 + 7);
    }
    if (tag == 102) {
      if (p[0] >= b.length) {
        throw new IllegalArgumentException(
            "unConstrData: unexpected end of data for general constructor");
      }
      p[1] = openConstrPair(b, p) ? 1 : 0;
      return decodeCborInteger(b, p);
    }
    throw new IllegalArgumentException("unConstrData: not a constructor (tag " + tag + ")");
  }

  /**
   * Read the head of a tag-102 {@code [index, fields]} wrapper at {@code p}. Upstream's {@code
   * decodeConstrExtended} reads it with {@code CBOR.decodeListLenOrIndef} (plutus {@code
   * PlutusCore/Data.hs:288-306}): any definite width holding length 2, or the indefinite form.
   *
   * @return true when the wrapper is indefinite (its break must follow the fields)
   */
  private static boolean openConstrPair(byte[] b, int[] p) {
    String bad = "unConstrData: general constructor must have array of 2";
    if (p[0] >= b.length) {
      throw new IllegalArgumentException(
          "unConstrData: unexpected end of data for general constructor");
    }
    int header = b[p[0]++] & 0xFF;
    int additional = header & 0x1F;
    if ((header >> 5) != 4 || (additional > 27 && additional != 31)) {
      throw new IllegalArgumentException(bad);
    }
    if (additional == 31) {
      return true;
    }
    long n;
    try {
      n = decodeCborLength(b, p, additional);
    } catch (RuntimeException e) {
      throw new IllegalArgumentException(bad);
    }
    if (n != 2) {
      throw new IllegalArgumentException(bad);
    }
    return false;
  }

  /** After the fields: an indefinite tag-102 wrapper needs its break ({@code decodeBreakOr}). */
  private static void closeConstrPair(byte[] b, int[] p, boolean indefinite) {
    if (!indefinite) {
      return;
    }
    if (p[0] >= b.length || (b[p[0]] & 0xFF) != 0xFF) {
      throw new IllegalArgumentException("unConstrData: Expected exactly two elements");
    }
    p[0]++;
  }

  /**
   * Read an array head at {@code p}: its element count, or {@code -1} when indefinite — {@link
   * #decodeCborArrayElements}'s rules. Leaves {@code p} at the first element.
   */
  private static long openArray(byte[] b, int[] p) {
    if (p[0] >= b.length) {
      throw new IllegalArgumentException("expected CBOR array but the data ends");
    }
    int initial = b[p[0]++] & 0xFF;
    if ((initial >> 5) != 4) {
      throw new IllegalArgumentException("expected CBOR array, got major type " + (initial >> 5));
    }
    int additional = initial & 0x1F;
    if (additional == 31) {
      return -1;
    }
    if (additional > 27) {
      throw new IllegalArgumentException("unConstrData: invalid array length encoding");
    }
    long n;
    try {
      n = decodeCborLength(b, p, additional);
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("unConstrData: invalid array length encoding");
    }
    if (n < 0) {
      throw new IllegalArgumentException(
          "unConstrData: array length exceeds the signed 64-bit bound");
    }
    return n;
  }

  /** Read a map head at {@code p}: its pair count, or {@code -1} when indefinite. */
  private static long openMap(byte[] b, int[] p) {
    int additional = b[p[0]++] & 0x1F;
    if (additional == 31) {
      return -1;
    }
    long n = decodeCborLength(b, p, additional);
    if (n < 0) {
      throw new IllegalArgumentException("unMapData: map length exceeds the signed 64-bit bound");
    }
    return n;
  }

  /**
   * Whether another item of an array or map whose head was just read follows: {@code remaining} of
   * them, or up to a break when {@code remaining < 0} (consuming the break that ends an indefinite
   * sequence). Running out of input is a failure either way, as upstream's {@code
   * decodeSequenceLenN} / {@code decodeSequenceLenIndef} fail on end of input. The caller threads
   * the primitive {@code long} remainder itself (decrementing after each consumed item), so no
   * cursor object is allocated per sequence.
   */
  private static boolean hasNextItem(byte[] b, int[] p, long remaining) {
    if (remaining < 0) {
      if (p[0] >= b.length) {
        throw new IllegalArgumentException("indefinite-length CBOR sequence is not terminated");
      }
      if ((b[p[0]] & 0xFF) == 0xFF) {
        p[0]++;
        return false;
      }
      return true;
    }
    if (remaining == 0) {
      return false;
    }
    if (p[0] >= b.length) {
      throw new IllegalArgumentException("CBOR sequence claims more items than the data holds");
    }
    return true;
  }

  // ===========================================================================
  // Canonical Data re-encoding (serialiseData)
  // ===========================================================================

  /**
   * Re-encode a Plutus {@code Data} CBOR value into its canonical form, matching {@code
   * PlutusCore.Data.encodeData}: {@code Constr 0..6} → CBOR tag {@code 121+i}; {@code 7..127} → tag
   * {@code 1280+(i-7)}; otherwise → tag {@code 102}, {@code [i, fields]}. A Constr field list and a
   * {@code List} are encoded INDEFINITE ({@code 0x9f … 0xff}) when non-empty, DEFINITE {@code 0x80}
   * when empty. A {@code Map} is a definite-length map. An integer inside the Word64 range is an
   * ordinary CBOR integer; a wider integer is tag 2/3 around the same byte-string encoding as a
   * {@code B} leaf (definite up to 64 bytes, otherwise 64-byte indefinite chunks). A byte string
   * ≤64 bytes is single, else 64-byte indefinite chunks. Idempotent on already-canonical input.
   */
  static byte[] canonicalizeData(byte[] cbor) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(Math.max(32, cbor.length));
    canonicalizeDataAt(cbor, 0, out);
    return out.toByteArray();
  }

  /**
   * {@link #canonicalizeData} for the single {@code Data} item starting at {@code offset},
   * returning the offset just past it. The walk advances one cursor using the same per-node rules
   * as the one-pass size/equality walks ({@link #classifyAt}, {@link #constrIndexAt}, {@link
   * #openArray}, {@link #openMap}, {@link #hasNextItem}, {@link #closeConstrPair}) instead of
   * re-decoding every child through {@code decodeCborConstr}/{@code decodeCborMap}/{@code
   * decodeCborList}, so no child {@code byte[]} slice is ever allocated.
   */
  private static int canonicalizeDataAt(byte[] cbor, int offset, ByteArrayOutputStream out) {
    int[] p = {offset, 0};
    canonicalizeAt(cbor, p, 0, out);
    return p[0];
  }

  /** {@link #canonicalizeDataAt} over the item at {@code p[0]}, advancing the cursor past it. */
  private static void canonicalizeAt(byte[] b, int[] p, int depth, ByteArrayOutputStream out) {
    if (depth > MAX_DATA_DEPTH) {
      throw new CekMachine.CekException("serialiseData: Data nesting exceeds " + MAX_DATA_DEPTH);
    }
    if (depth == DeepStack.DEEP_HOP_DEPTH && !DeepStack.onDeepStackThread()) {
      DeepStack.run(
          "uplc-deep-data",
          () -> {
            canonicalizeAt(b, p, depth, out);
            return null;
          });
      return;
    }
    switch (classifyAt(b, p[0])) {
      case 4 -> writePlutusIntegerInto(decodeCborInteger(b, p), out);
      case 5 -> writeCanonicalByteStringAt(b, p, out);
      case 1 -> { // Constr
        p[1] = 0;
        BigInteger tag = constrIndexAt(b, p);
        boolean wrapper = p[1] != 0;
        writeConstrHead(tag, out);
        writeCanonicalItems(b, p, openArray(b, p), depth, out);
        closeConstrPair(b, p, wrapper);
      }
      case 3 -> // List
          writeCanonicalItems(b, p, openArray(b, p), depth, out);
      case 2 -> { // Map: the canonical form is definite-length
        long count = openMap(b, p);
        if (count < 0) {
          // Indefinite: the pair count is not known up front, so buffer the entries, then write
          // the definite head. (Indefinite maps are vanishingly rare in Data; definite maps
          // stream straight into out.)
          ByteArrayOutputStream body = new ByteArrayOutputStream();
          long pairs = 0;
          for (long rem = count; hasNextItem(b, p, rem); rem--) {
            canonicalizeAt(b, p, depth + 1, body);
            canonicalizeAt(b, p, depth + 1, body);
            pairs++;
          }
          writeMapHead(out, pairs);
          out.writeBytes(body.toByteArray());
        } else {
          writeMapHead(out, count);
          for (long rem = count; hasNextItem(b, p, rem); rem--) {
            canonicalizeAt(b, p, depth + 1, out);
            canonicalizeAt(b, p, depth + 1, out);
          }
        }
      }
      default -> throw new IllegalStateException("unreachable: classifyAt returns 1..5 or throws");
    }
  }

  /** A definite-length map head for {@code count} pairs, written without a header allocation. */
  private static void writeMapHead(ByteArrayOutputStream out, long count) {
    if (count < 24) {
      out.write(0xA0 | (int) count);
    } else if (count < 256) {
      out.write(0xB8);
      out.write((int) count);
    } else if (count < 65536) {
      out.write(0xB9);
      out.write((int) (count >> 8));
      out.write((int) count);
    } else if (count <= 0xFFFFFFFFL) {
      out.write(0xBA);
      out.write((int) (count >> 24));
      out.write((int) (count >> 16));
      out.write((int) (count >> 8));
      out.write((int) count);
    } else {
      out.write(0xBB);
      out.write((int) (count >> 56));
      out.write((int) (count >> 48));
      out.write((int) (count >> 40));
      out.write((int) (count >> 32));
      out.write((int) (count >> 24));
      out.write((int) (count >> 16));
      out.write((int) (count >> 8));
      out.write((int) count);
    }
  }

  /** Canonical {@code Constr} head for {@code tag} (the tag-102 arm carries {@code [tag, …]}). */
  private static void writeConstrHead(BigInteger tag, ByteArrayOutputStream out) {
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
      writeCborIntegerInto(tag, out);
    }
  }

  /**
   * A Plutus {@code Data} array into {@code out}: indefinite ({@code 0x9f … 0xff}) if non-empty,
   * else {@code 0x80}. The fields stream through the {@code count}-framed {@link #hasNextItem}
   * cursor, so no element list is ever materialised.
   */
  private static void writeCanonicalItems(
      byte[] b, int[] p, long count, int depth, ByteArrayOutputStream out) {
    if (count == 0) {
      out.write(0x80);
      return;
    }
    if (count < 0 && p[0] < b.length && (b[p[0]] & 0xFF) == 0xFF) {
      // An immediately-terminated indefinite sequence is the empty array, exactly as the old
      // element-list decode produced (definite {@code 0x80}).
      p[0]++;
      out.write(0x80);
      return;
    }
    out.write(0x9f);
    for (long rem = count; hasNextItem(b, p, rem); rem--) {
      canonicalizeAt(b, p, depth + 1, out);
    }
    out.write(0xff);
  }

  /** A byte string: single CBOR bytes ≤64, else 64-byte indefinite chunks ({@code 0x5f … 0xff}). */
  static byte[] canonicalBytes(byte[] b) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    canonicalBytesInto(b, out);
    return out.toByteArray();
  }

  /** {@link #canonicalBytes} writing into a shared buffer. */
  private static void canonicalBytesInto(byte[] b, ByteArrayOutputStream out) {
    canonicalBytesInto(b, 0, b.length, out);
  }

  /**
   * As {@link #canonicalBytesInto(byte[], ByteArrayOutputStream)}, over the {@code len} bytes at
   * {@code off} — a definite leaf's payload straight from the source buffer, with no intermediate
   * slice.
   */
  private static void canonicalBytesInto(byte[] b, int off, int len, ByteArrayOutputStream out) {
    if (len <= 64) {
      if (len < 24) {
        out.write(0x40 | len);
      } else {
        out.write(0x58);
        out.write(len);
      }
      out.write(b, off, len);
      return;
    }
    out.write(0x5f); // indefinite-length byte string
    for (int o = 0; o < len; o += 64) {
      int cl = Math.min(64, len - o);
      if (cl < 24) {
        out.write(0x40 | cl);
      } else {
        out.write(0x58);
        out.write(cl);
      }
      out.write(b, off + o, cl);
    }
    out.write(0xff);
  }

  /**
   * Canonicalize the byte string at {@code posRef[0]}, advancing the cursor past it. A definite
   * leaf writes its canonical form straight from the source bytes (no slice is allocated); any
   * other form (indefinite chunks) decodes as before. The header, length, and bounds checks mirror
   * {@link #decodeCborByteString(byte[], int[], int)} — same messages, same order — so malformed
   * input fails identically.
   */
  private static void writeCanonicalByteStringAt(
      byte[] cbor, int[] posRef, ByteArrayOutputStream out) {
    int pos = posRef[0];
    if (pos >= cbor.length) {
      throw new IllegalArgumentException("truncated CBOR bytestring header");
    }
    int initial = cbor[pos] & 0xFF;
    if ((initial >> 5) == 2 && (initial & 0x1F) != 31) {
      long len = decodeCborLengthAt(cbor, pos + 1, initial & 0x1F);
      int start = pos + 1 + sizeOfAdditional(initial & 0x1F);
      if (len < 0 || Long.compareUnsigned(len, cbor.length - start) > 0) {
        throw new IllegalArgumentException("CBOR bytestring length out of bounds: " + len);
      }
      posRef[0] = start + (int) len;
      canonicalBytesInto(cbor, start, (int) len, out);
      return;
    }
    canonicalBytesInto(decodeCborByteString(cbor, posRef), out);
  }
}
