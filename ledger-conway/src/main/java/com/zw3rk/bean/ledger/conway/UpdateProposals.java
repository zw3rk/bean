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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
 * present, so {@link #classify(int)} maps each key to its type from the union of the three
 * encoders, and refuses a key of none of them. Which keys an update may carry is the era's: given
 * the protocol major of the block ({@link #fromTxBody(byte[], int)}), a key the era does not have
 * is refused ({@link #requireParameterOfEra}, defect L1). Coins and other scalars are {@code uint};
 * {@code a0}/{@code rho}/{@code tau}/{@code d} are {@code unit_interval}/{@code
 * nonnegative_interval} ({@code #6.30([num, den])}); {@code protocol_version} is {@code [major,
 * minor]}; {@code extra_entropy} is the {@code nonce} ({@code [0] // [1, bstr]}); and the
 * structured values ({@code cost_models}, {@code ex_unit_prices}, {@code ex_units}) are read by
 * their types, so a value the Haskell decoder fails is refused, and then captured verbatim rather
 * than modelled here.
 *
 * <p><b>Two identities (task T5.4-C, defect J7).</b> Every {@link ParamValue} keeps its value's
 * <em>verbatim</em> CBOR bytes, and each {@link ParamsUpdate} keeps the verbatim bytes of the whole
 * {@code protocol_param_update} map: those bytes are what is stored, checkpointed and enacted.
 * {@link ParamsUpdate#equals} / {@link ParamsUpdate#hashCode} are defined over them, so two
 * proposals are equal iff they are byte-identical. That is the identity of a stored proposal. It is
 * <em>not</em> the identity the genesis quorum counts votes by: upstream counts in a {@code Map
 * (PParamsUpdate era) Word64} ({@code votedFuturePParams}, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Ppup.hs:214-227} at {@code a8202cd7f3}), whose
 * key is the decoded update. {@link ParamsUpdate#values()} is that key: the width of an integer,
 * the order of the keys, the length form of a map or list and an unreduced ratio are spellings of
 * one value, and {@link PreConwayUpdateState#tally} counts by it.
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
   * equality — the same convention as {@code PreConwayPParamUpdate}. The map is an immutable copy
   * ({@link Map#copyOf}), so its iteration order is unspecified, not the wire order of the
   * proposals map (HC89). Every consumer is order-independent: the keys are distinct genesis keys,
   * so the last-write-wins merge does not depend on order, and the {@code PreConwayUpdateState}
   * quorum tally counts by value and picks the winning bytes deterministically.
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
   * the raw bytes (the identity of a stored proposal); {@link #values()} is the value the genesis
   * quorum counts a vote by (see the class doc).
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
     * The decoded value of each field by key: what the genesis quorum counts a vote by. Two updates
     * have equal {@code values()} iff they hold the same keys and, under each key, the same value,
     * however either was written. This is the equality of the Haskell {@code PParamsUpdate}, a
     * newtype of the record of its fields whose {@code Eq} and {@code Ord} are derived ({@code
     * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:229-238} at {@code a8202cd7f3};
     * {@code :212-221} at {@code cardano-ledger-conway-1.22.1.0}), and so the key of the vote count
     * of {@code votedFuturePParams} ({@code Shelley/Rules/Ppup.hs:214-227}; {@code :217-230}).
     *
     * <p>Each value is an object whose {@code equals} is the equality of the Haskell value: the
     * number of an integer field; the reduced {@link Ratio} of a bounded ratio ({@code
     * BoundedRatio} holds a {@code Ratio}, reduced by construction); the two terms of a protocol
     * version; the hash of a nonce, or none; the language-to-entries map of {@code cost_models}, a
     * later pair of a language replacing an earlier one ({@code Map.fromList}; {@code CostModel}
     * compares its language and its values, {@code
     * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:121-122}); the two ratios of
     * {@code ex_unit_prices}; the two words of {@code ex_units}.
     */
    public SortedMap<Integer, Object> values() {
      SortedMap<Integer, Object> values = new TreeMap<>();
      fields.forEach((key, value) -> values.put(key, valueOf(key, value)));
      return java.util.Collections.unmodifiableSortedMap(values);
    }

    /**
     * Byte-exact equality: two updates are equal iff their {@code protocol_param_update} bytes are
     * identical. This is the identity of a stored proposal, whose bytes are checkpointed and
     * enacted; it is not what the quorum counts by ({@link #values()}).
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
     * {@code ex_unit_prices} (19), {@code max_tx_ex_units} (20), {@code max_block_ex_units} (21).
     * Each is read by its type before it is captured ({@code readLegacyCostModels}, {@code
     * readRecordOfTwoHeader}). The bytes remain available for the whole-value tally and for a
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
   *
   * <p>Without an era: a key of any pre-Conway era is read ({@link #fromTxBody(byte[], int)} with
   * an unknown major). The fold of a block passes the block's major.
   */
  public static Optional<Update> fromTxBody(byte[] rawTxBody) {
    return fromTxBody(rawTxBody, ANY_ERA);
  }

  /**
   * {@link #fromTxBody(byte[])} for a body of the era of {@code protocolMajor}: an update that
   * names a parameter that era does not have is refused ({@link #requireParameterOfEra}). A major
   * outside 2 to 8 names no pre-Conway era, and then a key of any of them is read.
   */
  public static Optional<Update> fromTxBody(byte[] rawTxBody, int protocolMajor) {
    CborReader r =
        new CborReader(
            MemorySegment.ofArray(TxPartGrammar.normalize(rawTxBody, TxPartGrammar.Part.BODY)));
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      if (key == UPDATE_KEY) {
        return Optional.of(decodeUpdate(r, protocolMajor));
      }
      r.skipValue();
    }
    return Optional.empty();
  }

  /**
   * Decode the {@code update} value (tx body key 6) from its already-cut raw value bytes — the
   * same value {@link #fromTxBody(byte[], int)} hands to {@code decodeUpdate}, decoded the same
   * way. The single-pass body decoder cuts each key's value once per body and decodes key 6
   * through here, so the update is decoded exactly once and exactly as {@link #fromTxBody}
   * decodes it.
   *
   * @param rawUpdateValue the body's exact key-6 value bytes
   */
  public static Optional<Update> updateFromValue(byte[] rawUpdateValue, int protocolMajor) {
    CborReader r =
        new CborReader(
            MemorySegment.ofArray(Objects.requireNonNull(rawUpdateValue, "rawUpdateValue")));
    return Optional.of(decodeUpdate(r, protocolMajor));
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
   * ({@code Shelley/UTxO.hs:188-201}) is not decided here. A decoded update is a claim, not a vote:
   * {@link PreConwayUpdateState#collect} decides both before it stores a proposal.
   */
  private static Update decodeUpdate(CborReader r, int protocolMajor) {
    r.readArrayHeader(); // [ proposals, epoch ]
    long m = r.readMapHeader();
    boolean indefinite = m < 0;
    Map<String, ParamsUpdate> byKey = new LinkedHashMap<>();
    for (long j = 0; indefinite ? !r.tryReadBreak() : j < m; j++) {
      byte[] genesisKeyHash =
          new StrictCborReader(r)
              .readFixedBytes(KEY_HASH_BYTES, PRE_CONWAY_DECODER_VERSION, "genesis key hash");
      byte[] whole = CborSegments.bytes(r.readRawItem()); // verbatim protocol_param_update
      byKey.put(HEX.formatHex(genesisKeyHash), decodeParamsUpdate(whole, protocolMajor));
    }
    long targetEpoch = r.readUInt();
    return new Update(byKey, targetEpoch);
  }

  /**
   * Decode a {@code protocol_param_update = { * uint =&gt; value }} from its verbatim bytes: read
   * each present integer key and decode its value by the key's CBOR type ({@link #classify(int)}),
   * capturing the value's raw slice. The whole {@code whole} array is retained as the byte-exact
   * identity.
   *
   * <p>No key may appear twice. Below decoder version 12 a {@code PParamsUpdate} is {@code decode $
   * SparseKeyed …} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:262-267} at
   * {@code a8202cd7f3}), which reads the map pair by pair with {@code applyField}: the key by
   * {@code decodeWord}, then {@code duplicateKey} when that key was read before, whatever the two
   * values are ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:545-572, :634-640}).
   * That fails the decode of the transaction, so the update is refused here and the later value is
   * not kept.
   *
   * <p>No key may be one that no era gives a parameter: {@link #classify(int)} refuses it, and with
   * it the update.
   *
   * <p>Without an era: a key of any pre-Conway era is read. This is the reader of an update already
   * judged at its era (a checkpointed proposal); {@link #decodeParamsUpdate(byte[], int)} judges
   * one.
   */
  public static ParamsUpdate decodeParamsUpdate(byte[] whole) {
    return decodeParamsUpdate(whole, ANY_ERA);
  }

  /**
   * {@link #decodeParamsUpdate(byte[])} for an update of the era of {@code protocolMajor}: a key
   * that era does not have is refused ({@link #requireParameterOfEra}), whatever its value.
   */
  public static ParamsUpdate decodeParamsUpdate(byte[] whole, int protocolMajor) {
    CborReader r = new CborReader(MemorySegment.ofArray(whole));
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    SortedMap<Integer, ParamValue> fields = new TreeMap<>();
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      // D-REFTYPE: a non-negative int, checked before narrowing (upstream SparseKeyed fails on any
      // key it does not know, so no real key is anywhere near this bound).
      int key = new StrictCborReader(r).readSmallTag(Integer.MAX_VALUE);
      requireParameterOfEra(key, protocolMajor);
      if (fields.containsKey(key)) {
        throw new CborException("protocol_param_update repeats the field key " + key);
      }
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
      case WORD16 -> {
        long value = new StrictCborReader(r).readUInt16Exact();
        yield new ParamValue.Uint(value, r.copyBytes(start, r.position()));
      }
      case WORD32 -> {
        long value = new StrictCborReader(r).readUInt32Exact();
        yield new ParamValue.Uint(value, r.copyBytes(start, r.position()));
      }
      case NONNEGATIVE_INTERVAL -> {
        Ratio ratio = readRational(r);
        yield new ParamValue.Rational(ratio, r.copyBytes(start, r.position()));
      }
      case UNIT_INTERVAL -> {
        Ratio ratio = readUnitInterval(r);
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
      case COST_MODELS -> {
        readLegacyCostModels(r);
        yield new ParamValue.Structured(r.copyBytes(start, r.position()));
      }
      case PRICES -> {
        readRecordOfTwoHeader(r, "ex_unit_prices");
        readRational(r); // the price of memory
        readRational(r); // the price of steps
        yield new ParamValue.Structured(r.copyBytes(start, r.position()));
      }
      case EX_UNITS -> {
        readRecordOfTwoHeader(r, "ex_units");
        StrictCborReader strict = new StrictCborReader(r);
        strict.readUInt63(); // memory
        strict.readUInt63(); // steps
        yield new ParamValue.Structured(r.copyBytes(start, r.position()));
      }
    };
  }

  /**
   * The number of entries of a cost model below decoder version 9, by language: {@code
   * costModelInitParamCount}, 166 for {@code PlutusV1} (0) and 175 for {@code PlutusV2} (1) ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:233-241} at {@code
   * a8202cd7f3}). The legacy decoder reads no later language ({@code :321-323}).
   */
  private static final int[] LEGACY_COST_MODEL_ENTRIES = {166, 175};

  /**
   * {@code cost_models} (key 18) as the decoder of a body with an update reads it. That decoder
   * runs at the version of the body's era, 5 for Alonzo and 7 for Babbage, and below version 9
   * {@code CostModels} is {@code decodeCostModelsFailing} ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/CostModels.hs:306-317, :466-467} at {@code
   * a8202cd7f3}):
   *
   * <ul>
   *   <li>a map in either length form; a later pair of a language replaces an earlier one ({@code
   *       Map.fromList <$> decodeCollection decodeMapLenOrIndef}, {@code
   *       libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Decoder.hs:800-820}), and
   *       every pair is read;
   *   <li>the key a {@code Language}, {@code decodeEnumBounded} ({@code
   *       Plutus/Language.hs:332-334}, {@code Decoder.hs:701-709}), which {@code
   *       decodeCostModelLegacy} refuses after {@code PlutusV2} ({@code CostModels.hs:319-323}):
   *       the integer 0 or 1;
   *   <li>the value a list in either length form of {@code Int64} ({@code Decoder.hs:537-543,
   *       :1439-1440}) with exactly the entries of its language ({@code CostModels.hs:324-333}).
   * </ul>
   *
   * Anything else fails the decode of the transaction, so it is refused here. The decoder then
   * hands the list to Plutus ({@code mkCostModel}, {@code CostModels.hs:334-336}), which may still
   * refuse it; that check is not made here. The bytes are not changed: the caller keeps them
   * verbatim.
   *
   * @return the entries of each language, as {@code Map.fromList} leaves them: the last pair of a
   *     language
   */
  private static SortedMap<Long, List<Long>> readLegacyCostModels(CborReader r) {
    SortedMap<Long, List<Long>> costModels = new TreeMap<>();
    long pairs = r.readMapHeader();
    for (long i = 0; pairs < 0 ? !r.tryReadBreak() : i < pairs; i++) {
      long language = r.readUInt();
      if (language < 0 || language >= LEGACY_COST_MODEL_ENTRIES.length) {
        throw new CborException(
            "cost model language "
                + Long.toUnsignedString(language)
                + " is not read below decoder version 9 (PlutusV1 and PlutusV2 only)");
      }
      int expected = LEGACY_COST_MODEL_ENTRIES[(int) language];
      long length = r.readArrayHeader();
      if (length >= 0 && length != expected) {
        throw new CborException(
            "cost model of language "
                + language
                + " has "
                + length
                + " entries; expected "
                + expected);
      }
      List<Long> values = new ArrayList<>(expected);
      int entries = 0;
      for (; length < 0 ? !r.tryReadBreak() : entries < length; entries++) {
        if (entries == expected) {
          throw new CborException(
              "cost model of language " + language + " has more than " + expected + " entries");
        }
        values.add(r.readInt()); // an Int64: major type 0 or 1 within the signed 64-bit range
      }
      if (entries != expected) {
        throw new CborException(
            "cost model of language "
                + language
                + " has "
                + entries
                + " entries; expected "
                + expected);
      }
      costModels.put(language, List.copyOf(values)); // the last pair of a language wins
    }
    return costModels;
  }

  /**
   * The header of {@code ex_unit_prices} (key 19) and of {@code ex_units} (keys 20 and 21): a
   * definite list of two. Below decoder version 12 {@code Prices} is {@code RecD Prices <! From <!
   * From} and {@code ExUnits} is {@code RecD ExUnits <! D decNat <! D decNat} ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:208-244} at {@code a8202cd7f3}):
   * a record of two whose header is read and closed before its fields ({@code decodeRecordNamed
   * "RecD" (const 2)}, {@code Decoding/Coders.hs:482, :499-502}), so either {@code 82 f1 f2} or the
   * header-first {@code 9f ff f1 f2}; the fields two {@code NonNegativeInterval}s, or two {@code
   * Word64} that do not exceed {@code maxBound :: Int64} ({@code decNat}, {@code
   * ExUnits.hs:217-226}). Any other item fails the decode of the transaction.
   *
   * <p>This reader is given a body whose record headers {@link TxPartGrammar#normalize} has
   * rewritten ({@link #fromTxBody}), where both forms are the definite list of two, and a
   * checkpointed proposal, which holds those normalized bytes. So an indefinite header here is
   * either the fields-inside form, which the {@code RecD} decoder refuses below version 12 ("Excess
   * terms in array"), or a header-first record that was not normalized, which a structural reader
   * cannot hold: the item {@code 9f ff} is an empty list and the two fields would follow it as
   * other items. Both are refused.
   */
  private static void readRecordOfTwoHeader(CborReader r, String what) {
    long length = r.readArrayHeader();
    if (length < 0) {
      throw new CborException(
          what + " is an indefinite list; expected the normalized record of 2 fields");
    }
    if (length != 2) {
      throw new CborException(what + " is a record of " + length + " fields; expected 2");
    }
  }

  /**
   * {@code MaxVersion}, the highest major a {@code Version} decodes with ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Version.hs:63} at {@code a8202cd7f3} and
   * at {@code cardano-ledger-conway-1.22.1.0}).
   */
  private static final long MAX_VERSION = 13;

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
   * <p>The major is a {@code Version}: {@code decodeVersion = decodeWord32 >>= mkVersion32} ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:120-121}, {@code
   * Decoding/Decoder.hs:452-453}), an unsigned integer within {@code [MinVersion, MaxVersion]}, 0
   * to {@link #MAX_VERSION} ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Version.hs:59-63, :111-125}). A major
   * above it fails the decode of the transaction, so it is refused here. The same at {@code
   * cardano-ledger-conway-1.22.1.0} ({@code DecCBOR.hs:109-110}, {@code Decoder.hs:427-428}, {@code
   * Version.hs:59-63, :111-125}).
   *
   * <p>That is the whole of the bound the two revisions share, and nothing more is checked here.
   * {@code a8202cd7f3} also caps the major by the era ({@code decodeProtVer}, the successor of
   * {@code ProtVerHigh}: 3 in Shelley, 4 in Allegra, 5 in Mary, 7 in Alonzo, 9 in Babbage) and
   * reads the minor as a {@code Word32}; {@code cardano-ledger-conway-1.22.1.0} has no era cap
   * ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:457-463}) and reads the minor
   * as a {@code Natural} below decoder version 12 ({@code BaseTypes.hs:241-248}). A pre-Conway
   * update is read at its era's decoder version (2 to 8), so the union of the two is the relays'
   * {@code Natural} with no era cap: {@code decodeNatural}, i.e. {@code decodeInteger} and
   * non-negative ({@code Decoding/Decoder.hs:1337-1343} at the tag), any width and a bignum
   * included ({@link #readInteger}). A minor at or above {@code 2^32} therefore decodes (HC48).
   * A Natural beyond {@code Word64} is refused here: the relays decode it but refuse the
   * transaction ({@code PVCannotFollowPPUP}, {@code Shelley/Rules/Ppup.hs:172-178}), since no
   * reachable current minor is one below it, so the block verdict is the same.
   */
  private static long[] readProtocolVersion(CborReader r) {
    StrictCborReader strict = new StrictCborReader(r);
    boolean indefinite = strict.readRecordHeader(2);
    long major = r.readUInt();
    if (Long.compareUnsigned(major, MAX_VERSION) > 0) {
      throw new CborException(
          "protocol version major "
              + Long.toUnsignedString(major)
              + " exceeds the highest version "
              + MAX_VERSION);
    }
    BigInteger minor = readInteger(r);
    if (minor.signum() < 0 || minor.bitLength() > 64) {
      throw new CborException(
          "protocol version minor " + minor + " is not a Natural within Word64");
    }
    strict.readRecordEnd(indefinite);
    return new long[] {major, minor.longValue()};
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

  /** The tag of a rational number, which every bounded ratio carries. */
  private static final long RATIONAL_TAG = 30;

  /**
   * {@code #6.30([num, den])} → an exact {@link Ratio}.
   *
   * <p>Tag 30 is required. Below decoder version 12 a bounded ratio is {@code
   * Plain.decodeRationalWithTag} ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:387-403, :407-428} at {@code
   * a8202cd7f3}), and its first step is {@code assertTag 30} ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-161}): an item that is not a
   * tag fails with "Expected tag", and a tag of another value fails too ({@code :180-197}). So a
   * list of two terms under no tag, or under another tag, fails the decode of the transaction and
   * is refused here; it is not a ratio whose bytes could be kept for enactment. The tag is compared
   * by its value, in a head of any width ({@code tryConsumeTag}, {@code
   * Codec/CBOR/Read.hs:2115-2152} at cborg 0.2.10.0). The same at {@code
   * cardano-ledger-conway-1.22.1.0} ({@code BaseTypes.hs:371-387, :391-393}, {@code
   * Plain.hs:159-161, :180-197}).
   *
   * <p>The terms are integers, not unsigned integers: below decoder version 12 a bounded ratio is
   * {@code Plain.decodeRationalWithTag}, whose terms are {@code decodeInteger} and whose value is
   * {@code n % d}, reduced, the sign on the numerator ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168} at {@code a8202cd7f3};
   * {@code BaseTypes.hs:396-403, :417-428}). So {@code 30([-1, -2])} is 1/2. {@code boundRational}
   * then requires both reduced terms within {@code Word64} ({@code fromRationalBoundedRatio},
   * {@code BaseTypes.hs:349-361}), which refuses a negative ratio and a bignum that does not
   * reduce. Two unsigned terms always pass that check, so it refuses nothing this reader accepted
   * before it read signed terms. With the sign it is the whole of a {@code NonNegativeInterval},
   * {@code [0 % 1, maxBound % 1]} ({@code BaseTypes.hs:484-486}): {@code a0} and the two prices.
   * The upper bound of a {@code UnitInterval} is {@link #readUnitInterval}'s.
   *
   * <p>The list is {@code decodeCollectionWithLen decodeListLenOrIndef}: a definite list or an
   * indefinite one up to its break, and in either form exactly two terms ({@code
   * DecoderErrorSizeMismatch "Rational" 2}, {@code Plain.hs:162-167}). The break is part of the
   * value, so it is read here and is in the bytes kept for enactment.
   */
  private static Ratio readRational(CborReader r) {
    if (r.peekMajorType() != 6) {
      throw new CborException("ratio carries no tag; expected tag " + RATIONAL_TAG);
    }
    long tag = r.readTag();
    if (tag != RATIONAL_TAG) {
      throw new CborException(
          "ratio carries tag " + Long.toUnsignedString(tag) + "; expected tag " + RATIONAL_TAG);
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
   * A {@code UnitInterval}: the bounded ratio of {@link #readRational} that is at most one. {@code
   * rho}, {@code tau} and {@code d} (keys 10, 11 and 12) are {@code UnitInterval}s in every era
   * that has them ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:119-123}, {@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:248-252}, {@code
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/PParams.hs:112-114} at {@code a8202cd7f3}). {@code
   * boundRational} keeps a ratio only within {@code [minBound, maxBound]} of its interval ({@code
   * fromRatioBoundedRatio}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:366-379}), which for a {@code
   * UnitInterval} is {@code [0 % 1, 1 % 1]} ({@code :559-561}), and a ratio it does not keep fails
   * the decode of the transaction ({@code :386-403}), so it is refused here. The lower bound is
   * {@link #readRational}'s, which refuses a negative ratio.
   *
   * <p>The same at {@code cardano-ledger-conway-1.22.1.0} ({@code BaseTypes.hs:350-363, :524-526,
   * :370-393}; {@code Shelley/PParams.hs:118-122}, {@code Alonzo/PParams.hs:250-254}, {@code
   * Babbage/PParams.hs:111-113}).
   */
  private static Ratio readUnitInterval(CborReader r) {
    Ratio ratio = readRational(r);
    if (ratio.numerator().compareTo(ratio.denominator()) > 0) {
      throw new CborException(
          "ratio "
              + ratio.numerator()
              + "/"
              + ratio.denominator()
              + " is above one, the upper bound of a unit interval");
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

  /** The decoded value of one field: see {@link ParamsUpdate#values()}. */
  private static Object valueOf(int key, ParamValue value) {
    return switch (value) {
      case ParamValue.Uint uint -> uint.value();
      case ParamValue.Rational rational -> rational.ratio();
      case ParamValue.ProtocolVersion version -> List.of(version.major(), version.minor());
      case ParamValue.Nonce nonce -> nonce.hash().map(HEX::formatHex);
      case ParamValue.Structured structured -> structuredValueOf(key, structured.raw());
    };
  }

  /**
   * The decoded value of a structured field, read from its bytes by the reader that accepted them:
   * {@code cost_models} (18), {@code ex_unit_prices} (19) and the two {@code ex_units} (20, 21),
   * the keys {@link #classify} gives a structured kind. A structured value under any other key was
   * not made by {@link #decodeParamsUpdate}; no decoder reads it, and it is its bytes.
   */
  private static Object structuredValueOf(int key, byte[] raw) {
    CborReader r = new CborReader(MemorySegment.ofArray(raw));
    return switch (key) {
      case 18 -> readLegacyCostModels(r);
      case 19 -> {
        readRecordOfTwoHeader(r, "ex_unit_prices");
        Ratio memory = readRational(r);
        yield List.of(memory, readRational(r));
      }
      case 20, 21 -> {
        readRecordOfTwoHeader(r, "ex_units");
        StrictCborReader strict = new StrictCborReader(r);
        long memory = strict.readUInt63();
        yield List.of(memory, strict.readUInt63());
      }
      default -> HEX.formatHex(raw);
    };
  }

  /** The protocol major of a body whose era is not known: a key of any pre-Conway era is read. */
  private static final int ANY_ERA = -1;

  /**
   * L1: refuse a key that the era of {@code protocolMajor} has no parameter for. Below decoder
   * version 12 a {@code PParamsUpdate} is {@code decode $ SparseKeyed …} whose fields are those of
   * {@code eraPParams @era}; any other key is {@code invalidField k}, which fails the decode of the
   * transaction, whatever the value of the key and whatever the other keys of the map are
   * (cardano-ledger {@code a8202cd7f3}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:262-291}, {@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:159-160}). The era's
   * keys:
   *
   * <ul>
   *   <li>Shelley, Allegra and Mary (majors 2 to 4), {@code shelleyPParams}: 0 to 16 ({@code
   *       eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:508-526}, the tags at {@code
   *       :346-498}; {@code Allegra/PParams.hs:43}, {@code Mary/PParams.hs:50});
   *   <li>Alonzo (majors 5 and 6): 0 to 14 and 16 to 24, no {@code minUTxOValue} ({@code
   *       eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:344-369}, the tags at {@code
   *       :653-716});
   *   <li>Babbage (majors 7 and 8): 0 to 11, 14 and 16 to 24, no {@code d} and no {@code
   *       extraEntropy} either ({@code
   *       eras/babbage/impl/src/Cardano/Ledger/Babbage/PParams.hs:204-227}, {@code
   *       coinsPerUTxOByte} at tag 17, {@code :412}).
   * </ul>
   *
   * {@code cardano-ledger-conway-1.22.1.0}, which the relays run, has the same decoder and the same
   * lists ({@code Core/PParams.hs:245-264}, {@code Coders.hs:159-160}, {@code
   * Shelley/PParams.hs:488-506}, {@code Alonzo/PParams.hs:344-369}, {@code
   * Babbage/PParams.hs:203-226}).
   *
   * <p>The fold used to keep such a key: the retired key itself was dropped or diverted at
   * enactment, and the parameters beside it in the same map were enacted, from an update no node
   * decodes. A major outside 2 to 8 names no pre-Conway era, and then nothing is refused here.
   */
  private static void requireParameterOfEra(int key, int protocolMajor) {
    boolean known =
        switch (protocolMajor) {
          case 2, 3, 4 -> key >= 0 && key <= 16;
          case 5, 6 -> key >= 0 && key <= 24 && key != 15;
          case 7, 8 -> key >= 0 && key <= 24 && key != 12 && key != 13 && key != 15;
          default -> true;
        };
    if (!known) {
      throw new CborException(
          "protocol_param_update key "
              + key
              + " is not a parameter of the "
              + eraName(protocolMajor)
              + " era (protocol major "
              + protocolMajor
              + ")");
    }
  }

  /** The pre-Conway era of a protocol major 2 to 8. */
  private static String eraName(int protocolMajor) {
    return switch (protocolMajor) {
      case 2 -> "Shelley";
      case 3 -> "Allegra";
      case 4 -> "Mary";
      case 5, 6 -> "Alonzo";
      default -> "Babbage";
    };
  }

  /** The CBOR-type class of a {@code protocol_param_update} value, keyed by its integer index. */
  private enum Kind {
    UINT,
    WORD16,
    WORD32,
    NONNEGATIVE_INTERVAL,
    UNIT_INTERVAL,
    PROTOCOL_VERSION,
    NONCE,
    COST_MODELS,
    PRICES,
    EX_UNITS
  }

  /**
   * Classify a {@code protocol_param_update} integer key by its value's CBOR type, from the union
   * of the Shelley/Alonzo/Babbage encoders (a key's value type is identical across the eras in
   * which it appears).
   *
   * <p>A key outside {@code 0..24} is a parameter of no era and is refused. Below decoder version
   * 12 {@code SparseKeyed} picks the field of a key with {@code updateField}, which is {@code
   * invalidField k} for a key that is not among the era's parameters ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:262-267, :278-288} at {@code
   * a8202cd7f3}). The decoder of that field is {@code Invalid k}, the decoder error {@code
   * invalidKey k} ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/Coders.hs:158-160, :524,
   * :565-572}, {@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:95-98}), so the
   * decode of the transaction fails, whatever the value of the key and whatever the other keys of
   * the map are. The same at {@code cardano-ledger-conway-1.22.1.0} ({@code
   * Core/PParams.hs:245-264} over the same lines of {@code Coders.hs} and {@code Plain.hs}).
   *
   * <p>The keys are those of the union of the eras, not of the era of the body: a key of {@code
   * 0..24} that the era of the body does not have (15 after Mary, 12 and 13 in Babbage, 17 to 24
   * before Alonzo) is still classified here. {@link #requireParameterOfEra} refuses such a key
   * first when the era is known.
   *
   * <p>Eight of the unsigned integers have the bound of their Haskell type. {@code maxBBSize} (2)
   * and {@code maxTxSize} (3) are a {@code Word32}, {@code maxBHSize} (4) and {@code nOpt} (8) a
   * {@code Word16}, and {@code eMax} (7) an {@code EpochInterval}, a newtype of {@code Word32}, in
   * every era that has an update ({@code
   * eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:103-115}, {@code
   * eras/alonzo/impl/src/Cardano/Ledger/Alonzo/PParams.hs:231-244}, {@code
   * eras/babbage/impl/src/Cardano/Ledger/Babbage/PParams.hs:95-108} at {@code a8202cd7f3}; {@code
   * Cardano/Slotting/Slot.hs:128-130} at cardano-base {@code 242f1ebde}). Below decoder version 12
   * the value of a key is decoded by the {@code DecCBOR} of its field's type ({@code decode From},
   * {@code Core/PParams.hs:283-297}), here {@code decodeWord16} or {@code decodeWord32} ({@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:162-168, :669}), which
   * read an unsigned integer in a head of any width and fail above {@code 0xffff} or {@code
   * 0xffffffff} ({@code Codec/CBOR/Read.hs:284-302, :765-783} at cborg 0.2.10.0). A larger value
   * fails the decode of the transaction, so it is refused here and its bytes are not kept for
   * enactment. The same at {@code cardano-ledger-conway-1.22.1.0} ({@code
   * Shelley/PParams.hs:102-114}, {@code Alonzo/PParams.hs:233-246}, {@code
   * Babbage/PParams.hs:94-107}, {@code Core/PParams.hs:245-264}, {@code DecCBOR.hs:151-157, :571}).
   *
   * <p>So are {@code maxValSize} (22), a {@code Word32}, and {@code collateralPercentage} (23) and
   * {@code maxCollateralInputs} (24), each a {@code Word16} ({@code Alonzo/PParams.hs:276-281},
   * {@code Babbage/PParams.hs:130-135} at {@code a8202cd7f3}; ZD4). The remaining unsigned integers
   * are read in the whole of {@code Word64}, the type of the coins (keys 0, 1, 5, 6, 15, 16 and
   * 17).
   */
  private static Kind classify(int key) {
    return switch (key) {
      // 0 minFeeA, 1 minFeeB, 5 keyDeposit, 6 poolDeposit, 15 minUTxOValue, 16 minPoolCost,
      // 17 coinsPerUTxO(Word|Byte): Word64 coins.
      case 0, 1, 5, 6, 15, 16, 17 -> Kind.UINT;
      // ZD4: 22 maxValueSize is a Word32, 23 collateralPercentage and 24 maxCollateralInputs a
      // Word16 (Alonzo/PParams.hs:276-281 at 9df9f98c; the Babbage update reuses them).
      case 2, 3, 7, 22 -> Kind.WORD32; // maxBlockBody, maxTx, eMax, maxValueSize
      case 4, 8, 23, 24 -> Kind.WORD16; // maxBlockHdr, nOpt, collateralPct, maxCollateralInputs
      case 9 -> Kind.NONNEGATIVE_INTERVAL; // a0
      case 10, 11, 12 -> Kind.UNIT_INTERVAL; // rho, tau, d
      case 13 -> Kind.NONCE; // extra_entropy
      case 14 -> Kind.PROTOCOL_VERSION;
      case 18 -> Kind.COST_MODELS;
      case 19 -> Kind.PRICES; // ex_unit_prices
      case 20, 21 -> Kind.EX_UNITS; // max_tx_ex_units, max_block_ex_units
      default ->
          throw new CborException(
              "protocol_param_update key " + key + " is not a parameter of any pre-Conway era");
    };
  }
}
