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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The INVALID diagnostic must be bounded PROCESS-WIDE, not merely per announcing RB.
 *
 * <p>The per-RB throttle (first N, then every 100th) bounds one tally. It does not bound the
 * producer: every new announcing RB starts a fresh allowance, so at roughly one RB per second the
 * floor is ~14,400 lines/hour, and the retention window lets thousands of live contexts spend their
 * allowance at once. The {@code printf} runs INSIDE the offer path, so an unbounded diagnostic would
 * delay vote processing — perturbing the very producer the instrumentation exists to measure, and
 * flooding the multi-gigabyte log it exists to make readable.
 *
 * <p>This pins the ceiling itself. Deleting the budget check leaves every other test in this area
 * green, which is precisely why it needs its own regression: a guard nothing tests is a guard a
 * later edit removes without anyone noticing.
 */
final class Regression_leios_invalid_log_is_globally_bounded {

  private static final byte[] RB_HASH = fill(32, 0xA0);

  private static byte[] fill(int n, int seed) {
    byte[] b = new byte[n];
    for (int i = 0; i < n; i++) {
      b[i] = (byte) (seed + i);
    }
    return b;
  }

  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 7 + i + 1);
    }
    return b;
  }

  /** Two seated pools; the signer below is a THIRD pool, so no committee key can verify it. */
  private static LeiosVoteTally tally() {
    LeiosCommittee c =
        LeiosCommittee.select(
            java.util.List.of(new PoolStake(pool(1), 100), new PoolStake(pool(2), 300)), 1, 1);
    java.util.List<byte[]> keys = new java.util.ArrayList<>();
    for (LeiosCommittee.Member m : c.members()) {
      keys.add(BlsVote.publicKey(BlsVote.demoVoteSecretKeyFromPoolId(m.poolId())));
    }
    return new LeiosVoteTally(c, keys, RB_HASH, 3, 4);
  }

  /** A signature from a pool the committee does not contain — the RESOLVE_INVALID branch. */
  private static DemoLeiosNotify.Vote strangerVote(int voterId) {
    java.math.BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(pool(99));
    return new DemoLeiosNotify.Vote(
        RB_HASH, voterId, BlsVote.signDemoVote(sk, LeiosVoteTally.preimage(RB_HASH)));
  }

  private static String stdoutOf(Runnable body) {
    java.io.PrintStream saved = System.out;
    java.io.ByteArrayOutputStream buf = new java.io.ByteArrayOutputStream();
    try {
      System.setOut(new java.io.PrintStream(buf, true, java.nio.charset.StandardCharsets.UTF_8));
      body.run();
    } finally {
      System.setOut(saved);
    }
    return buf.toString(java.nio.charset.StandardCharsets.UTF_8);
  }

  /**
   * (-) THE CEILING. With the process-wide allowance spent, a fresh RB's FIRST invalid vote — the
   * one the per-RB throttle would always let through — must still be suppressed. This is the case
   * the per-RB clock cannot bound: every new RB refreshes its own allowance.
   */
  @Test
  @DisplayName("(-) a spent global budget suppresses even a fresh RB's first invalid line")
  void aSpentGlobalBudgetSuppressesEvenTheFirstLineOfAFreshRb() {
    long before = LeiosVoteTally.remainingInvalidLogBudgetForTest();
    try {
      LeiosVoteTally.setInvalidLogBudgetForTest(0L);
      LeiosVoteTally fresh = tally();
      String log = stdoutOf(() -> fresh.offer(strangerVote(0)));
      org.junit.jupiter.api.Assertions.assertFalse(
          log.contains("vote INVALID:"),
          "the global ceiling must bound the producer, not just one RB: " + log);
    } finally {
      LeiosVoteTally.setInvalidLogBudgetForTest(before);
    }
  }

  /** (+) With allowance remaining, the same vote IS named — the ceiling gates, it does not disable. */
  @Test
  @DisplayName("(+) with budget remaining the invalid vote is still named")
  void withBudgetRemainingTheInvalidVoteIsStillNamed() {
    long before = LeiosVoteTally.remainingInvalidLogBudgetForTest();
    try {
      LeiosVoteTally.setInvalidLogBudgetForTest(5L);
      LeiosVoteTally fresh = tally();
      String log = stdoutOf(() -> fresh.offer(strangerVote(0)));
      assertTrue(
          log.contains("vote INVALID:"),
          "a budgeted line must still be emitted — the ceiling must not silence the diagnostic: "
              + log);
    } finally {
      LeiosVoteTally.setInvalidLogBudgetForTest(before);
    }
  }
}
