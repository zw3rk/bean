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
package com.zw3rk.bean.consensus.leios;

/**
 * When an EB's voters may vote, measured in wall-clock milliseconds from the onset of its
 * announcing slot. This is upstream's {@code LeiosVoteTiming} (ouroboros-consensus {@code
 * 2416493b}, {@code ouroboros-consensus/src/ouroboros-consensus/LeiosDemoTypes.hs:2805-2826}):
 *
 * <pre>{@code
 * leiosVoteTiming pp = LeiosVoteTiming
 *   { leiosVoteOpens  = 3 * seconds (pp ^. ppLeiosAnnouncementPeriodLengthL)   -- key 40
 *   , leiosVoteWindow =     seconds (pp ^. ppLeiosVotePeriodLengthL) }         -- key 41
 * defaultLeiosVoteTiming = LeiosVoteTiming { leiosVoteOpens = 3, leiosVoteWindow = 4 }
 * }</pre>
 *
 * <p>The voter ({@code LeiosVoting.hs:179-211}) arms a timer at {@code voteAt = onset + opens} and
 * judges a vote too late when {@code now > deadline} with {@code deadline = voteAt + window}
 * ({@code LeiosVoting.hs:321, :377}). So both ends are inclusive instants: {@link #within} is
 * {@code opensAt <= now <= deadline}. The periods are durations, not slot counts, so nothing here
 * rounds; the slot projections ({@link #firstOpenSlot}, {@link #deadlineSlot}) are for
 * slot-granular diagnostics only and say what a decision taken at a slot's onset would see.
 *
 * @param voteOpensMs the equivocation-detection wait, {@code 3 · L_hdr}, in milliseconds
 * @param voteWindowMs how long after opening a vote is still in time, {@code L_vote}, in
 *     milliseconds
 */
public record LeiosVoteTiming(long voteOpensMs, long voteWindowMs) {

  /** Upstream's {@code defaultLeiosVoteTiming}: eras without Leios protocol parameters. */
  public static final LeiosVoteTiming DEFAULT = new LeiosVoteTiming(3000, 4000);

  public LeiosVoteTiming {
    if (voteOpensMs < 0 || voteWindowMs < 0) {
      throw new IllegalArgumentException(
          "a vote timing must not be negative: opens=" + voteOpensMs + " window=" + voteWindowMs);
    }
    Math.addExact(voteOpensMs, voteWindowMs); // the deadline offset must be representable
  }

  /**
   * The timing the protocol parameters set: {@code 3 ·} key 40 and key 41, both milliseconds.
   *
   * @param announcementPeriodMs {@code leiosAnnouncementPeriodLength} (update key 40)
   * @param votePeriodMs {@code leiosVotePeriodLength} (update key 41)
   */
  public static LeiosVoteTiming ofPeriods(long announcementPeriodMs, long votePeriodMs) {
    return new LeiosVoteTiming(Math.multiplyExact(3L, announcementPeriodMs), votePeriodMs);
  }

  /** The deadline as an offset from the announcing slot's onset: {@code opens + window}. */
  public long deadlineOffsetMs() {
    return voteOpensMs + voteWindowMs;
  }

  /** The instant the window opens for an EB whose announcing slot began at {@code onsetMs}. */
  public long opensAtMillis(long onsetMs) {
    return Math.addExact(onsetMs, voteOpensMs);
  }

  /** The last instant a vote is in time ({@code voteDeadline} upstream). */
  public long deadlineMillis(long onsetMs) {
    return Math.addExact(onsetMs, deadlineOffsetMs());
  }

  /** Whether the window has opened at {@code nowMs}: the vote timer has fired. */
  public boolean open(long onsetMs, long nowMs) {
    return nowMs >= opensAtMillis(onsetMs);
  }

  /** Upstream's {@code TooLate}: {@code now > deadline}, strictly. */
  public boolean tooLate(long onsetMs, long nowMs) {
    return nowMs > deadlineMillis(onsetMs);
  }

  /** Whether a vote may be cast at {@code nowMs}: open and not too late, both ends inclusive. */
  public boolean within(long onsetMs, long nowMs) {
    return open(onsetMs, nowMs) && !tooLate(onsetMs, nowMs);
  }

  /**
   * The first slot whose onset lies in the window ({@code announceSlot + ⌈opens / slot⌉}). On a
   * slot length that does not divide {@code opens} the window opens inside the slot before.
   */
  public long firstOpenSlot(long announceSlot, long slotLengthMs) {
    requireSlotLength(slotLengthMs);
    return announceSlot + Math.addExact(voteOpensMs, slotLengthMs - 1) / slotLengthMs;
  }

  /**
   * The last slot whose onset is not past the deadline ({@code announceSlot + ⌊(opens + window) /
   * slot⌋}): a slot {@code s} is past the deadline exactly when {@code s > deadlineSlot}. With
   * 1000/4000 ms and 1 s slots this is {@code announce + 7}.
   */
  public long deadlineSlot(long announceSlot, long slotLengthMs) {
    requireSlotLength(slotLengthMs);
    return announceSlot + deadlineOffsetMs() / slotLengthMs;
  }

  /**
   * As {@link #within}, for a decision taken at the onset of slot {@code nowSlot}: the clock is the
   * slot onset, so the answer depends on the slot only. Used where no wall clock is wired.
   */
  public boolean withinAtSlotOnset(long announceSlot, long nowSlot, long slotLengthMs) {
    requireSlotLength(slotLengthMs);
    return within(0, Math.multiplyExact(nowSlot - announceSlot, slotLengthMs));
  }

  private static void requireSlotLength(long slotLengthMs) {
    if (slotLengthMs <= 0) {
      throw new IllegalArgumentException("the slot length must be positive: " + slotLengthMs);
    }
  }
}
