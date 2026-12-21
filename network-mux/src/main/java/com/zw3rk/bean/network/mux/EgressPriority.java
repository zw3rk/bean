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
   * Consensus-critical and control: KeepAlive(8), ChainSync(2) — the protocols the node's
   * liveness and chain progress depend on. Also the <em>default</em> for every protocol not
   * explicitly enumerated as best-effort below (Handshake, PeerSharing, the Node-to-Client suite,
   * and the bean-custom producer↔relay auth/block-push links): a protocol is deprioritized only
   * when we have deliberately classified it as best-effort, so we never accidentally starve a
   * control/consensus path we forgot to list.
   */
  HIGH,

  /**
   * Peras certificates: PerasCert(16) only, ahead of {@link #ELEVATED} votes so a PerasVote(17)
   * flood can never starve the round certificate (a late cert misses the VR-1A voting window,
   * whereas votes are numerous and individually dispensable). Below {@link #HIGH}: KeepAlive /
   * ChainSync never wait behind a cert.
   */
  PERAS_CERT,

  /**
   * Peras votes: PerasVote(17), below {@link #PERAS_CERT} / {@link #HIGH} and above block/tx bulk
   * in {@link #NORMAL} / {@link #LOW}, so a vote is not starved behind bulk block/EB transfers
   * while a vote flood still cannot starve ChainSync/KeepAlive or the Peras certificate.
   */
  ELEVATED,

  /**
   * BlockFetch(3) bodies: below Peras (bulk downloads must not delay a round cert past its
   * voting window) but above best-effort {@link #LOW} diffusion, preserving the HC59 invariant
   * that a TxSubmission2 flood cannot starve block fetch.
   */
  NORMAL,

  /**
   * Best-effort diffusion: TxSubmission2(4), the upstream Leios demo pair (Notify 18 / Fetch 19)
   * and the bean-local Leios split (0x4C01..0x4C04). These yield the bearer to any ready higher
   * tier; under sustained higher-priority load a LOW writer may wait indefinitely, the intended
   * "consensus wins" trade-off.
   */
  LOW;

  /**
   * The egress class of the given mini-protocol number, by explicit switch over protocol ids
   * (never a contiguous range: 16..19 spans Peras 16/17 and demo Leios 18/19 since Wave P0.5):
   * PerasCert(16) is {@link #PERAS_CERT} (ahead of votes, so a vote flood cannot starve the round
   * cert); PerasVote(17) is {@link #ELEVATED}; BlockFetch(3) is {@link #NORMAL};
   * TxSubmission2(4), DemoLeiosNotify(18), DemoLeiosFetch(19) and the bean-local Leios ids
   * (0x4C01..0x4C04; see {@link MiniProtocolId}) are {@link #LOW}; everything else is {@link
   * #HIGH}. Total and
   * side-effect-free.
   */
  public static EgressPriority of(int protocolId) {
    return switch (protocolId) {
      case 16 -> PERAS_CERT; // PERAS_CERT (MiniProtocolId)
      case 17 -> ELEVATED; // PERAS_VOTE (MiniProtocolId)
      case 3 -> NORMAL; // BLOCK_FETCH (bulk bodies)
      case 4, 18, 19, 0x4C01, 0x4C02, 0x4C03, 0x4C04 -> LOW;
      default -> HIGH;
    };
  }
}
