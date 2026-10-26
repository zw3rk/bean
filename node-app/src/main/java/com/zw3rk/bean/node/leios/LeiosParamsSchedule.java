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
import com.zw3rk.bean.node.genesis.DijkstraGenesis.LeiosGenesisParams;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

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
   * long, long)}): in the genesis, this constructor throws, so the node does not start; in an
   * enacted update, {@link #enact} throws and keeps the parameters in force.
   */
  public LeiosParamsSchedule(
      LeiosGenesisParams genesis, long slotLengthMs, long sizeRb, LeiosPrototype generation) {
    this.genesis = genesis;
    this.base = genesis;
    this.slotLengthMs = slotLengthMs;
    this.sizeRb = sizeRb;
    this.generation = java.util.Objects.requireNonNull(generation, "generation");
    derive(genesis); // validates the genesis conversion once, up front
  }

  /** The Leios parameters in force during {@code epoch}. */
  public synchronized LeiosParams paramsFor(long epoch) {
    return derive(raw(epoch));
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
    install(candidate, base, baseEpoch);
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

  /**
   * Fold {@code candidate} over {@code newBase} and, only if the result converts, make all three
   * the schedule's state. Entries at or below {@code newBaseEpoch} are already in the base (a
   * snapshot's array is the parameters in force during its epoch) and are not applied again. Any
   * failure (an update that does not decode, a value the conversion or the W42 wire guard
   * refuses) leaves the schedule exactly as it was.
   */
  private void install(
      TreeMap<Long, List<byte[]>> candidate, LeiosGenesisParams newBase, long newBaseEpoch) {
    install(candidate, newBase, newBaseEpoch, previous, true);
  }

  private void install(
      TreeMap<Long, List<byte[]>> candidate,
      LeiosGenesisParams newBase,
      long newBaseEpoch,
      LeiosGenesisParams newPrevious,
      boolean commit) {
    TreeMap<Long, LeiosGenesisParams> next = new TreeMap<>();
    LeiosGenesisParams p = newBase;
    derive(p);
    for (Map.Entry<Long, List<byte[]>> e : candidate.entrySet()) {
      if (e.getKey() <= newBaseEpoch) {
        continue;
      }
      LeiosGenesisParams q = p;
      for (byte[] update : e.getValue()) {
        q = applyUpdate(q, update);
      }
      if (!q.equals(p)) {
        next.put(e.getKey(), q);
        p = q;
      }
    }
    derive(p); // an enacted set bean cannot convert must fail here, not at a vote
    if (newPrevious != null) {
      derive(newPrevious);
    }
    if (!commit) {
      return;
    }
    enacted.clear();
    enacted.putAll(candidate);
    inForce = next;
    base = newBase;
    baseEpoch = newBaseEpoch;
    previous = newPrevious;
  }

  /**
   * PARAM-RESTORE: whether {@link #restore} of {@code history} would succeed, without changing
   * anything (the check a checkpoint resume makes before it keeps the overlay). It folds onto the
   * base the schedule has NOW, which on a snapshot boot is the genesis until the snapshot seeds it.
   *
   * @throws RuntimeException the one {@link #restore} would throw
   */
  public synchronized void checkRestore(EnactedParamHistory history) {
    install(new TreeMap<>(history.entries()), base, baseEpoch, previous, false);
  }

  /**
   * PARAM-RESTORE: start from the parameters a snapshot's array carried for {@code epoch} (the
   * snapshot's epoch) instead of the genesis file. They answer for {@code epoch} and every epoch
   * before it; enactments after {@code epoch} fold onto them. A value the conversion refuses
   * (above the W42 wire limit) throws and leaves the schedule as it was.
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
    install(new TreeMap<>(enacted), snapshotParams, epoch, previousParams, true);
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🌿 [leios] governed parameters seeded from the snapshot array for epoch %d: %s"
                + " (below it: %s)",
            epoch,
            derive(snapshotParams),
            previousParams == null
                ? "no previous array, the current one answers"
                : derive(previousParams).toString()));
  }

  /**
   * PARAM-RESTORE: replace the enacted history with {@code history} (a checkpoint's), folded onto
   * the current base. Atomic: a history that does not decode or convert leaves the schedule as it
   * was and throws.
   */
  public synchronized void restore(EnactedParamHistory history) {
    install(new TreeMap<>(history.entries()), base, baseEpoch);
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
      install(candidate, base, baseEpoch);
    } catch (RuntimeException e) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 [leios] rollback to epoch " + epoch + " could not drop the later enactments: " + e);
    }
  }

  private LeiosParams derive(LeiosGenesisParams p) {
    return LeiosParams.fromDijkstraGenesis(
        generation,
        p.announcementPeriodMs(),
        p.votePeriodMs(),
        p.diffusionPeriodMs(),
        p.committeeSize(),
        p.quorumThreshold().numerator().longValueExact(),
        p.quorumThreshold().denominator().longValueExact(),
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
