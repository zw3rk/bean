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

import java.util.HexFormat;
import java.util.Optional;

/**
 * WS64: wedge forensics for a block the follow path REJECTED (an enforced {@link
 * com.zw3rk.bean.ledger.conway.MonitoredRule}, a baseline phase-1 rule, phase-2, L-SDH script
 * integrity, or a header rule — {@link NodeFollower#recordBlockRejection}).
 *
 * <p>Before this, a block-path rejection reached the follow loop's generic {@code catch
 * (RuntimeException disconnect)} indistinguishable from an ordinary network drop: one opaque
 * "connection ended ... reconnecting" line, no saved evidence, no counter, and — because the
 * follower simply reconnects and re-fetches the same point — a canonical block bean wrongly refuses
 * (the #156 wedge class) retried silently, forever, with nothing for an operator to grep for. This
 * class is the single place that recognises such a rejection and turns it into:
 *
 * <ul>
 *   <li>item 1 — ONE structured WARNING log line naming the cause, its kill-switch, the block (hash
 *       + slot + era) and the rule's own declared-vs-computed detail;
 *   <li>item 2 — a bounded on-disk capture of the raw block + a small public-data JSON (a later
 *       commit);
 *   <li>item 3 — a rate limit so a wedge (the same block retried every reconnect) logs the full
 *       line once and a short counter afterwards (a later commit);
 *   <li>item 4 — a per-cause counter read by {@code /metrics} (a later commit).
 * </ul>
 */
final class RejectedBlockForensics {

  private static final System.Logger LOG = System.getLogger(RejectedBlockForensics.class.getName());
  private static final HexFormat HEX = HexFormat.of();

  /** WS64: the cause bucket for a header (CONS-1) rejection — never a {@code MonitoredRule}. */
  static final String HEADER_CAUSE = "HEADER";

  RejectedBlockForensics() {}

  /**
   * One block-path rejection, already resolved to its cause and kill-switch by the caller (see
   * {@link NodeFollower#recordBlockRejection}) — this class renders and records it, it does not
   * classify it.
   *
   * @param cause a {@link com.zw3rk.bean.ledger.conway.MonitoredRule#name()}, {@link
   *     com.zw3rk.bean.ledger.conway.LedgerValidator#SCRIPT_INTEGRITY_CAUSE}, {@link
   *     BlockValidator#PHASE1_BASELINE_CAUSE}, {@link BlockValidator#PHASE2_CAUSE}, or {@link
   *     #HEADER_CAUSE}
   * @param killSwitchProperty the {@code -D} property that alone governs {@code cause}, or empty
   *     when only {@link BlockValidator#GENERAL_KILL_SWITCH} does
   * @param blockHash the rejected block's header hash
   * @param slot the rejected block's slot
   * @param era the rejected block's era name, or {@code "UNKNOWN"}
   * @param detail the rule's own message — already carries the offending tx id and the
   *     declared-vs-computed values for every rule surveyed (WS64 extended the one exception that
   *     did not: the generic phase-1 "fails at slot N" wrapper — see {@code BlockValidator#check})
   */
  record Rejection(
      String cause,
      Optional<String> killSwitchProperty,
      byte[] blockHash,
      long slot,
      String era,
      String detail) {}

  /** Log the one structured rejection line for {@code r}. */
  void onRejected(Rejection r) {
    LOG.log(System.Logger.Level.WARNING, formatRejectionLine(r));
  }

  /**
   * Pure line formatter (the test seam — {@code RejectedBlockForensicsTest} asserts on this
   * directly rather than intercepting {@link System.Logger} output).
   */
  static String formatRejectionLine(Rejection r) {
    String killSwitch =
        r.killSwitchProperty()
            .map(p -> "-D" + p + "=true, or the general " + BlockValidator.GENERAL_KILL_SWITCH)
            .orElse(BlockValidator.GENERAL_KILL_SWITCH);
    return "⛔ REJECT cause="
        + r.cause()
        + " block="
        + HEX.formatHex(r.blockHash())
        + " slot="
        + r.slot()
        + " era="
        + r.era()
        + " kill-switch="
        + killSwitch
        + " detail=\""
        + r.detail()
        + "\"";
  }
}
