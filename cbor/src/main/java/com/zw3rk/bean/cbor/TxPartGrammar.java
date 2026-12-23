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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.LongAdder;

/**
 * Where a transaction part ({@code transaction_body}, {@code transaction_witness_set}, {@code
 * auxiliary_data}) ends, and which record headers in it are framed the way only upstream's {@code
 * RecD} decoders accept (WS75, D-ENV-RECD-QUIRK).
 *
 * <h2>The quirk (cardano-ledger {@code a8202cd7f3})</h2>
 *
 * <p>A decoder built with {@code RecD} reads the record header — and, for an indefinite header, the
 * break — <em>before</em> its fields: {@code decodeCount (RecD cn) n = decodeRecordNamed "RecD"
 * (const n) (pure (n, cn))} ({@code libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/
 * Coders.hs:482}); {@code decodeListLikeT} reads the header, runs the (field-less) inner decoder,
 * then checks {@code matchSize} or the break ({@code Decoding/Decoder.hs:690-698}); the fields are
 * decoded afterwards by {@code ApplyD}/{@code ApplyAnn} ({@code Coders.hs:495-502}). So a record of
 * {@code k} fields is accepted as {@code 8k f1 … fk} or as {@code 9f ff f1 … fk} — the fields
 * outside the array — and the ordinary {@code 9f f1 … fk ff} is refused ("Excess terms in array").
 * From decoder version 12 each of these decoders is {@code decodeRecordNamed … (const k)} with the
 * fields inside, so the ordinary indefinite form is accepted and the header-first one refused
 * ({@code ifDecoderVersionAtLeast (natVersion @12)} at every site below). The Leios pin {@code
 * d93c6546} has the same sites and the same gate.
 *
 * <p>The records a transaction can carry (the inventory, WS75 step 1):
 *
 * <ul>
 *   <li>an output value {@code [coin, multiasset]} — {@code decodeValuePair}, {@code
 *       eras/mary/impl/src/Cardano/Ledger/Mary/Value.hs:306-318}, reached for every output and the
 *       collateral return through {@code decodeMaryValue} ({@code :295-304}, {@code CompactValue}
 *       {@code :419-426});
 *   <li>{@code ex_units} {@code [mem, steps]} — {@code libs/cardano-ledger-core/src/Cardano/Ledger/
 *       Plutus/ExUnits.hs:208-230}, in every redeemer ({@code Alonzo/TxWits.hs:574-600}) and in a
 *       protocol-parameter update (keys 20, 21, {@code Alonzo/PParams.hs:674-690});
 *   <li>{@code ex_unit_prices} — {@code ExUnits.hs:235-244}, parameter-update key 19 ({@code
 *       Alonzo/PParams.hs:665-672});
 *   <li>{@code anchor} {@code [url, hash]} — {@code libs/cardano-ledger-core/src/Cardano/Ledger/
 *       BaseTypes.hs:1003-1011}, in certificates 15, 16 and 18 ({@code Conway/TxCert.hs:747-763}),
 *       in a voting procedure, a proposal procedure and a constitution;
 *   <li>{@code gov_action_id} {@code [tx_id, index]} — {@code Conway/Governance/Procedures.hs:
 *       181-189}, the key of a voting-procedures entry and every previous-action reference;
 *   <li>{@code voting_procedure} {@code [vote, anchor / null]} — {@code Procedures.hs:487-497};
 *   <li>{@code proposal_procedure} {@code [deposit, reward_account, gov_action, anchor]} — {@code
 *       Procedures.hs:559-571};
 *   <li>{@code constitution} {@code [anchor, script_hash / null]} — {@code Procedures.hs:
 *       1036-1046};
 *   <li>{@code update} {@code [proposed_updates, epoch]} (Shelley to Babbage, body key 6) — {@code
 *       eras/shelley/impl/src/Cardano/Ledger/Shelley/PParams.hs:263-267}, never version-gated
 *       (Conway has no key 6);
 *   <li>the list form of {@code auxiliary_data} {@code [metadata, scripts]} — {@code
 *       Alonzo/TxAuxData.hs:245-252} ({@code decodeAllegra}; {@code decodeDijkstra} {@code
 *       :253-257} from 12) and {@code Allegra/TxAuxData.hs:205-210}.
 * </ul>
 *
 * <p>Every other record and record-sum on these paths ({@code decodeRecordNamed}, {@code
 * decodeRecordSum}, {@code Summands}) reads its fields inside the array at every version, so for
 * them the CBOR item and the decoder agree and this walker skips them as items.
 *
 * <h2>What this class does</h2>
 *
 * <p>{@link #read} walks one part at a decoder version exactly far enough to find those records: it
 * refuses a header upstream's decoder at that version refuses (a definite header must equal {@code
 * k}; before 12 an indefinite header must be followed by the break at once, from 12 it must not
 * be), and it leaves the reader just past the part — the bytes upstream consumes, which a
 * structural {@link CborReader#skipValue} gets wrong as soon as a header-first record is present.
 * Block bodies are split and their {@code block_body_hash} and every transaction id computed over
 * these extents ({@code withSlice}, {@code Alonzo/BlockBody/Internal.hs:220-257}).
 *
 * <p>{@link #normalize} gives bean's structural decoders bytes they can read: every indefinite
 * record header in a part, either form, becomes the definite two-byte header {@code 98 0k}, the
 * fields inside it. The rewrite keeps the length of every item, and the offset of every item that
 * is not inside a rewritten record — so sizes measured on the normalized bytes (fee size, an
 * output's {@code serializedSize}) are the verbatim ones, and a slice located in the normalized
 * bytes can be cut from the verbatim bytes. Hashes (transaction id, {@code auxiliary_data_hash},
 * {@code script_data_hash}, {@code block_body_hash}) stay over the verbatim bytes.
 *
 * <h2>Chunked strings</h2>
 *
 * <p>Below decoder version 12 an indefinite-length byte or text string is refused wherever the
 * ledger reads a typed value (a hash, address, reward account, asset name, key, signature, DNS
 * name, URL, the {@code #6.24} wrapper string), because {@code decodeBytes} / {@code
 * decodeByteArray} / {@code decodeString} are definite-only there ({@code
 * Decoding/Decoder.hs:358-363, :1379-1384, :1555-1560} at {@code a8202cd7f3}). The decoder version
 * is the era's {@code eraProtVerLow} (9 for Conway), so the rule holds at protocol 9, 10 and 11
 * alike. Two kinds of position are exempt and walked leniently as to strings: Plutus {@code Data}
 * (witness-set key 4, a redeemer's data, the content of an inline datum), which takes the chunked
 * form by plutus-core's own rules, and metadata (the Shelley map form, element 0 of the list form,
 * key 0 of the tag-259 map). {@link #normalize} never refuses. From rc-2026w51 (cardano-ledger
 * #6326) the same refusal holds at decoder version 12, with the same two exemptions; {@link
 * #useDefiniteStringsAtEveryVersion} arms it ({@link #refusesChunkedStrings}).
 *
 * <h2>Plutus Data</h2>
 *
 * <p>At every decoder version, every element of witness-set key 4, every redeemer's data and the
 * content of every inline datum must be one {@code Data} value as plutus-core's {@code decodeData}
 * reads it ({@link PlutusDataGrammar}: no version gate, {@code fromPlainDecoder} drops the decoder
 * version, {@code Plutus/Data.hs:99-103}), and an inline datum must be {@code #6.24} over a byte
 * string holding exactly one such value ({@code Plutus/Data.hs:220-239}). The gate sits in the
 * walk, so a wire transaction, a fetched or followed block, stored history and the forge all agree:
 * a block holding such a part is refused as a block, as {@code decodeShelleyBlock} refuses it.
 *
 * <h2>Reference scripts</h2>
 *
 * <p>The {@code script_ref} of every post-Alonzo output (key 3, in an output list, a collateral
 * return and a Dijkstra sub-transaction) is {@code #6.24} over a byte string whose content is one
 * {@code [type, script]} record, read at the part's decoder version and with no byte after it
 * ({@link TxAuxDataGrammar#scriptRefPayload}; {@code decodeCIC "Script"}, {@code Babbage/TxOut.hs:
 * 769-776} at {@code a8202cd7f3}). A key or script hash must be 28 bytes, a time-lock slot an
 * unsigned integer, a chunked string is refused below version 12, and native tag 6 and Plutus type
 * 4 exist from 12. A block holding a malformed reference script is refused as a block.
 *
 * <h2>Auxiliary-data native scripts</h2>
 *
 * <p>The native scripts of an {@code auxiliary_data} item (the second field of the list form, key 1
 * of the tag-259 map; in a block's auxiliary-data set and in a Dijkstra sub-transaction) are read
 * as the era's native script record-sum, at the part's decoder version ({@link
 * TxAuxDataGrammar#nativeScripts}; {@code Alonzo/TxAuxData.hs:245-252, :292-295}, {@code
 * Allegra/Scripts.hs:235-245} at {@code a8202cd7f3}). A block holding a malformed one is refused as
 * a block. Metadata and the Plutus script lists of the tag-259 map are not typed by the walk.
 *
 * <h2>Protocol parameter updates</h2>
 *
 * <p>The {@code update} of a parameter-change action (a proposal, body key 20) is typed as {@code
 * DecCBOR (PParamsUpdate era)} types it while the body is decoded ({@link PParamUpdateGrammar}): a
 * map, every key known to the era (Conway {@code 0-11, 16-33} below decoder version 12, Dijkstra
 * {@code 0-11, 16-48} from 12), no key twice, every value in its type, ratio terms any integer
 * below 12 and a {@code Word64} from 12. The gate sits in the walk, so a wire transaction, a
 * fetched or followed block, stored history and the forge agree: a block holding a malformed update
 * is refused as a block, as {@code decodeShelleyBlock} refuses it. The pre-Conway {@code update}
 * (body key 6) is not typed by this rule.
 */
public final class TxPartGrammar {

  private TxPartGrammar() {}

  /** The three parts of a transaction. */
  public enum Part {
    /** {@code transaction_body} (and a Dijkstra {@code sub_transaction_body}). */
    BODY,
    /** {@code transaction_witness_set}. */
    WITNESS_SET,
    /** {@code auxiliary_data}. */
    AUXILIARY_DATA
  }

  /**
   * The decoder version from which the records above read their fields inside the array: Dijkstra's
   * {@code eraProtVerLow} ({@code Internal/Definition/Era.hs:140}).
   */
  public static final int RECORD_FIELDS_INSIDE_VERSION = 12;

  /**
   * Whether the typed string positions refuse the chunked form at decoder version 12 too. Off by
   * default: rc-2026w42/w49 (and rc-2026w50, which reverts the change for Musashi) read typed byte
   * and text strings definite or chunked from 12 ({@code decodeBytesDefOrIndef} behind {@code
   * ifDecoderVersionAtLeast (natVersion @12)}). cardano-ledger #6326 ({@code 14ff54ef5}, in the
   * rc-2026w51 pin {@code 8261c3ff4}, {@code Decoding/Decoder.hs:358-359, :1383-1384, :1555-1556})
   * makes {@code decodeBytes}, {@code decodeByteArray} and {@code decodeString} definite-only at
   * every version. {@code LeiosPrototype.arm} sets it for {@code W51} and later, once per process,
   * like the wider update-key switch of {@link PParamUpdateGrammar}. Plutus {@code Data} and
   * metadata stay chunk-tolerant: they are not read by those decoders ({@code Metadata.hs:166-185}
   * at {@code 8261c3ff4}; plutus-core's own {@code Data} decoder).
   */
  private static volatile boolean definiteStringsAtEveryVersion;

  /**
   * Arm (or disarm) the #6326 rule: typed string positions refuse the chunked form at every decoder
   * version, not only below 12. Called by {@code LeiosPrototype.arm}; tests reset it.
   */
  public static void useDefiniteStringsAtEveryVersion(boolean definiteOnly) {
    definiteStringsAtEveryVersion = definiteOnly;
  }

  /** Whether the #6326 rule is armed in this process. */
  public static boolean definiteStringsAtEveryVersion() {
    return definiteStringsAtEveryVersion;
  }

  /**
   * {@code maxBound :: Word16}: the most transactions a Dijkstra block body or EB may carry
   * (cardano-ledger #6365; {@code TxIx} is a {@code Word16}). Lives here, with the other
   * generation-armed decoder switches, because {@code network-protocols} (the {@code
   * DijkstraEbReferences} decoder) sits below the module that owns the generation enum.
   */
  public static final int MAX_TXS_PER_BLOCK = 65_535;

  /**
   * The #6365 rule: the Dijkstra block-body / EB-references decoders refuse more than {@link
   * #MAX_TXS_PER_BLOCK} transactions. {@code LeiosPrototype.arm} sets it from {@code W51A} on, once
   * per process, like {@link #useDefiniteStringsAtEveryVersion}; below W51A the rc-2026w51 pin
   * decodes any count the surrounding size limits admit.
   */
  private static volatile boolean word16TxCapArmed;

  /**
   * Arm (or disarm) the #6365 Word16 transaction-count cap. Called by {@code LeiosPrototype.arm}.
   */
  public static void useWord16TxCap(boolean armed) {
    word16TxCapArmed = armed;
  }

  /** Whether the #6365 cap is armed in this process. */
  public static boolean word16TxCapArmed() {
    return word16TxCapArmed;
  }

  /**
   * Whether a typed byte or text string read at {@code decoderVersion} must be definite-length:
   * always below 12, and from 12 when {@link #useDefiniteStringsAtEveryVersion} armed #6326. A
   * negative version (the {@link #normalize} walk) never refuses.
   */
  public static boolean refusesChunkedStrings(int decoderVersion) {
    return decoderVersion >= 0
        && (decoderVersion < RECORD_FIELDS_INSIDE_VERSION || definiteStringsAtEveryVersion);
  }

  /** Walk mode for {@link #normalize}: either indefinite form is accepted, nothing is refused. */
  private static final int ANY_VERSION = -1;

  /**
   * Per-thread memo of the last part per slot whose walk found nothing to rewrite (T95): the raw
   * {@code indexOf(0x9f)} trigger fires on any {@code 0x9f} byte — including ones inside hashes,
   * addresses, and signatures — and each such part would otherwise pay a full structural walk on
   * every pass. Slots are {@link Part#ordinal()} plus one trailing slot for {@link
   * #normalizeOutput}; only a part returned unchanged (never a rewrite) is memoized, so a rewritten
   * array is never shared across callers.
   */
  private static final ThreadLocal<byte[][]> LAST_UNCHANGED =
      ThreadLocal.withInitial(() -> new byte[Part.values().length + 1][]);

  /** A definite array header with a one-byte length argument: {@code 0x98 k}. */
  private static final byte ARRAY_UINT8_LENGTH = (byte) 0x98;

  private static final int SET_TAG = 258;

  /**
   * The decoder version from which a certificate list and the witness set's Plutus data may carry
   * {@link #SET_TAG} (HC50): Conway's {@code eraProtVerLow}. From it the certificates are an {@code
   * OSet}, read by {@code decodeOSet} = {@code allowTag setTag} first (cardano-ledger {@code
   * a8202cd7f3} {@code Data/OSet/Strict.hs:109-116}, {@code Decoding/Decoder.hs:1073-1075}), and
   * the Plutus data {@code allowTag setTag} ({@code Alonzo/TxWits.hs:337-350}). Below it both are
   * read by {@code decodeListLenOrIndef}, which fails on a tag: certificates are a {@code
   * StrictSeq} ({@code Babbage/TxBody.hs:133}, {@code decodeStrictSeq}, {@code
   * Decoder.hs:1146-1147}), the data {@code decodeList}. {@code cardano-ledger-conway-1.22.1.0} has
   * the same rules.
   */
  private static final int SET_TAG_VERSION = 9;

  /** The certificate tag of the Leios prototype's {@code bls_key_registration_cert}. */
  private static final long BLS_KEY_REGISTRATION_TAG = 19;

  /**
   * AD169/AD170/AD171/AD172 gate. Upstream refuses a repeated witness-set / transaction-body key, a
   * foreign auxiliary_data tag and an unknown tag-259 auxiliary_data key; the walk used to skip
   * them (every production path is masked by a later typed decode). Making the walk itself refuse
   * is a new rejection of block-carried data without a history scan, so it is DEFAULT-OFF: with
   * {@code -Dcardano.bean.txpart.strictkeys.enforce=true} the walk throws {@link Refused};
   * otherwise it only counts the disagreement in the matching {@link LongAdder} and admits.
   */
  public static final class StrictKeys {
    /** AD169: a repeated witness_set key. */
    public static final LongAdder DUPLICATE_WITNESS_KEY = new LongAdder();

    /** AD170: an auxiliary_data tag other than 259. */
    public static final LongAdder FOREIGN_AUX_TAG = new LongAdder();

    /** AD171: an unknown tag-259 auxiliary_data field key. */
    public static final LongAdder UNKNOWN_AUX_KEY = new LongAdder();

    /** AD172: a repeated transaction_body key. */
    public static final LongAdder DUPLICATE_BODY_KEY = new LongAdder();

    private StrictKeys() {}

    /** Whether the walk refuses (rather than only counts) these disagreements. */
    public static boolean enforce() {
      return Boolean.getBoolean("cardano.bean.txpart.strictkeys.enforce");
    }

    static void disagree(LongAdder counter, String message) {
      counter.increment();
      if (enforce()) {
        throw new Refused(message);
      }
    }
  }

  /** A record header upstream's decoder at the walked version refuses. */
  public static final class Refused extends CborException {
    private static final long serialVersionUID = 1L;

    Refused(String message) {
      super(message);
    }
  }

  /**
   * Read one {@code part} at {@code r}'s cursor as upstream's decoder at {@code decoderVersion}
   * frames it, leaving the cursor just past the part. Throws {@link Refused} for a record header
   * that decoder refuses, and a plain {@link CborException} for bytes that are not CBOR or end
   * early, and also for an indefinite-length byte or text string at a typed position below decoder
   * version 12 (well-formed CBOR that the decoder at that version refuses; {@link Refused} is not
   * used for it).
   */
  public static void read(CborReader r, Part part, int decoderVersion) {
    if (decoderVersion < 0) {
      throw new IllegalArgumentException("decoder version " + decoderVersion);
    }
    new Walk(r, decoderVersion, null).part(part);
  }

  /** {@link #read}, returning the verbatim bytes of the part. */
  public static byte[] readPart(CborReader r, Part part, int decoderVersion) {
    long start = r.position();
    read(r, part, decoderVersion);
    return r.copyBytes(start, r.position());
  }

  /** {@link #read} over all of {@code bytes}; refuses anything after the part. */
  public static void check(byte[] bytes, Part part, int decoderVersion) {
    CborReader r = reader(bytes);
    read(r, part, decoderVersion);
    if (r.hasRemaining()) {
      throw new CborException("trailing bytes after the " + name(part));
    }
  }

  /**
   * The verbatim elements of an array of {@code part}s (a block's {@code transaction_bodies} or
   * {@code transaction_witness_sets} segment), each one ending where upstream's decoder at {@code
   * decoderVersion} ends it.
   */
  public static List<byte[]> items(byte[] arraySegment, Part part, int decoderVersion) {
    CborReader r = reader(arraySegment);
    long n = r.readArrayHeader();
    List<byte[]> items = new ArrayList<>(n > 0 ? (int) Math.min(n, 1024) : 16);
    // One walk for every element (read() built one per element). Created on first use so an
    // empty segment returns without reaching read()'s decoder-version gate, exactly as before.
    Walk w = null;
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      long start = r.position();
      if (w == null) {
        w = walk(r, decoderVersion);
      }
      w.part(part);
      items.add(Arrays.copyOfRange(arraySegment, (int) start, (int) r.position()));
    }
    return items;
  }

  /**
   * {@link #read}'s walk for a loop: validates the decoder version exactly as {@link #read} does,
   * so a reused walk refuses the same versions a per-element {@code read} refused.
   */
  private static Walk walk(CborReader r, int decoderVersion) {
    if (decoderVersion < 0) {
      throw new IllegalArgumentException("decoder version " + decoderVersion);
    }
    return new Walk(r, decoderVersion, null);
  }

  /**
   * The decoder version from which a map decoded by {@code decodeIntMap} may not repeat a key:
   * Conway's {@code eraProtVerLow} ({@code Internal/Definition/Era.hs:132}; the gate is {@code
   * ifDecoderVersionAtLeast (natVersion @9)}, {@code Decoding/Decoder.hs:852-859} at {@code
   * a8202cd7f3}).
   */
  private static final int DISTINCT_MAP_KEYS_VERSION = 9;

  /**
   * The verbatim values of a block's {@code auxiliary_data_set} segment ({@code {index =>
   * auxiliary_data}}), keyed by transaction index in segment order, each one ending where
   * upstream's decoder at {@code decoderVersion} ends it. A key must be an unsigned integer that
   * fits an {@code int}.
   *
   * <p>From decoder version 9 an index may appear once. The body decoder reads the segment as an
   * {@code IntMap} before it looks at any index ({@code auxDataMap <- decCBOR}, {@code
   * Alonzo/BlockBody/Internal.hs:226-228} at {@code a8202cd7f3}; {@code DecCBOR (IntMap v)} is
   * {@code decodeIntMap}, {@code Decoding/DecCBOR.hs:477-478}), and {@code decodeIntMap} fails when
   * the map it built is smaller than the number of pairs it read ({@code
   * Decoding/Decoder.hs:848-868}, the failure at {@code :1046-1051}). Below version 9 it is {@code
   * IntMap.fromList} ({@code :860}): the last pair of an index wins. Neither asks for sorted keys.
   * The tag the relays run, {@code cardano-ledger-conway-1.22.1.0}, has the same rule ({@code
   * Decoding/Decoder.hs:823-843, :1021-1026}).
   *
   * <p>The gate is on the version the caller passes. bean reads every Shelley-family body at its
   * era version ({@link #decoderVersionOfBlockArm}), so a Shelley-to-Babbage body is held to the
   * pre-Conway rule here, where upstream reads it at 2 to 8 and keeps the last pair.
   */
  public static Map<Integer, byte[]> auxiliaryDataSet(byte[] segment, int decoderVersion) {
    CborReader r = reader(segment);
    long n = r.readMapHeader();
    Map<Integer, byte[]> out = new LinkedHashMap<>();
    Walk w = null;
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      if (r.peekMajorType() != 0) {
        throw new CborException("auxiliary_data_set key must be an unsigned integer");
      }
      long key = r.readUInt();
      if (key < 0 || key > Integer.MAX_VALUE) {
        throw new CborException("auxiliary_data_set key " + Long.toUnsignedString(key));
      }
      long start = r.position();
      if (w == null) {
        w = walk(r, decoderVersion);
      }
      w.part(Part.AUXILIARY_DATA);
      byte[] earlier =
          out.put((int) key, Arrays.copyOfRange(segment, (int) start, (int) r.position()));
      if (earlier != null && decoderVersion >= DISTINCT_MAP_KEYS_VERSION) {
        throw new CborException(
            "auxiliary_data_set repeats transaction index "
                + key
                + ": from decoder version 9 a repeated key fails the decode (decodeIntMap)");
      }
    }
    return out;
  }

  /**
   * Skip one segregated block-body segment at {@code r}'s cursor: segment {@code index} 0 holds
   * transaction bodies, 1 witness sets, 2 the auxiliary-data set; any other segment holds no
   * transaction part and is skipped as one item. A segment of the wrong container type is skipped
   * as one item too: splitting is not judging, and the segment's decoder refuses it.
   */
  public static void skipBodySegment(CborReader r, int index, int decoderVersion) {
    int expected = index == 2 ? 5 : 4;
    if (index > 2 || r.peekMajorType() != expected) {
      r.skipValue();
      return;
    }
    switch (index) {
      case 0 -> skipArrayOf(r, Part.BODY, decoderVersion);
      case 1 -> skipArrayOf(r, Part.WITNESS_SET, decoderVersion);
      default -> {
        long n = r.readMapHeader();
        for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
          r.skipValue();
          read(r, Part.AUXILIARY_DATA, decoderVersion);
        }
      }
    }
  }

  /** The {@code cardanoBlock} union arm of the first Shelley-family era (0 EBB, 1 Byron). */
  private static final long SHELLEY_BLOCK_ARM = 2;

  /**
   * The decoder version a block of {@code cardanoBlock} arm {@code blockArm} is decoded at, as far
   * as this grammar is concerned: each Shelley-family era at its own {@code eraProtVerLow} (2
   * Shelley, 3 Allegra, 4 Mary, 5 Alonzo, 7 Babbage, 9 Conway), Dijkstra (arm 8) and later at 12.
   */
  public static int decoderVersionOfBlockArm(long blockArm) {
    // Narrowing a wire uint64 arm to int aliases arms >= 2^32 with low 32 bits in 2..7 to
    // Shelley-family versions (and negative longs to small positive ones); arms >= 8 are
    // Dijkstra-family, decoded at version 12.
    if (Long.compareUnsigned(blockArm, 8L) >= 0) {
      return TxEnvelope.DIJKSTRA_DECODER_VERSION;
    }
    return switch ((int) blockArm) {
      case 2 -> 2; // Shelley
      case 3 -> 3; // Allegra
      case 4 -> 4; // Mary
      case 5 -> 5; // Alonzo
      case 6 -> 7; // Babbage
      case 7 -> TxEnvelope.CONWAY_DECODER_VERSION; // Conway (9)
      default -> 2;
    };
  }

  /**
   * Skip one era-tagged block {@code [blockArm, block]} at {@code r}'s cursor, ending where the
   * node's decoder for that era ends it: a Shelley-family block's transaction parts may hold
   * header-first records, so neither the block nor the next one in a chunk sits at a structural
   * item boundary. A Byron block (arm 0 or 1) has none and is skipped as an item; so is a CIP-176
   * non-segregated Dijkstra body (one element), a single Dijkstra item.
   */
  public static void skipEraBlock(CborReader r) {
    long pair = r.readArrayHeader();
    if (pair != 2 || r.peekMajorType() != 0) {
      // Not a definite [blockArm, block] pair: skip it as items; the caller judges the shape.
      for (long i = 0; pair < 0 ? !r.tryReadBreak() : i < pair; i++) {
        r.skipValue();
      }
      return;
    }
    long arm = r.readUInt();
    if (arm < SHELLEY_BLOCK_ARM || r.peekMajorType() != 4) {
      r.skipValue();
      return;
    }
    int version = decoderVersionOfBlockArm(arm);
    long elements = r.readArrayHeader();
    boolean segregated = elements != 2;
    for (long i = 0; elements < 0 ? !r.tryReadBreak() : i < elements; i++) {
      if (i == 0 || !segregated) {
        r.skipValue(); // the header, or a non-segregated block_body
      } else {
        skipBodySegment(r, (int) Math.min(i - 1, 3), version);
      }
    }
  }

  private static void skipArrayOf(CborReader r, Part part, int decoderVersion) {
    long n = r.readArrayHeader();
    Walk w = null;
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      if (w == null) {
        w = walk(r, decoderVersion);
      }
      w.part(part);
    }
  }

  /**
   * {@code part} with every indefinite record header — the header-first form {@code 9f ff f1 … fk}
   * and the ordinary {@code 9f f1 … fk ff} — rewritten to {@code 98 0k f1 … fk}, so a structural
   * decoder reads the record the way upstream's did. Returns {@code part} itself when there is
   * nothing to rewrite, or when the bytes are not a well-framed part (the caller's decoder then
   * judges them as before). Item lengths are kept (see the class doc). Version-neutral: callers
   * normalize parts a {@link #read} at the right version has already admitted.
   */
  public static byte[] normalize(byte[] part, Part kind) {
    if (part == null || indexOf(part, (byte) 0x9f) < 0) {
      return part; // no indefinite array at all — the common case, no walk
    }
    byte[][] lastUnchanged = LAST_UNCHANGED.get();
    int slot = kind.ordinal();
    if (lastUnchanged[slot] == part) {
      return part; // walked before with nothing to rewrite
    }
    Edits edits = new Edits();
    try {
      CborReader r = reader(part);
      new Walk(r, ANY_VERSION, edits).part(kind);
    } catch (RuntimeException notAPart) {
      return part;
    }
    if (edits.isEmpty()) {
      lastUnchanged[slot] = part;
      return part;
    }
    return edits.apply(part);
  }

  /**
   * {@link #normalize} for one transaction output ({@code transaction_output}, either form): the
   * value record inside it.
   */
  public static byte[] normalizeOutput(byte[] output) {
    if (output == null || indexOf(output, (byte) 0x9f) < 0) {
      return output;
    }
    byte[][] lastUnchanged = LAST_UNCHANGED.get();
    int slot = Part.values().length;
    if (lastUnchanged[slot] == output) {
      return output; // walked before with nothing to rewrite
    }
    Edits edits = new Edits();
    try {
      new Walk(reader(output), ANY_VERSION, edits).txOut();
    } catch (RuntimeException notAnOutput) {
      return output;
    }
    if (edits.isEmpty()) {
      lastUnchanged[slot] = output;
      return output;
    }
    return edits.apply(output);
  }

  private static CborReader reader(byte[] bytes) {
    return new CborReader(MemorySegment.ofArray(bytes));
  }

  private static int indexOf(byte[] bytes, byte b) {
    for (int i = 0; i < bytes.length; i++) {
      if (bytes[i] == b) {
        return i;
      }
    }
    return -1;
  }

  private static String name(Part part) {
    return switch (part) {
      case BODY -> "transaction_body";
      case WITNESS_SET -> "transaction_witness_set";
      case AUXILIARY_DATA -> "auxiliary_data";
    };
  }

  /** The record-header rewrites {@link #normalize} found, applied in one forward copy. */
  private static final class Edits {
    private static final int HEADER_FIRST = 0; // 9f ff  -> 98 k   (2 bytes for 2)
    private static final int OPEN = 1; // 9f        -> 98 k   (2 bytes for 1)
    private static final int CLOSE = 2; // ff       -> nothing (0 bytes for 1)

    private long[] events = new long[8];
    private int size;

    boolean isEmpty() {
      return size == 0;
    }

    void add(long position, int kind, int fields) {
      if (size == events.length) {
        events = Arrays.copyOf(events, size * 2);
      }
      // position in the high bits keeps a plain sort in byte order; fields < 256, kind < 4
      events[size++] = (position << 10) | ((long) kind << 8) | fields;
    }

    byte[] apply(byte[] src) {
      long[] sorted = Arrays.copyOf(events, size);
      Arrays.sort(sorted);
      byte[] out = new byte[src.length];
      int in = 0;
      int o = 0;
      for (long e : sorted) {
        int at = (int) (e >>> 10);
        int kind = (int) ((e >>> 8) & 0x3);
        int fields = (int) (e & 0xFF);
        System.arraycopy(src, in, out, o, at - in);
        o += at - in;
        in = at;
        switch (kind) {
          case HEADER_FIRST -> {
            out[o++] = ARRAY_UINT8_LENGTH;
            out[o++] = (byte) fields;
            in += 2;
          }
          case OPEN -> {
            out[o++] = ARRAY_UINT8_LENGTH;
            out[o++] = (byte) fields;
            in += 1;
          }
          default -> in += 1; // CLOSE
        }
      }
      System.arraycopy(src, in, out, o, src.length - in);
      return out;
    }
  }

  /**
   * Check the content of a {@code script_ref} (the bytes inside its {@code #6.24} wrapper) as the
   * walk does, at {@code decoderVersion}: one {@code [type, script]} record, nothing after it.
   * Throws {@link CborException} when {@code decodeCIC "Script"} would fail (see {@link
   * TxAuxDataGrammar#scriptRefPayload}).
   */
  public static void checkScriptRefContent(byte[] content, int decoderVersion) {
    TxAuxDataGrammar.scriptRefPayload(content, decoderVersion);
  }

  /**
   * Check one native script (all of {@code script}, nothing after it) as the ledger decoder at
   * {@code decoderVersion} reads it: the record-sum of {@link TxAuxDataGrammar#nativeScript}, the
   * grammar the walk applies to the scripts of auxiliary data and of a {@code script_ref}. For a
   * caller that holds a witness-set native script its typed decoder cannot read (a Dijkstra guard
   * arm). Throws {@link CborException} when the decoder would fail.
   */
  public static void checkNativeScript(byte[] script, int decoderVersion) {
    TxAuxDataGrammar.nativeScript(script, decoderVersion);
  }

  /**
   * One walk over one part.
   *
   * <p>No input can overflow the stack (WS77). No method of the walk reaches itself: the one edge
   * back up the grammar, a sub-transaction's body, goes to the sub-level {@link #body(boolean)},
   * which never reads sub-transactions, because upstream reads them only in a top-level body. So
   * the walk's stack depth is a constant of the grammar, the same for every input. Everything below
   * the records the walk looks for is skipped by {@link CborReader#skipValue}, which is iterative
   * and keeps its work stack on the heap (CBOR-DEPTH).
   */
  private static final class Walk {
    private final CborReader r;
    private final int version;
    private final Edits edits; // null: validate only

    Walk(CborReader r, int version, Edits edits) {
      this.r = r;
      this.version = version;
      this.edits = edits;
    }

    void part(Part part) {
      switch (part) {
        case BODY -> body(true);
        case WITNESS_SET -> witnessSet();
        case AUXILIARY_DATA -> auxiliaryData();
      }
    }

    private boolean any() {
      return version == ANY_VERSION;
    }

    // ---- transaction_body -----------------------------------------------------------------

    /**
     * The body map: outputs (1), certificates (4), update (6, before 12), collateral return (16),
     * voting procedures (19), proposal procedures (20) and Dijkstra sub-transactions (23, from 12,
     * top level only).
     *
     * <p>{@code topLevel} is upstream's transaction level. Only a top-level body has
     * sub-transactions: {@code 23 | STopTx <- sTxLevel} (cardano-ledger {@code d93c6546} {@code
     * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/TxBody.hs:438-440}; {@code a8202cd7f3} {@code
     * :430-432}). In a {@code sub_transaction_body} key 23 falls to {@code _ -> Nothing} ({@code
     * d93c6546} {@code :471}), which {@code decodeSparseKeyed} refuses: "Unknown field key" ({@code
     * Decoding/Decoder.hs:1272-1273}). So sub-transactions never nest, and the walk never recurses
     * (WS77, WS75-REVIEW F1).
     */
    private void body(boolean topLevel) {
      if (r.peekMajorType() != 5) {
        typed();
        return;
      }
      long n = r.readMapHeader();
      long seenKeys = 0; // AD172: keys 0..63 seen so far (every body key is below 64)
      for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
        long key = key();
        if (!any() && key >= 0 && key < 64) {
          if ((seenKeys & (1L << key)) != 0) {
            StrictKeys.disagree(
                StrictKeys.DUPLICATE_BODY_KEY, "duplicate transaction_body map key " + key);
          }
          seenKeys |= 1L << key;
        }
        if (key == 1) {
          sequence(false, this::txOut); // a StrictSeq in every era: no tag (HC50)
        } else if (key == 16) {
          txOut();
        } else if (key == 4) {
          sequence(version >= SET_TAG_VERSION, this::certificate);
        } else if (key == 6 && (any() || version < RECORD_FIELDS_INSIDE_VERSION)) {
          update();
        } else if (key == 19) {
          votingProcedures();
        } else if (key == 20) {
          sequence(true, this::proposalProcedure);
        } else if (key == 23 && (any() || version >= RECORD_FIELDS_INSIDE_VERSION)) {
          subTransactions(topLevel);
        } else if (key == 24
            && !any()
            && version >= RECORD_FIELDS_INSIDE_VERSION
            && definiteStringsAtEveryVersion) {
          requiredTopLevelGuards();
        } else {
          typed();
        }
      }
    }

    /**
     * {@code required_top_level_guards = {+ credential => plutus_data / nil}} (body key 24, top and
     * sub level), walked only once #6326 is armed: the credential is a typed string position, the
     * datum is Plutus {@code Data} — {@code decodeNonEmptyMapNoDuplicatesAnn decCBOR
     * (decodeNullStrictMaybe decCBOR)} ({@code Dijkstra/TxBody.hs:476-479} at {@code 8261c3ff4})
     * with {@code Data}'s {@code decCBOR = fromPlainDecoder Cborg.decode} ({@code
     * Plutus/Data.hs:102}), plutus-core's chunk-tolerant reader. Without #6326 the whole value is
     * one typed item, which is chunk-tolerant at 12 anyway, so earlier generations are unchanged.
     * Anything but a map stays a typed item (the field decoder refuses it).
     */
    private void requiredTopLevelGuards() {
      if (r.peekMajorType() != 5) {
        typed();
        return;
      }
      long n = r.readMapHeader();
      for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
        typed();
        nullable(this::plutusData);
      }
    }

    /**
     * A list, definite or indefinite, each element read by {@code element}; tag 258 before it only
     * where {@code setTagAllowed} (HC50). A list upstream reads with {@code decodeListLenOrIndef}
     * alone ({@code decodeStrictSeq}, {@code decodeList}) fails on any tag, so {@link #read}
     * refuses the set tag there; {@link #normalize} refuses nothing.
     */
    private void sequence(boolean setTagAllowed, Runnable element) {
      if (r.peekMajorType() == 6) {
        long tag = r.readTag();
        if (tag == SET_TAG && !setTagAllowed && !any()) {
          throw new Refused(
              "set tag 258 on a list read by decodeListLenOrIndef (a StrictSeq, or a set below"
                  + " decoder version 9) at decoder version "
                  + version);
        }
        if (tag != SET_TAG || r.peekMajorType() != 4) {
          typed(); // the tagged item; the decoder refuses a foreign tag
          return;
        }
      }
      if (r.peekMajorType() != 4) {
        typed();
        return;
      }
      long n = r.readArrayHeader();
      for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
        element.run();
      }
    }

    /** {@code transaction_output}: the legacy array or the post-Alonzo map, the value inside. */
    void txOut() {
      switch (r.peekMajorType()) {
        case 4 -> {
          long n = r.readArrayHeader();
          for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
            if (i == 1) {
              value();
            } else {
              typed();
            }
          }
        }
        case 5 -> {
          long n = r.readMapHeader();
          // HC2: a repeated field key fails at every decoder version (Babbage/TxOut.hs:614-618):
          // below 12 the Coders SparseKeyed engine refuses it unconditionally (applyField,
          // Coders.hs:565-571 at a8202cd7f3 and cardano-ledger-conway-1.22.1.0), from 12
          // decodeSparseKeyed (Decoder.hs:1267-1276). normalize (any version) never refuses.
          boolean enforceDistinctKeys = !any();
          int seenKeys = 0;
          for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
            long key = key();
            if (enforceDistinctKeys && key >= 0 && key <= 3) {
              if ((seenKeys & (1 << key)) != 0) {
                throw new CborException("duplicate transaction_output key " + key);
              }
              seenKeys |= 1 << key;
            }
            if (key == 1) {
              value();
            } else if (key == 2) {
              datumOption();
            } else if (key == 3) {
              scriptRef();
            } else {
              typed();
            }
          }
        }
        default -> typed();
      }
    }

    /**
     * {@code datum_option = [0, hash32 // 1, data]} of a post-Alonzo output (key 2). The inline arm
     * is {@code decodeNestedCborBytes} then {@code decodeFull'} ({@code Plutus/Data.hs:220-239} at
     * {@code a8202cd7f3}, {@code Binary/Decoding.hs:213-217, :238-240}): the item must be tag 24
     * over a byte string, and the string's content exactly one Plutus {@code Data} value. The
     * wrapper string is a typed string: definite only below decoder version 12 ({@code
     * Decoding/Decoder.hs:358-363}), either form from 12. Every other shape is skipped as an item,
     * the typed decoder refuses it. {@link #normalize} never refuses.
     */
    private void datumOption() {
      if (any() || r.peekMajorType() != 4) {
        typed();
        return;
      }
      long n = r.readArrayHeader();
      if ((n >= 0 && n < 2) || (n < 0 && r.atBreak()) || r.peekMajorType() != 0) {
        rest(n, 0); // not [tag, x]: the typed decoder refuses it
        return;
      }
      long tag = r.readUInt();
      if (tag != 1 || (n < 0 && r.atBreak())) {
        rest(n, 1); // [0, hash] or another arm
        return;
      }
      PlutusDataGrammar.checkWhole(nestedCborBytes("inline datum"));
      rest(n, 2);
    }

    /**
     * {@code decodeNestedCborBytes} ({@code Binary/Decoding.hs:213-217, :238-240}): the item must
     * be tag 24 over a byte string, which is itself a typed string (definite only below decoder
     * version 12). {@code what} names the position in the refusal.
     */
    private MemorySegment nestedCborBytes(String what) {
      if (r.peekMajorType() != 6) {
        throw new Refused(what + " is not #6.24(bytes): decodeNestedCborTag needs a tag");
      }
      if (r.readTag() != 24) {
        throw new Refused(what + " is not #6.24(bytes): decodeNestedCborTag needs tag 24");
      }
      if (r.peekMajorType() != 2) {
        throw new Refused(what + " is #6.24 over something that is not a byte string");
      }
      if (refusesChunkedStrings(version) && r.atIndefiniteStringHead()) {
        throw new CborException(
            "indefinite-length byte string must be a definite byte string (the #6.24 wrapper)");
      }
      return r.readByteString();
    }

    /**
     * {@code script_ref = #6.24(bytes .cbor script)} (output key 3 of a post-Alonzo output). The
     * content is read as {@code decodeCIC "Script"} reads it, at this walk's decoder version, by
     * {@link TxAuxDataGrammar#scriptRefPayload}: a native script or Plutus script of the record-sum
     * {@code [type, script]}, nothing after it ({@code Babbage/TxOut.hs:640, :657-660, :769-776} at
     * {@code a8202cd7f3}). {@link #normalize} never refuses.
     */
    private void scriptRef() {
      if (any()) {
        typed();
        return;
      }
      TxAuxDataGrammar.scriptRefPayload(nestedCborBytes("script_ref"), version);
    }

    /** {@code value = coin / [coin, multiasset]}: the pair is a record (Mary/Value.hs:306-318). */
    private void value() {
      if (r.peekMajorType() == 4) {
        record(this::skip, this::skip);
      } else {
        typed();
      }
    }

    /**
     * A certificate record-sum. Tags 15, 16 and 18 carry an {@code anchor / null}
     * (Conway/TxCert.hs:747-763; Dijkstra reuses the decoder, Dijkstra/TxCert.hs:239-250 at {@code
     * d93c6546}); tag 3 has a field that exists from decoder version 12 only ({@link
     * #poolRegistration}); tag 19 is refused below decoder version 12 ({@link
     * #requireBlsKeyRegistrationVersion}); every other certificate is skipped as an item.
     */
    private void certificate() {
      if (r.peekMajorType() != 4) {
        typed();
        return;
      }
      long n = r.readArrayHeader();
      if (n == 0 || r.peekMajorType() != 0) {
        rest(n, 0);
        return;
      }
      long tag = r.readUInt();
      int size;
      if (tag == BLS_KEY_REGISTRATION_TAG) {
        requireBlsKeyRegistrationVersion();
      }
      if (tag == 3) {
        poolRegistration(n);
        return;
      } else if (tag == 15) { // [15, cold_credential, anchor / null]
        skip();
        nullable(this::anchor);
        size = 3;
      } else if (tag == 16) { // [16, drep_credential, coin, anchor / null]
        skip();
        skip();
        nullable(this::anchor);
        size = 4;
      } else if (tag == 18) { // [18, drep_credential, anchor / null]
        skip();
        nullable(this::anchor);
        size = 3;
      } else {
        rest(n, 1);
        return;
      }
      closeSum(n, size, "certificate " + tag);
    }

    /**
     * Certificate tag 19, {@code bls_key_registration_cert}, the tag already read (X23). Below
     * decoder version 12 no decoder reads it: Conway's certificate decoder sends tags from 7 to
     * {@code conwayTxCertDelegDecoder}, which reads 7 to 18 and ends in {@code k -> invalidKey k}
     * (cardano-ledger {@code a8202cd7f3}, {@code
     * eras/conway/impl/src/Cardano/Ledger/Conway/TxCert.hs:719-726, :728-764}), and the eras before
     * it end in {@code invalidKey} sooner; the tag the relays run, {@code
     * cardano-ledger-conway-1.22.1.0}, has the same ({@code Conway/TxCert.hs:647-654, :656-692}).
     * So a Conway or earlier part that carries it is refused, whatever its fields, a bare {@code
     * [19]} included. From version 12 the walk skips it as before: bean's Leios prototype reads the
     * certificate there, and the owner's Leios decisions cover it. The typed readers see only parts
     * this walk has admitted. {@link #normalize} never refuses.
     */
    private void requireBlsKeyRegistrationVersion() {
      if (!any() && version < RECORD_FIELDS_INSIDE_VERSION) {
        throw new Refused(
            "certificate tag 19 (bls_key_registration_cert) below decoder version 12: no decoder"
                + " before Dijkstra reads it (invalidKey)");
      }
    }

    /**
     * {@code pool_registration = [3, operator, vrf_keyhash, ? leios_key / nil, pledge, …]}, the tag
     * already read. The {@code leios_key} slot exists from decoder version 12: {@code
     * decodeStakePoolParamsFlat} peeks for it (a list is the key, a null an empty slot) only under
     * {@code ifDecoderVersionAtLeast (natVersion @12)}; below that the token after {@code
     * vrf_keyhash} is the pledge, a {@code Coin}, which an array or a null fails ({@code
     * libs/cardano-ledger-core/src/Cardano/Ledger/State/StakePool.hs:694-719} at {@code
     * a8202cd7f3}). The tag the relays run, {@code cardano-ledger-conway-1.22.1.0}, has no slot at
     * any version ({@code StakePool.hs:552-573}), so below 12 the two agree.
     *
     * <p>The gate sits in the walk because the walk runs at the decoder version of the boundary: a
     * Conway block or wire transaction that carries the slot is refused, a Dijkstra one (either
     * block shape, an Endorser Block closure entry) keeps it. The typed readers ({@code
     * PoolParameters.readOptionalLeiosKey}) read the slot wherever it stands; they see only parts
     * this walk has admitted. Any other token in the position is theirs to refuse. {@link
     * #normalize} never refuses.
     */
    private void poolRegistration(long n) {
      long read = 1; // the tag
      for (; read < 3; read++) { // operator, vrf_keyhash
        if (n >= 0 ? read >= n : r.atBreak()) {
          rest(n, read); // a short certificate: the typed decoder refuses it
          return;
        }
        typed();
      }
      if (!any() && version < RECORD_FIELDS_INSIDE_VERSION && (n >= 0 ? read < n : !r.atBreak())) {
        int major = r.peekMajorType();
        if (major == 4 || major == 7) {
          throw new Refused(
              "pool_registration holds "
                  + (major == 4 ? "an array" : "a simple value")
                  + " after vrf_keyhash: the leios_key slot exists from decoder version 12, below"
                  + " it this position is the pledge");
        }
      }
      rest(n, read);
    }

    /** {@code update = [proposed_protocol_parameter_updates, epoch]} (Shelley/PParams.hs:267). */
    private void update() {
      record(this::proposedUpdates, this::skip);
    }

    private void proposedUpdates() {
      if (r.peekMajorType() != 5) {
        typed();
        return;
      }
      long n = r.readMapHeader();
      for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
        typed(); // genesis key hash
        parameterUpdate();
      }
    }

    /**
     * A protocol-parameter update map: key 19 {@code ex_unit_prices}, keys 20 and 21 {@code
     * ex_units} (Alonzo/PParams.hs:665-690; Babbage, Conway and Dijkstra reuse these definitions).
     */
    private void parameterUpdate() {
      if (r.peekMajorType() != 5) {
        typed();
        return;
      }
      long n = r.readMapHeader();
      for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
        long key = key();
        if (key == 19 || key == 20 || key == 21) {
          record(this::skip, this::skip);
        } else {
          typed();
        }
      }
    }

    /**
     * The {@code update} of a parameter-change action, typed as {@code DecCBOR (PParamsUpdate era)}
     * types it while the body is decoded ({@link PParamUpdateGrammar}): a map, known keys of the
     * era's list only, no key twice, every value in its type. The era is the walk's decoder
     * version: the Conway key set and integer ratio terms below 12, the Dijkstra key set and {@code
     * Word64} terms from 12. Keys 49–56 are read only when {@link
     * PParamUpdateGrammar#widerUpdateKeys()} is set, and a Conway decoder still refuses them. Keys
     * 19, 20, 21 and 47 hold records framed {@code RecD} below 12, which {@link #record} reads and
     * edits. {@link #normalize} never refuses.
     */
    private void typedParameterUpdate() {
      if (any()) {
        parameterUpdate();
        return;
      }
      PParamUpdateGrammar.read(
          r,
          PParamUpdateGrammar.Rules.forDecoderVersion(
              version, PParamUpdateGrammar.widerUpdateKeys()),
          new PParamUpdateGrammar.Sink() {
            @Override
            public void record(CborReader reader, long key, Runnable first, Runnable second) {
              Walk.this.record(first, second);
            }
          });
    }

    /**
     * {@code voting_procedures = {voter => {gov_action_id => voting_procedure}}} ({@code
     * Procedures.hs:439-446}): the inner key and value are records.
     */
    private void votingProcedures() {
      if (r.peekMajorType() != 5) {
        typed();
        return;
      }
      long n = r.readMapHeader();
      for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
        typed(); // voter (a record-sum, fields inside)
        if (r.peekMajorType() != 5) {
          typed();
          continue;
        }
        long m = r.readMapHeader();
        for (long j = 0; m < 0 ? !r.tryReadBreak() : j < m; j++) {
          govActionId();
          record(this::skip, this::nullableAnchor); // [vote, anchor / null]
        }
      }
    }

    /** {@code [deposit, reward_account, gov_action, anchor]} (Procedures.hs:559-571). */
    private void proposalProcedure() {
      record(this::skip, this::skip, this::govAction, this::anchor);
    }

    /**
     * A governance-action record-sum (Procedures.hs:927-976): the previous-action ids, a parameter
     * update (tag 0) and a constitution (tag 5) hold records. Every known tag is closed at its size
     * ({@code Summands "GovAction"} below decoder version 12 and {@code decodeRecordSum} from it
     * both end in {@code matchSize} or the break, {@code Decoding/Decoder.hs:660-665, :690-698} at
     * {@code a8202cd7f3}): treasury withdrawals (tag 2) are 3 and the info action (tag 6) is 1
     * ({@code Procedures.hs:941, :945, :961, :975}; {@code cardano-ledger-conway-1.22.1.0}: {@code
     * :864, :868}), though neither holds a record (A11).
     */
    private void govAction() {
      if (r.peekMajorType() != 4) {
        typed();
        return;
      }
      long n = r.readArrayHeader();
      if (n == 0 || r.peekMajorType() != 0) {
        rest(n, 0);
        return;
      }
      long tag = r.readUInt();
      int size;
      switch ((tag < 0 || tag > 6) ? 7 : (int) tag) {
        case 0 -> { // [0, gov_action_id / null, update, policy_hash / null]
          nullable(this::govActionId);
          typedParameterUpdate();
          skip();
          size = 4;
        }
        case 1 -> { // [1, gov_action_id / null, protocol_version]
          nullable(this::govActionId);
          skip();
          size = 3;
        }
        case 3 -> { // [3, gov_action_id / null]
          nullable(this::govActionId);
          size = 2;
        }
        case 4 -> { // [4, gov_action_id / null, set, map, unit_interval]
          nullable(this::govActionId);
          skip();
          skip();
          skip();
          size = 5;
        }
        case 5 -> { // [5, gov_action_id / null, constitution]
          nullable(this::govActionId);
          record(this::anchor, this::skip); // constitution = [anchor, script_hash / null]
          size = 3;
        }
        case 2 -> { // [2, withdrawals, policy_hash / null]
          skip();
          skip();
          size = 3;
        }
        case 6 -> size = 1; // [6]
        default -> { // unknown: the typed decoder refuses the tag
          rest(n, 1);
          return;
        }
      }
      closeSum(n, size, "gov_action " + tag);
    }

    private void govActionId() {
      record(this::skip, this::skip); // [transaction_id, gov_action_index]
    }

    private void anchor() {
      record(this::skip, this::skip); // [url, anchor_data_hash]
    }

    /**
     * Body key 23. In a top-level body: the sub-transactions. In a sub-transaction's body upstream
     * refuses the key, and so does {@link #read}; {@link #normalize} skips it as an item, since no
     * decoder reads such a body.
     */
    private void subTransactions(boolean topLevel) {
      if (topLevel) {
        sequence(true, this::subTransaction);
      } else if (any()) {
        typed();
      } else {
        throw new Refused(
            "Unknown field key 23: sub_transactions are a field of a top-level transaction_body"
                + " only, never of a sub_transaction_body");
      }
    }

    /**
     * A Dijkstra sub-transaction {@code [sub_transaction_body, transaction_witness_set,
     * auxiliary_data / null]} ({@code Dijkstra/Tx.hs:181-186} at {@code d93c6546}).
     */
    private void subTransaction() {
      if (r.peekMajorType() != 4) {
        typed();
        return;
      }
      long n = r.readArrayHeader();
      int read = 0;
      for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
        switch (read++) {
          case 0 -> body(false);
          case 1 -> witnessSet();
          case 2 -> nullable(this::auxiliaryData);
          default -> typed();
        }
      }
    }

    // ---- transaction_witness_set ----------------------------------------------------------

    /** The witness map: only the redeemers (key 5) hold records. */
    private void witnessSet() {
      if (r.peekMajorType() != 5) {
        typed();
        return;
      }
      long n = r.readMapHeader();
      long seenKeys = 0; // AD169: keys 0..63 seen so far
      for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
        long key = key();
        if (!any() && key >= 0 && key < 64) {
          if ((seenKeys & (1L << key)) != 0) {
            StrictKeys.disagree(
                StrictKeys.DUPLICATE_WITNESS_KEY, "duplicate witness_set map key " + key);
          }
          seenKeys |= 1L << key;
        }
        if (key == 5) {
          redeemers();
        } else if (key == 4) {
          // [* plutus_data]: plutus-core's own decoder at every version (TxDats, TxWits.hs:337-356)
          if (any()) {
            r.skipValue();
          } else {
            sequence(version >= SET_TAG_VERSION, this::plutusData);
          }
        } else {
          typed();
        }
      }
    }

    /**
     * Redeemers ({@code Alonzo/TxWits.hs:552-600}): the map form {@code {[tag, index] => [data,
     * ex_units]}} or the list form {@code [* [tag, index, data, ex_units]]}; {@code ex_units} is a
     * record either way.
     */
    private void redeemers() {
      switch (r.peekMajorType()) {
        case 5 -> {
          long n = r.readMapHeader();
          for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
            typed(); // [tag, index]
            fieldsThenRest(1, true); // [data, ex_units]
          }
        }
        case 4 -> {
          long n = r.readArrayHeader();
          for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
            fieldsThenRest(3, false); // [tag, index, data, ex_units]
          }
        }
        default -> typed();
      }
    }

    /**
     * An array whose element {@code exUnitsAt} is {@code ex_units} and every other element an item:
     * a redeemer (record of 4) or a redeemer-map value (tuple of 2). Their own framing is not a
     * {@code RecD} one, so it is read as items.
     *
     * <p>The map value {@code [data, ex_units]} ({@code tupleOfTwo}) is the pair instance, {@code
     * decodeTuple 2}: definite only below decoder version 12, either spelling from 12 ({@code
     * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Decoding/DecCBOR.hs:289-295} at {@code
     * a8202cd7f3}, {@code :296-302} at {@code d93c6546}). The gate lives in the walk, which runs at
     * the true decoder version of every boundary, so a block that carries the form below 12 is
     * refused as a block. {@link #normalize} never refuses. The list-form redeemer is a record of 4
     * read by {@code decodeRecordNamed} at every version.
     */
    private void fieldsThenRest(int exUnitsAt, boolean tupleOfTwo) {
      if (r.peekMajorType() != 4) {
        typed();
        return;
      }
      long n = r.readArrayHeader();
      if (tupleOfTwo && n < 0 && !any() && version < RECORD_FIELDS_INSIDE_VERSION) {
        throw new Refused(
            "an indefinite-length redeemer [data, ex_units] is refused below decoder version 12,"
                + " as decodeTuple refuses it");
      }
      for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
        if (i == exUnitsAt) {
          record(this::skip, this::skip);
        } else if (i == exUnitsAt - 1) {
          plutusData(); // the redeemer's data (TxWits.hs:574-600)
        } else {
          typed();
        }
      }
    }

    // ---- auxiliary_data -------------------------------------------------------------------

    /**
     * Only the list form {@code [metadata, scripts]} is a record (TxAuxData.hs:245-257). The native
     * scripts of either form that holds them (the list's second field, key 1 of the tag-259 map)
     * are typed, see {@link #nativeScripts}.
     */
    private void auxiliaryData() {
      int major = r.peekMajorType();
      if (major == 4) {
        record(this::metadatum, this::nativeScripts); // [metadata, native scripts]
      } else if (major == 5) {
        metadatum(); // Shelley metadata: decodeMetadatum reads chunked strings at every version
      } else if (major == 6) {
        long tag = r.readTag();
        if (tag != 259 && !any()) {
          StrictKeys.disagree(
              StrictKeys.FOREIGN_AUX_TAG, "auxiliary_data tag must be 259, was " + tag);
        }
        if (tag != 259 || r.peekMajorType() != 5) {
          typed();
          return;
        }
        long n = r.readMapHeader();
        int seenKeys = 0;
        for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
          long key = key();
          // HC7: a repeated key fails at every version, in both upstream engines (TagD 259 $
          // SparseKeyed below 12, Alonzo/TxAuxData.hs:258-261, applyField Coders.hs:565-571 at
          // a8202cd7f3 and cardano-ledger-conway-1.22.1.0; decodeSparseKeyed from 12,
          // Decoder.hs:1267-1276). normalize (any version) never refuses.
          if (!any() && key >= 0 && key <= 5) {
            if ((seenKeys & (1 << key)) != 0) {
              throw new Refused("duplicate auxiliary_data map key " + key);
            }
            seenKeys |= 1 << key;
          }
          if (key == 0) {
            metadatum(); // metadata
          } else if (key == 1) {
            nativeScripts();
          } else if (!any() && key >= 2 && key <= 5) {
            // [PlutusBinary] (Alonzo/TxAuxData.hs:277-321), as the standalone aux reader reads it,
            // behind the same guardPlutus gate.
            TxAuxDataGrammar.guardPlutusAuxKey((int) key, version);
            TxAuxDataGrammar.plutusScripts(r, version);
          } else {
            if (!any()) {
              StrictKeys.disagree(
                  StrictKeys.UNKNOWN_AUX_KEY, "unknown auxiliary_data field key " + key);
            }
            typed(); // Plutus script bytes (normalize mode only: refused above otherwise)
          }
        }
      } else {
        typed();
      }
    }

    /**
     * The native scripts of an {@code auxiliary_data} item: a list, each element the era's native
     * script record-sum, read as the block decoder reads it while it decodes the body ({@code
     * auxDataMap <- decCBOR}, {@code Alonzo/BlockBody/Internal.hs:226-228} at {@code a8202cd7f3};
     * {@code decodeStrictSeq decCBOR} over {@code Timelock}, {@code Alonzo/TxAuxData.hs:245-252,
     * :292-295}, {@code Allegra/TxAuxData.hs:186-210}, {@code Allegra/Scripts.hs:235-245}). A key
     * hash must be 28 bytes, a definite header must equal the record size and an indefinite one end
     * on the break, an m-of-n count is an {@code Int}, a slot an unsigned integer, and tag 6 exists
     * from decoder version 12 ({@link TxAuxDataGrammar#nativeScripts}). So a block, and a Dijkstra
     * sub-transaction, that carries a malformed one is refused as a block, as a wire transaction
     * already is ({@link TxEnvelope#read}). {@link #normalize} never refuses.
     */
    private void nativeScripts() {
      if (any()) {
        r.skipValue();
        return;
      }
      TxAuxDataGrammar.nativeScripts(r, version);
    }

    /**
     * Skip one metadatum ({@code Metadata.hs:154-185}), which takes the chunked string form at
     * every version.
     */
    private void metadatum() {
      r.skipValue();
    }

    /**
     * One Plutus {@code Data} value ({@code Plutus/Data.hs:99-103}): plutus-core's own decoder,
     * {@link PlutusDataGrammar}, at every version (no gate; {@code fromPlainDecoder} drops the
     * decoder version). Read in place. {@link #normalize} skips it as an item, never refusing.
     */
    private void plutusData() {
      if (any()) {
        r.skipValue();
      } else {
        r.skipPlutusData();
      }
    }

    /**
     * Skip one item whose strings upstream reads with {@code decodeBytes} / {@code decodeByteArray}
     * / {@code decodeString}: definite only below decoder version 12 ({@code
     * Decoding/Decoder.hs:358-363, :1379-1384, :1555-1560} at {@code a8202cd7f3}; the same at
     * {@code d93c6546}), and at every version once #6326 is armed ({@link #refusesChunkedStrings}).
     * {@link #normalize} never refuses.
     */
    private void typed() {
      if (!any() && refusesChunkedStrings(version)) {
        r.skipValueDefiniteStrings();
      } else {
        r.skipValue();
      }
    }

    // ---- records --------------------------------------------------------------------------

    private void skip() {
      typed();
    }

    /**
     * A map key: an unsigned integer is read and returned; any other key is skipped and {@code -1}
     * returned, so its value is skipped as an item (the field decoders refuse such a key).
     */
    private long key() {
      if (r.peekMajorType() == 0) {
        long key = r.readUInt();
        return key < 0 ? -1 : key;
      }
      typed();
      return -1;
    }

    /**
     * {@code x / null} ({@code decodeNullStrictMaybe}): a simple value (null, or one the field
     * decoder refuses) holds no record and is skipped.
     */
    private void nullable(Runnable present) {
      if (r.peekMajorType() == 7) {
        typed();
      } else {
        present.run();
      }
    }

    /**
     * One of the records of the class doc, two fields. A definite header must equal the field count
     * ({@code matchSize}). An indefinite header is the header-first form when the break follows it
     * at once (accepted before version 12), else the ordinary form (accepted from 12).
     *
     * <p>Fixed-arity so no {@code Runnable[]} is allocated per record; the three- and four-field
     * overloads below are the same logic for wider records.
     */
    private void record(Runnable f0, Runnable f1) {
      if (r.peekMajorType() != 4) {
        typed(); // not a record at all: the field decoder refuses it
        return;
      }
      long start = r.position();
      long n = r.readArrayHeader();
      if (n >= 0) {
        if (n != 2) {
          throw new Refused("record has " + n + " fields; expected 2 (matchSize)");
        }
        f0.run();
        f1.run();
        return;
      }
      if (r.atBreak()) {
        if (!any() && version >= RECORD_FIELDS_INSIDE_VERSION) {
          throw new Refused(
              "an indefinite record must hold its 2 fields before the break from decoder version"
                  + " 12");
        }
        r.tryReadBreak();
        if (edits != null) {
          edits.add(start, Edits.HEADER_FIRST, 2);
        }
        f0.run();
        f1.run();
        return;
      }
      if (!any() && version < RECORD_FIELDS_INSIDE_VERSION) {
        throw new Refused(
            "Excess terms in array: before decoder version 12 this record reads its header and"
                + " break before its 2 fields (RecD)");
      }
      f0.run();
      f1.run();
      long breakAt = r.position();
      if (!r.tryReadBreak()) {
        throw new Refused("Excess terms in array: record of 2 fields");
      }
      if (edits != null) {
        edits.add(start, Edits.OPEN, 2);
        edits.add(breakAt, Edits.CLOSE, 0);
      }
    }

    /**
     * One of the records of the class doc, three fields; see {@link #record(Runnable, Runnable)}.
     */
    private void record(Runnable f0, Runnable f1, Runnable f2) {
      if (r.peekMajorType() != 4) {
        typed(); // not a record at all: the field decoder refuses it
        return;
      }
      long start = r.position();
      long n = r.readArrayHeader();
      if (n >= 0) {
        if (n != 3) {
          throw new Refused("record has " + n + " fields; expected 3 (matchSize)");
        }
        f0.run();
        f1.run();
        f2.run();
        return;
      }
      if (r.atBreak()) {
        if (!any() && version >= RECORD_FIELDS_INSIDE_VERSION) {
          throw new Refused(
              "an indefinite record must hold its 3 fields before the break from decoder version"
                  + " 12");
        }
        r.tryReadBreak();
        if (edits != null) {
          edits.add(start, Edits.HEADER_FIRST, 3);
        }
        f0.run();
        f1.run();
        f2.run();
        return;
      }
      if (!any() && version < RECORD_FIELDS_INSIDE_VERSION) {
        throw new Refused(
            "Excess terms in array: before decoder version 12 this record reads its header and"
                + " break before its 3 fields (RecD)");
      }
      f0.run();
      f1.run();
      f2.run();
      long breakAt = r.position();
      if (!r.tryReadBreak()) {
        throw new Refused("Excess terms in array: record of 3 fields");
      }
      if (edits != null) {
        edits.add(start, Edits.OPEN, 3);
        edits.add(breakAt, Edits.CLOSE, 0);
      }
    }

    /**
     * One of the records of the class doc, four fields; see {@link #record(Runnable, Runnable)}.
     */
    private void record(Runnable f0, Runnable f1, Runnable f2, Runnable f3) {
      if (r.peekMajorType() != 4) {
        typed(); // not a record at all: the field decoder refuses it
        return;
      }
      long start = r.position();
      long n = r.readArrayHeader();
      if (n >= 0) {
        if (n != 4) {
          throw new Refused("record has " + n + " fields; expected 4 (matchSize)");
        }
        f0.run();
        f1.run();
        f2.run();
        f3.run();
        return;
      }
      if (r.atBreak()) {
        if (!any() && version >= RECORD_FIELDS_INSIDE_VERSION) {
          throw new Refused(
              "an indefinite record must hold its 4 fields before the break from decoder version"
                  + " 12");
        }
        r.tryReadBreak();
        if (edits != null) {
          edits.add(start, Edits.HEADER_FIRST, 4);
        }
        f0.run();
        f1.run();
        f2.run();
        f3.run();
        return;
      }
      if (!any() && version < RECORD_FIELDS_INSIDE_VERSION) {
        throw new Refused(
            "Excess terms in array: before decoder version 12 this record reads its header and"
                + " break before its 4 fields (RecD)");
      }
      f0.run();
      f1.run();
      f2.run();
      f3.run();
      long breakAt = r.position();
      if (!r.tryReadBreak()) {
        throw new Refused("Excess terms in array: record of 4 fields");
      }
      if (edits != null) {
        edits.add(start, Edits.OPEN, 4);
        edits.add(breakAt, Edits.CLOSE, 0);
      }
    }

    /** {@code anchor / null}: the anchor is a two-field record. */
    private void nullableAnchor() {
      nullable(this::anchor);
    }

    /** Skip what is left of an array whose header declared {@code n} after {@code read} items. */
    private void rest(long n, long read) {
      if (n < 0) {
        while (!r.tryReadBreak()) {
          typed();
        }
        return;
      }
      for (long i = read; i < n; i++) {
        typed();
      }
    }

    /** Close a record-sum read field by field: {@code matchSize} or the break. */
    private void closeSum(long n, int size, String what) {
      if (n >= 0 ? n != size : !r.tryReadBreak()) {
        throw new Refused(
            n >= 0
                ? what + " has " + n + " fields; expected " + size + " (matchSize)"
                : "Excess terms in array: " + what);
      }
    }
  }
}
