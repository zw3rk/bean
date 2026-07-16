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

/**
 * The <b>ENFORCE-mode park</b> of a certified Ranking Block whose Endorser Block carries a
 * transaction that fails phase-1 validation (M9.2 P2 §6.3.4, {@code
 * lode/plan/m9.2-authoritative-leios-eb-validation.md}). It is thrown by the EB fold seam only when
 * <b>all</b> of: the node is on the Leios wire, the operator has flipped {@code
 * -Dcardano.bean.leios.eb.enforce=true} (default OFF), the certified EB's closure <b>was
 * obtained</b> (a missing closure is the WP9 availability case — always body-only, never a park),
 * and a closure transaction <b>decoded but failed a phase-1 rule</b> (double-spend / bad witness /
 * value not conserved). It mirrors the reference parking a CertRB whose closure is missing/invalid
 * ({@code respin-wire-2026-07.md} §certify-rule 4): bean refuses to fold the divergent EB state.
 *
 * <p><b>Why a throw is acceptable here (and the WP9 wedge is not).</b> The WP9 park-by-throw wedge
 * looped on a <em>transient availability</em> failure (a not-yet-fetched closure during normal
 * catch-up) — a false park that recurred forever. This park fires only on a <em>genuine
 * validity</em> failure (a decodable tx that violates a ledger rule), which never occurs on honest
 * settled history — the synthetic divergence soak proves zero false-reject before enforce is
 * flipped. Enforce is owner-gated and default-OFF precisely so this halt is a deliberate, post-soak
 * fail-closed posture, not a routine adoption path. In the shipped default (MONITOR) this is never
 * thrown — the fold banners and continues body-only, preserving the no-wedge invariant.
 */
public final class LeiosCertRbParkedException extends RuntimeException {

  public LeiosCertRbParkedException(String message) {
    super(message);
  }
}
