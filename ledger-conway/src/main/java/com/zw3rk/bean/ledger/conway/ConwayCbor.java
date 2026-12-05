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
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.cbor.StrictCborReader.DuplicateKeyPolicy;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;

/**
 * The <em>Conway-specific</em> half of the shared decode combinators: the era's set-tag rule, its
 * {@code credential} / {@code unit_interval} / {@code anchor} value grammars, and the keyed-map
 * adapters that give the era's {@code uint} key domain and its malformed-input signal.
 *
 * <p><b>What is deliberately not here.</b> The generic "definite count vs read-until-break" dance
 * and the one duplicate-key policy live in {@link StrictCborReader} ({@code forEachItem}, {@code
 * forEachMapEntry}, {@code forEachKeyedEntry}, {@code forEachByteKey}) — they are not era-specific,
 * and a second copy of them is exactly how a set-tag policy drifted between {@code ConwayTx} and
 * {@code Governance} (BEAN-AR2-23, finding F6). This class adds only what Conway decides: that a
 * set tag must be 258 when present, that a map key is a {@code uint} in {@code int} range, and that
 * a malformed item is signalled with {@link IllegalStateException} — the type this module's callers
 * (including the Dijkstra witness-typing fallback) classify on.
 *
 * <p>Extracted from {@code ConwayTx} so the transaction decoder and the {@code ConwayOutputCodec}
 * can share one combinator library (principle P4) without a class cycle.
 */
final class ConwayCbor {

  private ConwayCbor() {}

  @FunctionalInterface
  interface EntryReader {
    void read(int key);
  }

  /**
   * Iterate a map with unsigned-int keys, invoking {@code entry} with each key at its value. The
   * iteration is {@link StrictCborReader#forEachMapEntry}; what this adds is the era's key domain
   * ({@link #readIntKey}).
   */
  static void forEachMapEntry(CborReader r, EntryReader entry) {
    StrictCborReader.forEachMapEntry(r, () -> entry.read(readIntKey(r)));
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
    StrictCborReader.forEachIntKeyedEntry(
        r,
        () -> readIntKey(r),
        DuplicateKeyPolicy.REJECT,
        key -> new IllegalStateException("duplicate key " + key + " in a keyed transaction map"),
        entry::read);
  }

  /**
   * Iterate a Conway {@code set<…>}: consume the optional set tag — which, when present, must be
   * 258 ({@link #requireSetTag258}) — and then the array itself, definite or indefinite.
   *
   * <p><b>This pairing is the F5 / BEAN-AR2-23 rule, and it exists once.</b> Every {@code set<…>}
   * site used to spell it out as {@code if (peekMajorType() == 6) requireSetTag258(r);} immediately
   * before its own iteration — fifteen times in {@code ConwayTx} alone — and {@code Governance}'s
   * private copy of the same pairing kept {@code readTag()} instead, swallowing <em>any</em> tag,
   * so bean admitted governance transactions the node rejects at decode. One combinator, one rule.
   */
  static void forEachSetItem(CborReader r, Runnable item) {
    if (r.peekMajorType() == 6) {
      requireSetTag258(r); // optional set tag — if present must be 258 (F5)
    }
    StrictCborReader.forEachItem(r, item);
  }

  /**
   * As {@link #forEachSetItem(CborReader, Runnable)}, with the tag allowed only when {@code
   * setTagAllowed} (HC50): pass {@code !preConway} for a body field, {@code protocolMajor >= 9} for
   * a witness-set field. Below decoder version 9 upstream reads every one of these fields with
   * {@code decodeListLenOrIndef}, which fails on any tag: a {@code StrictSeq} by {@code
   * decodeStrictSeq}, a {@code Set} by {@code decodeSet}'s pre-9 arm ("set tag 258 is not
   * permitted"), a witness field by {@code decodeList} (cardano-ledger {@code a8202cd7f3} {@code
   * Decoding/Decoder.hs:929-952, :1146-1147}; {@code Alonzo/TxWits.hs:337-350, :629-634}; {@code
   * cardano-ledger-conway-1.22.1.0} the same). Every Shelley-to-Babbage ledger did the same.
   */
  static void forEachSetItem(CborReader r, boolean setTagAllowed, Runnable item) {
    if (!setTagAllowed && r.peekMajorType() == 6) {
      throw new IllegalStateException(
          "a tag before a list read by decodeListLenOrIndef: below decoder version 9 a set or"
              + " sequence takes no set tag");
    }
    forEachSetItem(r, item);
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
  /**
   * Canonicalise a captured anchor item ({@code [url, hash]} / {@code null}) to the bytes
   * cardano-ledger re-emits: {@code encCBOR Anchor = encode $ Rec Anchor !> To url !> To hash}
   * (cardano-ledger {@code a8202cd7f3} {@code BaseTypes.hs}) is the definite {@code 82 url hash}
   * form, so a header-first anchor (normalised to {@code 9802} by {@link
   * com.zw3rk.bean.cbor.TxPartGrammar}) re-encodes to the same bytes as its definite twin.
   * Empty for CBOR {@code null} ({@code SNothing}). Anything that does not parse as {@code
   * [text, bytes]} passes through verbatim — the caller retains it without wedging the fold.
   */
  static java.util.Optional<byte[]> canonicalAnchorItem(byte[] raw) {
    if (raw.length == 1 && raw[0] == (byte) 0xF6) {
      return java.util.Optional.empty();
    }
    try {
      CborReader r = new CborReader(java.lang.foreign.MemorySegment.ofArray(raw));
      if (r.readArrayHeader() != 2) {
        return java.util.Optional.of(raw);
      }
      String url = r.readTextString();
      byte[] hash = CborSegments.bytes(r.readByteString());
      if (r.hasRemaining()) {
        return java.util.Optional.of(raw);
      }
      return java.util.Optional.of(
          new CborWriter().writeArrayHeader(2).writeText(url).writeBytes(hash).toByteArray());
    } catch (RuntimeException e) {
      return java.util.Optional.of(raw);
    }
  }

  static Credential readCredential(CborReader r) {
    long n = r.readArrayHeader(); // [type, hash]
    long type = r.readUInt();
    if (type != 0 && type != 1) {
      // Unsigned: readUInt reports a uint64 ≥ 2^63 as a negative long (upstream's decodeWord).
      throw new IllegalStateException("unknown credential type " + Long.toUnsignedString(type));
    }
    Credential credential = new Credential(type == 1, CborSegments.bytes(r.readByteString()));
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
   * exact {@link Ratio}, with Conway's rules from cardano-ledger's {@code decodeRational} ({@code
   * Binary/Decoding/Decoder.hs}), which at decoder version ≥ 9 is {@code allowTag 30 >>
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
   * rational below the {@code UnitInterval}/{@code NonNegativeInterval} lower bound of 0. (Upstream
   * judges the sign of the reduced value, so it takes a pair of two negative terms, which this
   * reader refuses; {@link #readRationalOfSignedTerms} is the reader with that rule.)
   *
   * <p>A term is what {@code decodeInteger} reads, a bignum included ({@link #readInteger}), and
   * the <em>reduced</em> terms must fit {@code Word64}: every caller reads a {@code BoundedRatio b
   * Word64}, whose {@code boundRational} refuses a reduced numerator or denominator above {@code
   * maxBound} ({@code fromRationalBoundedRatio}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:349-361} at {@code a8202cd7f3}). Only
   * a bignum term can exceed it. This is the reader of a decoder version below 12 and of the
   * re-readers of stored state, which take a superset; see {@link #readRational(CborReader,
   * boolean)} for version 12.
   */
  static Ratio readRational(CborReader r) {
    return readRational(r, false);
  }

  /**
   * As {@link #readRational(CborReader)}; {@code word64Terms} selects the term domain of decoder
   * version 12, where a {@code BoundedRatio} is read by {@code decodeIntegralRational @Word64}
   * ({@code BaseTypes.hs:419-428}, {@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:263-272} at {@code
   * a8202cd7f3}): each term is an unsigned integer and a bignum is refused. Below 12 the decoder is
   * {@code Plain.decodeRationalWithTag} ({@code BaseTypes.hs:396-403}), whose terms are {@code
   * decodeInteger} ({@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-167}).
   */
  static Ratio readRational(CborReader r, boolean word64Terms) {
    return readRational(r, word64Terms, false);
  }

  /**
   * As {@link #readRational(CborReader)}, with the sign rule of the Haskell value in place of the
   * CDDL's {@code [uint, uint]}: a term may be negative, and it is the <em>reduced</em> ratio that
   * must not be. Below decoder version 12 a {@code BoundedRatio} is {@code
   * Plain.decodeRationalWithTag} then {@code boundRational} ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:396-403} at {@code a8202cd7f3}): the
   * terms are {@code decodeInteger} and the value is {@code n % d} ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168}), which reduces and puts
   * the sign on the numerator, so {@code 30([-1, -2])} is {@code 1 % 2}; {@code boundRational} then
   * refuses a reduced term below {@code minBound :: Word64} or above {@code maxBound} ({@code
   * fromRationalBoundedRatio}, {@code BaseTypes.hs:349-361}). The same text at {@code
   * cardano-ledger-conway-1.22.1.0} ({@code BaseTypes.hs:380-387, :333-345}).
   *
   * <p>For a re-reader of a value a verdict has already taken, which reads a superset: from decoder
   * version 12 the pin reads {@code Word64} terms ({@code BaseTypes.hs:419-428}) and this reader
   * does not narrow to them.
   */
  static Ratio readRationalOfSignedTerms(CborReader r) {
    return readRational(r, false, true);
  }

  private static Ratio readRational(CborReader r, boolean word64Terms, boolean signedTerms) {
    if (r.peekMajorType() == 6) {
      long tag = r.readTag();
      if (tag != 30) {
        throw new IllegalStateException("expected rational tag 30, got " + tag);
      }
    }
    long n = r.readArrayHeader(); // [numerator, denominator]
    BigInteger numerator =
        signedTerms ? readInteger(r) : requireNonNegative(r, "numerator", word64Terms);
    BigInteger denominator =
        signedTerms ? readInteger(r) : requireNonNegative(r, "denominator", word64Terms);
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
    // Reduced, and the sign on the numerator, as Haskell's (%) leaves it.
    Ratio ratio = new Ratio(numerator, denominator);
    if (ratio.numerator().signum() < 0) { // only signed terms reach this
      throw new IllegalStateException("rational is below zero: " + numerator + "/" + denominator);
    }
    if (ratio.numerator().compareTo(WORD64_MAX) > 0
        || ratio.denominator().compareTo(WORD64_MAX) > 0) {
      throw new IllegalStateException("rational does not fit Word64 after reduction");
    }
    return ratio;
  }

  /**
   * Read a {@code unit_interval} of a transaction, the pool margin: {@link
   * #readRational(CborReader, boolean)} with tag 30 <b>required</b>.
   *
   * <p>The margin is a {@code UnitInterval} ({@code sppMargin}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:459, :705} at {@code
   * a8202cd7f3}), a {@code BoundedRatio}, and its decoder asserts the tag at every decoder version:
   * {@code Plain.decodeRationalWithTag} below 12 ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:396-403}; {@code assertTag 30}, {@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-161, :180-188}) and {@code
   * decodeIntegralRational} from 12 ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:263-265}). The
   * optional tag of {@code decodeRational} belongs to the bare {@code Rational}, which is not the
   * type of this field, so a margin spelled as a plain two-element array fails the decode of the
   * transaction.
   *
   * <p>X68-SIB: below decoder version 12 ({@code !word64Terms}), {@code
   * Plain.decodeRationalWithTag} reads signed {@code Integer} terms via {@code decodeFraction
   * decodeInteger} and reduces with {@code %} before {@code boundRational} checks {@code [0, 1]}
   * and {@code Word64} bounds on the reduced terms, so {@code 30([-1, -2])} reduces to {@code 1/2}.
   */
  static Ratio readUnitInterval(CborReader r, boolean word64Terms) {
    if (r.peekMajorType() != 6) {
      throw new IllegalStateException("unit interval must carry tag 30");
    }
    return readRational(r, word64Terms, !word64Terms);
  }

  /** {@code maxBound :: Word64}, the largest reduced term of a {@code BoundedRatio b Word64}. */
  private static final BigInteger WORD64_MAX =
      BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  /** One {@code uint} component of a rational, as its exact unsigned value. */
  private static BigInteger requireNonNegative(CborReader r, String what, boolean word64Terms) {
    BigInteger value = word64Terms ? r.readBigInteger() : readInteger(r);
    if (value.signum() < 0) {
      throw new IllegalStateException("rational " + what + " must be a uint, was " + value);
    }
    return value;
  }

  /**
   * One integer as cardano-ledger's {@code decodeInteger} reads it, which is cborg's: major type 0
   * or 1 in any width, or a bignum, the one-byte head {@code 0xC2} ({@code n}) or {@code 0xC3}
   * ({@code -1 - n}) over a <em>definite</em> byte string of the big-endian magnitude. cborg's
   * {@code tryConsumeInteger} knows those two tag heads only (not the wider spellings of tag 2 and
   * 3) and {@code tryConsumeBytes} the definite string heads only ({@code
   * Codec/CBOR/Read.hs:1757-1849, :1853-1885, :2667-2698} at cborg 0.2.10.0). The same domain as
   * {@code PParamUpdateGrammar}'s ratio term.
   */
  static BigInteger readInteger(CborReader r) {
    if (r.peekMajorType() != 6) {
      return r.readBigInteger(); // major type 0 or 1; any other is the reader's CborException
    }
    int head = r.copyBytes(r.position(), r.position() + 1)[0] & 0xFF;
    if (head != 0xC2 && head != 0xC3) {
      throw new IllegalStateException("expected an integer, got a tag that is not a bignum");
    }
    r.readTag();
    if (r.peekMajorType() != 2) {
      throw new IllegalStateException("a bignum must contain a byte string");
    }
    BigInteger magnitude = new BigInteger(1, CborSegments.bytes(r.readByteStringDefinite()));
    return head == 0xC2 ? magnitude : magnitude.negate().subtract(BigInteger.ONE);
  }

  /**
   * Read a fixed-size hash byte string, refusing any other length with {@link TxFieldRefused}.
   * cardano-ledger decodes every hash through {@code PackedBytes n} ({@code decCBOR >>=
   * packByteString}), which fails unless the size is exactly {@code n} ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:547-553} at {@code
   * a8202cd7f3}); it never truncates (the over-length pool-id class). {@code size} is 28 for key,
   * script and pool hashes, 32 for transaction ids, data hashes and anchor data hashes, 4 and 16
   * for IP addresses.
   */
  static byte[] readHash(CborReader r, int size, String what) {
    byte[] h = CborSegments.bytes(r.readByteString());
    if (h.length != size) {
      throw new TxFieldRefused(what + " must be " + size + " bytes (got " + h.length + ")");
    }
    return h;
  }

  /**
   * Read a text string of at most {@code maxBytes} UTF-8 bytes ({@code textSizeN} counts bytes).
   * The {@code Url} and {@code DnsName} types are bounded at 128 from decoder version 9 and at 64
   * below ({@code Cardano/Ledger/BaseTypes.hs:645-661, :679-698} at {@code a8202cd7f3}).
   */
  static String readBoundedText(CborReader r, int maxBytes, String what) {
    if (r.peekMajorType() != 3) {
      throw new TxFieldRefused(what + " must be a text string");
    }
    String text = r.readTextString();
    int bytes = text.getBytes(StandardCharsets.UTF_8).length;
    if (bytes > maxBytes) {
      throw new TxFieldRefused(
          what + " must be at most " + maxBytes + " bytes (got " + bytes + ")");
    }
    return text;
  }

  /**
   * Read a {@code Word16}: a port or an input index. The domain is {@link
   * StrictCborReader#readUInt16Exact()}, the one reader the sigma fold's relay port ({@code Relay})
   * also uses, so what the verdict accepts the fold cannot drop; a value above 65535 (the whole
   * 64-bit argument compared) is re-thrown as {@link TxFieldRefused}, the block-refusing type.
   */
  static int readWord16(CborReader r, String what) {
    StrictCborReader strict = new StrictCborReader(r);
    if (r.peekMajorType() != 0) {
      return strict.readUInt16Exact(); // not an unsigned integer: the reader's own CborException
    }
    try {
      return strict.readUInt16Exact();
    } catch (CborException outOfDomain) {
      throw new TxFieldRefused(what + " must be at most 65535: " + outOfDomain.getMessage());
    }
  }

  /** The {@code Url} / {@code DnsName} bound: 128 bytes from decoder version 9, 64 below. */
  static int textBound(boolean preConway) {
    return preConway ? 64 : 128;
  }

  /**
   * Read a governance/DRep {@code anchor = [anchor_url, anchor_data_hash]} — the pointer at the
   * off-chain metadata document, shared by {@code ConwayTx}'s certificates and {@code Governance}'s
   * proposals, votes and constitution.
   *
   * <p><b>The url encoding is a parameter because the two former copies genuinely disagreed.</b>
   * Canonical acceptance is {@link AnchorUrl#TEXT}: upstream's {@code Anchor} decodes its url as a
   * {@code Url}, a {@code Text} newtype (cardano-ledger {@code Core/Anchor.hs}, {@code
   * BaseTypes.textToUrl}), so a byte-string url fails the decode and the transaction carrying it
   * never reaches the chain. {@code Governance}'s copy nevertheless tolerated one, deliberately and
   * with a comment — it decodes archive metadata, not consensus state, and its tolerance is pinned
   * by committed fixtures. Keeping the axis explicit preserves both behaviours exactly while the
   * array read, the url decode and the hash copy stop being written twice.
   *
   * <p>{@link AnchorUrl#TEXT} is the verdict reader: it applies every rule of the Haskell type
   * ({@code Anchor <$> decCBOR <*> decCBOR}, {@code BaseTypes.hs:991-1012} at {@code a8202cd7f3}) —
   * a record of exactly two fields, a {@code Url} of text with at most 128 bytes ({@code
   * :679-686}), a 32-byte {@code SafeHash}. {@link AnchorUrl#TEXT_OR_BYTES} is the archive reader
   * and stays as lenient as it was: stored governance metadata is read, never gated.
   */
  static Cert.Anchor readAnchor(CborReader r, AnchorUrl urlEncoding) {
    if (urlEncoding == AnchorUrl.TEXT) {
      if (r.peekMajorType() != 4) {
        throw new TxFieldRefused("anchor must be a [url, data_hash] record");
      }
      StrictCborReader sr = new StrictCborReader(r);
      boolean indef = sr.readRecordHeader(2); // [anchor_url, anchor_data_hash]
      String url = readBoundedText(r, textBound(false), "anchor url");
      byte[] hash = readHash(r, 32, "anchor data hash");
      sr.readRecordEnd(indef);
      return new Cert.Anchor(url, hash);
    }
    r.readArrayHeader(); // [anchor_url, anchor_data_hash]
    String url =
        r.peekMajorType() != 3
            ? new String(CborSegments.bytes(r.readByteString()), StandardCharsets.UTF_8)
            : r.readTextString();
    return new Cert.Anchor(url, CborSegments.bytes(r.readByteString()));
  }

  /** {@code anchor / nil} — {@code null} when nil. @see #readAnchor(CborReader, AnchorUrl) */
  static Cert.Anchor readAnchorOrNil(CborReader r, AnchorUrl urlEncoding) {
    if (r.peekMajorType() == 7) { // null (major type 7 simple value)
      r.readNull();
      return null;
    }
    return readAnchor(r, urlEncoding);
  }

  /** How an {@code anchor_url} may be encoded — the one axis the anchor decoders differed on. */
  enum AnchorUrl {
    /** {@code tstr} only, as upstream's {@code Url = Text} requires. The certificate wire path. */
    TEXT,
    /**
     * {@code tstr}, or a {@code bstr} decoded as UTF-8. The governance-metadata path's documented
     * leniency: an anchor there is archive metadata, not consensus, and the fold must not crash on
     * one (bean's decode-leniency policy).
     */
    TEXT_OR_BYTES
  }
}
