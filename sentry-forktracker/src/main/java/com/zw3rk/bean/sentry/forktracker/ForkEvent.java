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
package com.zw3rk.bean.sentry.forktracker;

import java.util.List;

/**
 * A fork-intelligence finding, rendered to {@code fork_events.jsonl} (design §9). Two kinds for the
 * MVP: {@code fork_created} (a common ancestor with two competing children — a chain split) and
 * {@code rollback_observed} (a peer abandoned its tip). All hashes are lower-case hex.
 *
 * @param network the network tag this finding belongs to (per-network forks never mix)
 * @param kind {@code fork_created} | {@code rollback_observed}
 * @param anchorHash the common ancestor (fork) or the rollback target (rollback)
 * @param related the competing tips (fork) or the abandoned tip (rollback)
 * @param slotNo the fork slot / rollback-to slot
 * @param value block height (fork) or rollback depth in slots (rollback)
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

  static ForkEvent forkCreated(
      String network,
      String commonAncestor,
      List<String> competingTips,
      long slotNo,
      long blockNo) {
    return new ForkEvent(
        network, "fork_created", commonAncestor, competingTips, slotNo, blockNo, "block_no");
  }

  static ForkEvent rollbackObserved(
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
