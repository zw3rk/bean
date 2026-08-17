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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * BEAN-AR-20260818-01 — the shared header-slot plausibility bound.
 *
 * <p>This predicate decides, for three separate header-validation paths, whether a peer's header is
 * examined at all. Both directions matter equally: too lenient and an unauthenticated peer buys an
 * unbounded pre-crypto epoch-tick loop, too strict and bean refuses a header the network accepted —
 * which on the follow path is a chain split. So the accept cases here are as load-bearing as the
 * reject ones, and the exact boundary values are pinned rather than approximated.
 */
final class HeaderSlotBoundTest {

  @Test
  void theAbsoluteCeilingIsInclusiveAndRejectsAboveIt() {
    assertTrue(
        HeaderSlotBound.plausible(HeaderSlotBound.MAX_HEADER_SLOT, 0, false),
        "the ceiling itself is a permitted slot");
    assertFalse(
        HeaderSlotBound.plausible(HeaderSlotBound.MAX_HEADER_SLOT + 1, 0, false),
        "one slot above the ceiling is refused");
    assertFalse(
        HeaderSlotBound.plausible(Long.MAX_VALUE, 0, false),
        "the cheapest attack — a 9-byte uint of 2^63-1 — is refused");
    assertFalse(
        HeaderSlotBound.plausible(1L << 62, 0, false),
        "the finding's own example slot (2^62) is refused");
  }

  @Test
  void aNegativeSlotIsRefusedBeforeAnyDecoderSeesIt() {
    // The header decoders' own `slot < 0` checks live INSIDE the verifiers, i.e. downstream of the
    // epoch evolution this guard exists to bound, so the bound has to reject them itself.
    assertFalse(HeaderSlotBound.plausible(-1, 0, false), "a negative slot is not a date");
    assertFalse(HeaderSlotBound.plausible(Long.MIN_VALUE, 0, false), "nor is the extreme");
  }

  @Test
  void theAdvanceOverAKnownReferenceIsInclusiveAndRejectsAboveIt() {
    long reference = 1_000_000L;
    assertTrue(
        HeaderSlotBound.plausible(reference + HeaderSlotBound.MAX_SLOT_ADVANCE, reference, true),
        "a gap of exactly the bound is permitted");
    assertFalse(
        HeaderSlotBound.plausible(reference + HeaderSlotBound.MAX_SLOT_ADVANCE + 1, reference, true),
        "one slot beyond the bound is refused");
  }

  @Test
  void aKnownReferenceIsIgnoredWhenTheCallerSaysItIsNotPositioned() {
    // The first header off a hash-only anchor has no parent slot to measure against; only the
    // absolute ceiling applies there, and a live-scale slot must still be admitted.
    long liveMainnetScaleSlot = 170_000_000L;
    assertTrue(
        HeaderSlotBound.plausible(liveMainnetScaleSlot, 0, false),
        "a real mainnet-scale slot must be admitted off an unpositioned anchor");
    assertFalse(
        HeaderSlotBound.plausible(liveMainnetScaleSlot, 0, true),
        "the same slot IS refused when slot 0 is authoritative — that is a 5-year jump");
  }

  @Test
  void anUninitialisedReferenceDoesNotOverflowIntoAcceptingEverything() {
    // Callers legitimately hold Long.MIN_VALUE as "nothing folded yet" while still reporting a known
    // reference, so a naive `slot - reference` would overflow to a negative difference and admit any
    // slot at all — the guard would silently become a no-op on exactly the fresh-start path.
    assertTrue(
        HeaderSlotBound.plausible(500, Long.MIN_VALUE, true),
        "a small slot is admitted against a sentinel reference");
    assertFalse(
        HeaderSlotBound.plausible(HeaderSlotBound.MAX_SLOT_ADVANCE + 1, Long.MIN_VALUE, true),
        "but the bound still binds: the sentinel is clamped to 0, not treated as minus infinity");
  }

  @Test
  void aSlotBehindTheReferenceIsNotThisGuardsBusiness() {
    // Re-delivered and rolled-back headers are handled by the callers' own idempotency guards; this
    // predicate must not start rejecting them, or a rollback would look like an attack.
    assertTrue(
        HeaderSlotBound.plausible(5, 1_000_000, true), "a past slot is plausible as far as this goes");
  }
}
