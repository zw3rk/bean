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
package com.zw3rk.bean.network.mux;

import java.util.Set;

/**
 * Egress priority class of a mini-protocol on a shared mux bearer. Consensus-critical protocols
 * ({@link #HIGH}) must never be starved of bearer bandwidth by best-effort diffusion ({@link
 * #LOW}): a ~50 tx/s TxSubmission2 flood was observed saturating the shared mux so that a follow's
 * BlockFetch/ChainSync got no egress and the tip froze. The egress scheduler ({@link
 * EgressScheduler}) serves a ready HIGH-class writer ahead of any waiting LOW-class writer, so no
 * volume of best-effort traffic can starve block fetch.
 *
 * <p>HC59: the classes apply only under {@link EgressScheduling#PRIORITY} ({@code
 * -Dcardano.bean.mux.egress=priority}). The default, {@link EgressScheduling#ROUND_ROBIN}, is
 * upstream's muxer and treats every mini-protocol alike (one SDU per writer per turn). The
 * incidents this gate was built for were later traced elsewhere: the 2026-07-21 follow stall to
 * thin upstream peers ({@code lode/research/performance/follow-stall-under-diffusion-load.md},
 * "peer-caused"), the 2026-07-22 tip freeze to an adopt-side fork-lock ({@code
 * lode/research/consensus/2026-07-22-leios-sustained-load-tip-wedge.md}).
 *
 * <p><b>This is the single, centralized, auditable mapping</b> from a mini-protocol number to its
 * egress class — deliberately kept in one place so the policy is reviewable at a glance. It changes
 * only the <em>scheduling order</em> of which ready SDU is written next; it does not touch the wire
 * format, the SDU header, or any mini-protocol's semantics.
 */
public enum EgressPriority {
  /**
   * Consensus-critical: KeepAlive(8), ChainSync(2), BlockFetch(3) — the protocols the node's
   * liveness and chain progress depend on. Also the <em>default</em> for every protocol not
   * explicitly enumerated as best-effort below (Handshake, PeerSharing, the Node-to-Client suite,
   * and the bean-custom producer↔relay auth/block-push links): a protocol is deprioritized only
   * when we have deliberately classified it as best-effort, so we never accidentally starve a
   * control/consensus path we forgot to list.
   */
  HIGH,

  /**
   * Best-effort diffusion: TxSubmission2(4) and the provisional Ouroboros Leios (CIP-0164)
   * announce/notify/fetch/votes range (16..19). These yield the bearer to any ready consensus
   * writer. Under sustained HIGH load a LOW writer may wait indefinitely — that is the intended
   * "consensus wins" trade-off, not a bug: block diffusion must proceed even if tx/EB diffusion
   * stalls on a saturated link.
   */
  LOW;

  /**
   * Best-effort (LOW-class) mini-protocol numbers: TxSubmission2 (4) and the provisional Leios N2N
   * range (LeiosAnnounce 16 .. LeiosVotes 19; see {@link MiniProtocolId}). Every other id defaults
   * to {@link #HIGH}. Kept as an explicit set (rather than folded into the switch) so the
   * best-effort policy is auditable in one line.
   */
  static final Set<Integer> BEST_EFFORT = Set.of(4, 16, 17, 18, 19);

  /**
   * Consensus-critical (HIGH-class) mini-protocol numbers we call out by name for the audit trail:
   * KeepAlive(8), ChainSync(2), BlockFetch(3). Not consulted by {@link #of(int)} (HIGH is the
   * default), but documented + asserted by the tests so a future edit to {@link #BEST_EFFORT} that
   * accidentally deprioritized one of these is caught.
   */
  static final Set<Integer> CONSENSUS = Set.of(2, 3, 8);

  /**
   * The egress class of the given mini-protocol number. Best-effort ids ({@link #BEST_EFFORT}) are
   * {@link #LOW}; everything else — consensus, control, N2C, unknown — is {@link #HIGH}. Total and
   * side-effect-free. The branch chain classifies exactly the {@link #BEST_EFFORT} ids without
   * boxing the argument for a set probe on the hot path.
   */
  public static EgressPriority of(int protocolId) {
    return forProtocol(protocolId);
  }

  /**
   * The egress class of the given mini-protocol number: TxSubmission2 and the provisional Leios
   * range are {@link #LOW}, everything else {@link #HIGH}. Same classification as {@link #of(int)}
   * (which delegates here); kept as a branch chain so the hot path boxes nothing.
   */
  public static EgressPriority forProtocol(int protocolId) {
    return (protocolId == MiniProtocolId.TX_SUBMISSION2.number()
            || (protocolId >= MiniProtocolId.LEIOS_ANNOUNCE.number()
                && protocolId <= MiniProtocolId.LEIOS_VOTES.number()))
        ? LOW
        : HIGH;
  }
}
