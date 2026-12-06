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
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.BitSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * ENACT — apply a ratified governance action to the served Conway {@code PParams}, producing the
 * new pparams bytes a client reads over N2C {@code GetCurrentPParams}. Increment 5/6 of the
 * live-pparams enactment milestone ({@code lode/plan/conway-governance-pparam-enactment.md}).
 *
 * <p>bean serves the pparams as the Conway {@code PParams} <b>positional array</b> (verbatim from
 * the snapshot — {@link SnapshotLoader#rawProtocolParams}), whose field order is the {@code
 * ConwayPParams} record order (cardano-ledger {@code Conway/PParams.hs}): idx 0 {@code minFeeA} …
 * idx 11 {@code tau}, idx <b>12 {@code protocolVersion}</b>, idx 13 {@code minPoolCost} … idx 30
 * {@code minFeeRefScriptCostPerByte}.
 *
 * <ul>
 *   <li>A <b>{@code ParameterChange}</b> overlays its {@code protocol_param_update} map onto the
 *       array: each present field replaces the array element at its position. The update map keys
 *       are 0–11 and 16–33 (there is no key for the non-updatable {@code protocolVersion}); the
 *       key→position map is therefore {@code key ≤ 11 → key} and {@code key 16..33 → key − 3}. The
 *       one field that is not replaced whole is {@code costModels} (key 18): the update's languages
 *       go over the held ones and every other language is kept ({@link CostModels#updateEncoded}).
 *   <li>A <b>{@code HardForkInitiation}</b> replaces idx 12 with the new {@code [major, minor]}.
 * </ul>
 *
 * Unchanged fields keep their exact original bytes (the elements are copied verbatim), so the
 * result stays byte-stable except where the action changes it. This is a pure transformation; what
 * drives it (which actions ratified, at the epoch boundary) is the RATIFY rule + the live wiring.
 *
 * <p><b>Pre-Conway update proposals (T5.4-B).</b> A from-genesis replay also enacts the older
 * Shelley..Babbage {@code update} mechanism, whose {@code protocol_param_update} map has a
 * <em>different</em> key set (cardano-ledger CDDL): an <b>updatable</b> {@code protocolVersion} at
 * key 14 and the since-removed {@code d} (key 12), {@code extraEntropy} (13) and {@code
 * minUTxOValue} (15). {@link #applyPreConwayUpdate} overlays those keys onto the <em>same</em> bean
 * Conway array via {@link #arrayIndexForPreConwayUpdateKey}: key 0..11 verbatim, key 14 → idx 12,
 * key 16..24 → idx (key−3). Key 12 ({@code d}) is not a served array field but drives the
 * protocol's decentralisation schedule, so it is surfaced separately in {@link
 * PreConwayUpdateResult} (for T5.4-F); keys 13 and 15 are dropped (not served).
 */
public final class Enact {

  private static final System.Logger LOG = System.getLogger(Enact.class.getName());

  /**
   * How many {@code protocol_param_update} entries this process skipped because their index lies
   * past the end of the array they were applied to, counted once per (key, update) within a short
   * window ({@link #SKIP_WINDOW_NANOS}). One enacted update is applied to the RATIFY monitor's own
   * working copy by several recomputations of the same boundary ({@code
   * RatifyMonitor.candidateForEpoch}, called by each consumer of the candidate) within
   * milliseconds, and each skips the same key; they must not multiply the count. The same update at
   * a later boundary, or a different update for the same key, counts again.
   *
   * <p>This counts what the array handed to {@link #applyParameterChange} could not hold. It is
   * <em>not</em> a measure of network divergence: components registered through {@link
   * #registerFollower} follow keys from the enacted updates without this array.
   */
  private static final java.util.concurrent.atomic.AtomicLong skippedUpdateKeys =
      new java.util.concurrent.atomic.AtomicLong();

  /** How long a reported skip is remembered; the passes of one boundary are within 200 ms. */
  static final long SKIP_WINDOW_NANOS = 60_000_000_000L;

  /** Backstop on remembered skips; the oldest (first-in, first-out) is forgotten first. */
  private static final int SEEN_SKIPS_CAP = 1024;

  /** Time source for the dedupe window; tests substitute it. */
  private static volatile java.util.function.LongSupplier skipClock = System::nanoTime;

  /** One skipped entry: the key plus the exact bytes of the update it arrived in. */
  private record SkipId(long key, java.nio.ByteBuffer update) {}

  /** Skip → time of first report, in insertion (= age) order. Guarded by itself. */
  private static final java.util.LinkedHashMap<SkipId, Long> SEEN_SKIPS =
      new java.util.LinkedHashMap<>();

  /** Whether (key, update) is not already reported within the window; records it. */
  private static boolean firstSkip(long key, byte[] update) {
    SkipId id = new SkipId(key, java.nio.ByteBuffer.wrap(update.clone()));
    synchronized (SEEN_SKIPS) {
      long now = skipClock.getAsLong();
      var it = SEEN_SKIPS.values().iterator();
      while (it.hasNext() && now - it.next() >= SKIP_WINDOW_NANOS) {
        it.remove();
      }
      if (SEEN_SKIPS.containsKey(id)) {
        return false;
      }
      SEEN_SKIPS.put(id, now);
      if (SEEN_SKIPS.size() > SEEN_SKIPS_CAP) {
        var eldest = SEEN_SKIPS.values().iterator();
        eldest.next();
        eldest.remove();
      }
      return true;
    }
  }

  /** Substitute the dedupe clock (nanoseconds). For tests; {@link #resetSkipStateForTesting}. */
  static void setSkipClockForTesting(java.util.function.LongSupplier clock) {
    skipClock = clock;
  }

  /** Forget reported skips, restore the real clock and zero the counter. For tests. */
  static void resetSkipStateForTesting() {
    synchronized (SEEN_SKIPS) {
      SEEN_SKIPS.clear();
    }
    skipClock = System::nanoTime;
    skippedUpdateKeys.set(0);
  }

  private static final java.util.concurrent.ConcurrentHashMap<Long, java.util.Set<String>>
      FOLLOWERS = new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * Declare that {@code component} follows update key {@code key} from the enacted updates
   * regardless of this array. Called by the code that actually installs the consumer, so the skip
   * message names only followers that exist in this process. Thread-safe and idempotent (a boot
   * harness may boot several times per JVM).
   */
  public static void registerFollower(long key, String component) {
    FOLLOWERS
        .computeIfAbsent(key, k -> java.util.concurrent.ConcurrentHashMap.newKeySet())
        .add(component);
  }

  /** The components registered as following {@code key}, sorted; empty when none. */
  public static java.util.SortedSet<String> followersOf(long key) {
    java.util.Set<String> who = FOLLOWERS.get(key);
    return who == null ? new java.util.TreeSet<>() : new java.util.TreeSet<>(who);
  }

  /** Forget every registered follower. For tests. */
  public static void resetFollowersForTesting() {
    FOLLOWERS.clear();
  }

  /**
   * {@code protocol_param_update} entries skipped for want of a wide enough array, once per (key,
   * update) within a short window (see the counter's note; not a divergence measure).
   */
  public static long skippedUpdateKeyCount() {
    return skippedUpdateKeys.get();
  }

  /** {@link #skippedUpdateKeyCount} in Prometheus text form. */
  public static String prometheus() {
    return "# HELP bean_enact_skipped_update_keys_total protocol_param_update entries"
        + " skipped because the array they were applied to is too short for their index; other"
        + " components may follow those keys separately, so this is not a count of parameters"
        + " the node failed to follow (cumulative, per (key, update) within a short window)\n"
        + "# TYPE bean_enact_skipped_update_keys_total counter\n"
        + "bean_enact_skipped_update_keys_total "
        + skippedUpdateKeyCount()
        + "\n";
  }

  private static final String[] UPDATE_KEY_NAMES = {
    "maxRefScriptSizePerBlock", // 34
    "maxRefScriptSizePerTx", // 35
    "refScriptCostStride", // 36
    "refScriptCostMultiplier", // 37
    "maxPledgeLeverage", // 38
    "minPoolMargin", // 39
    "leiosAnnouncementPeriodLength", // 40
    "leiosVotePeriodLength", // 41
    "leiosDiffusionPeriodLength", // 42
    "leiosCommitteeSize", // 43
    "leiosQuorumStakeThreshold", // 44
    "maxEndorserBlockReferencesSize", // 45
    "maxEndorserBlockTxsSize", // 46
    "maxEndorserBlockExecutionUnits", // 47
    "maxRefScriptSizePerEndorserBlock", // 48
    "perasMinCandidateBlockAge", // 49
    "perasHealingFactor", // 50
    "perasCertBoost", // 51
    "perasTargetCommitteeSize", // 52
    "perasBootstrapRound", // 53
    "perasQuorumThresholdSafetyMargin", // 54
    "refInputsCostPerMultiAssetPolicy", // 55 (W42; W49 renames it, see below)
    "refInputsCostPerDatumByte" // 56
  };

  /**
   * The parameter name of Dijkstra update key {@code key} (34..56), or {@code null}. Reads the
   * armed process generation, so key 55 labels correctly on both lines.
   */
  static String updateKeyName(long key) {
    return updateKeyName(key, LeiosPrototype.active());
  }

  /**
   * The parameter name of Dijkstra update key {@code key} under {@code generation}, or {@code
   * null}. Key 55 is {@code refInputsCostPerMultiAssetPolicy} on W42 and {@code
   * refInputsCostPerMultiAssetByte} from W49 (cardano-ledger <a
   * href="https://github.com/IntersectMBO/cardano-ledger/pull/6263">#6263</a> renamed it); every
   * other key is generation-independent.
   */
  static String updateKeyName(long key, LeiosPrototype generation) {
    if (key == 55 && generation != null && generation.atLeast(LeiosPrototype.W49)) {
      return "refInputsCostPerMultiAssetByte";
    }
    int i = (int) key - 34;
    return key >= 34 && i < UPDATE_KEY_NAMES.length ? UPDATE_KEY_NAMES[i] : null;
  }

  /**
   * The log line for one skipped entry: what was skipped, in which array, that THIS copy keeps its
   * old value, and which component (if any) is registered as following the key regardless. Pure,
   * for tests.
   */
  static String skippedKeyMessage(long key, int idx, int arrayLength, long skippedSoFar) {
    String name = updateKeyName(key);
    java.util.SortedSet<String> who = followersOf(key);
    String follower =
        who.isEmpty()
            ? "no component in this process follows it"
            : String.join(", ", who) + " follows it";
    return String.format(
        "[enact] protocol_param_update key %d%s maps to array index %d, but the array it was"
            + " applied to holds only %d entries — this copy keeps its old value; %s"
            + " (distinct skips so far: %d)",
        key, name == null ? "" : " (" + name + ")", idx, arrayLength, follower, skippedSoFar);
  }

  private Enact() {}

  /**
   * The switch that makes the protocol parameters the RATIFY monitor enacts at each epoch boundary
   * the ones bean validates, admits, forges and serves under ({@code GovernanceBoot}'s enact sink).
   */
  public static final String RATIFY_ENACT_PROPERTY = "cardano.bean.ratify.enact";

  /**
   * C5-PP: whether the RATIFY monitor's enacted parameters are applied. ON unless the property is
   * {@code false}. Upstream every rule reads the ledger state's {@code curPParams}, which EPOCH
   * replaces with the enacted {@code nextEpochPParams} at each boundary (cardano-ledger {@code
   * a8202cd7f3} {@code eras/conway/impl/src/Cardano/Ledger/Conway/Rules/Epoch.hs:327}, the {@code
   * ParameterChange} applied by {@code Rules/Enact.hs:89-91}), and BBODY judges a block under them
   * ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/API/Validation.hs:222}). Off, a snapshot
   * boot kept the snapshot's parameters for ever: the live preprod producer judged 17,465,877-mem
   * transactions against the 16.5M {@code maxTxExUnits} preprod raised to 17.5M at epoch 305, and
   * an enforcing gate would have refused those blocks. {@code =false} is the escape hatch it always
   * was.
   */
  public static boolean ratifyEnactConfigured() {
    String value = System.getProperty(RATIFY_ENACT_PROPERTY);
    return value == null || !value.trim().equalsIgnoreCase("false");
  }

  /** The positional index of {@code protocolVersion} in the Conway PParams array. */
  public static final int PROTOCOL_VERSION_INDEX = 12;

  /**
   * The highest {@code protocol_param_update} key available without a Leios generation: 48. Under
   * {@link LeiosPrototype#W42} keys up to {@link DijkstraW41Parameters#LAST_UPDATE_KEY} (56) are
   * mapped too, see {@link #arrayIndexForUpdateKey}.
   */
  public static final int MAX_UPDATE_KEY = 48;

  /** The {@code protocol_param_update} key of {@code costModels}. */
  public static final int COST_MODELS_UPDATE_KEY = 18;

  /** The {@code protocol_param_update} key of {@code committeeMinSize}, a {@code Word16}. */
  public static final int COMMITTEE_MIN_SIZE_UPDATE_KEY = 27;

  /** The {@code protocol_param_update} key of {@code perasBootstrapRound} (W42+), a StrictMaybe. */
  public static final int PERAS_BOOTSTRAP_ROUND_UPDATE_KEY = 53;

  /**
   * AD81: the update value of a {@code StrictMaybe} parameter ({@code nullable(UINT)} on the wire)
   * as the served-array slot form: CBOR null becomes {@code []} ({@code SNothing}) and a uint
   * {@code x} becomes {@code [x]} ({@code SJust x}), as {@code DijkstraW41Parameters} writes the
   * slot. Installing the update verbatim left a slot neither bean's strictMaybe re-read nor
   * upstream's {@code decodeMaybeVarLen} can decode.
   */
  private static byte[] strictMaybeSlot(byte[] update) {
    CborReader r = new CborReader(MemorySegment.ofArray(update));
    CborWriter w = new CborWriter();
    if (r.peekMajorType() == 0) {
      w.writeArrayHeader(1).writeUInt(r.readUInt());
      return w.toByteArray();
    }
    if (update.length == 1 && (update[0] & 0xFF) == 0xF6) {
      w.writeArrayHeader(0);
      return w.toByteArray();
    }
    // Neither shape: the transaction gate's nullable(UINT) already refuses it; leave it untouched.
    return update;
  }

  /** Whether {@code item} is one CBOR unsigned integer of at most {@code 0xFFFF}. */
  private static boolean isWord16(byte[] item) {
    CborReader r = new CborReader(MemorySegment.ofArray(item));
    if (r.peekMajorType() != 0) {
      return false;
    }
    long value = r.readUInt();
    return value >= 0 && value <= 0xFFFFL;
  }

  /**
   * The PParams positional-array index a {@code protocol_param_update} map key maps to, or {@code
   * -1} for keys that do not correspond to an updatable parameter (12–15, which the non-updatable
   * {@code protocolVersion} occupies in the array, 49–56 unless {@link LeiosPrototype#W42} is
   * armed, and anything else out of range).
   *
   * <p>The window runs to <b>48</b> (56 under W42, see below), not 33: Dijkstra adds the ref-script
   * fee tiers (34–37), max pledge leverage (38) and min pool margin (39), and cardano-ledger#6002
   * adds the nine Leios parameters (40–48). {@code applyParameterChange} treats an unmapped key as
   * a malformed proposal and throws, so leaving them out meant that ratifying any Dijkstra-era
   * parameter change aborted the whole epoch boundary's enactment and left bean serving stale
   * parameters.
   *
   * <p><b>[inferred]</b> The index mapping simply continues past 33 ({@code key - 3}), which
   * assumes the served Dijkstra parameters array appends 34–48 in tag order after Conway's 31
   * entries. A shorter (Conway-length) array is tolerated either way — {@code applyParameterChange}
   * skips an index past its end — so this only decides where the value lands once bean serves a
   * Dijkstra-length array. Re-verify against the release's array shape.
   */
  public static int arrayIndexForUpdateKey(long key) {
    if (key >= 0 && key <= 11) {
      return (int) key;
    }
    if (key >= 16 && key <= MAX_UPDATE_KEY) {
      return (int) key - 3; // shift past the 12–15 gap (idx 12 = protocolVersion)
    }
    // W42 (cardano-ledger 505fa722 Dijkstra/PParams.hs:1008-1121): the Dijkstra Peras and
    // reference-input-cost parameters (keys 49..56) extend the served 54-element array at indices
    // 46..53 (updateKey - 3), but only while LeiosPrototype.W42 is armed. Disarmed (or W36) they
    // stay non-updatable, preserving the W41 behaviour.
    if (key >= 49 && key <= 56 && LeiosPrototype.active().atLeast(LeiosPrototype.W42)) {
      return (int) key - 3;
    }
    return -1;
  }

  /**
   * Overlay a {@code protocol_param_update} map onto the served PParams positional array, as {@code
   * conwayApplyPPUpdates} does (cardano-ledger {@code a8202cd7f3} {@code
   * eras/conway/impl/src/Cardano/Ledger/Conway/PParams.hs:1184-1232}): a present field replaces the
   * held one, except {@code costModels}, which is {@code updateCostModels held update} ({@code
   * :1206-1210}).
   *
   * @throws IllegalArgumentException when the update carries a key that is not an updatable
   *     parameter, a key twice, or a {@code committeeMinSize} (key 27) that is not a {@code
   *     Word16}: none is a map {@code DecCBOR (PParamsUpdate era)} decodes
   */
  public static byte[] applyParameterChange(byte[] pparamsArray, byte[] protocolParamUpdate) {
    List<byte[]> fields = decodeArrayItems(pparamsArray);
    CborReader r = new CborReader(MemorySegment.ofArray(protocolParamUpdate));
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    BitSet seen = new BitSet(DijkstraW41Parameters.LAST_UPDATE_KEY + 1);
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      byte[] value = raw(r.readRawItem());
      int idx = arrayIndexForUpdateKey(key);
      if (idx < 0) {
        // AR4-11b: a key that maps to NO updatable parameter (the 12–15 protocolVersion gap, out of
        // the 0–48 range, or 49–56 while W42 is not armed) is a malformed ParameterChange —
        // upstream fails the proposal DECODE rather than silently dropping the entry, which would
        // quietly enact a DIFFERENT change than the one on the wire. Reject it. (A caller treats a
        // throw as "do not enact this candidate".) A valid key whose index simply exceeds a shorter
        // served array is NOT this case — it is tolerated (skipped) below, so a pre-Conway-length
        // array does not reject a Conway-era update.
        throw new IllegalArgumentException(
            "protocol_param_update carries an unknown/non-updatable key " + key);
      }
      if (seen.get((int) key)) {
        // V6: a map with a key twice is not an update. Upstream fails its decode on a key already
        // seen (SparseKeyed's applyField, cardano-ledger a8202cd7f3 Decoding/Coders.hs:565-570;
        // decodeSparseKeyed from decoder version 12, Decoding/Decoder.hs:1268-1271), and so do the
        // transaction gate and σ's reader of an enacted update (PParamUpdateGrammar). Keeping the
        // later value enacted a change no node decoded. The rule is by key, not by slot: a key
        // past a shorter served array (skipped below) is a key already seen all the same.
        throw new IllegalArgumentException("protocol_param_update carries key " + key + " twice");
      }
      seen.set((int) key);
      if (key == COMMITTEE_MIN_SIZE_UPDATE_KEY && !isWord16(value)) {
        // P32: committeeMinSize is a Word16 (cardano-ledger a8202cd7f3 Conway/PParams.hs:696,
        // Dijkstra/PParams.hs:175), and DecCBOR (PParamsUpdate era) reads it with decodeWord16
        // (Core/PParams.hs:295-297; Binary/Decoding/Decoder.hs:1664), so no node decodes an update
        // with a larger one. Installed, a uint at or above 2^63 read back as a negative minimum
        // that every committee met.
        throw new IllegalArgumentException(
            "protocol_param_update key " + key + " (committeeMinSize) is not a Word16");
      }
      if (idx < fields.size()) {
        // A6: an update that names cost models changes the languages it names and keeps the rest.
        // Writing the update's map over the slot dropped every language it did not name.
        fields.set(
            idx,
            key == COST_MODELS_UPDATE_KEY
                ? CostModels.updateEncoded(fields.get(idx), value)
                : key == PERAS_BOOTSTRAP_ROUND_UPDATE_KEY ? strictMaybeSlot(value) : value);
      } else {
        // Tolerated, but never SILENT: a valid key whose index exceeds a shorter array must not
        // reject the whole update, but the operator should see it once. The same enacted update is
        // applied by several passes, so report each (key, update) once. Whether the node still
        // follows the key through another component is the message's business.
        if (firstSkip(key, protocolParamUpdate)) {
          long total = skippedUpdateKeys.incrementAndGet();
          final int arrayLength = fields.size();
          LOG.log(
              System.Logger.Level.WARNING, () -> skippedKeyMessage(key, idx, arrayLength, total));
        }
      }
    }
    return encodeArray(fields);
  }

  // --- pre-Conway (Shelley..Babbage) update-proposal overlay (T5.4-B) ----------------------------

  /** Pre-Conway {@code protocol_param_update} key for the decentralisation constant {@code d}. */
  public static final int PRECONWAY_DECENTRALISATION_KEY = 12;

  /** Pre-Conway update key for {@code extraEntropy} (a nonce) — not a served PParams field. */
  public static final int PRECONWAY_EXTRA_ENTROPY_KEY = 13;

  /** Pre-Conway update key for {@code protocolVersion} ({@code [major, minor]}) — updatable. */
  public static final int PRECONWAY_PROTOCOL_VERSION_KEY = 14;

  /** Pre-Conway update key for {@code minUTxOValue} (Shelley/Alonzo) — not a served field. */
  public static final int PRECONWAY_MIN_UTXO_VALUE_KEY = 15;

  /**
   * The bean Conway PParams array index a <em>pre-Conway</em> ({@code Shelley..Babbage}) {@code
   * protocol_param_update} map key maps to, or {@code -1} for keys that are not written to the
   * served array.
   *
   * <p>Unlike {@link #arrayIndexForUpdateKey} (Conway), the pre-Conway {@code protocolVersion} is
   * <b>updatable</b>: key 14 → idx 12 (this drives hard-fork detection in T5.4-F). Keys 16..24 map
   * exactly as in Conway (idx key−3). Keys 12 ({@code d}), 13 ({@code extraEntropy}) and 15 ({@code
   * minUTxOValue}) return {@code -1}: {@code d} is surfaced out-of-band (see {@link
   * #applyPreConwayUpdate}); the other two are not fields bean serves.
   */
  public static int arrayIndexForPreConwayUpdateKey(int key) {
    if (key >= 0 && key <= 11) {
      return key; // shelley scalars, verbatim
    }
    if (key == PRECONWAY_PROTOCOL_VERSION_KEY) {
      return PROTOCOL_VERSION_INDEX; // 14 → idx 12: protocolVersion IS updatable pre-Conway
    }
    if (key >= 16 && key <= 24) {
      return key - 3; // 16→13 (minPoolCost) … 24→21 (maxCollateralInputs) — same as Conway
    }
    // key 12 (d — surfaced separately), 13 (extraEntropy), 15 (minUTxOValue), out of range.
    return -1;
  }

  /**
   * Result of overlaying a pre-Conway update: the new served PParams array plus the
   * decentralisation constant {@code d} (update key 12) when present. {@code d} is not a served
   * array field, but the enactment layer (T5.4-F) needs it to feed the protocol's decentralisation
   * schedule, so it is carried here as its verbatim raw CBOR value bytes ({@link Optional#empty()}
   * when the update did not set {@code d}).
   *
   * <p>The {@code byte[]} inputs are defensively cloned by the compact constructor. The accessors
   * return the internal arrays <b>by reference</b> (not a copy) — callers must not mutate them.
   */
  public record PreConwayUpdateResult(byte[] pparamsArray, Optional<byte[]> decentralisationParam) {
    public PreConwayUpdateResult {
      pparamsArray = pparamsArray.clone();
      decentralisationParam = decentralisationParam.map(byte[]::clone);
    }
  }

  /**
   * Overlay a <em>pre-Conway</em> {@code protocol_param_update} onto the served Conway PParams
   * positional array.
   *
   * <p>The update is taken as the survey §1 model shape — {present int key → verbatim raw CBOR
   * value bytes} — so this overlay is independent of how the proposal was decoded (T5.4-A owns the
   * decoder; at integration the caller passes {@code update.presentFields()} or equivalent). Each
   * present key overwrites the array element at {@link #arrayIndexForPreConwayUpdateKey}; unchanged
   * elements keep their exact original bytes. The decentralisation constant {@code d} (key 12) is
   * routed to {@link PreConwayUpdateResult#decentralisationParam()} instead of the array; keys 13
   * and 15 (not served) are dropped.
   *
   * <p>{@code costModels} (key 18) is overwritten whole like every other key. That is the
   * pre-Conway rule: Alonzo and Babbage use the generic {@code applyPPUpdates}, whose {@code SJust
   * x -> x} replaces the field (cardano-ledger {@code a8202cd7f3} {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Core/PParams.hs:345-348}). The per-language merge
   * of {@link #applyParameterChange} is Conway's.
   */
  public static PreConwayUpdateResult applyPreConwayUpdate(
      byte[] pparamsArray, Map<Integer, byte[]> presentFields) {
    List<byte[]> fields = decodeArrayItems(pparamsArray);
    byte[] decentralisation = null;
    for (Map.Entry<Integer, byte[]> entry : presentFields.entrySet()) {
      int key = entry.getKey();
      byte[] value = entry.getValue();
      if (key == PRECONWAY_DECENTRALISATION_KEY) {
        decentralisation = value; // d — surfaced for T5.4-F, never written to the array
        continue;
      }
      int idx = arrayIndexForPreConwayUpdateKey(key);
      if (idx >= 0 && idx < fields.size()) {
        fields.set(idx, value);
      }
      // keys 13 (extraEntropy), 15 (minUTxOValue) and out-of-range map to -1: intentionally
      // dropped.
    }
    return new PreConwayUpdateResult(encodeArray(fields), Optional.ofNullable(decentralisation));
  }

  // --- pre-Conway update overlay onto a pre-Conway-SHAPE array (T5.4-F)
  // ---------------------------
  //
  // The three shape slot-counts (mirroring HardForkPParams): Shelley/Allegra/Mary = 18, Alonzo =
  // 25,
  // Babbage = 23. The Conway 30/31-slot layout is handled by applyPreConwayUpdate above.
  private static final int SHELLEY_SHAPE_SLOTS = 18;
  private static final int ALONZO_SHAPE_SLOTS = 25;
  private static final int BABBAGE_SHAPE_SLOTS = 23;

  /**
   * Overlay a <em>pre-Conway</em> {@code protocol_param_update} onto a positional pparams array
   * that is still in a <b>pre-Conway era SHAPE</b> (Shelley/Allegra/Mary = 18 slots, Alonzo = 25,
   * Babbage = 23) — the representation the from-genesis update fold (T5.4-F) holds and walks
   * forward with {@link HardForkPParams}. This is the shape-aware sibling of {@link
   * #applyPreConwayUpdate}, which targets only the Conway 30/31-slot layout (its {@code 14→idx12},
   * {@code 16..24→idx−3} map is the Conway record order, wrong for the earlier shapes). Holding the
   * pre-Conway shape is required so an Alonzo {@code coinsPerUTxOWord} update (key 17) lands in
   * <b>per-word</b> units at the Alonzo slot, before the single Alonzo→Babbage ÷8 ({@link
   * HardForkPParams#alonzoToBabbage}).
   *
   * <p>Key routing, identical value semantics to {@link #applyPreConwayUpdate} but mapped to the
   * era's own slot layout:
   *
   * <ul>
   *   <li>keys 0–11 (minFeeA … tau) → slot = key, verbatim in every shape;
   *   <li>key 14 ({@code protocolVersion}, {@code [major, minor]}) → the inline group's two slots
   *       (Shelley/Alonzo 14&amp;15, Babbage 12&amp;13) — the value is split back into two {@code
   *       uint} slots (the pre-Conway group encoding), <em>not</em> Conway's single nested slot;
   *   <li>key 16 (minPoolCost) / 17 (coinsPerUTxO) / 18–24 (the Alonzo suite) → the shape's slot
   *       for that field (see {@link HardForkPParams}); {@code costModels} (key 18) is overwritten
   *       whole, the pre-Conway rule (see {@link #applyPreConwayUpdate});
   *   <li>key 12 ({@code d}) → routed to {@link PreConwayUpdateResult#decentralisationParam()} (the
   *       decentralisation schedule), never the array;
   *   <li>keys 13 ({@code extraEntropy}) and 15 ({@code minUTxOValue}) → dropped (not served in the
   *       final Conway array — {@code extraEntropy} is consensus-only, {@code minUTxOValue} is
   *       removed at Mary→Alonzo), and any key with no slot in the current shape is dropped.
   * </ul>
   *
   * @throws IllegalArgumentException if {@code preConwayArray} is not an 18/25/23-slot pre-Conway
   *     positional array (a Conway-shape array must use {@link #applyPreConwayUpdate})
   */
  public static PreConwayUpdateResult applyPreConwayUpdateInShape(
      byte[] preConwayArray, Map<Integer, byte[]> presentFields) {
    List<byte[]> fields = decodeArrayItems(preConwayArray);
    int shape = fields.size();
    if (shape != SHELLEY_SHAPE_SLOTS
        && shape != ALONZO_SHAPE_SLOTS
        && shape != BABBAGE_SHAPE_SLOTS) {
      throw new IllegalArgumentException(
          "applyPreConwayUpdateInShape expects an 18/25/23-slot pre-Conway array, got " + shape);
    }
    int pvMajorSlot = shape == BABBAGE_SHAPE_SLOTS ? 12 : 14; // Babbage folded d/extraEntropy out
    byte[] decentralisation = null;
    for (Map.Entry<Integer, byte[]> entry : presentFields.entrySet()) {
      int key = entry.getKey();
      byte[] value = entry.getValue();
      if (key == PRECONWAY_DECENTRALISATION_KEY) {
        decentralisation = value; // d — surfaced for the schedule, never written to the array
        continue;
      }
      if (key == PRECONWAY_PROTOCOL_VERSION_KEY) {
        // The pre-Conway shapes carry protocolVersion as an inline [major, minor] group (two
        // adjacent uint slots), so split the update's nested [major, minor] value across them.
        CborReader r = new CborReader(MemorySegment.ofArray(value));
        r.readArrayHeader();
        fields.set(pvMajorSlot, raw(r.readRawItem()));
        fields.set(pvMajorSlot + 1, raw(r.readRawItem()));
        continue;
      }
      int idx = slotForKeyInPreConwayShape(shape, key);
      if (idx >= 0 && idx < fields.size()) {
        fields.set(idx, value);
      }
      // keys 13 (extraEntropy), 15 (minUTxOValue), and any key with no slot in this shape: dropped.
    }
    return new PreConwayUpdateResult(encodeArray(fields), Optional.ofNullable(decentralisation));
  }

  /**
   * The positional slot a non-{@code protocolVersion}, non-{@code d} pre-Conway update key writes
   * to in the given pre-Conway array {@code shape} (its slot count), or {@code -1} if the field has
   * no slot in that era. Mirrors the era layouts documented on {@link HardForkPParams}.
   */
  private static int slotForKeyInPreConwayShape(int shape, int key) {
    if (key >= 0 && key <= 11) {
      return key; // minFeeA … tau — verbatim in every shape
    }
    return switch (shape) {
      case SHELLEY_SHAPE_SLOTS ->
          switch (key) {
            case 16 -> 17; // minPoolCost (Shelley slot 17; slot 16 is minUTxOValue)
            default -> -1; // 17..24 do not exist in the Shelley shape
          };
      case ALONZO_SHAPE_SLOTS ->
          // 16 minPoolCost → 16, 17 coinsPerUTxOWord → 17, 18..24 → key (verbatim).
          (key >= 16 && key <= 24) ? key : -1;
      case BABBAGE_SHAPE_SLOTS ->
          // Babbage dropped d + extraEntropy, so 16..24 shift down two: 16→14 … 24→22.
          (key >= 16 && key <= 24) ? key - 2 : -1;
      default -> -1;
    };
  }

  /**
   * The protocol version currently in the served PParams array (idx 12, {@code [major, minor]}).
   * The minor is read as the exact {@code Natural} that {@link #applyHardFork} writes with {@code
   * writeInteger}: a uint up to {@code 2^64-1}, or a tag-2 bignum beyond it. Reading it with {@code
   * readUInt} would make every later read fail once a bignum minor was enacted. A negative minor is
   * refused by {@link ProtocolVersion}.
   */
  public static ProtocolVersion protocolVersionOf(byte[] pparamsArray) {
    CborReader r = new CborReader(MemorySegment.ofArray(pparamsArray));
    r.readArrayHeader();
    for (int i = 0; i < PROTOCOL_VERSION_INDEX; i++) {
      r.skipValue();
    }
    r.readArrayHeader(); // protocol_version = [major, minor]
    long major = r.readUInt();
    return new ProtocolVersion(major, ConwayCbor.readInteger(r));
  }

  /**
   * Replace the protocol version (idx 12) — the effect of enacting a {@code HardForkInitiation}.
   */
  public static byte[] applyHardFork(byte[] pparamsArray, ProtocolVersion version) {
    List<byte[]> fields = decodeArrayItems(pparamsArray);
    if (fields.size() <= PROTOCOL_VERSION_INDEX) {
      throw new IllegalStateException(
          "pparams array has no protocolVersion field (only " + fields.size() + " fields)");
    }
    fields.set(
        PROTOCOL_VERSION_INDEX,
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(version.major())
            .writeInteger(version.exactMinor())
            .toByteArray());
    return encodeArray(fields);
  }

  /** Decode a definite/indefinite CBOR array into its elements' verbatim bytes. */
  private static List<byte[]> decodeArrayItems(byte[] array) {
    CborReader r = new CborReader(MemorySegment.ofArray(array));
    long n = r.readArrayHeader();
    boolean indefinite = n < 0;
    List<byte[]> items = new ArrayList<>(indefinite ? 32 : (int) n);
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      items.add(raw(r.readRawItem()));
    }
    return items;
  }

  /** Re-encode the elements as a definite-length CBOR array. */
  private static byte[] encodeArray(List<byte[]> items) {
    CborWriter w = new CborWriter().writeArrayHeader(items.size());
    for (byte[] item : items) {
      w.writeEncoded(item);
    }
    return w.toByteArray();
  }

  private static byte[] raw(MemorySegment seg) {
    return seg.toArray(ValueLayout.JAVA_BYTE);
  }
}
