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
import com.zw3rk.bean.cbor.StrictCborReader;
import com.zw3rk.bean.cbor.TxPartGrammar;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;
import java.util.SortedMap;
import java.util.TreeMap;

/**
 * Decoder for the <b>pre-Conway</b> protocol-parameter update mechanism carried in transaction-body
 * key <b>6</b> — the Shelley→Babbage {@code update} field, by which the federated genesis keys
 * propose a parameter change to take effect at a target epoch boundary (the Shelley PPUP/UPEC rule;
 * Conway replaced this with on-chain governance {@code ParameterChange} actions). This is the
 * <em>read-only</em> counterpart to {@link StakeDelegationCerts#fromTxBody} — a focused,
 * independent read of a single body key that leaves the rest of the body untouched.
 *
 * <p>Wire (upstream {@code IntersectMBO/cardano-ledger}):
 *
 * <pre>
 *   update                              = [ proposed_protocol_parameter_updates, epoch ]
 *   proposed_protocol_parameter_updates = { * genesishash =&gt; protocol_param_update }
 *   protocol_param_update               = { * uint =&gt; value }   ; param index =&gt; new value
 * </pre>
 *
 * <p><b>Byte-exact.</b> The integer key set of {@code protocol_param_update} — and each key's value
 * <em>CBOR type</em> — follows the Haskell {@code EncCBOR} encoders, <em>not</em> the (lagging)
 * test CDDL. The per-era encoders are:
 *
 * <ul>
 *   <li><b>Shelley</b> keys 0–16 ({@code Shelley/PParams.hs} {@code EncCBOR (ShelleyPParams
 *       StrictMaybe)}): 0–14 the common scalars/ratios/version/nonce, {@code 15 =} {@code
 *       minUTxOValue} (coin), {@code 16 =} {@code minPoolCost} (coin) — note key 16 is present even
 *       though the test CDDL stops at 15.
 *   <li><b>Alonzo</b> keys 0–14, 16–24 ({@code Alonzo/PParams.hs} {@code encodePParamsUpdate}):
 *       drops {@code 15}; adds {@code 17 =} {@code coinsPerUTxOWord} (coin), {@code 18 =} {@code
 *       cost_models}, {@code 19 =} {@code ex_unit_prices}, {@code 20 =} {@code max_tx_ex_units},
 *       {@code 21 =} {@code max_block_ex_units}, {@code 22 =} {@code max_value_size}, {@code 23 =}
 *       {@code collateral_percentage}, {@code 24 =} {@code max_collateral_inputs}.
 *   <li><b>Babbage</b> keys 0–11, 14, 16–24 ({@code Babbage/PParams.hs} {@code
 *       encodePParamsUpdate}): additionally drops {@code 12 =} {@code d} and {@code 13 =} {@code
 *       extra_entropy}; {@code 17 =} {@code coinsPerUTxOByte} (coin — the same CBOR shape as
 *       Alonzo's per-word variant).
 * </ul>
 *
 * The value <em>CBOR type</em> of a given key is identical across every era in which the key is
 * present, so this decoder is era-agnostic: {@link #classify(int)} maps each key to its type from
 * the union of the three encoders. Coins and other scalars are {@code uint}; {@code a0}/{@code
 * rho}/{@code tau}/{@code d} are {@code unit_interval}/{@code nonnegative_interval} ({@code
 * #6.30([num, den])}); {@code protocol_version} is {@code [major, minor]}; {@code extra_entropy} is
 * the {@code nonce} ({@code [0] // [1, bstr]}); and the structured values ({@code cost_models},
 * {@code ex_unit_prices}, {@code ex_units}) are captured verbatim rather than modelled here.
 *
 * <p><b>Whole-value equality (task T5.4-C).</b> Every {@link ParamValue} keeps its value's
 * <em>verbatim</em> CBOR bytes, and each {@link ParamsUpdate} keeps the verbatim bytes of the whole
 * {@code protocol_param_update} map. {@link ParamsUpdate#equals} / {@link ParamsUpdate#hashCode}
 * are defined over those raw bytes, so two proposals are equal iff they are byte-identical — the
 * exact tally basis the UPEC quorum uses (mirroring {@code PreConwayPParamUpdate.quorumWinner},
 * which groups by the hex of the raw update bytes). The typed {@link ParamValue} views are a
 * convenience layer and are <em>not</em> the equality basis (e.g. {@link Ratio} reduces {@code
 * num/den} by their GCD and so cannot round-trip a non-canonical ratio, and {@link CborReader}
 * decodes non-canonical integers leniently — the raw bytes are the authoritative identity).
 */
public final class UpdateProposals {

  private static final HexFormat HEX = HexFormat.of();

  /** Transaction-body map key for the pre-Conway {@code update} field. */
  private static final int UPDATE_KEY = 6;

  /**
   * The highest decoder version a body with an {@code update} is read at: the {@code eraProtVerLow}
   * of Babbage (Shelley 2, Allegra 3, Mary 4, Alonzo 5, Babbage 7; {@code
   * libs/cardano-ledger-core/internal/Cardano/Ledger/Internal/Definition/Era.hs:95-125} at {@code
   * a8202cd7f3}). The rules it selects here are the same for all five: below version 12 a typed
   * byte string is a definite one.
   */
  private static final int PRE_CONWAY_DECODER_VERSION = 7;

  /** The size of a {@code KeyHash}: a {@code Hash ADDRHASH}, Blake2b-224. */
  private static final int KEY_HASH_BYTES = 28;

  private UpdateProposals() {}

  // ---- model ---------------------------------------------------------------------------------

  /**
   * The decoded {@code update} field: each proposing genesis key's {@link ParamsUpdate}, keyed by
   * the lowercase hex of its 28-byte genesis-key hash, plus the target epoch at whose boundary the
   * change would take effect.
   *
   * <p>The map is keyed by hex (not {@code byte[]}) because a {@code byte[]} map key uses identity
   * equality — the same convention as {@code PreConwayPParamUpdate}. Iteration order is the wire
   * order of the proposals map.
   */
  public record Update(Map<String, ParamsUpdate> byGenesisKey, long targetEpoch) {
    public Update {
      byGenesisKey = Map.copyOf(byGenesisKey);
    }

    /** Whether any genesis key proposed a parameter change. */
    public boolean isEmpty() {
      return byGenesisKey.isEmpty();
    }
  }

  /**
   * One {@code protocol_param_update}: the present integer keys mapped to their typed {@link
   * ParamValue}s (sorted by key), plus the verbatim CBOR bytes of the whole map. Equality is over
   * the raw bytes (byte-exact whole-value identity — see the class doc).
   */
  public record ParamsUpdate(SortedMap<Integer, ParamValue> fields, byte[] rawBytes) {

    public ParamsUpdate {
      fields = java.util.Collections.unmodifiableSortedMap(new TreeMap<>(fields));
      rawBytes = rawBytes.clone();
    }

    /** The verbatim CBOR of the whole {@code protocol_param_update} map. Returns a copy. */
    @Override
    public byte[] rawBytes() {
      return rawBytes.clone();
    }

    /** Whether this update proposes a value for the given integer parameter key. */
    public boolean has(int key) {
      return fields.containsKey(key);
    }

    /** The typed value for the given key, if present. */
    public Optional<ParamValue> value(int key) {
      return Optional.ofNullable(fields.get(key));
    }

    /**
     * Byte-exact whole-value equality: two updates are equal iff their {@code
     * protocol_param_update} bytes are identical (the UPEC tally basis — task T5.4-C).
     */
    @Override
    public boolean equals(Object o) {
      return o instanceof ParamsUpdate other && Arrays.equals(rawBytes, other.rawBytes);
    }

    @Override
    public int hashCode() {
      return Arrays.hashCode(rawBytes);
    }

    @Override
    public String toString() {
      return "ParamsUpdate" + fields.keySet();
    }
  }

  /**
   * A single decoded {@code protocol_param_update} field value. Every variant keeps the value's
   * verbatim CBOR bytes ({@link #raw()}) so callers have a byte-exact handle regardless of the
   * typed view.
   */
  public sealed interface ParamValue
      permits ParamValue.Uint,
          ParamValue.Rational,
          ParamValue.ProtocolVersion,
          ParamValue.Nonce,
          ParamValue.Structured {

    /** The verbatim CBOR bytes of this value. Implementations return a copy. */
    byte[] raw();

    /** A {@code uint} scalar — coins/deposits and the non-coin sizes/counts/percentages. */
    record Uint(long value, byte[] raw) implements ParamValue {
      public Uint {
        raw = raw.clone();
      }

      @Override
      public byte[] raw() {
        return raw.clone();
      }
    }

    /**
     * A rational ({@code unit_interval} / {@code nonnegative_interval}, {@code #6.30([num, den])}):
     * {@code a0}, {@code rho}, {@code tau}, {@code d}. The {@link Ratio} is GCD-reduced; {@link
     * #raw()} preserves the exact wire {@code num}/{@code den}.
     */
    record Rational(Ratio ratio, byte[] raw) implements ParamValue {
      public Rational {
        raw = raw.clone();
      }

      @Override
      public byte[] raw() {
        return raw.clone();
      }
    }

    /** {@code protocol_version = [major, minor]} (key 14). */
    record ProtocolVersion(long major, long minor, byte[] raw) implements ParamValue {
      public ProtocolVersion {
        raw = raw.clone();
      }

      @Override
      public byte[] raw() {
        return raw.clone();
      }
    }

    /**
     * {@code extra_entropy} (key 13) as a {@code nonce}: {@code [0]} (neutral, {@code hash} empty)
     * or {@code [1, bstr]} (a 32-byte hash).
     */
    record Nonce(Optional<byte[]> hash, byte[] raw) implements ParamValue {
      public Nonce {
        hash = hash.map(byte[]::clone);
        raw = raw.clone();
      }

      @Override
      public byte[] raw() {
        return raw.clone();
      }
    }

    /**
     * A structured value captured verbatim (not further modelled here): {@code cost_models} (18),
     * {@code ex_unit_prices} (19), {@code max_tx_ex_units} (20), {@code max_block_ex_units} (21) —
     * and any unrecognised key. The bytes remain available for the whole-value tally and for a
     * later, dedicated decode.
     */
    record Structured(byte[] raw) implements ParamValue {
      public Structured {
        raw = raw.clone();
      }

      @Override
      public byte[] raw() {
        return raw.clone();
      }
    }
  }

  // ---- decoders ------------------------------------------------------------------------------

  /**
   * Extract the pre-Conway {@code update} field (tx-body key 6) from a raw {@code
   * transaction_body}, ignoring all other keys, or {@link Optional#empty()} if the body carries
   * none. Mirrors {@link StakeDelegationCerts#fromTxBody}: a {@link CborReader} over the body
   * bytes, iterating the body map and reading only key 6. The body wire is not modified.
   */
  public static Optional<Update> fromTxBody(byte[] rawTxBody) {
    CborReader r =
        new CborReader(
            MemorySegment.ofArray(TxPartGrammar.normalize(rawTxBody, TxPartGrammar.Part.BODY)));
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      if (key == UPDATE_KEY) {
        return Optional.of(decodeUpdate(r));
      }
      r.skipValue();
    }
    return Optional.empty();
  }

  /**
   * Decode the {@code update = [proposed_protocol_parameter_updates, epoch]} value (the reader sits
   * on the 2-element array). Each proposal's {@code protocol_param_update} is captured verbatim
   * (for the byte-exact whole-value tally) and then decoded into its field map.
   *
   * <p>A proposal's key is a {@code KeyHash GenesisRole} ({@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:270-271} at {@code a8202cd7f3}): a
   * definite byte string of exactly 28 bytes ({@code Keys/Internal.hs:132-136}; {@code
   * Decoding/DecCBOR.hs:547-553}, {@code Decoding/Decoder.hs:358-363}). Any other key fails the
   * decode of the transaction. This is the length of the key only: that it is one of the genesis
   * keys ({@code Shelley/Rules/Ppup.hs:163-168}) and that its delegate signed the transaction
   * ({@code Shelley/UTxO.hs:188-201}) is not decided here, and {@link PreConwayUpdateState} does
   * not decide it either.
   */
  private static Update decodeUpdate(CborReader r) {
    r.readArrayHeader(); // [ proposals, epoch ]
    long m = r.readMapHeader();
    boolean indefinite = m < 0;
    Map<String, ParamsUpdate> byKey = new LinkedHashMap<>();
    for (long j = 0; indefinite ? !r.tryReadBreak() : j < m; j++) {
      byte[] genesisKeyHash =
          new StrictCborReader(r)
              .readFixedBytes(KEY_HASH_BYTES, PRE_CONWAY_DECODER_VERSION, "genesis key hash");
      byte[] whole = CborSegments.bytes(r.readRawItem()); // verbatim protocol_param_update
      byKey.put(HEX.formatHex(genesisKeyHash), decodeParamsUpdate(whole));
    }
    long targetEpoch = r.readUInt();
    return new Update(byKey, targetEpoch);
  }

  /**
   * Decode a {@code protocol_param_update = { * uint =&gt; value }} from its verbatim bytes: read
   * each present integer key and decode its value by the key's CBOR type ({@link #classify(int)}),
   * capturing the value's raw slice. The whole {@code whole} array is retained as the byte-exact
   * identity.
   */
  public static ParamsUpdate decodeParamsUpdate(byte[] whole) {
    CborReader r = new CborReader(MemorySegment.ofArray(whole));
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    SortedMap<Integer, ParamValue> fields = new TreeMap<>();
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      // D-REFTYPE: a non-negative int, checked before narrowing (upstream SparseKeyed fails on any
      // key it does not know, so no real key is anywhere near this bound).
      int key = new StrictCborReader(r).readSmallTag(Integer.MAX_VALUE);
      fields.put(key, decodeValue(r, key));
    }
    return new ParamsUpdate(fields, whole);
  }

  /**
   * Decode one field value at the reader's current position, dispatching on the parameter key's
   * value type, and capture the value's verbatim bytes. The reader is left just past the value.
   */
  private static ParamValue decodeValue(CborReader r, int key) {
    long start = r.position();
    return switch (classify(key)) {
      case UINT -> {
        long value = r.readUInt();
        yield new ParamValue.Uint(value, r.copyBytes(start, r.position()));
      }
      case RATIONAL -> {
        Ratio ratio = readRational(r);
        yield new ParamValue.Rational(ratio, r.copyBytes(start, r.position()));
      }
      case PROTOCOL_VERSION -> {
        long[] version = readProtocolVersion(r);
        yield new ParamValue.ProtocolVersion(
            version[0], version[1], r.copyBytes(start, r.position()));
      }
      case NONCE -> {
        Optional<byte[]> hash = readNonce(r);
        yield new ParamValue.Nonce(hash, r.copyBytes(start, r.position()));
      }
      case STRUCTURED -> {
        r.skipValue(); // cost_models / ex_unit_prices / ex_units / unrecognised — kept verbatim
        yield new ParamValue.Structured(r.copyBytes(start, r.position()));
      }
    };
  }

  /**
   * A {@code ProtVer}: {@code [major, minor]}, the list in either length form, returned as {@code
   * {major, minor}}. Key 14 is read by {@code decCBOR} of {@code ProtVer} ({@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:474-481} and {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:254-264} at {@code a8202cd7f3}), which
   * is {@code deriving via (CBORGroup ProtVer)}, a group of two ({@code BaseTypes.hs:212-215,
   * :242-245}): {@code decodeRecordNamed "CBORGroup"} ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Group.hs:27-35}), a list header, the two
   * terms, then a definite length equal to two ({@code matchSize}) or the break of an indefinite
   * list ({@code Decoding/Decoder.hs:644-658, :690-699}). Any other length, and a third term before
   * the break, fails the decode of the transaction. The break is part of the value, so it is read
   * here and is in the bytes kept for enactment. The fields are inside the list at every decoder
   * version: this is not a {@code RecD} record.
   *
   * <p>The two terms are read as unsigned integers, as before. Their bounds are not this rule and
   * are not checked here: the major is a {@code Version} that {@code decodeProtVer} caps by the era
   * and the minor a {@code Word32} at {@code a8202cd7f3}; at {@code cardano-ledger-conway-1.22.1.0}
   * there is no cap and the minor is a {@code Natural} below decoder version 12 ({@code
   * BaseTypes.hs:241-248}).
   */
  private static long[] readProtocolVersion(CborReader r) {
    StrictCborReader strict = new StrictCborReader(r);
    boolean indefinite = strict.readRecordHeader(2);
    long major = r.readUInt();
    long minor = r.readUInt();
    strict.readRecordEnd(indefinite);
    return new long[] {major, minor};
  }

  /** The size of the hash of a {@code Nonce}: a {@code Hash Blake2b_256}. */
  private static final int NONCE_HASH_BYTES = 32;

  /**
   * A {@code Nonce}: {@code [0]}, the neutral nonce (empty), or {@code [1, hash]}; the list in
   * either length form. Below decoder version 12 it is {@code Summands "Nonce"} with {@code 0 ->
   * SumD NeutralNonce}, {@code 1 -> SumD Nonce <! From}, {@code k -> Invalid k} ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:580-594} at {@code a8202cd7f3}), which
   * is {@code decodeRecordSum} ({@code Decoding/Coders.hs:479}, {@code
   * Decoding/Decoder.hs:660-698}): a {@code Word} tag, the fields of that tag, then a definite
   * length equal to the fields read ({@code matchSize}) or the break of an indefinite list. The
   * hash is a definite byte string of exactly 32 bytes ({@code Decoding/DecCBOR.hs:547-553}, {@code
   * Decoding/Decoder.hs:358-363}). Any other tag, length or hash fails the decode of the
   * transaction, so it is refused here and not read as the neutral nonce.
   */
  private static Optional<byte[]> readNonce(CborReader r) {
    long length = r.readArrayHeader();
    long tag = r.readUInt();
    Optional<byte[]> hash;
    if (tag == 0) {
      hash = Optional.empty();
    } else if (tag == 1) {
      hash =
          Optional.of(
              new StrictCborReader(r)
                  .readFixedBytes(NONCE_HASH_BYTES, PRE_CONWAY_DECODER_VERSION, "nonce hash"));
    } else {
      throw new CborException("unknown nonce tag " + Long.toUnsignedString(tag));
    }
    long fields = hash.isPresent() ? 2 : 1;
    if (length < 0) {
      if (!r.tryReadBreak()) {
        throw new CborException("nonce of tag " + tag + " carries excess terms");
      }
    } else if (length != fields) {
      throw new CborException(
          "nonce of tag " + tag + " is a list of " + length + "; expected " + fields);
    }
    return hash;
  }

  /** {@code maxBound :: Word64}, the bound of each reduced term of a bounded ratio. */
  private static final BigInteger WORD64_MAX =
      BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  /**
   * {@code #6.30([num, den])} (optional tag 30) → an exact {@link Ratio}.
   *
   * <p>The terms are integers, not unsigned integers: below decoder version 12 a bounded ratio is
   * {@code Plain.decodeRationalWithTag}, whose terms are {@code decodeInteger} and whose value is
   * {@code n % d}, reduced, the sign on the numerator ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168} at {@code a8202cd7f3};
   * {@code BaseTypes.hs:396-403, :417-428}). So {@code 30([-1, -2])} is 1/2. {@code boundRational}
   * then requires both reduced terms within {@code Word64} ({@code fromRationalBoundedRatio},
   * {@code BaseTypes.hs:349-361}), which refuses a negative ratio and a bignum that does not
   * reduce. Two unsigned terms always pass that check, so it refuses nothing this reader accepted
   * before it read signed terms. The upper bound of the interval itself (1 for {@code rho}, {@code
   * tau} and {@code d}) is not checked here.
   *
   * <p>The list is {@code decodeCollectionWithLen decodeListLenOrIndef}: a definite list or an
   * indefinite one up to its break, and in either form exactly two terms ({@code
   * DecoderErrorSizeMismatch "Rational" 2}, {@code Plain.hs:162-167}). The break is part of the
   * value, so it is read here and is in the bytes kept for enactment.
   */
  private static Ratio readRational(CborReader r) {
    if (r.peekMajorType() == 6) {
      r.readTag(); // 30 (rational)
    }
    long terms = r.readArrayHeader(); // [numerator, denominator], or [_ numerator, denominator]
    if (terms >= 0 && terms != 2) {
      throw new CborException("ratio is a list of " + terms + " terms; expected 2");
    }
    BigInteger numerator = readInteger(r);
    BigInteger denominator = readInteger(r);
    if (terms < 0 && !r.tryReadBreak()) {
      throw new CborException("ratio is an indefinite list of more than 2 terms");
    }
    Ratio ratio = new Ratio(numerator, denominator); // reduced; a zero denominator throws
    if (ratio.numerator().signum() < 0
        || ratio.numerator().compareTo(WORD64_MAX) > 0
        || ratio.denominator().compareTo(WORD64_MAX) > 0) {
      throw new CborException(
          "ratio "
              + ratio.numerator()
              + "/"
              + ratio.denominator()
              + " has a reduced term outside Word64");
    }
    return ratio;
  }

  /**
   * One term of a ratio as cborg's {@code decodeInteger} reads it: an unsigned or a negative
   * integer of any width, or a bignum, which is the one-byte tag head {@code 0xC2} (the value) or
   * {@code 0xC3} ({@code -1 -} the value) over a definite byte string ({@code tryConsumeInteger}
   * knows no other tag head and {@code tryConsumeBytes} no chunked string, {@code
   * Codec/CBOR/Read.hs:1758-1851, :1853-1885, :2667-2700} at cborg 0.2.10.0). The same rule as
   * {@code PParamUpdateGrammar}'s ratio term below decoder version 12.
   */
  private static BigInteger readInteger(CborReader r) {
    int major = r.peekMajorType();
    if (major == 0 || major == 1) {
      return r.readBigInteger();
    }
    int head = r.copyBytes(r.position(), r.position() + 1)[0] & 0xFF;
    if (head == 0xC2 || head == 0xC3) {
      r.readTag();
      if (r.peekMajorType() == 2) {
        BigInteger magnitude = new BigInteger(1, CborSegments.bytes(r.readByteStringDefinite()));
        return head == 0xC2 ? magnitude : magnitude.negate().subtract(BigInteger.ONE);
      }
    }
    throw new CborException("ratio term is not an integer");
  }

  /** The CBOR-type class of a {@code protocol_param_update} value, keyed by its integer index. */
  private enum Kind {
    UINT,
    RATIONAL,
    PROTOCOL_VERSION,
    NONCE,
    STRUCTURED
  }

  /**
   * Classify a {@code protocol_param_update} integer key by its value's CBOR type, from the union
   * of the Shelley/Alonzo/Babbage encoders (a key's value type is identical across the eras in
   * which it appears). Keys outside {@code 0..24} — none is emitted by any era encoder — fall back
   * to {@link Kind#STRUCTURED} so their bytes are still captured verbatim.
   */
  private static Kind classify(int key) {
    return switch (key) {
      // 0 minFeeA, 1 minFeeB, 2 maxBlockBody, 3 maxTx, 4 maxBlockHdr, 5 keyDeposit, 6 poolDeposit,
      // 7 eMax, 8 nOpt, 15 minUTxOValue, 16 minPoolCost, 17 coinsPerUTxO(Word|Byte),
      // 22 maxValueSize, 23 collateralPct, 24 maxCollateralInputs — all uint.
      case 0, 1, 2, 3, 4, 5, 6, 7, 8, 15, 16, 17, 22, 23, 24 -> Kind.UINT;
      case 9, 10, 11, 12 -> Kind.RATIONAL; // a0, rho, tau, d
      case 13 -> Kind.NONCE; // extra_entropy
      case 14 -> Kind.PROTOCOL_VERSION;
      case 18, 19, 20, 21 -> Kind.STRUCTURED; // cost_models, ex_unit_prices, ex_units
      default -> Kind.STRUCTURED;
    };
  }
}
