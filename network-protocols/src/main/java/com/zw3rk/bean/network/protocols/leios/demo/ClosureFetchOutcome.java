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
 * body itself: bean's own responder sends NO reply for content it does not hold ({@code
 * DemoLeiosFetchServer}, the #126 skip), so both look like a bounded receive timeout — that is
 * {@link #NO_EB_REPLY}, and its description says so.
 *
 * <p><b>The Haskell node behaves differently.</b> At the pinned revision {@code 840e789b} a
 * LeiosFetch request for data the node does not hold is not skipped: {@code msgLeiosBlockRequest}
 * throws {@code ExnLeiosUnknownBlockRequested} (and {@code msgLeiosBlockTxsRequest} throws {@code
 * ExnLeiosUnknownTxsRequested}), both defined in {@code ouroboros-consensus/src/ouroboros-consensus/
 * LeiosDemoLogic.hs} ({@code :279}, {@code :328-332}, {@code :1955-1958}). The exception leaves the
 * server peer and the connection goes down with it. Against such a peer a miss therefore shows up
 * as a dropped connection ({@link #FETCH_FAILED}), not as a timeout, and each such request costs
 * the whole link, with everything else multiplexed on it.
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
   * No usable EB-body reply arrived within the deadline — the peer does not hold the EB (bean's
   * own #126 skip sends nothing) or is unresponsive; the wire cannot tell those apart. A Haskell
   * peer does not skip: it drops the connection on a request for unknown data (see the class
   * comment), which is {@link #FETCH_FAILED}.
   */
  NO_EB_REPLY("no EB-body reply within the deadline: peer missing it, or unresponsive"),
  /**
   * The peer answered with an <b>empty</b> EB body — it does not hold this EB (yet).
   *
   * <p>This is how peers on magic-164 say "I don't have it", and it is the single most common
   * in-window outcome there (measured; not derived from the pinned Haskell source, where a request
   * for an unknown EB throws {@code ExnLeiosUnknownBlockRequested} and ends the connection, see the
   * class comment). It is NOT the {@code #126 skip} semantics the {@link
   * #NO_EB_REPLY} doc describes: rather than sending nothing, the responder sends a well-formed EB
   * body carrying zero transaction references, whose hash is therefore {@code Blake2b256(0xa0)} —
   * the same twelve leading hex digits, {@code d36a2619a672}, on every peer and every slot
   * (measured: 90 of 90 records, then 148 of 148). Reporting it as {@link #EB_MISMATCH} conflated a
   * routine negative with a corrupt one and split a single event across two labels, which made
   * every exhaustion measurement read as two unrelated problems.
   *
   * <p>Peers answer this in LOCKSTEP: for one announced EB all thirteen sources return it inside
   * the same wave, so it carries no information about the peer, only about the EB. Treat it as
   * cheap (~230 ms) and definitive-for-now, never as a reason to drop a source — the same peer that
   * answers absent nine times serves two hundred more.
   */
  EB_ABSENT("peer answered with an empty EB body: it does not hold this EB yet"),
  /**
   * The peer served a NON-EMPTY EB body whose hash does not match the announced point
   * (corrupt/mispaired). Genuinely anomalous — {@link #EB_ABSENT} covers the routine negative.
   */
  EB_MISMATCH("EB body served but its hash does not match the announced point"),
  /** The peer served the EB body but the tx closure could not be completed from it. */
  CLOSURE_INCOMPLETE("EB body served but the tx closure could not be completed"),
  /**
   * The peer served a closure tx body that does not hash to the reference its EB commits to
   * (upstream {@code ExnLeiosBlockTxsJobMismatch … JobCommitmentMismatch}). The reply was rejected
   * whole, nothing was deposited, and the connection ended; the EB stays unacquired (never voted
   * on, never applied) and the next source is tried, as upstream releases the jobs for another
   * peer. See {@code ClosureCommitment} for the policy and its upstream lines.
   */
  COMMITMENT_MISMATCH(
      "closure tx body does not hash to its EB reference: reply rejected, connection ended"),
  /** The connection or protocol failed mid-fetch (after the handshake), or the fetcher threw. */
  FETCH_FAILED("connection/protocol failure mid-fetch"),
  /**
   * WE tore the dial down: another source won the concurrent race for this closure (see {@code
   * LeiosClosureSources#racingDialer}), so the connection was closed and the thread interrupted
   * before this source could conclude. Deliberately NOT one of the failure values above — a loser
   * we cancelled says nothing about that peer's health, and counting it as a peer failure would
   * poison exactly the forensics this enum exists to provide.
   */
  RACE_ABANDONED("dial abandoned: another source won the race"),
  /**
   * BF-5: nothing was requested — {@link LeiosFetchAdmission} held this attempt back until its
   * deadline, because another copy of the same EB body or closure was in flight and had not
   * stalled (or the node-wide fetch byte budget stayed full). Like {@link #RACE_ABANDONED} it says
   * nothing about the peer, and a fresh dial for the same datum would only wait in the same place.
   */
  ADMISSION_DEFERRED("not requested: another copy was in flight, or the fetch budget was full");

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
