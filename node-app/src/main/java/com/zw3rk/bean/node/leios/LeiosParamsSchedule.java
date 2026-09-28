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
import com.zw3rk.bean.consensus.leios.LeiosParams;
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
 * is in force for every slot of {@code e} and later, and for none before: enactment happens only
 * at an epoch boundary (Conway {@code EPOCH} rule), so the parameters never change mid-epoch.
 * {@link #paramsFor}{@code (e)} is that set. It is not the committee size the network seats
 * during {@code e}. Upstream stores {@code ppLeiosCommitteeSize} on the mark taken at the
 * boundary into {@code e-1} — Dijkstra SNAP runs after enactment, so that size is the one in
 * force in {@code e-1} — and {@code mkSetSnapShot} seats the committee of {@code e} from it. τ
 * for {@code e} is {@code paramsFor(e)} ({@code getCurrentThreshold}). {@link
 * com.zw3rk.bean.node.leios.LeiosProducerService#seatingParamsFor} is that split, shared by
 * the vote committee and the certificate committee. {@link #enact} is keyed by the entering
 * epoch — the same epoch the RATIFY monitor's enacted-id source is asked for when the ledger
 * crosses into it (see {@code FullNodeMain.buildRatifyMonitor}) — and {@link #paramsFor} answers
 * for any epoch by folding every entry at or below it.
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

  /** Entering epoch → the enacted {@code protocol_param_update} maps, in enactment order. */
  private final TreeMap<Long, List<byte[]>> enacted = new TreeMap<>();

  /** Entering epoch → the raw parameters in force from that epoch (derived from the above). */
  private TreeMap<Long, LeiosGenesisParams> inForce = new TreeMap<>();

  public LeiosParamsSchedule(LeiosGenesisParams genesis, long slotLengthMs, long sizeRb) {
    this.genesis = genesis;
    this.slotLengthMs = slotLengthMs;
    this.sizeRb = sizeRb;
    derive(genesis); // validates the genesis conversion once, up front
  }

  /** The Leios parameters in force during {@code epoch}. */
  public synchronized LeiosParams paramsFor(long epoch) {
    Map.Entry<Long, LeiosGenesisParams> e = inForce.floorEntry(epoch);
    return derive(e == null ? genesis : e.getValue());
  }

  /**
   * DIJKSTRA-REFSCRIPT-CAPS: the {@code maxRefScriptSizePerEndorserBlock} (update key 48) in force
   * during {@code epoch}, in bytes. {@link LeiosParams} does not carry it; the forge's EB packer
   * reads it here.
   */
  public synchronized long maxRefScriptSizePerEbFor(long epoch) {
    Map.Entry<Long, LeiosGenesisParams> e = inForce.floorEntry(epoch);
    return (e == null ? genesis : e.getValue()).maxRefScriptSizePerEndorserBlock();
  }

  /**
   * Record the {@code ParameterChange} updates enacted entering {@code epoch} (any other keys in
   * the maps are ignored here). An empty list clears the epoch — a re-crossing that enacts nothing.
   */
  public synchronized void enact(long epoch, List<byte[]> protocolParamUpdates) {
    LeiosParams before = paramsFor(epoch);
    if (protocolParamUpdates.isEmpty()) {
      enacted.remove(epoch);
    } else {
      enacted.put(epoch, List.copyOf(protocolParamUpdates));
    }
    TreeMap<Long, LeiosGenesisParams> next = new TreeMap<>();
    LeiosGenesisParams p = genesis;
    for (Map.Entry<Long, List<byte[]>> e : enacted.entrySet()) {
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
    inForce = next;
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

  private LeiosParams derive(LeiosGenesisParams p) {
    return LeiosParams.fromDijkstraGenesis(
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
   * cardano-ledger {@code Dijkstra/PParams.hs}: 40–42 {@code Milliseconds32}, 43 {@code Word16},
   * 44 {@code UnitInterval} ({@code #6.30([n, d])}), 45/46/48 {@code Word32}, 47 {@code ExUnits}
   * {@code [mem, steps]}. Every other key is skipped.
   */
  static LeiosGenesisParams applyUpdate(LeiosGenesisParams p, byte[] protocolParamUpdate) {
    long announce = p.announcementPeriodMs();
    long vote = p.votePeriodMs();
    long diffuse = p.diffusionPeriodMs();
    long committee = p.committeeSize();
    Ratio quorum = p.quorumThreshold();
    long refs = p.maxEndorserBlockReferencesSize();
    long txs = p.maxEndorserBlockTxsSize();
    long mem = p.maxEndorserBlockExecutionUnitsMemory();
    long steps = p.maxEndorserBlockExecutionUnitsSteps();
    long refScripts = p.maxRefScriptSizePerEndorserBlock();
    CborReader r = new CborReader(MemorySegment.ofArray(protocolParamUpdate));
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      switch ((int) Math.min(key, Integer.MAX_VALUE)) {
        case 40 -> announce = r.readUInt();
        case 41 -> vote = r.readUInt();
        case 42 -> diffuse = r.readUInt();
        case 43 -> committee = r.readUInt();
        case 44 -> quorum = readUnitInterval(r);
        case 45 -> refs = r.readUInt();
        case 46 -> txs = r.readUInt();
        case 47 -> {
          if (r.readArrayHeader() != 2) {
            throw new IllegalArgumentException("ExUnits must be [mem, steps]");
          }
          mem = r.readUInt();
          steps = r.readUInt();
        }
        case 48 -> refScripts = r.readUInt();
        default -> r.skipValue();
      }
    }
    return new LeiosGenesisParams(
        announce, vote, diffuse, committee, quorum, refs, txs, mem, steps, refScripts);
  }

  private static Ratio readUnitInterval(CborReader r) {
    if (r.peekMajorType() == 6 && r.readTag() != 30) {
      throw new IllegalArgumentException("UnitInterval must carry tag 30");
    }
    if (r.readArrayHeader() != 2) {
      throw new IllegalArgumentException("UnitInterval must be [numerator, denominator]");
    }
    BigInteger num = BigInteger.valueOf(r.readUInt());
    BigInteger den = BigInteger.valueOf(r.readUInt());
    if (den.signum() == 0 || num.compareTo(den) > 0) {
      throw new IllegalArgumentException("UnitInterval out of range: " + num + "/" + den);
    }
    return new Ratio(num, den);
  }
}
