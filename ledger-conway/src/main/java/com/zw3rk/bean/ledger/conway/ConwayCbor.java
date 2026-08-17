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

import com.zw3rk.bean.cbor.CborReader;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.HashSet;
import java.util.Set;

/**
 * Small CBOR-iteration combinators shared by the Conway codecs. The Conway wire format is full of
 * arrays and maps that may be definite- or indefinite-length; these fold the "definite count vs
 * read-until-break" branch into one place so each decoder reads as a flat {@code forEach…} over its
 * elements rather than re-implementing the length dance. Extracted from {@code ConwayTx} so the
 * transaction decoder and the {@code ConwayOutputCodec} can share one combinator library (principle
 * P4) without a class cycle.
 */
final class ConwayCbor {

  private ConwayCbor() {}

  /**
   * Materialise a {@link MemorySegment} as a {@code byte[]} (the decoders' verbatim-bytes helper).
   */
  static byte[] bytes(MemorySegment segment) {
    return segment.toArray(ValueLayout.JAVA_BYTE);
  }

  @FunctionalInterface
  interface ItemReader {
    void read();
  }

  @FunctionalInterface
  interface EntryReader {
    void read(int key);
  }

  @FunctionalInterface
  interface ByteKeyReader {
    void read(byte[] key);
  }

  /**
   * Iterate an array (definite or indefinite), invoking {@code item} positioned at each element.
   */
  static void forEachItem(CborReader r, ItemReader item) {
    long n = r.readArrayHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        item.read();
      }
    } else {
      for (long i = 0; i < n; i++) {
        item.read();
      }
    }
  }

  /** Iterate a map with unsigned-int keys, invoking {@code entry} with each key at its value. */
  static void forEachMapEntry(CborReader r, EntryReader entry) {
    long n = r.readMapHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        entry.read(readIntKey(r));
      }
    } else {
      for (long i = 0; i < n; i++) {
        entry.read(readIntKey(r));
      }
    }
  }

  private static int readIntKey(CborReader r) {
    long key = r.readUInt();
    if (key < 0 || key > Integer.MAX_VALUE) {
      throw new IllegalStateException("unsigned map key exceeds supported integer range: " + key);
    }
    return (int) key;
  }

  /**
   * As {@link #forEachMapEntry} but rejects a repeated integer key (F3). This matches the Haskell
   * ledger's {@code SparseKeyed} decoder, whose {@code applyField} raises {@code "Duplicate key:"}
   * on a key it has already seen (cardano-ledger-binary {@code Decoding/Coders.hs}). Use it
   * <b>only</b> for the keyed wire maps the node decodes that way — the {@code transaction_body}
   * and {@code witness_set}.
   *
   * <p><b>The caveat is about {@code SparseKeyed}, not about duplicates in general.</b> This
   * combinator is keyed by {@code uint}, so it does not fit a byte-string- or credential-keyed
   * value map at all; and for such a map the node's <em>duplicate</em> policy comes from {@code
   * decodeMap}, not from {@code SparseKeyed}. That policy is era-dependent: {@code decodeMapByKey}
   * selects {@code decodeMapEnforceNoDuplicates} at decoder version ≥ 9, so in <b>Conway a repeated
   * key in a plain map does fail the decode</b> (multiasset and cost-models are decoded by other
   * upstream combinators and keep their own leniency, but {@code withdrawals} — a plain {@code Map
   * RewardAccount Coin} — is enforced; see {@code ConwayTx.sumWithdrawals}, A-MED-18). Reach for
   * the matching per-site {@code seen}-set check rather than assuming duplicates are tolerated.
   */
  static void forEachMapEntryNoDuplicateKeys(CborReader r, EntryReader entry) {
    Set<Integer> seen = new HashSet<>();
    forEachMapEntry(
        r,
        key -> {
          if (!seen.add(key)) {
            throw new IllegalStateException("duplicate key " + key + " in a keyed transaction map");
          }
          entry.read(key);
        });
  }

  /**
   * Consume the CBOR set tag, requiring it to be 258 (F5). Call <b>only</b> when a major-type-6 tag
   * is known present (the caller peeked major type 6) before a set. A Conway set may be a bare list
   * or carry the set tag 258 — the node permits but does not enforce 258 (cardano-ledger {@code
   * decodeSet}, version ≥9) — but a <em>different</em> tag is rejected ({@code decodeSetTag}/{@code
   * allowTag} errors on a non-258 tag). bean previously swallowed any major-6 tag, an over-lenient
   * divergence.
   */
  static void requireSetTag258(CborReader r) {
    long tag = r.readTag();
    if (tag != 258) {
      throw new IllegalStateException("expected set tag 258, got " + tag);
    }
  }

  /**
   * Read a {@code credential = [0, addr_keyhash // 1, script_hash]} — the one decoder every Conway
   * credential site shares (certificates, delegations, governance, and the bootstrap-snapshot
   * loaders), so the type tag and the arity are checked in exactly one place.
   *
   * <p><b>Exact type tag, exact arity.</b> Upstream decodes it with {@code decodeRecordSum
   * "Credential"} (cardano-ledger {@code Credential.hs}), whose branch list ends in {@code k ->
   * Plain.invalidKey k} and whose {@code matchSize} requires the declared length to equal the 2 the
   * branch consumed — so a type tag outside {@code {0,1}}, or any other arity, fails the
   * <em>whole</em> transaction decode. bean discarded the array header and mapped every tag {@code
   * != 1} to a key-hash, so {@code [2, h]} was admitted as a key credential (and routed into the
   * required-key witnesses) and a 3-element {@code [0, h, x]} left {@code x} to be eaten by the
   * certificate-level drain, silently mis-parsing the rest of the certificate stream.
   *
   * <p>The indefinite-length form is accepted — upstream's {@code decodeListLenOrIndef} takes it
   * and then requires the break — provided the break immediately follows the hash.
   */
  static Credential readCredential(CborReader r) {
    long n = r.readArrayHeader(); // [type, hash]
    long type = r.readUInt();
    if (type != 0 && type != 1) {
      // Unsigned: readUInt reports a uint64 ≥ 2^63 as a negative long (upstream's decodeWord).
      throw new IllegalStateException("unknown credential type " + Long.toUnsignedString(type));
    }
    Credential credential = new Credential(type == 1, bytes(r.readByteString()));
    if (n < 0) {
      if (!r.tryReadBreak()) {
        throw new IllegalStateException("credential array carries excess terms");
      }
    } else if (n != 2) {
      throw new IllegalStateException("credential must be a 2-element array, got " + n);
    }
    return credential;
  }

  /**
   * Read a {@code unit_interval}/{@code nonnegative_interval} — {@code #6.30([num, den])} — as an
   * exact {@link Ratio}, with Conway's rules from cardano-ledger's {@code decodeRational}
   * ({@code Binary/Decoding/Decoder.hs}), which at decoder version ≥ 9 is {@code allowTag 30 >>
   * decodeRationalWithoutTag}:
   *
   * <ul>
   *   <li>tag 30 is <b>optional</b> ({@code allowTag} consumes it only when present) but a
   *       <em>different</em> tag fails — bean swallowed any major-6 tag, the same over-leniency
   *       {@link #requireSetTag258} fixed for sets, while {@code RatifyThresholds} went the other
   *       way and <em>required</em> the tag, rejecting a tag-less rational the node accepts;
   *   <li>the array is exactly 2 items ({@code DecoderErrorSizeMismatch "Rational" 2}), definite or
   *       indefinite-with-break ({@code decodeListLenOrIndef});
   *   <li>a <b>zero denominator fails</b> ({@code when (d == 0) (fail "Denominator cannot be
   *       zero")}) — {@code ConwayTx} used to map it to the most operator-favourable {@code 0.0}
   *       margin instead, admitting a pool registration the node drops at decode.
   * </ul>
   *
   * <p>Both components are read as exact integers, because a {@code positive_int} denominator spans
   * the full uint64 range a signed {@code long} cannot hold; a <b>negative</b> component is
   * rejected, as the CDDL says {@code [uint, uint]} and upstream's {@code boundRational} rejects a
   * rational below the {@code UnitInterval}/{@code NonNegativeInterval} lower bound of 0.
   */
  static Ratio readRational(CborReader r) {
    if (r.peekMajorType() == 6) {
      long tag = r.readTag();
      if (tag != 30) {
        throw new IllegalStateException("expected rational tag 30, got " + tag);
      }
    }
    long n = r.readArrayHeader(); // [numerator, denominator]
    java.math.BigInteger numerator = requireNonNegative(r, "numerator");
    java.math.BigInteger denominator = requireNonNegative(r, "denominator");
    if (n < 0) {
      if (!r.tryReadBreak()) {
        throw new IllegalStateException("rational array carries excess terms");
      }
    } else if (n != 2) {
      throw new IllegalStateException("rational must be a 2-element array, got " + n);
    }
    if (denominator.signum() == 0) {
      throw new IllegalStateException("rational denominator cannot be zero");
    }
    return new Ratio(numerator, denominator);
  }

  /** One {@code uint} component of a rational, as its exact unsigned value. */
  private static java.math.BigInteger requireNonNegative(CborReader r, String what) {
    java.math.BigInteger value = r.readBigInteger();
    if (value.signum() < 0) {
      throw new IllegalStateException("rational " + what + " must be a uint, was " + value);
    }
    return value;
  }

  /** Iterate a map whose keys are byte strings, leaving the reader at each value. */
  static void forEachByteKey(CborReader r, ByteKeyReader entry) {
    long n = r.readMapHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        entry.read(bytes(r.readByteString()));
      }
    } else {
      for (long i = 0; i < n; i++) {
        entry.read(bytes(r.readByteString()));
      }
    }
  }
}
