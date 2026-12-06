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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.PParamUpdateGrammar;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits;
import com.zw3rk.bean.node.genesis.DijkstraGenesis.LeiosGenesisParams;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * L-GOVPARAM — the governed Leios parameters <b>per epoch</b>: the {@code dijkstra-genesis.json}
 * values, overlaid with every enacted {@code ParameterChange} that touches the nine Leios update
 * keys (cardano-ledger#6002, tags 40–48).
 *
 * <p><b>Which boundary.</b> A {@code ParameterChange} enacted at the boundary INTO epoch {@code e}
 * is in force for every slot of {@code e} and later, and for none before: enactment happens only at
 * an epoch boundary (Conway {@code EPOCH} rule), so the parameters never change mid-epoch. {@link
 * #paramsFor}{@code (e)} is that set. It is not the committee size the network seats during {@code
 * e}. Upstream stores {@code ppLeiosCommitteeSize} on the mark taken at the boundary into {@code
 * e-1} — Dijkstra SNAP runs after enactment, so that size is the one in force in {@code e-1} — and
 * {@code mkSetSnapShot} seats the committee of {@code e} from it. τ for {@code e} is {@code
 * paramsFor(e)} ({@code getCurrentThreshold}). {@link
 * com.zw3rk.bean.node.leios.LeiosProducerService#seatingParamsFor} is that split, shared by
 * the vote committee and the certificate committee. {@link #enact} is keyed by the entering epoch —
 * the same epoch the RATIFY monitor's enacted-id source is asked for when the ledger crosses into
 * it (see {@code FullNodeMain.buildRatifyMonitor}) — and {@link #paramsFor} answers for any epoch
 * by folding every entry at or below it.
 *
 * <p>Why a separate overlay rather than the served pparams array: bean serves a Conway-length
 * array, so {@code Enact.applyParameterChange} skips keys 40–48 (logged, counted). Widening the
 * served array changes the N2C wire; this reads the same enacted updates without touching it.
 *
 * <p><b>Keep-old on a key 45 above the wire ceiling</b> (owner decision 2026-10-26, Q4). Under
 * {@link LeiosPrototype#W42} an enacted {@code maxEndorserBlockReferencesSize} above {@value
 * LeiosResourceLimits#W41_MAX_EB_BYTES} cannot be used by any peer: upstream's {@code
 * guardLeiosWireLimit} calls {@code error}. Bean does not stop. The EB limits (keys 45 and 46,
 * which the graduation plan raises in step) stay at the last valid values from that epoch on, the
 * other keys follow the enactment, an ERROR is logged once per epoch, and {@link
 * #rejectedEnactmentInForce()} and {@link #rejectedEnactmentsTotal()} say so. The network's raw
 * values are kept apart ({@link #netParamsFor}), so a later enactment back under the ceiling
 * restores normal following, including the value of key 46 the rejected enactment carried. The
 * genesis file itself must still be valid (the constructor throws). Boot replay, live boundary,
 * rollback and a checkpoint restore all go through the one fold, so they give the same answer.
 *
 * <p>Idempotent under re-crossing: a rollback that re-crosses a boundary re-enacts that epoch,
 * which REPLACES its entry. Thread-safe (the follow thread writes, producer threads read).
 */
public final class LeiosParamsSchedule {

  private static final System.Logger LOG = System.getLogger(LeiosParamsSchedule.class.getName());

  private final LeiosGenesisParams genesis;
  private final long slotLengthMs;
  private final long sizeRb;

  /** The armed Leios generation: it decides which parameter values the conversion refuses. */
  private final LeiosPrototype generation;

  /** Entering epoch → the enacted {@code protocol_param_update} maps, in enactment order. */
  private final TreeMap<Long, List<byte[]>> enacted = new TreeMap<>();

  /** Entering epoch → the raw parameters in force from that epoch (derived from the above). */
  private TreeMap<Long, LeiosGenesisParams> inForce = new TreeMap<>();

  /**
   * The parameters every enactment folds onto: the genesis, until {@link #seedBase} installs the
   * array a snapshot carried. Answers for every epoch before the first entry of {@link #inForce}.
   */
  private LeiosGenesisParams base;

  /**
   * The state the enacted history is folded from: where the writer's own fold started. Genesis
   * ({@code epoch -1}) on a from-genesis boot, the snapshot base on a snapshot boot. A history
   * entry at or below {@link Origin#epoch()} is already in it. It travels with the history in the
   * checkpoint sidecar (payload v2), because the last valid EB limits at a later epoch are a
   * function of the history AND of where it started: the same history folded from the genesis file
   * gives other kept limits than folded from a snapshot that was already running on 308,000.
   */
  private Origin origin;

  /**
   * Where a history starts: the epoch whose parameters {@code net} are, the network's raw values at
   * it, and the EB limits (keys 45 and 46) bean was running on at it, which differ from {@code
   * net}'s only while a refused enactment is held.
   *
   * @param epoch the epoch of {@code net} ({@code -1}: the genesis file)
   * @param net the network's raw parameters at {@code epoch}
   * @param effRefs the {@code maxEndorserBlockReferencesSize} in force there
   * @param effTxs the {@code maxEndorserBlockTxsSize} in force there
   */
  public record Origin(long epoch, LeiosGenesisParams net, long effRefs, long effTxs) {}

  /** The network's raw value of {@link #base}: {@code base} with the keep-old limits applied. */
  private LeiosGenesisParams baseNet;

  /** The network's raw parameters per change epoch, before keep-old (see the class doc). */
  private TreeMap<Long, LeiosGenesisParams> netInForce = new TreeMap<>();

  /** The raw value of {@link #previous}, or {@code null}. */
  private LeiosGenesisParams previousNet;

  /** Entering epoch → the enactment the wire ceiling kept out (rebuilt by every install). */
  private TreeMap<Long, Rejection> rejections = new TreeMap<>();

  /**
   * Epochs whose rejection was already logged and counted, across rollbacks and replays. Never
   * shrinks: it holds one long per rejected epoch (a handful over a chain's life), and keeping them
   * is what stops a replay or a re-crossing from logging and counting an epoch twice.
   */
  private final Set<Long> reportedRejections = ConcurrentHashMap.newKeySet();

  private final AtomicLong rejectedTotal = new AtomicLong();

  /** The epoch {@link #base} is in force for ({@code -1}: the genesis, no snapshot base). */
  private long baseEpoch = -1;

  /**
   * The parameters of the epoch before {@link #baseEpoch}, from the snapshot's previous array, or
   * {@code null}: then {@link #base} answers below its epoch too. The committee of epoch {@code e}
   * is seated from the size in force in {@code e - 1}, so the snapshot's own epoch needs this.
   */
  private LeiosGenesisParams previous;

  /** The unarmed schedule: no generation cap on the wire limit. */
  public LeiosParamsSchedule(LeiosGenesisParams genesis, long slotLengthMs, long sizeRb) {
    this(genesis, slotLengthMs, sizeRb, LeiosPrototype.NONE);
  }

  /**
   * The schedule of the Leios generation {@code generation}. Under {@link LeiosPrototype#W42} a
   * {@code maxEndorserBlockReferencesSize} above 600,000 is refused ({@link
   * LeiosParams#fromDijkstraGenesis(LeiosPrototype, long, long, long, long, long, long, long, long,
   * long, long)}): in the genesis, this constructor throws, so the node does not start. In an
   * enacted update, {@link #enact} keeps the last valid EB limits and raises the alarm (owner
   * decision Q4, see the class doc); it does not throw.
   */
  public LeiosParamsSchedule(
      LeiosGenesisParams genesis, long slotLengthMs, long sizeRb, LeiosPrototype generation) {
    this.genesis = genesis;
    this.base = genesis;
    this.baseNet = genesis;
    this.origin =
        new Origin(
            -1,
            genesis,
            genesis.maxEndorserBlockReferencesSize(),
            genesis.maxEndorserBlockTxsSize());
    this.slotLengthMs = slotLengthMs;
    this.sizeRb = sizeRb;
    this.generation = java.util.Objects.requireNonNull(generation, "generation");
    derive(genesis); // validates the genesis conversion once, up front
  }

  /**
   * The Leios parameters in force during {@code epoch}. {@link LeiosParams#sizeEb()} is the limit
   * bean forges, fetches and votes by (the kept-old value while a refused enactment holds); {@link
   * LeiosParams#enactedSizeEb()} is the network's enacted value, which the header check reads.
   */
  public synchronized LeiosParams paramsFor(long epoch) {
    return derive(raw(epoch)).withEnactedSizeEb(netRaw(epoch).maxEndorserBlockReferencesSize());
  }

  /**
   * The enactment the W42 wire ceiling kept out: the entering epoch, the key, the network's value
   * and the ceiling.
   */
  public record Rejection(long epoch, int key, long value, long ceiling) {}

  /** The network's raw parameters in force during {@code epoch}, before keep-old limits. */
  public synchronized LeiosGenesisParams netParamsFor(long epoch) {
    return netRaw(epoch);
  }

  /**
   * Whether the network's latest known parameters carry a {@code maxEndorserBlockReferencesSize}
   * the wire ceiling refuses, so the EB limits are the last valid ones. The gauge the authority
   * metric reads: this schedule is then not what the network enacted.
   */
  public synchronized boolean rejectedEnactmentInForce() {
    LeiosGenesisParams latest = netInForce.isEmpty() ? baseNet : netInForce.lastEntry().getValue();
    return exceedsCeiling(latest);
  }

  /** Whether the network's parameters during {@code epoch} carry a refused key 45. */
  public synchronized boolean rejectedEnactmentInForce(long epoch) {
    return exceedsCeiling(netRaw(epoch));
  }

  /** The rejections currently in the schedule's history, by entering epoch. */
  public synchronized List<Rejection> rejections() {
    return List.copyOf(rejections.values());
  }

  /** Rejections logged and counted since boot; a replay or a re-crossing counts an epoch once. */
  public long rejectedEnactmentsTotal() {
    return rejectedTotal.get();
  }

  /**
   * PARAM-RESTORE: the schedule as one line for the boot log, the genesis parameters first and then
   * every epoch whose entry changes them, e.g. {@code {genesis: LeiosParams[...], 24:
   * LeiosParams[...]}}. The values are the ones {@link #paramsFor} answers, so an operator reads
   * the same numbers the enactment line logs.
   */
  public synchronized String describe() {
    StringBuilder out = new StringBuilder("{genesis: ").append(derive(genesis));
    if (baseEpoch >= 0) {
      out.append(", snapshot@").append(baseEpoch).append(": ").append(derive(base));
      out.append(", below it: ")
          .append(previous == null ? "current array (no previous array)" : derive(previous));
    }
    for (Map.Entry<Long, LeiosGenesisParams> e : inForce.entrySet()) {
      out.append(", ").append(e.getKey()).append(": ").append(derive(e.getValue()));
    }
    if (!rejections.isEmpty()) {
      out.append(", rejected(keep-old): ");
      for (Rejection r : rejections.values()) {
        out.append(String.format("%d: key %d=%d>%d ", r.epoch(), r.key(), r.value(), r.ceiling()));
      }
    }
    return out.append('}').toString();
  }

  /** The epochs with an entry of their own (an enactment that changed the parameters). */
  public synchronized java.util.List<Long> changeEpochs() {
    return List.copyOf(inForce.keySet());
  }

  /**
   * DIJKSTRA-REFSCRIPT-CAPS: the {@code maxRefScriptSizePerEndorserBlock} (update key 48) in force
   * during {@code epoch}, in bytes. {@link LeiosParams} does not carry it; the forge's EB packer
   * reads it here.
   */
  public synchronized long maxRefScriptSizePerEbFor(long epoch) {
    return raw(epoch).maxRefScriptSizePerEndorserBlock();
  }

  /**
   * LEI30-1: the {@code maxEndorserBlockExecutionUnits} memory budget (update key 47, first field)
   * in force during {@code epoch}. {@link LeiosParams} does not carry it; the EB forge reads it
   * here. {@link Long#MAX_VALUE} when ungoverned (non-positive): no budget, the forge packs as
   * before.
   */
  public synchronized long maxEbExUnitsMemFor(long epoch) {
    long mem = raw(epoch).maxEndorserBlockExecutionUnitsMemory();
    return mem <= 0 ? Long.MAX_VALUE : mem;
  }

  /**
   * LEI30-1: the {@code maxEndorserBlockExecutionUnits} steps budget (update key 47, second field)
   * in force during {@code epoch}. As {@link #maxEbExUnitsMemFor}: {@link Long#MAX_VALUE} when
   * ungoverned.
   */
  public synchronized long maxEbExUnitsStepsFor(long epoch) {
    long steps = raw(epoch).maxEndorserBlockExecutionUnitsSteps();
    return steps <= 0 ? Long.MAX_VALUE : steps;
  }

  /**
   * Record the {@code ParameterChange} updates enacted entering {@code epoch} (any other keys in
   * the maps are typed and ignored here, see {@link #applyUpdate}). An empty list clears the epoch
   * — a re-crossing that enacts nothing.
   */
  public synchronized void enact(long epoch, List<byte[]> protocolParamUpdates) {
    LeiosParams before = paramsFor(epoch);
    // Fold into a candidate first: an update set bean cannot convert (a 0 ms period, τ = 0/1)
    // throws here and leaves both the stored lists and the parameters in force as they were, so it
    // cannot poison every later enactment.
    TreeMap<Long, List<byte[]>> candidate = new TreeMap<>(enacted);
    if (protocolParamUpdates.isEmpty()) {
      candidate.remove(epoch);
    } else {
      candidate.put(epoch, List.copyOf(protocolParamUpdates));
    }
    install(candidate, baseNet, baseEpoch);
    LeiosParams after = paramsFor(epoch);
    if (!after.equals(before)) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🌿 [leios] enacted parameter change in force from epoch %d: %s (was %s); the"
                  + " dijkstra-genesis file says %s",
              epoch, after, before, derive(genesis)));
    }
  }

  /** The raw parameters in force during {@code epoch}. Caller holds the lock. */
  private LeiosGenesisParams raw(long epoch) {
    Map.Entry<Long, LeiosGenesisParams> e = inForce.floorEntry(epoch);
    if (e != null) {
      return e.getValue();
    }
    return previous != null && epoch < baseEpoch ? previous : base;
  }

  /** The network's raw parameters in force during {@code epoch}. Caller holds the lock. */
  private LeiosGenesisParams netRaw(long epoch) {
    Map.Entry<Long, LeiosGenesisParams> e = netInForce.floorEntry(epoch);
    if (e != null) {
      return e.getValue();
    }
    return previousNet != null && epoch < baseEpoch ? previousNet : baseNet;
  }

  private static LeiosGenesisParams withEbLimits(LeiosGenesisParams p, long refs, long txs) {
    return new LeiosGenesisParams(
        p.announcementPeriodMs(),
        p.votePeriodMs(),
        p.diffusionPeriodMs(),
        p.committeeSize(),
        p.quorumThreshold(),
        refs,
        txs,
        p.maxEndorserBlockExecutionUnitsMemory(),
        p.maxEndorserBlockExecutionUnitsSteps(),
        p.maxRefScriptSizePerEndorserBlock());
  }

  private boolean exceedsCeiling(LeiosGenesisParams p) {
    return generation.atLeast(LeiosPrototype.W42)
        && p.maxEndorserBlockReferencesSize() > LeiosResourceLimits.W41_MAX_EB_BYTES;
  }

  /**
   * {@code net} as this node runs it: unchanged, or, when its key 45 is above the wire ceiling,
   * with the EB limits (keys 45 and 46, which graduate together) of {@code lastValid}.
   */
  private LeiosGenesisParams limited(LeiosGenesisParams net, LeiosGenesisParams lastValid) {
    if (!exceedsCeiling(net)) {
      return net;
    }
    return new LeiosGenesisParams(
        net.announcementPeriodMs(),
        net.votePeriodMs(),
        net.diffusionPeriodMs(),
        net.committeeSize(),
        net.quorumThreshold(),
        lastValid.maxEndorserBlockReferencesSize(),
        lastValid.maxEndorserBlockTxsSize(),
        net.maxEndorserBlockExecutionUnitsMemory(),
        net.maxEndorserBlockExecutionUnitsSteps(),
        net.maxRefScriptSizePerEndorserBlock());
  }

  /**
   * Fold {@code candidate} over {@code newBase} and, only if the result converts, make all three
   * the schedule's state. Entries at or below {@code newBaseEpoch} are already in the base (a
   * snapshot's array is the parameters in force during its epoch) and are not applied again. Any
   * failure (an update that does not decode, a value the conversion refuses, or a base above the
   * W42 wire ceiling whose last valid limits cannot be established, see {@link #lastValidFor})
   * leaves the schedule exactly as it was.
   */
  private void install(
      TreeMap<Long, List<byte[]>> candidate, LeiosGenesisParams newBase, long newBaseEpoch) {
    install(candidate, newBase, newBaseEpoch, previousNet, true, origin);
  }

  private void install(
      TreeMap<Long, List<byte[]>> candidate,
      LeiosGenesisParams newBaseNet,
      long newBaseEpoch,
      LeiosGenesisParams newPreviousNet,
      boolean commit,
      Origin originIn) {
    TreeMap<Long, LeiosGenesisParams> next = new TreeMap<>();
    TreeMap<Long, LeiosGenesisParams> nextNet = new TreeMap<>();
    TreeMap<Long, Rejection> nextRejections = new TreeMap<>();
    // A history's origin is checked against the base on every seed, not only above the ceiling.
    if (originIn != null) {
      checkOriginExplainsBase(candidate, newBaseNet, newBaseEpoch, originIn);
    }
    // A base above the ceiling falls back to the limits that were last valid at its epoch: the
    // history's origin folded with the history up to it, else the previous array. Neither:
    // refuse. A null origin is a fresh seed with no history: the base is its own origin.
    LeiosGenesisParams effBase =
        exceedsCeiling(newBaseNet)
            ? limited(
                newBaseNet,
                lastValidFor(candidate, newBaseNet, newBaseEpoch, newPreviousNet, originIn))
            : newBaseNet;
    Origin newOrigin =
        originIn != null
            ? originIn
            : new Origin(
                newBaseEpoch,
                newBaseNet,
                effBase.maxEndorserBlockReferencesSize(),
                effBase.maxEndorserBlockTxsSize());
    LeiosGenesisParams p = effBase;
    LeiosGenesisParams net = newBaseNet;
    derive(p);
    if (newBaseEpoch >= 0 && exceedsCeiling(newBaseNet)) {
      nextRejections.put(newBaseEpoch, rejectionOf(newBaseEpoch, newBaseNet));
    }
    for (Map.Entry<Long, List<byte[]>> e : candidate.entrySet()) {
      if (e.getKey() <= newBaseEpoch) {
        continue;
      }
      LeiosGenesisParams net0 = net;
      LeiosGenesisParams qNet = net;
      for (byte[] update : e.getValue()) {
        qNet = applyUpdate(qNet, update);
      }
      if (qNet.equals(net)) {
        continue;
      }
      net = qNet;
      nextNet.put(e.getKey(), qNet);
      // A rejection is an update that SETS key 45 above the ceiling. A later update that leaves
      // key 45 alone (the raw state still exceeds) is not one; the in-force gauge says that.
      if (exceedsCeiling(qNet)
          && qNet.maxEndorserBlockReferencesSize() != net0.maxEndorserBlockReferencesSize()) {
        nextRejections.put(e.getKey(), rejectionOf(e.getKey(), qNet));
      }
      LeiosGenesisParams q = limited(qNet, p);
      if (!q.equals(p)) {
        next.put(e.getKey(), q);
        p = q;
      }
    }
    derive(p); // an enacted set bean cannot convert must fail here, not at a vote
    LeiosGenesisParams newPrevious =
        newPreviousNet == null
            ? null
            : exceedsCeiling(newPreviousNet)
                ? limited(
                    newPreviousNet,
                    lastValidFor(candidate, newPreviousNet, newBaseEpoch - 1, null, originIn))
                : newPreviousNet;
    if (newPrevious != null) {
      derive(newPrevious);
    }
    if (!commit) {
      return;
    }
    enacted.clear();
    enacted.putAll(candidate);
    inForce = next;
    netInForce = nextNet;
    rejections = nextRejections;
    base = effBase;
    baseNet = newBaseNet;
    baseEpoch = newBaseEpoch;
    previous = newPrevious;
    previousNet = newPreviousNet;
    origin = newOrigin;
    reportRejections();
  }

  /**
   * W43 nit (1): a history's {@code origin} must lie at or before the base's epoch, and the history
   * folded from it up to that epoch must reproduce the base's raw keys 45 and 46. Else the origin
   * is not where this history started (a sidecar of another fork or a later epoch) and adopting it
   * would carry limits the base does not explain. Throws, leaving the schedule as it was.
   */
  private void checkOriginExplainsBase(
      TreeMap<Long, List<byte[]>> candidate,
      LeiosGenesisParams baseNet,
      long baseEpoch,
      Origin origin) {
    if (origin.epoch() > baseEpoch) {
      throw new IllegalStateException(
          "the parameter-history origin (epoch "
              + origin.epoch()
              + ") is ahead of the base (epoch "
              + baseEpoch
              + "): it is not where this history started. Refusing the sidecar; a fresh fold"
              + " rebuilds it");
    }
    LeiosGenesisParams net = origin.net();
    for (Map.Entry<Long, List<byte[]>> e :
        candidate.subMap(origin.epoch(), false, baseEpoch, true).entrySet()) {
      for (byte[] update : e.getValue()) {
        net = applyUpdate(net, update);
      }
    }
    if (net.maxEndorserBlockReferencesSize() != baseNet.maxEndorserBlockReferencesSize()
        || net.maxEndorserBlockTxsSize() != baseNet.maxEndorserBlockTxsSize()) {
      throw new IllegalStateException(
          "the parameter history folded from its origin (epoch "
              + origin.epoch()
              + ") gives maxEndorserBlockReferencesSize="
              + net.maxEndorserBlockReferencesSize()
              + " / maxEndorserBlockTxsSize="
              + net.maxEndorserBlockTxsSize()
              + " at epoch "
              + baseEpoch
              + ", but the base carries "
              + baseNet.maxEndorserBlockReferencesSize()
              + " / "
              + baseNet.maxEndorserBlockTxsSize()
              + ". Refusing the seed: the sidecar is not this snapshot's history");
    }
  }

  /**
   * The EB limits that were last valid at {@code epoch}, for a snapshot array {@code wanted} that
   * the wire ceiling refuses. First the history's {@code origin} folded with the enacted history
   * from the origin's epoch to {@code epoch}, provided that fold explains the array (its network
   * values for keys 45 and 46 equal the array's). The origin carries the limits bean was running on
   * where the history started, so a history written by a snapshot-booted node folds onto the
   * snapshot's limits, not onto the genesis file's. Else the previous array, if it is under the
   * ceiling. Else nothing is known and the seed is refused: guessing the limits would weaken the
   * header and EB checks, and the node would disagree with itself across a restart.
   *
   * @param origin where the history starts; {@code null}: no history, only the previous array
   * @throws IllegalStateException when the last valid limits cannot be established
   */
  private LeiosGenesisParams lastValidFor(
      TreeMap<Long, List<byte[]>> candidate,
      LeiosGenesisParams wanted,
      long epoch,
      LeiosGenesisParams previousArray,
      Origin origin) {
    if (origin != null && epoch >= origin.epoch()) {
      LeiosGenesisParams net = origin.net();
      LeiosGenesisParams eff = withEbLimits(net, origin.effRefs(), origin.effTxs());
      for (Map.Entry<Long, List<byte[]>> e :
          candidate.subMap(origin.epoch(), false, epoch, true).entrySet()) {
        LeiosGenesisParams q = net;
        for (byte[] update : e.getValue()) {
          q = applyUpdate(q, update);
        }
        net = q;
        eff = limited(q, eff);
      }
      if (net.maxEndorserBlockReferencesSize() == wanted.maxEndorserBlockReferencesSize()
          && net.maxEndorserBlockTxsSize() == wanted.maxEndorserBlockTxsSize()) {
        return eff;
      }
    }
    if (previousArray != null && !exceedsCeiling(previousArray)) {
      return previousArray;
    }
    throw new IllegalStateException(
        "a snapshot parameter array carries maxEndorserBlockReferencesSize="
            + wanted.maxEndorserBlockReferencesSize()
            + " above the wire ceiling "
            + LeiosResourceLimits.W41_MAX_EB_BYTES
            + " and the last valid EB limits cannot be established: the enacted history up to epoch"
            + " "
            + epoch
            + " does not explain it and there is no previous array under the ceiling."
            + " Refusing, rather than guess the limits");
  }

  private Rejection rejectionOf(long epoch, LeiosGenesisParams net) {
    return new Rejection(
        epoch, 45, net.maxEndorserBlockReferencesSize(), LeiosResourceLimits.W41_MAX_EB_BYTES);
  }

  /**
   * ERROR once per epoch for each enactment the ceiling kept out, and the counter. An epoch already
   * reported (a replay, a rollback that re-crosses it) is neither logged nor counted again.
   */
  private void reportRejections() {
    for (Rejection r : rejections.values()) {
      if (!reportedRejections.add(r.epoch())) {
        continue;
      }
      rejectedTotal.incrementAndGet();
      LeiosParams kept = paramsFor(r.epoch());
      LOG.log(
          System.Logger.Level.ERROR,
          String.format(
              "🌿 [leios] REJECTED ENACTMENT entering epoch %d: update key %d"
                  + " (maxEndorserBlockReferencesSize) = %d exceeds the LeiosFetch wire ceiling %d"
                  + " (maxLeiosEbBytesSize); upstream's guardLeiosWireLimit would stop the node."
                  + " Bean keeps running on the last valid EB limits (S_EB=%d B, S_EB-tx=%d B)"
                  + " from this epoch on; the other enacted keys are followed. A later enactment"
                  + " at or under the ceiling restores normal following.",
              r.epoch(), r.key(), r.value(), r.ceiling(), kept.sizeEb(), kept.sizeEbTx()));
    }
  }

  /**
   * PARAM-RESTORE: whether {@link #restore} of {@code history} would succeed, without changing
   * anything (the check a checkpoint resume makes before it keeps the overlay). It folds onto the
   * base the schedule has NOW, which on a snapshot boot is the genesis until the snapshot seeds it.
   *
   * <p>The genesis-base dry run equals the real restore (onto the snapshot base) only while {@code
   * derive}'s guards are per-field: each enacted set is converted on its own, so a set that
   * converts on one base converts on the other. A guard that read two fields together (for example
   * a bound between the announcement and vote periods) could pass here and fail at the real
   * restore, which then aborts the boot ({@link ParamRestore#apply}). Keep derive per-field, or
   * make this check fold onto the snapshot base.
   * Also (C5 nit 3, no change): {@code install} derives only the final fold, so an intermediate
   * entry that fails derive but is overridden by a later one throws only at {@code paramsFor} of
   * that epoch.
   *
   * @throws RuntimeException the one {@link #restore} would throw
   */
  public synchronized void checkRestore(EnactedParamHistory history) {
    install(new TreeMap<>(history.entries()), baseNet, baseEpoch, previousNet, false, origin);
  }

  /**
   * As above for a sidecar's history and the {@code historyOrigin} it was folded from: the dry run
   * starts at that origin, so it is the same fold the seed and the restore make, and a history that
   * cannot be folded from its own origin is refused here, before the overlay is kept.
   */
  public synchronized void checkRestore(EnactedParamHistory history, Origin historyOrigin) {
    install(
        new TreeMap<>(history.entries()),
        historyOrigin.net(),
        historyOrigin.epoch(),
        null,
        false,
        historyOrigin);
  }

  /** The state the enacted history is folded from; written with it into the checkpoint sidecar. */
  public synchronized Origin origin() {
    return origin;
  }

  /**
   * PARAM-RESTORE: start from the parameters a snapshot's array carried for {@code epoch} (the
   * snapshot's epoch) instead of the genesis file. They answer for {@code epoch} and every epoch
   * before it; enactments after {@code epoch} fold onto them. An array above the W42 wire ceiling
   * takes the last valid EB limits from the history or the previous array ({@link #lastValidFor});
   * with neither, this throws and leaves the schedule as it was.
   */
  public synchronized void seedBase(long epoch, LeiosGenesisParams snapshotParams) {
    seedBase(epoch, snapshotParams, null);
  }

  /**
   * As above, with the parameters of the epoch before {@code epoch} (the snapshot's previous
   * array). They answer for every epoch below {@code epoch}, which is what seats the committee of
   * {@code epoch} itself. {@code null}: the current array answers below too.
   */
  public synchronized void seedBase(
      long epoch, LeiosGenesisParams snapshotParams, LeiosGenesisParams previousParams) {
    seedBase(epoch, snapshotParams, previousParams, null);
  }

  /**
   * As above, with the enacted history a TRUST resume restores ({@code null}: keep what the
   * schedule holds). The history is installed in the same step as the base, so a base above the
   * wire ceiling can take the last valid limits from the entries at or below its epoch.
   */
  public synchronized void seedBase(
      long epoch,
      LeiosGenesisParams snapshotParams,
      LeiosGenesisParams previousParams,
      EnactedParamHistory history) {
    seedBase(epoch, snapshotParams, previousParams, history, null);
  }

  /**
   * As above, with the {@code historyOrigin} the history was folded from (a sidecar's). {@code
   * null} with a history: the schedule's own origin. {@code null} without one: the snapshot base is
   * the origin from here on.
   */
  public synchronized void seedBase(
      long epoch,
      LeiosGenesisParams snapshotParams,
      LeiosGenesisParams previousParams,
      EnactedParamHistory history,
      Origin historyOrigin) {
    install(
        history == null ? new TreeMap<>(enacted) : new TreeMap<>(history.entries()),
        snapshotParams,
        epoch,
        previousParams,
        true,
        history == null ? null : historyOrigin != null ? historyOrigin : origin);
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🌿 [leios] governed parameters seeded from the snapshot array for epoch %d: %s"
                + " (below it: %s)",
            epoch,
            derive(base),
            previous == null
                ? "no previous array, the current one answers"
                : derive(previous).toString()));
  }

  /**
   * PARAM-RESTORE: replace the enacted history with {@code history} (a checkpoint's), folded onto
   * the current base. Atomic: a history that does not decode or convert leaves the schedule as it
   * was and throws. An enactment above the wire ceiling in the history is kept out (Q4), not an
   * error.
   */
  public synchronized void restore(EnactedParamHistory history) {
    restore(history, origin);
  }

  /** As above, folding from the {@code historyOrigin} the sidecar carried. */
  public synchronized void restore(EnactedParamHistory history, Origin historyOrigin) {
    install(new TreeMap<>(history.entries()), baseNet, baseEpoch, previousNet, true, historyOrigin);
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🌿 [leios] governed parameters restored from the checkpoint: %d enacted epoch(s)",
            history.size()));
  }

  /** The enacted history at or below {@code epoch}: what a checkpoint settled at it may keep. */
  public synchronized EnactedParamHistory snapshotHistory(long epoch) {
    return EnactedParamHistory.of(enacted).upTo(epoch);
  }

  /**
   * PARAM-RESTORE: a rollback to a point in {@code epoch} undoes every boundary after it. Drops
   * the entries above {@code epoch}; the re-crossing, if the new fork has one, enacts again
   * (replacing). If the remaining history does not convert, nothing changes and a WARNING says so.
   */
  public synchronized void discardAfter(long epoch) {
    if (enacted.isEmpty() || enacted.lastKey() <= epoch) {
      return;
    }
    TreeMap<Long, List<byte[]>> candidate = new TreeMap<>(enacted.headMap(epoch, true));
    try {
      install(candidate, baseNet, baseEpoch);
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 [leios] rollback to epoch " + epoch + " could not drop the later enactments: " + e);
    }
  }

  /**
   * AD47: the quorum threshold as {@code [numerator, denominator]} longs. A valid enacted {@code
   * UnitInterval} may carry {@code Word64} terms above {@code 2^63 - 1} (reduced terms kept as
   * {@link java.math.BigInteger}); {@code longValueExact} threw there, which refused the whole
   * boundary's Leios update and left the old τ in force while the chain followed the new one. When
   * the terms do not fit, the ratio is re-expressed over {@code 2^62} with the numerator rounded UP,
   * so the quorum test (a BigInteger-safe cross-multiplication) never accepts less than the exact
   * threshold; the threshold moves by less than {@code 2^-62}, far below one lovelace of the total
   * stake. A threshold outside (0, 1] is left to {@link LeiosParams}' fraction check, as before.
   */
  static long[] quorumTerms(Ratio q) {
    java.math.BigInteger n = q.numerator();
    java.math.BigInteger d = q.denominator();
    if (n.bitLength() <= 63 && d.bitLength() <= 63) {
      return new long[] {n.longValue(), d.longValue()};
    }
    if (n.signum() <= 0 || n.compareTo(d) > 0) {
      throw new IllegalArgumentException("τ must be a fraction in (0,1], got " + n + "/" + d);
    }
    java.math.BigInteger den = java.math.BigInteger.ONE.shiftLeft(62);
    java.math.BigInteger[] qr = n.multiply(den).divideAndRemainder(d);
    java.math.BigInteger num = qr[1].signum() == 0 ? qr[0] : qr[0].add(java.math.BigInteger.ONE);
    return new long[] {num.longValueExact(), den.longValueExact()};
  }

  private LeiosParams derive(LeiosGenesisParams p) {
    return LeiosParams.fromDijkstraGenesis(
        generation,
        p.announcementPeriodMs(),
        p.votePeriodMs(),
        p.diffusionPeriodMs(),
        p.committeeSize(),
        quorumTerms(p.quorumThreshold())[0],
        quorumTerms(p.quorumThreshold())[1],
        p.maxEndorserBlockReferencesSize(),
        p.maxEndorserBlockTxsSize(),
        sizeRb,
        slotLengthMs);
  }

  /**
   * Overlay one {@code protocol_param_update} map's Leios keys onto {@code p}. Value types follow
   * cardano-ledger {@code Dijkstra/PParams.hs}: 40–42 {@code Milliseconds32}, 43 {@code Word16}, 44
   * {@code UnitInterval} ({@code #6.30([n, d])}), 45/46/48 {@code Word32}, 47 {@code ExUnits}
   * {@code [mem, steps]}. Every other key is typed and ignored.
   *
   * <p>The update is read by {@link PParamUpdateGrammar}, the one typed reader the transaction gate
   * and σ's reader of the same enacted updates ({@code EnactedParamUpdate}) use, so the three agree
   * on what an update is. The era of the proposal is not kept with the bytes, so it reads at {@link
   * PParamUpdateGrammar#storedRules()}: {@link PParamUpdateGrammar.Rules#STORED} until a successful
   * W42 arm, and {@link PParamUpdateGrammar.Rules#STORED_W41} after it. The threshold is a {@code
   * BoundedRatio} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:295, :544-545}
   * at {@code a8202cd7f3}): tag 30 over a list in either length form of exactly two terms, any
   * integer below decoder version 12 and a {@code Word64} from it, and the value is {@code n % d},
   * reduced, with the sign on the numerator ({@code BaseTypes.hs:396-403, :419-428}; {@code
   * libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168}; {@code
   * Decoding/DecCBOR.hs:263-272}). The execution units are a record of two fields in a definite
   * list or an indefinite one closed by its break ({@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/Plutus/ExUnits.hs:208-226}). An earlier reader here
   * took a definite pair of unsigned terms only, and so applied none of an update that spelled the
   * threshold with negative or bignum terms, or either field in an indefinite list.
   *
   * @throws RuntimeException when the map does not decode
   */
  static LeiosGenesisParams applyUpdate(LeiosGenesisParams p, byte[] protocolParamUpdate) {
    Overlay fields = new Overlay(p);
    PParamUpdateGrammar.read(
        new CborReader(MemorySegment.ofArray(protocolParamUpdate)),
        PParamUpdateGrammar.storedRules(),
        fields);
    return fields.params();
  }

  /** Update key 47, {@code maxEndorserBlockExecutionUnits}. */
  private static final int EB_EX_UNITS_KEY = 47;

  /** Keeps the Leios keys the typed reader reports, over the values of the base. */
  private static final class Overlay implements PParamUpdateGrammar.Sink {
    private long announce;
    private long vote;
    private long diffuse;
    private long committee;
    private Ratio quorum;
    private long refs;
    private long txs;
    private long mem;
    private long steps;
    private long refScripts;

    Overlay(LeiosGenesisParams base) {
      announce = base.announcementPeriodMs();
      vote = base.votePeriodMs();
      diffuse = base.diffusionPeriodMs();
      committee = base.committeeSize();
      quorum = base.quorumThreshold();
      refs = base.maxEndorserBlockReferencesSize();
      txs = base.maxEndorserBlockTxsSize();
      mem = base.maxEndorserBlockExecutionUnitsMemory();
      steps = base.maxEndorserBlockExecutionUnitsSteps();
      refScripts = base.maxRefScriptSizePerEndorserBlock();
    }

    LeiosGenesisParams params() {
      return new LeiosGenesisParams(
          announce, vote, diffuse, committee, quorum, refs, txs, mem, steps, refScripts);
    }

    @Override
    public void word(long key, long value) {
      switch ((int) key) {
        case 40 -> announce = value;
        case 41 -> vote = value;
        case 42 -> diffuse = value;
        case 43 -> committee = value;
        case 45 -> refs = value;
        case 46 -> txs = value;
        case 48 -> refScripts = value;
        default -> {} // not a Leios key
      }
    }

    @Override
    public void ratio(long key, BigInteger numerator, BigInteger denominator) {
      if (key == 44) {
        quorum = new Ratio(numerator, denominator);
      }
    }

    /**
     * The reader frames the record and judges both fields; the sink is not told their values, so
     * the two of key 47 are read back from the bytes each field consumed.
     */
    @Override
    public void record(CborReader r, long key, Runnable first, Runnable second) {
      boolean exUnits = key == EB_EX_UNITS_KEY;
      PParamUpdateGrammar.Sink.super.record(
          r,
          key,
          exUnits ? () -> mem = judgedWord(r, first) : first,
          exUnits ? () -> steps = judgedWord(r, second) : second);
    }

    /** The unsigned integer {@code field} reads at {@code r}'s cursor, at most {@code 2^63 - 1}. */
    private static long judgedWord(CborReader r, Runnable field) {
      long start = r.position();
      field.run();
      return new CborReader(MemorySegment.ofArray(r.copyBytes(start, r.position()))).readUInt();
    }
  }
}
