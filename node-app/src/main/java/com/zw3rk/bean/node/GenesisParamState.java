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
package com.zw3rk.bean.node;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Enact;
import com.zw3rk.bean.ledger.conway.GenesisPParams;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.UnaryOperator;

/**
 * B1: the one from-genesis parameter state. The genesis entries ({@link GenesisPParams}: 54 on a
 * Dijkstra-born chain, 31 on a Conway-born one) plus what the RATIFY monitor enacted since, kept as
 * the raw {@code protocol_param_update} maps per ENTERING epoch, as {@link
 * com.zw3rk.bean.node.leios.LeiosParamsSchedule} and {@link RefScriptCapSchedule} keep theirs.
 * Nothing is mutated in place: the arrays are folds of the base and the history, so a rollback
 * ({@link #discardAfter}) is exact and a re-crossing replaces its epoch's entry (idempotent).
 *
 * <p>Two views:
 *
 * <ul>
 *   <li>{@link #servedArrayFor}: what N2C {@code GetCurrentPParams} serves. With {@code
 *       -Dcardano.bean.ratify.enact} ON (the default since C5-PP) that is every enacted key, as
 *       {@link #enactedArrayFor}: the ledger enforces them, so serving genesis values would lie to
 *       clients (the QuantumDingo epoch-10 {@code maxTxExUnits} stale-serve). With the flag OFF
 *       the legacy WS76 F2 posture (owner decision 2026-10-01) applies: only the FOLLOWED keys
 *       ({@link #FOLLOWED_KEYS}) and the protocol version are enacted here, and every other key
 *       stays at its genesis value.
 *   <li>{@link #enactedArrayFor}: the base with EVERY enacted key, which is what RATIFY's own chain
 *       holds (and what the from-genesis mempool runs on, whatever the flag says).
 * </ul>
 *
 * <p>An enactment that touches a deferred key leaves a stale record (epoch, key), logged once —
 * only while the flag is OFF; with it ON nothing is deferred, so nothing is stale.
 *
 * <p><b>The Conway to Dijkstra translation.</b> A Conway-born chain that enters Dijkstra (a
 * governance {@code HardForkInitiation} to major 12, recorded by {@link #enactVersion}) gets the
 * cost models upstream's era translation leaves: {@code upgradeDijkstraPParams}'s {@code
 * dppCostModels}, the Conway map with the dijkstra genesis's PlutusV4 vector under language 3
 * ({@link com.zw3rk.bean.node.genesis.DijkstraGenesis.W41GenesisParams#costModelsAtTranslation}).
 * Both views apply it from the first epoch at Dijkstra's major, after that boundary's enacted
 * updates and before any later one. The same translation widens the array from the Conway 31
 * fields to the Dijkstra 54: the staged dijkstra genesis's tail (entries 31-53, keys 34-56,
 * {@link GenesisPParams#dijkstraTail}) when one is staged, else the empty Dijkstra tail. The
 * widening runs before the boundary's own updates apply, so a Dijkstra-only key enacted entering
 * the fork lands in its slot; a 31-field array is never served under era 7. Like everything else
 * here it is a fold of the base and the history, so a boot that replays the chain re-derives it
 * and a rollback undoes it exactly.
 *
 * <p>The from-genesis mempool runs on {@link #enactedArrayFor} ({@link FromGenesisParamFollower},
 * OWNER 2026-11-02: the network's parameters); {@link #servedArrayFor} is the N2C-served view and
 * is read by the shadow as the expected N2C value. Thread-safe (the follow thread writes, the
 * mempool follower, the shadow and metrics read).
 */
public final class GenesisParamState {

  private static final System.Logger LOG = System.getLogger(GenesisParamState.class.getName());

  /**
   * Update keys served as enacted: the two reference-script caps (34, 35) and the Leios keys (40 to
   * 48). The protocol version is followed too ({@link #enactVersion}). One constant, so the owner's
   * final list (queue Q1) is a one-line change.
   */
  public static final Set<Integer> FOLLOWED_KEYS =
      Set.of(34, 35, 40, 41, 42, 43, 44, 45, 46, 47, 48);

  private static final String[] NAMES = {
    "txFeePerByte",
    "txFeeFixed",
    "maxBBSize",
    "maxTxSize",
    "maxBHSize",
    "keyDeposit",
    "poolDeposit",
    "eMax",
    "nOpt",
    "a0",
    "rho",
    "tau",
    "d",
    "extraEntropy",
    "protocolVersion",
    "minUTxOValue",
    "minPoolCost",
    "coinsPerUTxOByte",
    "costModels",
    "prices",
    "maxTxExUnits",
    "maxBlockExUnits",
    "maxValSize",
    "collateralPercentage",
    "maxCollateralInputs",
    "poolVotingThresholds",
    "dRepVotingThresholds",
    "committeeMinSize",
    "committeeMaxTermLength",
    "govActionLifetime",
    "govActionDeposit",
    "dRepDeposit",
    "dRepActivity",
    "minFeeRefScriptCostPerByte",
    "maxRefScriptSizePerBlock",
    "maxRefScriptSizePerTx",
    "refScriptCostStride",
    "refScriptCostMultiplier",
    "maxPledgeLeverage",
    "minPoolMargin",
    "leiosAnnouncementPeriodLength",
    "leiosVotePeriodLength",
    "leiosDiffusionPeriodLength",
    "leiosCommitteeSize",
    "leiosQuorumStakeThreshold",
    "maxEndorserBlockReferencesSize",
    "maxEndorserBlockTxsSize",
    "maxEndorserBlockExecutionUnits",
    "maxRefScriptSizePerEndorserBlock",
    "perasMinCandidateBlockAge",
    "perasHealingFactor",
    "perasCertBoost",
    "perasTargetCommitteeSize",
    "perasBootstrapRound",
    "perasQuorumThresholdSafetyMargin",
    "refInputsCostPerMultiAssetPolicy", // 55 on W42; nameOfKey names it per generation
    "refInputsCostPerDatumByte"
  };

  /** Dijkstra-keyed updates skipped on a Conway-width state (no slot holds them). */
  private static final AtomicLong conwaySkippedDijkstraKeys = new AtomicLong();

  /** The {@link #conwaySkippedDijkstraKeys} count, for tests and diagnostics. */
  static long conwaySkippedDijkstraKeys() {
    return conwaySkippedDijkstraKeys.get();
  }

  private final List<byte[]> base;

  /**
   * The Conway to Dijkstra cost-model translation (Conway map to Dijkstra map), or {@code null}:
   * set only on a Conway-born base whose dijkstra genesis carries a PlutusV4 vector. A
   * Dijkstra-born base already holds that vector ({@link GenesisPParams#build}).
   */
  private final UnaryOperator<byte[]> dijkstraCostModels;

  /**
   * The Dijkstra tail entries (31-53, update keys 34-56) appended when a Conway-born state
   * translates into Dijkstra, or {@code null}: the translation then widens with {@link
   * GenesisPParams#emptyDijkstraTail()}. Set only on a Conway-width base.
   */
  private final List<byte[]> dijkstraTail;

  /**
   * The served posture captured at construction: {@code -Dcardano.bean.ratify.enact} as read by
   * {@link Enact#ratifyEnactConfigured()} when this state was built (boot or test). Captured once
   * so a later property flip cannot change what a live state's views serve mid-flight; tests that
   * need the other posture construct a state under it (or use the package-private constructor).
   */
  private final boolean ratifyEnact;

  /** Entering epoch to the enacted update maps, in enactment order. */
  private final TreeMap<Long, List<byte[]>> enacted = new TreeMap<>();

  /** Entering epoch to the protocol version [major, minor] the monitor enacted. */
  private final TreeMap<Long, byte[]> versions = new TreeMap<>();

  /**
   * Every (epoch, key) reported stale this process, for the one-log and distinct-count rule. AD17:
   * never evicted. It holds at most one id per (enacting epoch, deferred key), so it is bounded by
   * the chain's epochs times the deferred keys; evicting the oldest made a re-enacted pair (after
   * {@code discardAfter}) count again and {@link #staleDistinctTotal()} stop counting distinct
   * pairs.
   */
  private final Set<Long> seenStale = new HashSet<>();

  private long staleDistinct;
  private long foldFailures;

  /** Bumped by every change to the enacted history, so a reader can cache a decoded fold. */
  private long generation;

  /**
   * @param baseEntries the genesis entries: 54 on a Dijkstra-born chain ({@link
   *     GenesisPParams#WIDTH}), 31 on a Conway-born one ({@link GenesisPParams#CONWAY_WIDTH})
   */
  public GenesisParamState(List<byte[]> baseEntries) {
    this(baseEntries, null, null, Enact.ratifyEnactConfigured());
  }

  /**
   * @param baseEntries as {@link #GenesisParamState(List)}
   * @param dijkstraCostModels the Conway to Dijkstra cost-model translation of the staged dijkstra
   *     genesis, or {@code null} when none is staged; ignored on a Dijkstra-born base
   */
  public GenesisParamState(List<byte[]> baseEntries, UnaryOperator<byte[]> dijkstraCostModels) {
    this(baseEntries, dijkstraCostModels, null, Enact.ratifyEnactConfigured());
  }

  /**
   * As {@link #GenesisParamState(List, UnaryOperator)} with the Dijkstra tail entries (31-53,
   * keys 34-56, {@link GenesisPParams#dijkstraTail}) the Conway to Dijkstra translation appends,
   * or {@code null} for the empty tail ({@link GenesisPParams#emptyDijkstraTail()}); ignored on a
   * Dijkstra-born base.
   */
  public GenesisParamState(
      List<byte[]> baseEntries, UnaryOperator<byte[]> dijkstraCostModels, List<byte[]> dijkstraTail) {
    this(baseEntries, dijkstraCostModels, dijkstraTail, Enact.ratifyEnactConfigured());
  }

  /** Test form: the ratify.enact posture is given instead of read from the property. */
  GenesisParamState(
      List<byte[]> baseEntries,
      UnaryOperator<byte[]> dijkstraCostModels,
      List<byte[]> dijkstraTail,
      boolean ratifyEnact) {
    if (baseEntries.size() != GenesisPParams.WIDTH
        && baseEntries.size() != GenesisPParams.CONWAY_WIDTH) {
      throw new IllegalArgumentException("expected 54 or 31 entries, got " + baseEntries.size());
    }
    if (dijkstraTail != null && dijkstraTail.size() != GenesisPParams.WIDTH - GenesisPParams.CONWAY_WIDTH) {
      throw new IllegalArgumentException(
          "expected " + (GenesisPParams.WIDTH - GenesisPParams.CONWAY_WIDTH) + " Dijkstra tail entries, got "
              + dijkstraTail.size());
    }
    List<byte[]> copy = new ArrayList<>(baseEntries.size());
    for (byte[] e : baseEntries) {
      copy.add(e.clone());
    }
    this.base = List.copyOf(copy);
    boolean conway = baseEntries.size() == GenesisPParams.CONWAY_WIDTH;
    this.dijkstraCostModels = conway ? dijkstraCostModels : null;
    if (conway && dijkstraTail != null) {
      List<byte[]> tailCopy = new ArrayList<>(dijkstraTail.size());
      for (byte[] e : dijkstraTail) {
        tailCopy.add(e.clone());
      }
      this.dijkstraTail = List.copyOf(tailCopy);
    } else {
      this.dijkstraTail = null;
    }
    this.ratifyEnact = ratifyEnact;
  }

  /**
   * The parameter name of update key {@code key}, or {@code "key N"}. Reads the armed process
   * generation, so key 55 labels correctly on both lines without every diagnostic call site
   * threading one.
   */
  public static String nameOfKey(long key) {
    return nameOfKey(key, com.zw3rk.bean.ledger.conway.LeiosPrototype.active());
  }

  /**
   * The parameter name of update key {@code key} under {@code generation}, or {@code "key N"}. Key
   * 55 is {@code refInputsCostPerMultiAssetPolicy} on W42 and {@code
   * refInputsCostPerMultiAssetByte} from W49 (cardano-ledger <a
   * href="https://github.com/IntersectMBO/cardano-ledger/pull/6263">#6263</a> renamed it); every
   * other key is generation-independent.
   */
  public static String nameOfKey(long key, com.zw3rk.bean.ledger.conway.LeiosPrototype generation) {
    if (key == 55
        && generation != null
        && generation.atLeast(com.zw3rk.bean.ledger.conway.LeiosPrototype.W49)) {
      return "refInputsCostPerMultiAssetByte";
    }
    if (key == 14) {
      return "protocolVersion";
    }
    boolean gap = key >= 12 && key <= 15;
    return key >= 0 && key < NAMES.length && !gap ? NAMES[(int) key] : "key " + key;
  }

  /** The genesis entries (copies). */
  public synchronized List<byte[]> baseEntries() {
    List<byte[]> out = new ArrayList<>(base.size());
    for (byte[] e : base) {
      out.add(e.clone());
    }
    return out;
  }

  /**
   * Record the {@code ParameterChange} updates enacted entering {@code epoch}. An empty list clears
   * the epoch (a re-crossing that enacts nothing). Reports each deferred key the updates touch.
   */
  public synchronized void enact(long epoch, List<byte[]> protocolParamUpdates) {
    generation++;
    if (protocolParamUpdates.isEmpty()) {
      enacted.remove(epoch);
      return;
    }
    List<byte[]> copy = new ArrayList<>(protocolParamUpdates.size());
    for (byte[] u : protocolParamUpdates) {
      copy.add(u.clone());
    }
    enacted.put(epoch, List.copyOf(copy));
    for (byte[] update : copy) {
      try {
        validateCostModels(update);
        if (!servedFollowsEnacted()) {
          for (long key : keysOf(update)) {
            if (base.size() == GenesisPParams.WIDTH
                && GenesisPParams.indexOfUpdateKey(key) >= 0
                && !FOLLOWED_KEYS.contains((int) key)) {
              reportStale(epoch, (int) key);
            }
          }
        }
      } catch (RuntimeException unreadable) {
        foldFailures++;
        LOG.log(
            System.Logger.Level.WARNING,
            "[genesis-params] an update enacted entering epoch "
                + epoch
                + " does not decode; its keys are not checked for staleness and it is counted as a"
                + " fold failure: "
                + unreadable);
      }
    }
  }

  /**
   * Record the protocol version the monitor enacted, in force from {@code epoch}.
   *
   * @return whether this moved the epoch the Conway to Dijkstra translation applies from, so the
   *     arrays from {@code epoch} on now carry different cost models
   */
  public synchronized boolean enactVersion(long epoch, long major, long minor) {
    generation++;
    Long before = dijkstraEntryEpoch();
    versions.put(
        epoch,
        new CborWriter().writeArrayHeader(2).writeUInt(major).writeUInt(minor).toByteArray());
    return !java.util.Objects.equals(before, dijkstraEntryEpoch());
  }

  /**
   * A rollback to a point in {@code epoch} undoes every boundary after it: drop the entries above
   * it. The re-crossing, if the new fork has one, enacts again (replacing).
   */
  public synchronized void discardAfter(long epoch) {
    generation++;
    enacted.tailMap(epoch, false).clear();
    versions.tailMap(epoch, false).clear();
  }

  /**
   * Whether the served view follows every enacted key: {@code -Dcardano.bean.ratify.enact} ON (the
   * default), captured at construction. The boot-time consumers read it through {@link
   * #servedArrayFor}/{@link #staleSince}.
   */
  boolean servedFollowsEnacted() {
    return ratifyEnact;
  }

  /**
   * The N2C-served array: the base with every enacted key and the protocol version at or before
   * {@code epoch} when {@link #servedFollowsEnacted()}, else (the WS76 F2 escape hatch) the base
   * with only the followed keys and the protocol version enacted.
   */
  public synchronized byte[] servedArrayFor(long epoch) {
    return GenesisPParams.toArray(fold(epoch, !servedFollowsEnacted()));
  }

  /** The base with every enacted key and the protocol version at or before {@code epoch}. */
  public synchronized byte[] enactedArrayFor(long epoch) {
    return GenesisPParams.toArray(fold(epoch, false));
  }

  /**
   * C5-PP B1: the array the boundary into {@code epoch} would put in force if it enacts {@code
   * updates}: every enacted key before {@code epoch}, then {@code updates}, as {@link #enact}
   * followed by {@link #enactedArrayFor} would give it, without changing this state. The protocol
   * version is the one in force before {@code epoch}; the caller applies a decided hard fork.
   */
  public synchronized byte[] previewEnactedArray(long epoch, List<byte[]> updates) {
    return previewEnactedArray(epoch, updates, java.util.OptionalLong.empty());
  }

  /**
   * As {@link #previewEnactedArray(long, List)} when the boundary also enacts a hard fork to {@code
   * decidedMajor}: a crossing into Dijkstra applies the cost-model translation after {@code
   * updates}, as {@link #fold} does for a recorded crossing. The protocol version is still the one
   * in force before {@code epoch}; the caller writes the decided one.
   */
  public synchronized byte[] previewEnactedArray(
      long epoch, List<byte[]> updates, java.util.OptionalLong decidedMajor) {
    List<byte[]> out = fold(epoch - 1, false);
    boolean crossing =
        out.size() == GenesisPParams.CONWAY_WIDTH
            && majorOf(out.get(GenesisPParams.PROTOCOL_VERSION_INDEX)) < DIJKSTRA_MAJOR
            && decidedMajor.isPresent()
            && decidedMajor.getAsLong() >= DIJKSTRA_MAJOR;
    if (crossing) {
      // Widen before the boundary's updates apply, as fold does; the cost-model translation
      // still runs after them.
      expandToDijkstra(out);
    }
    for (byte[] update : updates) {
      overlay(out, update, false); // a throw: the caller has no array for that epoch
    }
    if (crossing) {
      translateCostModels(out);
    }
    try {
      out.set(
          GenesisPParams.COST_MODELS_INDEX,
          GenesisPParams.upstreamCostModels(out.get(GenesisPParams.COST_MODELS_INDEX)));
    } catch (RuntimeException unreadable) {
      // keep the entry as folded, as fold does
    }
    return GenesisPParams.toArray(out);
  }

  /**
   * The keys stale in {@code epoch}: key to the first epoch at or below it that made it stale.
   * Empty while {@link #servedFollowsEnacted()}: nothing is deferred, so nothing can be stale.
   */
  public synchronized Map<Integer, Long> staleSince(long epoch) {
    Map<Integer, Long> out = new TreeMap<>();
    if (servedFollowsEnacted()) {
      return out;
    }
    for (Map.Entry<Long, List<byte[]>> e : enacted.headMap(epoch, true).entrySet()) {
      for (byte[] update : e.getValue()) {
        try {
          for (long key : keysOf(update)) {
            if (GenesisPParams.indexOfUpdateKey(key) >= 0 && !FOLLOWED_KEYS.contains((int) key)) {
              out.putIfAbsent((int) key, e.getKey());
            }
          }
        } catch (RuntimeException unreadable) {
          // counted when it was enacted
        }
      }
    }
    return out;
  }

  /**
   * A counter that changes whenever {@link #enact}, {@link #enactVersion} or {@link #discardAfter}
   * runs.
   */
  public synchronized long generation() {
    return generation;
  }

  /** Distinct (epoch, key) pairs reported stale this process. */
  public synchronized long staleDistinctTotal() {
    return staleDistinct;
  }

  /** Updates that did not decode. */
  public synchronized long foldFailureTotal() {
    return foldFailures;
  }

  /** The epochs with an entry (for logs). */
  public synchronized List<Long> changeEpochs() {
    java.util.TreeSet<Long> all = new java.util.TreeSet<>(enacted.keySet());
    all.addAll(versions.keySet());
    return List.copyOf(all);
  }

  // ---------------------------------------------------------------------------------- internals

  private void reportStale(long epoch, int key) {
    long id = (epoch << 8) | key;
    if (!seenStale.add(id)) {
      return;
    }
    staleDistinct++;
    Set<String> who = Enact.followersOf(key);
    LOG.log(
        System.Logger.Level.WARNING,
        String.format(
            "[genesis-params] key %d (%s) enacted entering epoch %d but deferred (WS76 F2): the"
                + " B1 served value stays the genesis one; stale from epoch %d; followed elsewhere"
                + " by: %s",
            key,
            nameOfKey(key),
            epoch,
            epoch,
            who.isEmpty() ? "nothing registered" : String.join(", ", who)));
  }

  private List<byte[]> fold(long epoch, boolean followedOnly) {
    List<byte[]> out = new ArrayList<>(base);
    Long dijkstraFrom = dijkstraEntryEpoch();
    boolean translate = dijkstraFrom != null && dijkstraFrom <= epoch;
    boolean expanded = !translate;
    boolean costTranslated = !translate;
    for (Map.Entry<Long, List<byte[]>> e : enacted.headMap(epoch, true).entrySet()) {
      if (translate && !expanded && e.getKey() >= dijkstraFrom) {
        // Widen to the 54-field Dijkstra shape BEFORE the boundary's own updates apply, so a
        // Dijkstra-only key enacted entering the fork epoch lands in its slot instead of being
        // skipped past a 31-entry array. The cost-model translation still runs after them.
        expandToDijkstra(out);
        expanded = true;
      }
      if (translate && !costTranslated && e.getKey() > dijkstraFrom) {
        translateCostModels(out);
        costTranslated = true;
      }
      for (byte[] update : e.getValue()) {
        try {
          overlay(out, update, followedOnly);
        } catch (RuntimeException unreadable) {
          // reported when enacted; the fold keeps the entries it has
        }
      }
    }
    if (translate) {
      if (!expanded) {
        expandToDijkstra(out);
      }
      if (!costTranslated) {
        translateCostModels(out);
      }
    }
    Map.Entry<Long, byte[]> v = versions.floorEntry(epoch);
    if (v != null) {
      out.set(GenesisPParams.PROTOCOL_VERSION_INDEX, v.getValue());
    }
    // Upstream holds the decoded CostModels and re-encodes them when it serves them, so the served
    // bytes are in its length-threshold form whatever bytes an update carried.
    try {
      out.set(
          GenesisPParams.COST_MODELS_INDEX,
          GenesisPParams.upstreamCostModels(out.get(GenesisPParams.COST_MODELS_INDEX)));
    } catch (RuntimeException unreadable) {
      // keep the entry as folded
    }
    return out;
  }

  /** Dijkstra's protocol major: a version at or above it is past the Conway to Dijkstra fork. */
  private static final long DIJKSTRA_MAJOR =
      com.zw3rk.bean.network.protocols.era.Era.DIJKSTRA.protocolMajorLow();

  /**
   * The first entering epoch whose recorded version is at Dijkstra's major, when this state
   * translates (a Conway-born base below that major); else {@code null}.
   */
  private Long dijkstraEntryEpoch() {
    if (base.size() != GenesisPParams.CONWAY_WIDTH
        || majorOf(base.get(GenesisPParams.PROTOCOL_VERSION_INDEX)) >= DIJKSTRA_MAJOR) {
      return null;
    }
    for (Map.Entry<Long, byte[]> v : versions.entrySet()) {
      if (majorOf(v.getValue()) >= DIJKSTRA_MAJOR) {
        return v.getKey();
      }
    }
    return null;
  }

  /**
   * Upstream's Conway to Dijkstra cost-model translation, in place. The order around that
   * boundary's own enactments follows {@code upgradeDijkstraPParams} on the ratified parameters:
   * the boundary's updates first, the genesis PlutusV4 vector over them. Throws when the held map
   * does not decode; the caller's fold failure handling applies.
   */
  private void translateCostModels(List<byte[]> entries) {
    if (dijkstraCostModels == null) {
      return;
    }
    entries.set(
        GenesisPParams.COST_MODELS_INDEX,
        dijkstraCostModels.apply(entries.get(GenesisPParams.COST_MODELS_INDEX)));
  }

  /**
   * Widen a 31-entry Conway array to the 54-entry Dijkstra shape in place: append the staged
   * dijkstra-genesis tail (entries 31-53), or the empty Dijkstra tail when none is staged. No-op
   * on an array already at Dijkstra width. Serving the 31-entry array under era 7 would emit a
   * shape with no stock form (and drop every Dijkstra-keyed update past its end), so the widening
   * is unconditional at the translation.
   */
  private void expandToDijkstra(List<byte[]> entries) {
    if (entries.size() != GenesisPParams.CONWAY_WIDTH) {
      return;
    }
    List<byte[]> tail = dijkstraTail != null ? dijkstraTail : GenesisPParams.emptyDijkstraTail();
    for (byte[] e : tail) {
      entries.add(e.clone());
    }
  }

  /** The major of an encoded {@code [major, minor]}. */
  private static long majorOf(byte[] version) {
    CborReader r = new CborReader(MemorySegment.ofArray(version));
    r.readArrayHeader();
    return r.readUInt();
  }

  private static void overlay(List<byte[]> entries, byte[] update, boolean followedOnly) {
    CborReader r = new CborReader(MemorySegment.ofArray(update));
    long n = r.readMapHeader();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      long start = r.position();
      r.skipValue();
      byte[] value = r.copyBytes(start, r.position());
      int idx = GenesisPParams.indexOfUpdateKey(key);
      if (idx < 0 || (followedOnly && !FOLLOWED_KEYS.contains((int) key))) {
        continue;
      }
      if (idx >= entries.size()) {
        // A Dijkstra-keyed update (34-56) on a Conway-width state: no slot holds it, so the
        // fold keeps the entries it has. The fail-closed verdict lives in the grammar —
        // PParamUpdateGrammar refuses keys outside the era's set below decoder 12, so this
        // skip is unreachable on a well-formed Conway overlay. Counted belt-and-braces for a
        // malformed overlay that bypassed the grammar (never by exception: fold() keeps the
        // entries it has on an unreadable update).
        conwaySkippedDijkstraKeys.incrementAndGet();
        continue;
      }
      entries.set(
          idx,
          key == Enact.COST_MODELS_UPDATE_KEY
              ? CostModels.updateEncoded(entries.get(idx), value)
              : key == Enact.PERAS_BOOTSTRAP_ROUND_UPDATE_KEY
                  // The update encodes null/uint; the full array slot is []/[uint] (Enact's
                  // conversion, as its own overlay applies). Copied verbatim, StockShapes throws
                  // normalizing the served array at W42+.
                  ? Enact.strictMaybeSlot(value)
                  : value);
    }
  }

  /**
   * B1-F 7: a key-18 (cost models) value must decode as {@link CostModels} (language keys that fit
   * a {@code Word8}, int vectors). The fold keeps the vector's raw bytes, so without this a vector
   * with non-int elements would be served raw and uncounted. Throws what the decoder throws; the
   * caller counts it as a fold failure.
   */
  private static void validateCostModels(byte[] update) {
    CborReader r = new CborReader(MemorySegment.ofArray(update));
    long n = r.readMapHeader();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      if (key == Enact.COST_MODELS_UPDATE_KEY) {
        CostModels.decode(r);
      } else {
        r.skipValue();
      }
    }
  }

  private static List<Long> keysOf(byte[] update) {
    CborReader r = new CborReader(MemorySegment.ofArray(update));
    long n = r.readMapHeader();
    List<Long> keys = new ArrayList<>();
    for (long i = 0; n < 0 ? !r.tryReadBreak() : i < n; i++) {
      keys.add(r.readUInt());
      r.skipValue();
    }
    return keys;
  }
}
