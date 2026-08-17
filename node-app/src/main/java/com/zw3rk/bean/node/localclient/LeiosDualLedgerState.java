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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.consensus.leios.LeiosEbApplicator;
import com.zw3rk.bean.consensus.leios.LeiosEbApplicator.RbKind;
import com.zw3rk.bean.network.protocols.leios.LeiosRbFields;
import com.zw3rk.bean.storage.MultiForkUtxo;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * The Linear Leios <b>dual ledger state</b> for {@code S = LedgerHandle} backed by a {@link
 * MultiForkUtxo} (the D2 task in {@code lode/plan/multi-fork-leios-handoff.md}). It binds the
 * abstract CIP-0164 §9 base-state selection ({@link LeiosEbApplicator#baseStateFor}) to real
 * forkable handles: it resolves which existing fork a new Ranking Block extends and {@link
 * MultiForkUtxo#fork forks} it into a fresh, independent speculative line.
 *
 * <p><b>CIP-0164 §9.</b> A Ranking Block's base state is one of two handles, by RB kind:
 *
 * <ul>
 *   <li>a <b>CertRB</b> (its header sets {@code certified_eb}) extends the handle produced by the
 *       <b>certified EB</b> — the EB whose hash the RB's {@code announced_eb} certifies. That EB's
 *       transactions are already applied on its own fork (D1's {@link LedgerHandleTxApplier} +
 *       {@link LeiosEbApplicator#applyEb}); the CertRB builds on top of it.
 *   <li>a plain <b>TxRB</b> (no {@code certified_eb}) extends its <b>predecessor RB's</b> handle.
 * </ul>
 *
 * <p>Both candidate handles descend from the one shared settled backing via {@link MultiForkUtxo},
 * so forking either is O(1) copy-on-write and the two speculative lines never interfere: applying
 * to one fork leaves the other (and their common parent) byte-for-byte unchanged. This is exactly
 * the abstract-{@code S} §9 pick made concrete — the existing {@link
 * LeiosEbApplicator#baseStateFor} selects between two already-resolved states; here we additionally
 * <i>resolve</i> the correct parent from the fork registry and <i>fork</i> it.
 *
 * <p><b>§9 error.</b> A CertRB that certifies an EB the node has not registered as a fork (an
 * unknown/missing EB, or a CertRB carrying no {@code announced_eb} hash to identify one) is a
 * protocol/wiring error — the certified EB must be applied (its fork built) before the CertRB that
 * extends it. {@link #baseFork} fails loudly rather than silently extending the predecessor.
 *
 * <p><b>D3 — pipelined EBs.</b> Beyond the D2 base-state selection, this class drives the
 * <i>pipeline</i> of in-flight EBs (the D3 task). Each registered EB ({@link #registerEb}) is one
 * speculative {@link MultiForkUtxo} fork, applied independently and concurrently with the others
 * (CoW keeps them from interfering). On certification {@link #certify} <b>adopts</b> the certified
 * fork (an O(1) switch to the certified line) and <b>prunes</b> the EBs abandoned by that
 * certification; a lone losing EB is dropped with {@link #abandon}. The <b>work-reuse set</b> (the
 * {@link LeiosEbApplicator} seen-tx skip) maps directly onto handle-extension: a transaction
 * already applied in a parent fork's layers is visible to a child fork through CoW inheritance, so
 * the applicator skips it rather than re-applying it (re-applying an already-consumed input would
 * be a double-spend). Linear Leios on this branch has only EBs — no separate Input Block type — so
 * "one fork per in-flight IB/EB" is realised EB-only; an IB would register identically were the
 * model to add one.
 *
 * <p><b>D4 — bounded speculative memory.</b> Pipelining without bound would leak layers: every
 * streamed EB/RB prepends volatile layers. {@link #settleThrough} (clamped) / {@link #settle}
 * collapse the shared settled prefix across all live forks into the backing on the follow loop's
 * cadence, so the resident layer count is bounded by the rollback window (~k), independent of total
 * throughput. The clamp ({@link MultiForkUtxo#minCommonSettledSlot}) guarantees a settle never cuts
 * a still-in-flight EB fork's divergent layers.
 *
 * <p><b>Threading.</b> This mirrors {@link MultiForkUtxo}'s single-writer contract: the
 * follow/selection loop owns both the fork set and this EB registry, mutating them under its own
 * monitor. The registry holds only a small {@code EB id → fork id} map and never the (immutable)
 * handles themselves.
 */
public final class LeiosDualLedgerState {

  private final MultiForkUtxo forks;

  /**
   * How many recently-<b>certified</b> EB forks stay resolvable through {@link #baseFork}. An EB's
   * entry is needed only from its certification until the CertRB that carries the certificate is
   * processed — a handful of Ranking Blocks at most (the CIP-0164 vote window is {@code [aw+3,
   * aw+7]}). Without a bound the map kept one entry per EB ever certified for the process lifetime of
   * an always-on Leios node; with it the index is O(1) in total throughput while staying far wider
   * than the protocol's own ordering window. Only the <em>resolution index</em> is trimmed: fork
   * lifetime stays with {@link MultiForkUtxo} (adopt / prune / settle).
   */
  private static final int CERTIFIED_EB_RETENTION = 32;

  /**
   * EB hash (hex) → the fork id holding that EB's applied handle. A CertRB resolves its base
   * through this map. Mutable, but confined to this instance under the single-writer follow loop.
   * Insertion-ordered so {@link #trimResolvableEbs} evicts the oldest resolved entry first. An entry
   * lives exactly as long as its fork is resolvable: it is removed when the EB is {@link #abandon
   * abandoned}, when {@link #certify} prunes it as a loser, and when it ages out of {@link
   * #CERTIFIED_EB_RETENTION} — never left pointing at a pruned fork.
   */
  private final Map<String, Object> ebForkByHash = new LinkedHashMap<>();

  /**
   * The <b>in-flight</b> (speculative, not-yet-resolved) EBs: hash (hex) → fork id, in registration
   * order. D3 pipelines one speculative {@link MultiForkUtxo} fork per in-flight EB; on
   * certification ({@link #certify}) the certified fork is adopted and the remaining in-flight
   * forks are pruned, and an explicitly-abandoned EB ({@link #abandon}) is pruned on its own. An EB
   * leaves this map exactly when it is certified or abandoned — {@code ebForkByHash} keeps the
   * certified fork for a later CertRB to resolve through {@link #baseFork}, but the
   * speculative-line bookkeeping ends here. {@link LinkedHashMap} so pruning visits siblings
   * deterministically.
   */
  private final Map<String, Object> inFlightEbByHash = new LinkedHashMap<>();

  /** A dual ledger state over an existing multi-fork ledger (the candidate registry). */
  public LeiosDualLedgerState(MultiForkUtxo forks) {
    this.forks = forks;
  }

  /**
   * Register a certified EB's speculative line: {@link MultiForkUtxo#fork fork} a fresh handle for
   * the EB off {@code parentForkId} (the RB line the EB was announced on) and record {@code ebHash
   * →} that fork so a later CertRB can extend it. The EB's transactions are then applied to this
   * fork by D1's {@link LeiosEbApplicator#applyEb} over a {@link LedgerHandleTxApplier}.
   *
   * @return the EB's fork id (the key to apply the EB's txs to and that {@link #baseFork} resolves
   *     a CertRB onto)
   */
  public Object registerEb(byte[] ebHash, Object parentForkId) {
    String key = HexFormat.of().formatHex(ebHash);
    Object ebFork = "eb:" + key;
    forks.fork(parentForkId, ebFork); // O(1) CoW: the EB line starts as a copy of its announcer
    ebForkByHash.put(key, ebFork);
    inFlightEbByHash.put(key, ebFork); // pipelined: this EB's speculative line is now in flight
    return ebFork;
  }

  /**
   * The number of EBs whose speculative line is currently in flight (registered but not yet {@link
   * #certify certified} or {@link #abandon abandoned}). With D3's pipelining this equals the number
   * of live speculative EB forks the {@link MultiForkUtxo} carries beyond the RB lines.
   */
  public int inFlightCount() {
    return inFlightEbByHash.size();
  }

  /**
   * <b>D3 — certify (adopt the certified fork, prune the abandoned ones).</b> When a Ranking Block
   * carries a quorum certificate over the EB named by {@code ebHash}, that EB's speculative line
   * becomes the chain: {@link MultiForkUtxo#adopt adopt} it as the selected view (an O(1) pointer
   * switch — the pipelining payoff, no rollback-replay) and then {@link MultiForkUtxo#prune prune}
   * every <i>other</i> in-flight EB's fork (the speculative lines abandoned by this certification).
   * The certified fork's handle is left in {@link #ebForkByHash} so a later CertRB can extend it
   * via {@link #baseFork}; only the speculative bookkeeping is cleared.
   *
   * <p><b>The losers leave {@link #ebForkByHash} too.</b> Pruning a fork without deregistering it
   * left {@link #hasEb} answering {@code true} for an EB whose fork no longer exists, so the
   * documented pre-CertRB ordering check passed and the {@link MultiForkUtxo#fork} inside {@link
   * #baseFork} then failed with a misleading {@code unknown parent fork}
   * {@link IllegalArgumentException} instead of the §9 diagnosis — and the map grew by one entry per
   * EB ever registered, for the process lifetime (A-MED-25b). {@link #abandon} always did this; this
   * path now matches it, and the surviving certified entries are bounded by {@link
   * #CERTIFIED_EB_RETENTION}.
   *
   * <p><b>§9 error.</b> Certifying an EB that was never registered (no speculative fork) is a
   * protocol/wiring error — the EB must have been applied (its fork built) before its certificate
   * is processed.
   *
   * @return the certified EB's fork id (now the selected line in the {@link MultiForkUtxo})
   */
  public Object certify(byte[] ebHash) {
    String key = HexFormat.of().formatHex(ebHash);
    Object winner = inFlightEbByHash.get(key);
    if (winner == null) {
      throw new IllegalStateException(
          "certifying an EB that is not in flight (never registered, or already resolved): " + key);
    }
    forks.adopt(winner); // O(1) switch to the certified line BEFORE pruning (cannot prune selected)
    for (Map.Entry<String, Object> e : inFlightEbByHash.entrySet()) {
      if (!e.getKey().equals(key)) {
        forks.prune(e.getValue()); // reclaim each abandoned speculative line
        ebForkByHash.remove(e.getKey()); // ... and stop advertising a fork that no longer exists
      }
    }
    inFlightEbByHash.clear(); // none of these EBs are speculative any longer
    // Re-insert the winner so it is the newest entry in insertion order, then age out the oldest
    // certified EBs beyond the retention window.
    ebForkByHash.remove(key);
    ebForkByHash.put(key, winner);
    trimResolvableEbs();
    return winner;
  }

  /**
   * Bound {@link #ebForkByHash} to {@link #CERTIFIED_EB_RETENTION} <b>resolved</b> entries, evicting
   * oldest-first. An in-flight EB is never evicted — its speculative line is still live and a
   * certification must be able to find it.
   */
  private void trimResolvableEbs() {
    var it = ebForkByHash.entrySet().iterator();
    while (it.hasNext() && ebForkByHash.size() > CERTIFIED_EB_RETENTION) {
      if (!inFlightEbByHash.containsKey(it.next().getKey())) {
        it.remove();
      }
    }
  }

  /**
   * How many EB forks are currently resolvable through {@link #baseFork} / {@link #hasEb} — the
   * in-flight ones plus the retained recently-certified ones. Bounded by construction (see {@link
   * #CERTIFIED_EB_RETENTION}); the pipeline's own liveness is {@link #inFlightCount}.
   */
  public int resolvableEbCount() {
    return ebForkByHash.size();
  }

  /**
   * <b>D3 — abandon (prune a single losing EB's speculative line).</b> An EB that loses the
   * certification race outright — never certified, e.g. an equivocation or a stale announcement —
   * is dropped: {@link MultiForkUtxo#prune prune} its fork (reclaiming its layers) and deregister
   * it from both the speculative set and {@link #ebForkByHash}. Unlike {@link #certify} this
   * resolves one EB without touching the others or the selected view.
   *
   * <p><b>Error.</b> Abandoning an EB that is not in flight (never registered, or already resolved)
   * is a wiring error.
   */
  public void abandon(byte[] ebHash) {
    String key = HexFormat.of().formatHex(ebHash);
    Object fork = inFlightEbByHash.remove(key);
    if (fork == null) {
      throw new IllegalStateException(
          "abandoning an EB that is not in flight (never registered, or already resolved): " + key);
    }
    ebForkByHash.remove(key);
    forks.prune(fork); // reclaim the abandoned speculative line
  }

  /**
   * Resolve the base handle the next Ranking Block extends (CIP-0164 §9) and fork it into a fresh
   * independent line {@code childForkId}:
   *
   * <ul>
   *   <li><b>CERT_RB</b> → fork the <b>certified EB's</b> handle (looked up by the RB's {@code
   *       announced_eb} hash). Errors if that EB was never registered, or the CertRB carries no
   *       hash.
   *   <li><b>TX_RB</b> → fork the <b>predecessor RB's</b> handle ({@code predecessorForkId}).
   * </ul>
   *
   * Forking is O(1) copy-on-write, so the new line shares its parent's chain until it diverges and
   * never perturbs the parent or any sibling fork.
   *
   * @return {@code childForkId} (now a live fork in the {@link MultiForkUtxo}); read its handle
   *     with {@link MultiForkUtxo#handle}.
   */
  public Object baseFork(LeiosRbFields rbFields, Object predecessorForkId, Object childForkId) {
    Object parent =
        switch (RbKind.of(rbFields)) {
          case CERT_RB -> certifiedEbFork(rbFields);
          case TX_RB -> predecessorForkId;
        };
    forks.fork(parent, childForkId);
    return childForkId;
  }

  /**
   * Resolve the fork holding the EB a CertRB certifies, from its {@code announced_eb} hash. A
   * CertRB with no hash, or one naming an EB the node never registered (§9: the certified EB must
   * be applied first), is a protocol/wiring error.
   */
  private Object certifiedEbFork(LeiosRbFields rbFields) {
    Optional<byte[]> announced = rbFields.announcedEb();
    if (announced.isEmpty()) {
      throw new IllegalStateException(
          "CertRB sets certified_eb but carries no announced_eb hash to identify the certified EB");
    }
    String key = HexFormat.of().formatHex(announced.get());
    Object ebFork = ebForkByHash.get(key);
    if (ebFork == null) {
      throw new IllegalStateException(
          "CertRB certifies an EB that has not been applied (no registered fork): " + key);
    }
    return ebFork;
  }

  /**
   * Whether an EB's fork is registered <b>and still live</b> (its handle is available to extend) —
   * the fetch/apply ordering check before processing a CertRB. {@code true} here guarantees {@link
   * #baseFork} can resolve that EB; an EB that lost a certification race, was abandoned, or has aged
   * out of the retention window answers {@code false} (A-MED-25b: this used to answer {@code true}
   * for a pruned fork, turning the ordering check into a misleading {@code unknown parent fork}
   * failure inside {@link MultiForkUtxo#fork}).
   */
  public boolean hasEb(byte[] ebHash) {
    return ebForkByHash.containsKey(HexFormat.of().formatHex(ebHash));
  }

  /**
   * <b>D4 — bound speculative-handle memory.</b> Settle the shared settled prefix into the backing,
   * collapsing the volatile layers every live line (the selected RB plus the in-flight EB forks)
   * agrees on, so the resident layer count stays bounded by the rollback window (~k) regardless of
   * how many EBs/RBs have streamed through. Delegates to {@link MultiForkUtxo#settleTo}, which
   * <b>clamps</b> {@code throughSlot} down to {@link MultiForkUtxo#minCommonSettledSlot()} — so a
   * request to settle a slot a still-in-flight EB has diverged at is reduced to the deepest slot
   * all forks still share, never cutting an in-flight fork's divergent layers.
   *
   * <p>This is the smallest clean settle API: one method on the dual state, driven by the follow
   * loop on its existing cadence (e.g. after each certification, when the settled tip advances).
   *
   * @param throughSlot the slot to settle through (the new ≥k-deep settled point of the chain); it
   *     is clamped to the safe anchor.
   * @return the slot actually settled (≤ {@code throughSlot})
   */
  public long settleThrough(long throughSlot) {
    return forks.settleTo(throughSlot);
  }

  /**
   * <b>D4 — settle as far as is currently safe.</b> The no-argument cadence convenience: settle the
   * entire shared prefix across all live forks (the selected RB line and every in-flight EB),
   * collapsing it into the backing. Equivalent to {@code settleThrough(}{@link
   * MultiForkUtxo#minCommonSettledSlot()}{@code )}.
   *
   * @return the slot actually settled
   */
  public long settle() {
    return forks.settleTo(forks.minCommonSettledSlot());
  }
}
