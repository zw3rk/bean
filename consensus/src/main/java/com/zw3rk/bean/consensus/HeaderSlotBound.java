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

/**
 * BEAN-AR-20260818-01 — is a peer-supplied header's slot a plausible date at all?
 *
 * <p><b>Why this is a shared policy and not a local check.</b> Every header-validation path in bean
 * evolves its Praos epoch nonce up to the header's epoch <em>before</em> it verifies any signature
 * — one Blake2b {@code PraosNonces.tickEpoch} per epoch crossed — so the header's slot alone
 * decides how much work an unauthenticated peer can buy. A single 9-byte {@code uint} of {@code
 * 2^62} costs {@code epochOf(2^62)} ≈ 10¹³ hash-and-allocate iterations: days of one carrier thread
 * at 100% CPU per adversarial peer.
 *
 * <p>The cost is not only CPU. The tick <em>mutates</em> the validator's epoch/nonce state, and not
 * every path has an undo log ({@code HeaderMonitor} notably does not), so a far-future header can
 * leave the maintained η thousands of epochs ahead — after which every legitimate header is scored
 * against the wrong epoch nonce, permanently. Refusing the header before the tick is what prevents
 * that; a bound on the loop alone would not.
 *
 * <p>There were three such paths with the same defect and no shared notion of "plausible", so the
 * bound lives here once: {@link CandidateFragment#extend} (multi-peer follow), {@code
 * HeaderMonitor#check} (single-peer follow), and {@code PeerHeaderValidator#verify}
 * (defence-in-depth, since it is a public {@code HeaderVerifier} anyone may wire).
 *
 * <p><b>What these bounds are worth depends on the epoch length</b>, because what they really bound
 * is {@code slots / epochLength} tick iterations. For every network {@code
 * EpochSchedule.forNetwork} names — mainnet and preprod at 432 000-slot epochs, preview and leios
 * at 86 400 — the advance bound is ≤ 50 ticks per header, and the absolute ceiling ≤ 24 855 ticks
 * for the one header that has no reference slot: a few milliseconds, once. A devnet built through
 * {@code EpochSchedule.fromGenesis} may choose a much shorter epoch, where the same slot distance
 * spans proportionally more epochs; the bound is then looser — still finite, so no peer can spin a
 * thread indefinitely, but not the tight bound the named networks get.
 *
 * <p>Tightening that would mean bounding the epoch delta directly, and such a bound is deliberately
 * NOT added here: it cannot be shown safe without establishing that a legitimate delta is always
 * small on every startup path, and a validator seeded from an old snapshot and then handed a live
 * header — rather than walking to it — would advance many epochs at once and must not be refused. A
 * wrong refusal on the follow path is a chain split, which is worse than the residue.
 */
public final class HeaderSlotBound {

  private HeaderSlotBound() {}

  /**
   * Absolute ceiling on a header's slot. {@code 2^31} slots is ≈ 68 years at the 1-second
   * Shelley-onward slot length, and the live networks are at slot ≈ 1.7·10⁸ (mainnet, 2026) — so
   * this is ~12× the largest slot any network has reached and no conforming peer can produce a
   * header above it this century. It is the bound that still applies when there is no authoritative
   * preceding slot to measure against (the first header off a hash-only anchor), where it alone
   * caps the tick loop at {@code 2^31 / epochLength} iterations — ≈ 5·10³ on mainnet's 432 000-slot
   * epochs.
   */
  public static final long MAX_HEADER_SLOT = 1L << 31;

  /**
   * Largest slot advance a header may make over the last slot we authoritatively know, enforced
   * wherever such a slot is available. 4 320 000 slots is 50 days at the 1-second slot length — ten
   * mainnet epochs — which bounds the pre-crypto tick loop to ≤ 11 iterations per header on
   * mainnet.
   *
   * <p><b>Headroom against conforming traffic.</b> Every path this guards processes a peer's chain
   * header by header, so this bounds the gap between <em>consecutive blocks</em>, never how far
   * behind the node is: a node resuming after months off still receives its anchor's immediate
   * successor first. On mainnet ({@code f = 0.05}) a 50-day empty-slot run has probability {@code
   * 0.95^(4.32e6)} — indistinguishable from zero, and a chain halted that long is dead regardless.
   * 50 days rather than one epoch is deliberate headroom for the dev/test networks bean also
   * follows, where a devnet genuinely can be stopped for weeks and then resume the same chain with
   * a wall-clock-sized slot gap. Byron's 20-second slots make it 1000 days there.
   */
  public static final long MAX_SLOT_ADVANCE = 4_320_000L;

  /**
   * Largest slot a header may lie ahead of the wall-clock slot (CON-2). 300 slots is 5 minutes at
   * the 1-second Shelley-onward slot length — generous headroom for clock skew between honest nodes
   * and for propagation delay, while far below what any stake minority needs to pre-mine a {@code
   * k}-deep future fork (a 1%-stake pool expects ~3 won slots per 300). A header beyond this is
   * either from a peer whose clock disagrees with ours or a pre-mined future chain that would wedge
   * the follow on a fork the network has not produced yet; both are refused before any epoch
   * evolution, the same fail-safe direction as {@link #plausible}.
   */
  public static final long MAX_FUTURE_SLOT_SKEW = 300L;

  /**
   * Whether {@code slot} is within the wall-clock ceiling for a header (CON-2) — {@code slot <=
   * wallClockSlot + MAX_FUTURE_SLOT_SKEW}.
   *
   * <p>Pure and allocation-free, like {@link #plausible}. An unknown wall clock ({@code
   * wallClockSlot < 0}) fails open ({@code true}): a follow with no slot clock wired keeps today's
   * acceptance, and the per-hop {@link #plausible} bound still applies.
   *
   * @param slot the candidate header's slot, exactly as the peer encoded it
   * @param wallClockSlot the current wall-clock slot, or a negative value when unknown
   * @return false when the header is too far ahead of wall-clock and must be refused before any
   *     epoch evolution
   */
  public static boolean timely(long slot, long wallClockSlot) {
    if (slot < 0) {
      return false;
    }
    if (wallClockSlot < 0) {
      return true;
    }
    // `slot` is non-negative and `wallClockSlot` is non-negative, so the difference cannot
    // overflow: a far-future `slot` stays a large positive value and is refused.
    return slot - wallClockSlot <= MAX_FUTURE_SLOT_SKEW;
  }

  /**
   * Whether {@code slot} is a plausible date for a header that follows {@code referenceSlot}.
   *
   * <p>Pure, allocation-free, and cheap enough to run ahead of even a hash comparison — which is
   * the point: it has to be the first thing any of these paths does with a peer-supplied slot.
   *
   * @param slot the candidate header's slot, exactly as the peer encoded it
   * @param referenceSlot the last slot this validator authoritatively knows (a parent header's
   *     slot, or the last folded slot); ignored when {@code referenceKnown} is false
   * @param referenceKnown whether {@code referenceSlot} is a real position rather than an
   *     uninitialised sentinel or a hash-only anchor — when false, only {@link #MAX_HEADER_SLOT}
   *     applies
   * @return false when the header must be refused before any epoch evolution
   */
  public static boolean plausible(long slot, long referenceSlot, boolean referenceKnown) {
    // Negative slots are refused here too: the header decoders' own `slot < 0` checks run inside
    // the
    // verifiers, i.e. after the epoch evolution this guard exists to bound.
    if (slot < 0 || slot > MAX_HEADER_SLOT) {
      return false;
    }
    if (!referenceKnown) {
      return true;
    }
    // Clamped so the subtraction cannot overflow for any reference a caller could hand us (callers
    // legitimately hold Long.MIN_VALUE as "nothing folded yet"); `slot` is already bounded above,
    // so
    // the difference always fits.
    return slot - Math.max(0L, referenceSlot) <= MAX_SLOT_ADVANCE;
  }
}
