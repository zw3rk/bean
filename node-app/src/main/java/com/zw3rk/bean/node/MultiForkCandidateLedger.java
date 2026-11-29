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

import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The L2.3 A2/A3 eager per-candidate ledger (ADR-0023, #65/#66): one speculative {@link
 * LedgerHandle} fork per live candidate chain over a <b>single shared settled backing</b>, so the
 * follower keeps every peer's UTxO state up to date <em>as that peer's headers arrive</em> — not
 * only the winning chain's, the prior policy. Each candidate's fork is built from the common base
 * (the snapshot/settled anchor) and extended block-by-block ({@link MultiForkUtxo#fork} + {@link
 * MultiForkUtxo#apply}); a chain-selection switch is then an <b>O(1)</b> {@link
 * MultiForkUtxo#adopt} of the winner's fork ({@link #adoptCandidate}) instead of a rollback-replay,
 * and abandoned candidates are reclaimed by {@link #pruneExcept}. {@link #boundMemory} settles the
 * common prefix to keep the resident layers bounded by the live forks' divergence, not chain length.
 *
 * <p><b>Why net-negative for honest Praos, gated.</b> Eagerly applying every candidate is continuous
 * work that only pays off when forks are frequent (and is the substrate Leios's speculative IB/EB
 * application, L2.4, builds on). On a quiet honest chain the single-selected-chain {@link
 * MultiForkUtxoSink} (A1) is cheaper, so this eager path is exercised by the scripted multi-candidate
 * tests + the synthetic fork-choice soak (A4) and is opt-in on the live follow — see {@link
 * MultiPeerFollower}.
 *
 * <p><b>Threading.</b> {@link MultiForkUtxo} is single-writer; this class confines every mutation
 * under its own monitor (all public methods are {@code synchronized}), so the follower's concurrent
 * peer threads can apply their candidates and the selection pass can adopt without racing the fork
 * set. Each fork's handle is immutable, so the adopted handle a caller publishes to the live view is
 * a consistent snapshot. The settled backing is the shared one every fork agrees on (settled data is
 * never rolled back), so the per-candidate forks read the same canonical UTxO beneath their layers.
 */
public final class MultiForkCandidateLedger {

  private final MultiForkUtxo forks;
  private final Object baseId; // the committed main fork every candidate is rooted on
  // The slot up to which each candidate fork has been applied (so re-delivery / a shorter suffix is
  // idempotent and a candidate is reset cleanly when its anchor moves). Keyed by candidate id.
  private final Map<Object, Long> appliedSlot = new HashMap<>();

  /**
   * Over the <b>shared</b> {@link MultiForkUtxo} the A1 follow sink also drives (the unified model
   * the handoff describes): {@code baseId} is the committed main fork the sink advances, and
   * candidates branch off it. Sharing one instance is what lets a chain-selection switch adopt a
   * candidate's already-built fork as the new committed chain with no rollback-replay.
   */
  public MultiForkCandidateLedger(MultiForkUtxo forks, Object baseId) {
    this.forks = forks;
    this.baseId = baseId;
  }

  /**
   * Convenience for tests / standalone use: root a fresh {@link MultiForkUtxo} on {@code settled} at
   * {@code baseId}. The live node shares the sink's instance via the other constructor.
   */
  public MultiForkCandidateLedger(SettledStore settled, Object baseId) {
    this(new MultiForkUtxo(settled, baseId), baseId);
  }

  /** The id of the base/main fork candidates branch from. */
  public Object baseId() {
    return baseId;
  }

  /** The number of live forks (the base plus the live candidates). */
  public synchronized int forkCount() {
    return forks.forkCount();
  }

  /** A candidate's current handle, or {@code null} if it has no fork yet. */
  public synchronized LedgerHandle handle(Object candidateId) {
    return forks.handle(candidateId);
  }

  /** The currently-selected fork's handle (the live view to publish). */
  public synchronized LedgerHandle selected() {
    return forks.selected();
  }

  /**
   * Eagerly extend candidate {@code candidateId}'s speculative fork with {@code rawBlocks} (a run of
   * validated blocks, oldest→newest, paired with their slots) at and after {@code fromSlot}. The
   * candidate's fork is created off the base on first sight (a fresh re-replay of its suffix from the
   * common settled anchor); already-applied blocks (slot ≤ the candidate's applied slot) are skipped,
   * so a re-delivered or overlapping run is idempotent. Each block's body is decoded and folded into
   * a forward diff via {@link UtxoBlockDiff} — the per-candidate phase-1 body application (a body
   * that does not decode is rejected: the run stops and the candidate keeps its last good state).
   *
   * @return the number of blocks newly applied to the candidate's fork.
   */
  public synchronized int applyCandidate(
      Object candidateId, List<RawBlockAt> rawBlocks, long fromSlot) {
    if (!forks.forkIds().contains(candidateId)) {
      forks.fork(baseId, candidateId); // O(1) CoW off the common base
      appliedSlot.put(candidateId, baseSlot());
    }
    long applied = appliedSlot.getOrDefault(candidateId, baseSlot());
    int n = 0;
    for (RawBlockAt b : rawBlocks) {
      if (b.slot() <= applied || b.slot() < fromSlot) {
        continue; // already applied / before the run anchor — idempotent skip
      }
      Map<UtxoKey, UtxoLookup> diff = diffOf(b.rawBlock());
      if (diff == null) {
        break; // un-decodable / pre-Conway body — stop the run, keep the last good state
      }
      forks.apply(candidateId, diff, b.slot());
      applied = b.slot();
      n++;
    }
    appliedSlot.put(candidateId, applied);
    return n;
  }

  /**
   * Adopt {@code candidateId} as the selected chain — an O(1) pointer swap (the reorg payoff, A3).
   * Returns the now-selected handle for the caller to publish to the live view. A candidate with no
   * fork yet is forked off the base first (it selected before any of its bodies arrived).
   */
  public synchronized LedgerHandle adoptCandidate(Object candidateId) {
    if (!forks.forkIds().contains(candidateId)) {
      forks.fork(baseId, candidateId);
      appliedSlot.put(candidateId, baseSlot());
    }
    forks.adopt(candidateId);
    return forks.selected();
  }

  /**
   * Prune every fork except the {@code keep} set and the base — abandoned candidates' exclusive
   * layers become unreferenced (GC-reclaimed), A3. The selected fork and the base are never pruned
   * even if absent from {@code keep} (pruning the selected fork is illegal; the base anchors the
   * rest). Returns the number of forks pruned.
   */
  public synchronized int pruneExcept(Set<?> keep) {
    int pruned = 0;
    for (Object id : forks.forkIds()) {
      if (id.equals(baseId) || id.equals(forks.selectedId()) || keep.contains(id)) {
        continue;
      }
      forks.prune(id);
      appliedSlot.remove(id);
      pruned++;
    }
    return pruned;
  }

  /**
   * Bound the speculative-handle memory (A3): settle the deepest prefix every live fork shares with
   * the selected fork into the shared backing and re-anchor the rest, dropping the now-redundant
   * layers. Clamped to {@link MultiForkUtxo#minCommonSettledSlot()} so a divergent candidate's
   * layers are never cut. Returns the slot actually settled.
   */
  public synchronized long boundMemory() {
    return forks.settleTo(forks.minCommonSettledSlot());
  }

  /** The deepest slot every live fork still shares with the selected fork (the safe settle anchor). */
  public synchronized long minCommonSettledSlot() {
    return forks.minCommonSettledSlot();
  }

  /** The underlying multi-fork ledger (for tests + advanced wiring). */
  synchronized MultiForkUtxo forks() {
    return forks;
  }

  /** The base fork's current tip slot — where a fresh candidate starts replaying from. */
  private long baseSlot() {
    return forks.handle(baseId).slot();
  }

  /**
   * The forward UTxO diff of a raw block, or {@code null} for a pre-Conway / unknown era. Mirrors
   * {@link MultiForkUtxoSink} and {@code SnapshotUtxoLsm}: a Conway block folds its whole body; a
   * Dijkstra arm-8 ranking block folds only its Conway-shaped first four segments.
   */
  private static Map<UtxoKey, UtxoLookup> diffOf(byte[] rawBlock) {
    try {
      BlockView block = BlockView.decode(rawBlock);
      if (block.isConway() || block.isDijkstra()) {
        // Conway-shaped transactions — legacy segregated segments or the CIP-176 non-segregated
        // Dijkstra body (task #184), via ConwayShapedBody.
        return UtxoBlockDiff.of(ConwayShapedBody.of(block));
      }
      return null; // pre-Conway / unknown era — nothing to apply
    } catch (RuntimeException malformed) {
      // A body that does not decode (truncated / adversarial CBOR) is rejected: return null so the
      // caller stops the candidate's run and keeps its last good state rather than crashing the
      // follow. The CONS-3 body↔header check upstream already rejects a body that is not the named
      // block; this is the belt-and-braces phase-1 body-decode guard.
      return null;
    }
  }

  /** One raw block at its slot — the unit the follower feeds the eager per-candidate apply. */
  public record RawBlockAt(long slot, byte[] rawBlock) {
    public RawBlockAt {
      rawBlock = rawBlock.clone();
    }

    @Override
    public byte[] rawBlock() {
      return rawBlock.clone();
    }
  }
}
