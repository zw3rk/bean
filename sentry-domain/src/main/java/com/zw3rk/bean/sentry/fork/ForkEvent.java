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
package com.zw3rk.bean.sentry.fork;

import java.util.List;

/**
 * A fork-intelligence finding, rendered to {@code fork_events.jsonl} (design §C/§9). Three kinds:
 *
 * <ul>
 *   <li>{@code fork_created} — a common ancestor first gains a second competing child (a chain
 *       split). {@code anchorHash} = the common ancestor, {@code related} = the competing tips,
 *       {@code value} = the block height, {@code valueName} = {@code block_no}.
 *   <li>{@code rollback_observed} — a peer abandoned its tip (a RollBackward seen on the feed).
 *       {@code anchorHash} = the rollback-to point, {@code related} = the abandoned tip, {@code
 *       value} = the rollback depth in slots, {@code valueName} = {@code rollback_depth_slots}.
 *   <li>{@code fork_resolved} — one branch won past the settle-depth K (design §C.2). {@code
 *       anchorHash} = the fork anchor, {@code related} = {@code [winnerTip, loserTip…]}, {@code
 *       value} = the settle depth K, {@code valueName} = {@code settle_depth}.
 * </ul>
 *
 * <p>All hashes are lower-case hex. The triple is additive over the original two-kind MVP: existing
 * {@code fork_created}/{@code rollback_observed} consumers and JSON keys are unchanged.
 *
 * @param network the network tag this finding belongs to (per-network forks never mix)
 * @param kind {@code fork_created} | {@code rollback_observed} | {@code fork_resolved}
 * @param anchorHash the common ancestor (fork/resolved) or the rollback target (rollback)
 * @param related the competing tips (fork) / the abandoned tip (rollback) / {@code [winner,
 *     losers…]} (resolved)
 * @param slotNo the fork slot / rollback-to slot / winner-tip slot
 * @param value block height (fork) / rollback depth in slots (rollback) / settle depth (resolved)
 * @param valueName the JSON key for {@code value}
 */
public record ForkEvent(
    String network,
    String kind,
    String anchorHash,
    List<String> related,
    long slotNo,
    long value,
    String valueName) {

  public ForkEvent {
    related = List.copyOf(related);
  }

  public static ForkEvent forkCreated(
      String network,
      String commonAncestor,
      List<String> competingTips,
      long slotNo,
      long blockNo) {
    return new ForkEvent(
        network, "fork_created", commonAncestor, competingTips, slotNo, blockNo, "block_no");
  }

  public static ForkEvent rollbackObserved(
      String network, String rollbackTo, String abandonedTip, long slotNo, long depthSlots) {
    return new ForkEvent(
        network,
        "rollback_observed",
        rollbackTo,
        List.of(abandonedTip),
        slotNo,
        depthSlots,
        "rollback_depth_slots");
  }

  /**
   * One branch won past the settle-depth K. {@code related} leads with the winning tip, then the
   * loser tip(s); {@code slotNo} is the winning tip's slot; {@code value} is the settle depth K.
   */
  public static ForkEvent forkResolved(
      String network,
      String forkAnchor,
      String winnerTip,
      List<String> loserTips,
      long winnerSlot,
      long settleDepth) {
    List<String> related = new java.util.ArrayList<>(loserTips.size() + 1);
    related.add(winnerTip);
    related.addAll(loserTips);
    return new ForkEvent(
        network,
        "fork_resolved",
        forkAnchor,
        List.copyOf(related),
        winnerSlot,
        settleDepth,
        "settle_depth");
  }

  /** One JSON object on a line (hex/identifier fields need no escaping). */
  public String toJson() {
    StringBuilder b = new StringBuilder(128);
    b.append("{\"network\":\"").append(network).append('"');
    b.append(",\"kind\":\"").append(kind).append('"');
    b.append(",\"anchor_hash\":\"").append(anchorHash).append('"');
    b.append(",\"related\":[");
    for (int i = 0; i < related.size(); i++) {
      if (i > 0) {
        b.append(',');
      }
      b.append('"').append(related.get(i)).append('"');
    }
    b.append("]");
    b.append(",\"slot_no\":").append(slotNo);
    b.append(",\"").append(valueName).append("\":").append(value);
    return b.append("}").toString();
  }
}
