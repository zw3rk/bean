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

import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.node.perf.MetricsSections;
import java.util.function.LongSupplier;

/**
 * The demo store's vote-relay counters on {@code /metrics}: what the rc-2026w47 relay filter
 * refused or reopened, and — count first, no behaviour change — the relayed peer votes an
 * rc-2026w49 receiver would disconnect bean on (a signature the tally later disproved, a vote
 * relayed too early or too late for the receiver's window). All are monotonic counters since boot.
 */
public final class LeiosVoteRelayMetrics {

  /** The previous registration, so a second boot in one JVM (a test) does not double the lines. */
  private static MetricsSections.Registration registration;

  private LeiosVoteRelayMetrics() {}

  /** The Prometheus lines for {@code store}. */
  public static String prometheus(LeiosRelayStore store) {
    StringBuilder out = new StringBuilder();
    counter(
        out,
        "bean_leios_vote_relay_disproven_total",
        "Peer votes relayed downstream whose signature the tally later proved invalid (an"
            + " rc-2026w49 receiver disconnects on each: ExnLeiosInvalidVote).",
        store::votesRelayDisproven);
    counter(
        out,
        "bean_leios_vote_relay_too_early_total",
        "Peer votes relayed more than 2 s before onset + 3*L_hdr of their RB (an rc-2026w49"
            + " receiver disconnects on each: ExnLeiosVoteTooEarly).",
        store::votesRelayTooEarly);
    counter(
        out,
        "bean_leios_vote_relay_too_late_total",
        "Peer votes relayed more than 60 s after onset + 3*L_hdr + L_vote + L_diff of their RB"
            + " (an rc-2026w49 receiver disconnects on each: ExnLeiosVoteTooLate).",
        store::votesRelayTooLate);
    counter(
        out,
        "bean_leios_vote_relay_timing_unknown_total",
        "Peer votes relayed while their RB's receive window was not yet known (timing not"
            + " judged).",
        store::votesRelayTimingUnknown);
    counter(
        out,
        "bean_leios_vote_relay_seat_taken_total",
        "Peer votes not relayed because their seat already relayed an undisproven vote.",
        store::votesRelaySeatTaken);
    counter(
        out,
        "bean_leios_vote_relay_reopened_total",
        "Seats that relayed a second vote after the tally disproved the first.",
        store::votesRelayReopened);
    counter(
        out,
        "bean_leios_vote_relay_malformed_in_window_total",
        "Peer sessions ended for an in-window vote whose signature is not a G1 point.",
        store::votesMalformedInWindow);
    counter(
        out,
        "bean_leios_vote_relay_accepted_total",
        "Tally-accepted votes relayed for a seat a forgery had taken.",
        store::votesRelayAccepted);
    return out.toString();
  }

  private static void counter(StringBuilder out, String name, String help, LongSupplier value) {
    out.append("# HELP ").append(name).append(' ').append(help).append('\n');
    out.append("# TYPE ").append(name).append(" counter\n");
    out.append(name).append(' ').append(value.getAsLong()).append('\n');
  }

  /** Export {@code store}'s counters on {@code /metrics}, replacing a previous registration. */
  public static void register(LeiosRelayStore store) {
    synchronized (LeiosVoteRelayMetrics.class) { // the registration is static: the class lock
      if (registration != null) {
        registration.close();
      }
      registration = MetricsSections.shared().register("leios-vote-relay", () -> prometheus(store));
    }
  }
}
