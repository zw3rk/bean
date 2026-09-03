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
package com.zw3rk.bean.network.protocols.leios.demo;

/**
 * The distinguishable result of ONE targeted closure fetch against ONE source ({@link
 * LeiosEbFollower#fetchClosureOutcome}).
 *
 * <p><b>Why this exists.</b> The 2026-08-30T00:28Z body-only concession (certified Leios EB closure
 * unobtainable → ledger divergence → from-genesis rebuild) could not be root-caused from the log:
 * the concession line reported only an attempt COUNT, so transient connectivity, a timing squeeze,
 * and a fetch-path defect were indistinguishable after the fact. Each value below separates one of
 * those explanations: a {@link #CONNECT_FAILED} run is connectivity, a {@link #NO_EB_REPLY} run is
 * the peer missing the data (or a hang), a {@link #CLOSURE_INCOMPLETE} run is a peer that answered
 * but could not complete the closure, and a late {@link #SERVED} is a timing squeeze.
 *
 * <p>{@link #RACE_ABANDONED} is the one value that is not about the peer at all: it says the
 * closure race cancelled this dial because another source had already served. Keeping it separate
 * is what stops a healthy peer from looking dead in the journal once every rung dials in parallel.
 *
 * <p>The wire cannot split "the peer does not hold it" from "the peer is unresponsive" for the EB
 * body itself: a w27+ responder legitimately sends NO reply for content it does not hold (#126 skip
 * semantics), so both look like a bounded receive timeout — that is {@link #NO_EB_REPLY}, and its
 * description says so.
 */
public enum ClosureFetchOutcome {
  /** The closure was already held locally — no dial happened. */
  ALREADY_HELD("closure already held locally, no dial"),
  /** The peer served the EB body and its full, hash-verified tx closure. */
  SERVED("EB + full closure served"),
  /** The TCP connect (or the connect-phase of the dial) failed. */
  CONNECT_FAILED("TCP connect failed"),
  /** The peer accepted the connection but not the handshake (version/magic refusal or error). */
  HANDSHAKE_REJECTED("handshake not accepted"),
  /**
   * No usable EB-body reply arrived within the deadline — the peer does not hold the EB (#126 skip
   * sends nothing) or is unresponsive; the wire cannot tell those apart.
   */
  NO_EB_REPLY("no EB-body reply within the deadline: peer missing it, or unresponsive"),
  /**
   * The peer served an EB body whose hash does not match the announced point (corrupt/mispaired).
   */
  EB_MISMATCH("EB body served but its hash does not match the announced point"),
  /** The peer served the EB body but the tx closure could not be completed from it. */
  CLOSURE_INCOMPLETE("EB body served but the tx closure could not be completed"),
  /** The connection or protocol failed mid-fetch (after the handshake), or the fetcher threw. */
  FETCH_FAILED("connection/protocol failure mid-fetch"),
  /**
   * WE tore the dial down: another source won the concurrent race for this closure (see {@code
   * LeiosClosureSources#racingDialer}), so the connection was closed and the thread interrupted
   * before this source could conclude. Deliberately NOT one of the failure values above — a loser
   * we cancelled says nothing about that peer's health, and counting it as a peer failure would
   * poison exactly the forensics this enum exists to provide.
   */
  RACE_ABANDONED("dial abandoned: another source won the race");

  private final String detail;

  ClosureFetchOutcome(String detail) {
    this.detail = detail;
  }

  /** True when the closure is held locally after this outcome — the fetch succeeded. */
  public boolean held() {
    return this == ALREADY_HELD || this == SERVED;
  }

  /** One short human-readable phrase for log lines. */
  public String detail() {
    return detail;
  }
}
