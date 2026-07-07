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

import java.util.Set;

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
}
