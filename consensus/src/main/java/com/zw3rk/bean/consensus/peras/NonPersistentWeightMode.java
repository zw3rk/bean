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
package com.zw3rk.bean.consensus.peras;

/**
 * How a non-persistent voter's weight is computed from the seats local sortition granted them.
 * The mode is explicit configuration, never silently inferred: certifying a voter under the
 * wrong mode changes quorum arithmetic, so a committee records the mode it was built with.
 */
public enum NonPersistentWeightMode {

  /**
   * The mathematically sound CCS '23 / WFALS-model formula (upstream {@code
   * WFALS/Model.hs} {@code localSortition}): each non-persistent seat carries weight {@code
   * nonPersistentStake / nonPersistentCommitteeSize}, so a voter's weight is {@code numSeats *
   * (nonPersistentStake / nonPersistentCommitteeSize) / totalStake}. In expectation
   * ({@code E[numSeats] = lambda}) this reproduces the voter's stake share, and the expected
   * total committee weight is exactly 1. This is the default and the only mode a production
   * committee should use.
   */
  SPEC_MODEL,

  /**
   * Byte-for-byte upstream {@code Committee/WFALS.hs} {@code implEligiblePartyVoteWeight} at
   * {@code WFALS.hs:542-545}: weight {@code = numSeats * voterStake / nonPersistentStake /
   * totalStake}. This is quadratic in the voter's stake instead of linear, so it breaks quorum
   * normalization (a large non-persistent voter's expected weight is over-counted, a small
   * one's under-counted) — the live upstream bug recorded in the Wave P1 plan. It exists solely
   * so interoperability tests against an unpatched upstream node can switch explicitly; it must
   * never be the silent default.
   */
  UPSTREAM_BUG_COMPAT
}
