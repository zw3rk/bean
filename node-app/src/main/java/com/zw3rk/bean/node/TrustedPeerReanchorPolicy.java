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

import com.zw3rk.bean.consensus.SelectView;
import java.util.Arrays;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;

/**
 * #183 (LF-2): the <b>pure, side-effect-free</b> decision at the heart of the trusted-peer
 * deep-fork fix. When a candidate peer's preferred chain forks <em>deeper than k</em> below bean's
 * current tip, {@link MultiPeerFollower} must decide whether to BAN the peer (the long-range-attack
 * defense) or RE-ANCHOR onto its chain (the operator-trusted seed is authoritative; bean is on the
 * wrong fork).
 *
 * <h2>Why a trusted peer must never be banned on a deep fork</h2>
 *
 * <p>The {@code >k} fork ban is a long-range-attack defense aimed at <em>untrusted</em> discovered
 * / ledger peers: honest Praos never rolls back more than the security parameter, so a {@code
 * k}+-deep fork from a random peer is adversarial. But the operator-configured seed/bootstrap peers
 * ({@code --peers} / {@code --target} / bootstrap peers / trusted local-roots) are the operator's
 * <b>trust anchors</b> — they define the canonical chain. A {@code >k} divergence from the seed
 * means bean adopted the <em>wrong fork</em> (e.g. a minority fork after a fast genesis resync, or
 * a testnet respin), <b>not</b> that the seed is attacking. Banning the seed removes bean's only
 * path back to canonical and <b>wedges the node</b> — the live symptom this fixes (bean frozen at
 * block 17246 while the seed held a validated chain at 18431, seed banned "fork deeper than k").
 *
 * <p>So for a trusted peer the decision is {@link Action#REANCHOR} (never ban; adopt the trusted
 * canonical chain via a bounded deep rollback / re-sync). For an untrusted peer it stays {@link
 * Action#BAN} exactly as before — the attack defense is preserved. When no trusted set is
 * configured (the empty default) every peer is untrusted and the behaviour is byte-identical to
 * before this fix.
 */
public final class TrustedPeerReanchorPolicy {

  private static final System.Logger LOG =
      System.getLogger(TrustedPeerReanchorPolicy.class.getName());

  /** What to do with a peer whose preferred chain forks deeper than {@code k} below our tip. */
  public enum Action {
    /** Untrusted peer offering a {@code >k} fork: ban it (the long-range-attack defense). */
    BAN,
    /**
     * Operator-trusted seed/bootstrap peer: never ban — re-anchor onto its authoritative chain (a
     * bounded deep rollback / re-sync). bean was on the wrong fork.
     */
    REANCHOR
  }

  private TrustedPeerReanchorPolicy() {}

  /**
   * Whether {@code peer} is one of the operator-configured trust anchors. Pure membership test; a
   * {@code null} peer or an empty trusted set is never trusted.
   */
  public static boolean isTrusted(String peer, Set<String> trustedPeers) {
    return peer != null && trustedPeers != null && trustedPeers.contains(peer);
  }

  /**
   * Classify a {@code >k} deep-fork event for {@code peer}. Pure: depends only on its arguments.
   *
   * @param peer the peer whose preferred candidate chain forks deeper than {@code k} below our tip
   * @param trustedPeers the operator-configured trust anchors ({@code --peers} / {@code --target} /
   *     bootstrap peers) — a trusted peer is re-anchored to, never banned
   * @return {@link Action#REANCHOR} iff {@code peer} is trusted, else {@link Action#BAN}
   */
  public static Action onDeepFork(String peer, Set<String> trustedPeers) {
    return isTrusted(peer, trustedPeers) ? Action.REANCHOR : Action.BAN;
  }

  /**
   * #184 (LF-3): prefer an operator-trusted seed's chain at an equal-height <em>divergence</em>.
   * Given the strict-Praos selection {@code winner}, when it is an <em>untrusted</em> peer whose
   * tip is the SAME height as a trusted seed's but a DIFFERENT block (a genuine competing fork —
   * e.g. an untrusted {@code --ledger-peers} peer that forked from the seed's canonical), the
   * trusted seed's peer id is returned instead: the seed is authoritative, so building on the
   * untrusted sibling strands bean on a minority fork it must then reorg back off (the live LF-3
   * symptom — bean's recent chain was built via an untrusted peer that diverged from the trusted
   * seed). Otherwise {@code winner} is returned unchanged — a strictly-longer chain (from either
   * peer) already won by length, so an untrusted peer on the seed's own chain keeps serving fast
   * catch-up (the seed is not a throughput gate). Pure: depends only on its arguments.
   *
   * @param winner the strict-Praos selection winner's peer id
   * @param candidateTips each peer's current candidate tip {@link SelectView}
   * @param trustedPeers the operator-configured trust anchors
   * @return the trusted seed's peer id at an equal-height divergence, else {@code winner}
   */
  public static String preferTrustedSeedAtEqualHeight(
      String winner, Map<String, SelectView> candidateTips, Set<String> trustedPeers) {
    return preferTrustedSeedAtEqualHeight(winner, candidateTips, trustedPeers, p -> null, false);
  }

  /** ZD168: system property that makes a same-fields, different-hash tie a divergence. */
  static final String HASH_TIE_PROPERTY = "cardano.bean.reanchor.sameSlotHashTie";

  /** ZD168: ties whose views were equal but whose tip header hashes differed (count-first). */
  private static final AtomicLong HASH_ONLY_DIVERGENCES = new AtomicLong();

  static long hashOnlyDivergences() {
    return HASH_ONLY_DIVERGENCES.get();
  }

  /** Whether {@link #HASH_TIE_PROPERTY} is on; default off (count and log only). */
  static boolean hashTieEnforced() {
    return Boolean.getBoolean(HASH_TIE_PROPERTY);
  }

  /**
   * As above, additionally telling a same-slot double-sign from the same block. {@link SelectView}
   * carries no header hash, and the VRF output is a deterministic function of (slot, epoch nonce,
   * VRF key), so two blocks the same issuer signed at the SAME slot have identical views: they
   * looked like "the same block", and the untrusted sibling won exactly the tie this policy exists
   * to settle (ZD168). {@code tipHashOf} supplies each peer's candidate tip header hash (null =
   * unknown, which keeps the old identity test). Where the views are equal but both hashes are
   * known and differ, the blocks are distinct: with {@code enforceHashDistinct} that is a
   * divergence like any other; without it the case is only counted and logged, so the live choice
   * does not move until the count has been read (count-first).
   */
  public static String preferTrustedSeedAtEqualHeight(
      String winner,
      Map<String, SelectView> candidateTips,
      Set<String> trustedPeers,
      Function<String, byte[]> tipHashOf,
      boolean enforceHashDistinct) {
    if (winner == null
        || trustedPeers == null
        || trustedPeers.isEmpty()
        || isTrusted(winner, trustedPeers)) {
      return winner; // no trust anchors, or the winner is already the trusted chain
    }
    SelectView winnerView = candidateTips.get(winner);
    if (winnerView == null) {
      return winner;
    }
    for (Map.Entry<String, SelectView> e : candidateTips.entrySet()) {
      SelectView view = e.getValue();
      if (!isTrusted(e.getKey(), trustedPeers) || view.blockNo() != winnerView.blockNo()) {
        continue;
      }
      if (!sameBlock(view, winnerView)) {
        return e.getKey();
      }
      if (view.issueNo() < winnerView.issueNo()) {
        // Upstream comparePraos prefers the higher opcert issue number for a same-slot,
        // same-issuer pair: the winner is the better block, so the seed must not displace it.
        continue;
      }
      byte[] seedHash = tipHashOf.apply(e.getKey());
      byte[] winnerHash = tipHashOf.apply(winner);
      if (seedHash != null && winnerHash != null && !Arrays.equals(seedHash, winnerHash)) {
        long n = HASH_ONLY_DIVERGENCES.incrementAndGet();
        LOG.log(
            System.Logger.Level.WARNING,
            String.format(
                "[reanchor] ZD168: trusted %s and untrusted %s tips are equal in (block, slot,"
                    + " issuer, VRF) but differ in header hash — a same-slot double-sign; %s"
                    + " (%d so far)",
                e.getKey(),
                winner,
                enforceHashDistinct
                    ? "preferring the trusted seed"
                    : "NOT redirecting (-D" + HASH_TIE_PROPERTY + "=true to enforce)",
                n));
        if (enforceHashDistinct) {
          return e.getKey();
        }
      }
    }
    return winner;
  }

  /**
   * The tip hash to use for {@code snapshot}'s peer: {@code live}'s hash, but only when {@code
   * live}'s view (read together with the hash under one lock) still equals the snapshot's selection
   * fields. A tip that moved since the snapshot yields {@code null} (unknown), so a concurrent
   * extend cannot pair a stale view with a newer header's hash (ZD168).
   */
  static byte[] hashIfSnapshotCurrent(
      SelectView snapshot,
      java.util.Optional<com.zw3rk.bean.consensus.CandidateFragment.TipAndHash> live) {
    if (snapshot == null || live.isEmpty()) {
      return null;
    }
    SelectView v = live.get().view();
    boolean same = sameBlock(snapshot, v) && snapshot.issueNo() == v.issueNo();
    return same ? live.get().hash() : null;
  }

  /**
   * Whether two {@link SelectView}s agree on height, slot, issuer and certified VRF output. This is
   * NOT block identity: the VRF output is a deterministic function of (slot, epoch nonce, VRF key),
   * so a self-issued double-forge at one slot has the same VRF and is told apart only by the header
   * hash (see the hash-tie handling in {@code preferTrustedSeedAtEqualHeight}). A genuine
   * equal-height fork by a different leader differs in issuer and VRF, which is what this excludes.
   */
  private static boolean sameBlock(SelectView a, SelectView b) {
    return a.blockNo() == b.blockNo()
        && a.slot() == b.slot()
        && Arrays.equals(a.issuer(), b.issuer())
        && Arrays.equals(a.tieBreakVRF(), b.tieBreakVRF());
  }
}
