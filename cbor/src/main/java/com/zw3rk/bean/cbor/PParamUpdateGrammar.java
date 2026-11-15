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
import java.util.BitSet;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The typed reader of a {@code protocol_param_update}, the {@code update} of a parameter-change
 * governance action, as {@code DecCBOR (PParamsUpdate era)} types it while a transaction body is
 * decoded ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:262-298} at {@code
 * a8202cd7f3}; the same at {@code d93c6546} with {@code :264-300}). One reader serves the grammar
 * walk ({@link TxPartGrammar}, the verdict on every wire, block and replay path) and the enactment
 * of a ratified update ({@code EnactedParamUpdate}), so the two agree on what an update is.
 *
 * <p>The rule, at every decoder version:
 *
 * <ul>
 *   <li>the item is a map, either length form ({@code decodeMapLenOrIndef}, {@code
 *       Decoding/Coders.hs:553});
 *   <li>every key is an unsigned integer ({@code decodeWord}, {@code Coders.hs:567});
 *   <li>no key twice ({@code duplicateKey}, {@code Coders.hs:568-569});
 *   <li>only a key of the era's {@code eraPParams} list that has a {@code ppUpdate}: Conway {@code
 *       0-11, 16-33} ({@code eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:863-895}; {@code
 *       ppGovProtocolVersion}, key 14, has {@code ppUpdate = Nothing}, {@code :1348-1355}),
 *       Dijkstra {@code 0-11, 16-48} at the Leios pin ({@code
 *       eras/dijkstra/impl/src/Cardano/Ledger/ Dijkstra/PParams.hs:612-659, :661-867}), and {@code
 *       0-11, 16-56} on an rc-2026w41 network ({@code 505fa722} {@code :741-795, :1008-1121});
 *       neither the pin nor the relays' {@code cardano-ledger-conway-1.22.1.0} (keys to 37) has
 *       49-56, so only {@link Rules#DIJKSTRA_W41} and {@link Rules#STORED_W41} read them;
 *   <li>every value in the type of its field (table in {@link #read}).
 * </ul>
 *
 * <p>The decoder version is the era's {@code eraProtVerLow} (Conway 9, Dijkstra 12). It selects the
 * key set, and the terms of a bounded ratio: below 12 any integer, a bignum included ({@code
 * Plain.decodeRationalWithTag}, {@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/
 * Plain.hs:159-168}); from 12 a {@code Word64} ({@code decodeIntegralRational}, {@code
 * Decoding/DecCBOR.hs:263-272}); {@code ifDecoderVersionAtLeast (natVersion @12)} at {@code
 * BaseTypes.hs:407-428}. {@code Prices} and {@code ExUnits} are framed {@code RecD} below 12 and
 * {@code decodeRecordNamed} from 12 ({@code Plutus/ExUnits.hs:208-244}); that framing is the
 * caller's, through {@link Sink#record}.
 *
 * <p>An empty map decodes; the ledger refuses it later ({@code ppuWellFormed}, not a decoder rule).
 * The reader refuses with {@link TxPartGrammar.Refused}, a {@link CborException}.
 */
public final class PParamUpdateGrammar {

  /**
   * Keys 49–56 on the transaction walk and on a stored re-read. Default false. A successful arm of
   * a generation at least W42 sets it; a refused arm does not, and a test reset clears it.
   */
  private static final AtomicBoolean WIDER_UPDATE_KEYS = new AtomicBoolean();

  private PParamUpdateGrammar() {}

  /** Whether keys 49–56 are part of an update this process accepts. */
  public static boolean widerUpdateKeys() {
    return WIDER_UPDATE_KEYS.get();
  }

  /**
   * Select the key set for the transaction walk and the stored re-read. A refused W42 arm must not
   * call this with {@code true}.
   */
  public static void useWiderUpdateKeys(boolean wider) {
    WIDER_UPDATE_KEYS.set(wider);
  }

  /**
   * The rules for an update read back from bean's own state. {@link Rules#STORED_W41} only while
   * {@link #widerUpdateKeys()} is set; a W36 re-read stays {@link Rules#STORED}.
   */
  public static Rules storedRules() {
    return widerUpdateKeys() ? Rules.STORED_W41 : Rules.STORED;
  }

  /** The decoder-version dependent part of the rule. */
  public record Rules(int maxKey, boolean word64RatioTerms) {

    /** The rules of the decoder at {@code decoderVersion}: Conway below 12, Dijkstra from 12. */
    public static Rules forDecoderVersion(int decoderVersion) {
      return decoderVersion >= TxPartGrammar.RECORD_FIELDS_INSIDE_VERSION ? DIJKSTRA : CONWAY;
    }

    /**
     * The rules of the decoder at {@code decoderVersion} on a network of the Leios generation that
     * {@code rc2026w41} says: {@link #DIJKSTRA_W41} for a Dijkstra decoder on an rc-2026w41 (or
     * later) network, else {@link #forDecoderVersion(int)}. A Conway decoder has no Dijkstra keys
     * at any generation.
     */
    public static Rules forDecoderVersion(int decoderVersion, boolean rc2026w41) {
      Rules rules = forDecoderVersion(decoderVersion);
      return rc2026w41 && rules == DIJKSTRA ? DIJKSTRA_W41 : rules;
    }

    /**
     * The rules for an update read back from bean's own state, whose era is not known: the widest
     * key set and the widest ratio terms, so nothing a verdict accepted is refused. A reader of
     * stored data is not a verdict. Its key set is the w36 line's; an rc-2026w41 node reads at
     * {@link #STORED_W41}.
     */
    public static final Rules STORED = new Rules(48, false);

    /** Decoder version 9. */
    public static final Rules CONWAY = new Rules(33, false);

    /** Decoder version 12. */
    public static final Rules DIJKSTRA = new Rules(48, true);

    /** Decoder version 12 on an rc-2026w41 network: the Dijkstra key set and keys 49-56. */
    public static final Rules DIJKSTRA_W41 = new Rules(56, true);

    /** {@link #STORED} on an rc-2026w41 node: its ratio terms, the rc-2026w41 key set. */
    public static final Rules STORED_W41 = new Rules(56, false);
  }

  /** What a caller observes, and how it frames the two-field records of the update. */
  public interface Sink {

    /**
     * Keys 19 ({@code Prices}), 20, 21 and 47 ({@code ExUnits}): a record of two fields, {@code
     * first} then {@code second}, each of which reads exactly its item. The default frames the
     * record as {@code decodeRecordNamed} does, the fields inside a definite array of two or an
     * indefinite array; the grammar walk overrides it with the {@code RecD} framing and its edits.
     */
    default void record(CborReader r, long key, Runnable first, Runnable second) {
      long n = r.readArrayHeader();
      if (n >= 0 && n != 2) {
        throw new TxPartGrammar.Refused("record has " + n + " fields; expected 2 (matchSize)");
      }
      first.run();
      second.run();
      if (n < 0 && !r.tryReadBreak()) {
        throw new TxPartGrammar.Refused("Excess terms in array: record of 2 fields");
      }
    }

    /** An unsigned integer field, the raw 64 bits of the value (past 2^63 it is negative). */
    default void word(long key, long value) {}

    /** A bounded ratio field, reduced; the denominator is positive. */
    default void ratio(long key, BigInteger numerator, BigInteger denominator) {}

    /**
     * A {@code StrictMaybe} field (keys 38 and 53) that the update sets to {@code null}: {@code
     * decodeNullStrictMaybe} reads it as {@code SNothing} and the field setter wraps it in {@code
     * SJust} ({@code Core/PParams.hs:295-298, :376-377} at {@code a8202cd7f3}), so the update is
     * present and clears the parameter. It is not an absent key (HC3).
     */
    default void unset(long key) {}
  }

  /** The kinds of bounded ratio ({@code BaseTypes.hs:484-486, :504-510, :560-562}). */
  private enum Bounds {
    /** {@code NonNegativeInterval}: {@code [0, maxBound Word64]}. */
    NON_NEGATIVE,
    /** {@code UnitInterval}: {@code [0, 1]}. */
    UNIT,
    /** {@code PositiveInterval}: {@code [1 % 10^19, maxBound Word64]}. */
    POSITIVE
  }

  private static final BigInteger WORD64_MAX =
      BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  /**
   * {@code positiveIntervalEpsilon = 1 % 10 ^ maxDecimalsWord64}, 19 ({@code
   * BaseTypes.hs:209-210}).
   */
  private static final BigInteger POSITIVE_EPSILON_DENOMINATOR = BigInteger.TEN.pow(19);

  /**
   * Read one {@code protocol_param_update} at {@code r}'s cursor, leaving the cursor just past it.
   *
   * <p>The field types, by key ({@code Conway/PParams.hs}, {@code Dijkstra/PParams.hs:338-353} and
   * the {@code ppuTag} lines):
   *
   * <ul>
   *   <li>0, 17 {@code CoinPerByte}; 1, 5, 6, 16, 30, 31 {@code CompactForm Coin}: {@code Word64}
   *       ({@code Coin.hs:193-194, :220-222});
   *   <li>2, 3, 22, 34, 35, 45, 46, 48 {@code Word32}; 7, 28, 29, 32 {@code EpochInterval}; 40, 41,
   *       42 {@code Milliseconds32}: {@code Word32} ({@code Decoder.hs:1672}; {@code
   *       BaseTypes.hs:704-708});
   *   <li>4, 8, 23, 24, 27, 43 {@code Word16} ({@code Decoder.hs:1664});
   *   <li>36 {@code NonZero Word32} ({@code BaseTypes/NonZero.hs:102-103});
   *   <li>10, 11, 39, 44 {@code UnitInterval}; 9, 33 {@code NonNegativeInterval}; 37 {@code
   *       PositiveInterval}; 38 {@code StrictMaybe NonNegativeInterval}, {@code null} or a ratio
   *       ({@code Core/PParams.hs:376-377});
   *   <li>18 {@code CostModels}: {@code Map Word8 [Int64]}, no language twice ({@code
   *       decodeCostModelsLenient}, {@code Plutus/CostModels.hs:302-316}; the Plutus parameter
   *       count of a known language is a warning, not an error);
   *   <li>19 {@code Prices}: two {@code NonNegativeInterval}; 20, 21, 47 {@code OrdExUnits}: two
   *       {@code Word64}, each at most {@code maxBound Int64} ({@code ExUnits.hs:208-244});
   *   <li>25 {@code PoolVotingThresholds}: five {@code UnitInterval}; 26 {@code
   *       DRepVotingThresholds}: ten, in a {@code decodeRecordNamed} array of either length form at
   *       every version ({@code Conway/PParams.hs:367-375, :520-533});
   *   <li>rc-2026w41 ({@code 505fa722} {@code Dijkstra/PParams.hs:1008-1121}): 49 {@code
   *       SlotInterval}, a {@code Word32} (cardano-base {@code c1e1ed8d} {@code
   *       Cardano/Slotting/Slot.hs:56-57}); 50 {@code PositiveInterval}; 51, 52 {@code Word16}; 53
   *       {@code StrictMaybe Word32} under {@code decodeNullStrictMaybe}, {@code null} or the value
   *       ({@code :1072-1079}); 54 {@code UnitInterval}; 55 {@code Coin}, 56 {@code CoinPerByte}:
   *       {@code Word64} ({@code Coin.hs:108-112, :193-194, :220-222}).
   * </ul>
   *
   * @throws TxPartGrammar.Refused when the bytes are not an update the decoder at {@code rules}
   *     accepts
   */
  public static void read(CborReader r, Rules rules, Sink sink) {
    if (r.peekMajorType() != 5) {
      throw new TxPartGrammar.Refused("protocol_param_update is not a map");
    }
    long n = r.readMapHeader();
    BitSet seen = new BitSet(64);
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      long key = word(r, 64, "protocol_param_update key");
      if (key < 0 || key > rules.maxKey() || (key >= 12 && key <= 15)) {
        throw new TxPartGrammar.Refused(
            "protocol_param_update: unknown field key " + Long.toUnsignedString(key));
      }
      if (seen.get((int) key)) {
        throw new TxPartGrammar.Refused("protocol_param_update: duplicate field key " + key);
      }
      seen.set((int) key);
      field(r, rules, sink, (int) key);
    }
  }

  private static void field(CborReader r, Rules rules, Sink sink, int key) {
    switch (key) {
      case 0, 1, 5, 6, 16, 17, 30, 31 -> sink.word(key, word(r, 64, "coin"));
      case 2, 3, 7, 22, 28, 29, 32, 34, 35, 40, 41, 42, 45, 46, 48 ->
          sink.word(key, word(r, 32, "Word32"));
      case 4, 8, 23, 24, 27, 43 -> sink.word(key, word(r, 16, "Word16"));
      case 9, 33 -> ratio(r, rules, sink, key, Bounds.NON_NEGATIVE);
      case 10, 11, 39, 44 -> ratio(r, rules, sink, key, Bounds.UNIT);
      case 37 -> ratio(r, rules, sink, key, Bounds.POSITIVE);
      case 18 -> costModels(r);
      case 19 -> {
        requireArray(r, "Prices");
        sink.record(
            r,
            key,
            () -> ratio(r, rules, null, key, Bounds.NON_NEGATIVE),
            () -> ratio(r, rules, null, key, Bounds.NON_NEGATIVE));
      }
      case 20, 21, 47 -> {
        requireArray(r, "ExUnits");
        sink.record(r, key, () -> exUnit(r), () -> exUnit(r));
      }
      case 25 -> thresholds(r, rules, 5);
      case 26 -> thresholds(r, rules, 10);
      case 36 -> {
        long v = word(r, 32, "NonZero Word32");
        if (v == 0) {
          throw new TxPartGrammar.Refused("protocol_param_update: zero where NonZero is read");
        }
        sink.word(key, v);
      }
      case 38 -> {
        if (r.peekMajorType() == 7) {
          r.readNull();
          sink.unset(key);
        } else {
          ratio(r, rules, sink, key, Bounds.NON_NEGATIVE);
        }
      }
      // rc-2026w41 (505fa722 Dijkstra/PParams.hs:1008-1121); only rules with maxKey 56 reach here.
      case 49 -> sink.word(key, word(r, 32, "SlotInterval")); // perasMinCandidateBlockAge
      case 50 -> ratio(r, rules, sink, key, Bounds.POSITIVE); // perasHealingFactor
      case 51, 52 -> sink.word(key, word(r, 16, "Word16")); // perasCertBoost, …CommitteeSize
      case 53 -> { // perasBootstrapRound: decodeNullStrictMaybe decodeWord32 (:1072-1079)
        if (r.peekMajorType() == 7) {
          nullValue(r);
          sink.unset(key);
        } else {
          sink.word(key, word(r, 32, "Word32"));
        }
      }
      case 54 -> ratio(r, rules, sink, key, Bounds.UNIT); // perasQuorumThresholdSafetyMargin
      case 55, 56 -> sink.word(key, word(r, 64, "coin")); // Coin, CoinPerByte: decodeWord64
      default -> throw new AssertionError("checked key " + key);
    }
  }

  /**
   * {@code decodeNull} of {@code decodeNullStrictMaybe}: the null simple value and nothing else
   * ({@code Decoding/Decoder.hs:625-632} at {@code 505fa722}).
   */
  private static void nullValue(CborReader r) {
    if (r.copyBytes(r.position(), r.position() + 1)[0] != (byte) 0xF6) {
      throw new TxPartGrammar.Refused(
          "protocol_param_update: expected null or an unsigned integer");
    }
    r.readNull();
  }

  /** An unsigned integer below {@code 2^bits} ({@code decodeWord16/32/64}); the raw 64 bits. */
  private static long word(CborReader r, int bits, String what) {
    if (r.peekMajorType() != 0) {
      throw new TxPartGrammar.Refused(what + ": expected an unsigned integer");
    }
    long v = r.readUInt();
    if (bits < 64 && (v < 0 || v >= (1L << bits))) {
      throw new TxPartGrammar.Refused(what + ": out of range for Word" + bits);
    }
    return v;
  }

  /**
   * {@code decNat}: a {@code Word64} that is at most {@code maxBound Int64} ({@code
   * ExUnits.hs:219-226}).
   */
  private static void exUnit(CborReader r) {
    if (word(r, 64, "ExUnits term") < 0) {
      throw new TxPartGrammar.Refused("ExUnits term exceeds maxBound Int64");
    }
  }

  /** The record keys are arrays; {@link TxPartGrammar} would skip another item silently. */
  private static void requireArray(CborReader r, String what) {
    if (r.peekMajorType() != 4) {
      throw new TxPartGrammar.Refused(what + ": expected a record");
    }
  }

  /** {@code decodeRecordNamed … (const k)} of {@code k} unit intervals, either length form. */
  private static void thresholds(CborReader r, Rules rules, int k) {
    requireArray(r, "voting thresholds");
    long n = r.readArrayHeader();
    if (n >= 0 && n != k) {
      throw new TxPartGrammar.Refused("thresholds record has " + n + " fields; expected " + k);
    }
    for (int i = 0; i < k; i++) {
      ratio(r, rules, null, -1, Bounds.UNIT);
    }
    if (n < 0 && !r.tryReadBreak()) {
      throw new TxPartGrammar.Refused("Excess terms in array: thresholds record of " + k);
    }
  }

  /**
   * One term of a ratio: a {@code Word64} from decoder version 12; any integer below ({@code
   * decodeInteger}: major 0 and 1, and a bignum {@code 0xC2}/{@code 0xC3} over a definite byte
   * string; cborg's {@code tryConsumeInteger} knows the one-byte tag heads only and {@code
   * tryConsumeBytes} the definite string heads only, {@code Codec/CBOR/Read.hs:1757-1885} at cborg
   * 0.2.10.0).
   */
  private static final BigInteger TWO_POW_64 = BigInteger.ONE.shiftLeft(64);

  private static BigInteger ratioTerm(CborReader r, Rules rules) {
    if (rules.word64RatioTerms()) {
      long v = word(r, 64, "ratio term");
      return v >= 0 ? BigInteger.valueOf(v) : BigInteger.valueOf(v).add(TWO_POW_64);
    }
    int major = r.peekMajorType();
    if (major == 0 || major == 1) {
      return r.readBigInteger();
    }
    if (major == 6) {
      int head = r.copyBytes(r.position(), r.position() + 1)[0] & 0xFF;
      if (head == 0xC2 || head == 0xC3) {
        r.readTag();
        if (r.peekMajorType() == 2 && !r.atIndefiniteStringHead()) {
          MemorySegment bytes = r.readByteString();
          BigInteger magnitude = new BigInteger(1, bytes.toArray(ValueLayout.JAVA_BYTE));
          return head == 0xC2 ? magnitude : magnitude.negate().subtract(BigInteger.ONE);
        }
      }
    }
    throw new TxPartGrammar.Refused("ratio term: expected an integer");
  }

  /**
   * A bounded ratio: tag 30 over a list (either length form) of exactly two terms, a non-zero
   * denominator, the reduced terms within {@code Word64}, and the value within the bounds of the
   * type ({@code BaseTypes.hs:349-374, :407-428}).
   */
  private static void ratio(CborReader r, Rules rules, Sink sink, int key, Bounds bounds) {
    if (r.peekMajorType() != 6 || r.readTag() != 30) {
      throw new TxPartGrammar.Refused("bounded ratio: expected tag 30");
    }
    if (r.peekMajorType() != 4) {
      throw new TxPartGrammar.Refused("bounded ratio: expected a list");
    }
    long n = r.readArrayHeader();
    BigInteger[] t = new BigInteger[2];
    int count = 0;
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      BigInteger term = ratioTerm(r, rules);
      if (count < 2) {
        t[count] = term;
      }
      count++;
    }
    if (count != 2) {
      throw new TxPartGrammar.Refused("bounded ratio: " + count + " terms; expected 2");
    }
    if (t[1].signum() == 0) {
      throw new TxPartGrammar.Refused("bounded ratio: denominator cannot be zero");
    }
    BigInteger g = t[0].gcd(t[1]);
    BigInteger num = t[0].divide(g);
    BigInteger den = t[1].divide(g);
    if (den.signum() < 0) {
      num = num.negate();
      den = den.negate();
    }
    if (num.signum() < 0 || num.compareTo(WORD64_MAX) > 0 || den.compareTo(WORD64_MAX) > 0) {
      throw new TxPartGrammar.Refused("bounded ratio: outside Word64");
    }
    if (bounds == Bounds.UNIT && num.compareTo(den) > 0) {
      throw new TxPartGrammar.Refused("bounded ratio: above 1");
    }
    if (bounds == Bounds.POSITIVE
        && num.multiply(POSITIVE_EPSILON_DENOMINATOR).compareTo(den) < 0) {
      throw new TxPartGrammar.Refused("bounded ratio: below the positive lower bound");
    }
    if (sink != null) {
      sink.ratio(key, num, den);
    }
  }

  /** {@code Map Word8 [Int64]}, no language twice ({@code decodeCostModelsLenient}). */
  private static void costModels(CborReader r) {
    if (r.peekMajorType() != 5) {
      throw new TxPartGrammar.Refused("cost_models is not a map");
    }
    long n = r.readMapHeader();
    BitSet seen = new BitSet(256);
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      int language = (int) word(r, 8, "cost model language");
      if (seen.get(language)) {
        throw new TxPartGrammar.Refused("cost_models: duplicate language " + language);
      }
      seen.set(language);
      if (r.peekMajorType() != 4) {
        throw new TxPartGrammar.Refused("cost model is not a list");
      }
      long m = r.readArrayHeader();
      for (long j = 0; m < 0 ? !r.tryReadBreak() : j < m; j++) {
        int major = r.peekMajorType();
        if (major != 0 && major != 1) {
          throw new TxPartGrammar.Refused("cost model parameter is not an integer");
        }
        try {
          r.readInt();
        } catch (CborException outOfRange) {
          throw new TxPartGrammar.Refused("cost model parameter out of Int64 range");
        }
      }
    }
  }
}
