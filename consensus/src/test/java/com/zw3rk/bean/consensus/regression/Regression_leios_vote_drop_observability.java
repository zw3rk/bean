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
package com.zw3rk.bean.consensus.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * Observability regression — the two <b>blind spots</b> in {@link LeiosVoteTally}'s vote-drop
 * accounting, found while diagnosing why a bean Leios producer on musashi has never had a
 * signature reach chain.
 *
 * <p>The diagnosis is that bean's committee SEAT TABLE disagrees with the network's, so bean stamps
 * its votes with a seat index the network assigns to a different pool. The evidence — 42,973
 * {@code 🔎 vote recovered:} lines over three epochs, a stable non-order-preserving permutation, and
 * a set deficit of exactly 2 pools — came entirely from the RECOVERED path, because:
 *
 * <ul>
 *   <li>{@code RESOLVE_INVALID} — a vote from a pool bean does not hold AT ALL — was counted and
 *       never logged. Those are precisely the pools the NETWORK has that bean lacks, so the
 *       measured deficit of 2 was only a LOWER BOUND: an unnamed drop cannot be attributed.
 *   <li>{@code RESOLVE_UNRECOVERABLE} — a committee key verified, but the stake gap exceeded the
 *       σ-drift tolerance — logged the claimed seat and DISCARDED the resolved signer's identity,
 *       even though the resolution had just computed it. One ambiguous pool in the analysis had to
 *       be inferred from the surrounding seat table instead of read off the line.
 * </ul>
 *
 * <p>Nothing here changes acceptance: every assertion below is about counters and operator lines,
 * and the accept/recover/reject verdict for each vote is the pre-existing one.
 */
final class Regression_leios_vote_drop_observability {

  /** A distinct 28-byte pool id per seed. */
  private static byte[] pool(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 7 + i);
    }
    return b;
  }

  private static final byte[] RB_HASH = new byte[32];

  static {
    for (int i = 0; i < 32; i++) {
      RB_HASH[i] = (byte) (0xa0 + i);
    }
  }

  private static String shortHex(byte[] b) {
    return HexFormat.of().formatHex(b).substring(0, 12);
  }

  /**
   * Two pools whose stakes are an order of magnitude apart: seats run stake-ASCENDING, so seat 0 is
   * {@code pool(1)} at 100 and seat 1 is {@code pool(2)} at 1000 — a 900% gap, far outside the 1%
   * σ-drift tolerance, which is what makes a cross-seat signature UNRECOVERABLE rather than
   * recovered.
   */
  private static final List<PoolStake> DIST =
      List.of(new PoolStake(pool(1), 100), new PoolStake(pool(2), 1000));

  private static LeiosCommittee committee() {
    return LeiosCommittee.select(DIST, 1, 1);
  }

  private static List<byte[]> keys(LeiosCommittee c) {
    List<byte[]> keys = new ArrayList<>(c.size());
    for (LeiosCommittee.Member m : c.members()) {
      keys.add(BlsVote.publicKey(BlsVote.demoVoteSecretKeyFromPoolId(m.poolId())));
    }
    return keys;
  }

  private static LeiosVoteTally tally() {
    LeiosCommittee c = committee();
    return new LeiosVoteTally(c, keys(c), RB_HASH, 3, 4);
  }

  /** A vote claiming {@code voterId}, signed by {@code signerPoolId}'s derived key. */
  private static DemoLeiosNotify.Vote voteBy(byte[] signerPoolId, int voterId) {
    BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(signerPoolId);
    return new DemoLeiosNotify.Vote(
        RB_HASH, voterId, BlsVote.signDemoVote(sk, LeiosVoteTally.preimage(RB_HASH)));
  }

  /** Run {@code body} with {@code System.out} captured, and return what it printed. */
  private static String captureOut(Runnable body) {
    PrintStream saved = System.out;
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    try {
      System.setOut(new PrintStream(buf, true, StandardCharsets.UTF_8));
      body.run();
    } finally {
      System.setOut(saved);
    }
    return buf.toString(StandardCharsets.UTF_8);
  }

  // ---- RESOLVE_INVALID: counted, and now NAMED ---------------------------------------------

  /**
   * (+) A vote no committee key verifies — the pool at the network's seat 1 is one bean's committee
   * does not hold — must NAME the claimed seat and the RB, not just tick a counter. This is the
   * line that turns "bean is short some pools" into "bean is short THESE pools".
   */
  @Test
  @DisplayName("(+) an unverifiable vote is named on the operator log, with rb + claimed seat")
  void anInvalidVoteIsNamed() {
    LeiosVoteTally tally = tally();
    String log = captureOut(() -> assertFalse(tally.offer(voteBy(pool(99), 1))));

    assertEquals(1, tally.invalidCount(), "the drop is counted");
    assertEquals(1, tally.resolvedCount(), "and it reached a signature check (the denominator)");
    assertEquals(0, tally.collectedCount(), "acceptance is unchanged: it is NOT tallied");

    assertTrue(log.contains("🔎 vote INVALID:"), "the drop is on the operator log: " + log);
    assertTrue(log.contains("rb=" + shortHex(RB_HASH)), "naming the RB (short hex): " + log);
    assertTrue(log.contains("voterId=1"), "naming the claimed seat: " + log);
    assertTrue(
        log.contains("bean seats " + shortHex(pool(2)) + " at 1"),
        "and the pool BEAN seats there, so the two tables can be diffed: " + log);
    // The line must not over-claim. RESOLVE_INVALID establishes only that no key in bean's
    // committee verified the signature — NOT who the network seats, and NOT that the vote is
    // honest, since a malformed or forged signature reaches the same branch. An operator acting on
    // "the network seats a pool we lack" could be reading attacker-supplied input.
    assertTrue(
        log.contains("the signer is NOT identified"),
        "the line must say the signer is unidentified: " + log);
    assertFalse(
        log.contains("the network seats"),
        "and must NOT assert what the network seats — verification did not establish it: " + log);
  }

  /**
   * (-) The throttle. A producer emits thousands of votes an hour against a multi-gigabyte log, so
   * an unthrottled per-vote line would swamp the very log the diagnosis reads. The clock is this
   * tally's own invalid count, i.e. PER announcing RB: every RB names its first few (4) — enough to
   * enumerate a handful-sized set deficit — and a systemic mismatch collapses to a 1-in-100 sample.
   * The COUNT is never suppressed; it rides the 🌿 status line.
   */
  @Test
  @DisplayName("(-) the invalid line is throttled per RB — the count is not")
  void theInvalidLineIsThrottled() {
    LeiosVoteTally tally = tally();
    String log =
        captureOut(
            () -> {
              for (int i = 0; i < 12; i++) {
                tally.offer(voteBy(pool(99), 1));
              }
            });

    assertEquals(12, tally.invalidCount(), "every drop is counted");
    assertEquals(
        4,
        log.split("🔎 vote INVALID:", -1).length - 1,
        "only the first 4 of the 12 are printed: " + log);
    assertTrue(log.contains("(invalid #4 on this rb)"), "the line carries its ordinal: " + log);
  }

  // ---- RESOLVE_UNRECOVERABLE: the resolved signer is no longer discarded ---------------------

  /**
   * (+) A committee member DID sign, but at a seat whose weight is 10× the claimed seat's — beyond
   * the σ-drift tolerance, so the vote is dropped. The resolution knows exactly who signed; the
   * line must say so. Re-deriving it afterwards would cost a second pass of pairings, which is why
   * the identity rides out of the resolution instead.
   */
  @Test
  @DisplayName("(+) the distant-weight drop names the pool that actually signed, and its stake")
  void theUnrecoverableDropNamesTheSigner() {
    LeiosVoteTally tally = tally();
    // pool(2) sits at seat 1 (stake 1000) but the vote claims seat 0 (pool(1), stake 100).
    String log = captureOut(() -> assertFalse(tally.offer(voteBy(pool(2), 0))));

    assertEquals(1, tally.unrecoverableCount(), "the drop is counted");
    assertEquals(0, tally.invalidCount(), "it is NOT an invalid vote — a committee key verified");
    assertEquals(0, tally.collectedCount(), "acceptance is unchanged: it is NOT tallied");

    assertTrue(log.contains("🔎 vote UNRECOVERABLE:"), log);
    assertTrue(
        log.contains("seat[0]=" + shortHex(pool(1)) + " (weight 100)"),
        "the claimed end: bean's seat and the stake it holds there: " + log);
    assertTrue(
        log.contains("signed by " + shortHex(pool(2)) + " (seat 1, weight 1000)"),
        "the resolved end: WHO signed and at what stake — this used to be discarded: " + log);
  }

  // ---- the denominator ------------------------------------------------------------------------

  /**
   * (+) {@code resolvedCount} counts every vote that reached a signature check, so the three drop
   * counters are rates OF something. A vote that never gets that far — a foreign RB — must not
   * inflate it, or the rate reads low for the wrong reason.
   */
  @Test
  @DisplayName("(+) resolvedCount is the denominator, and a foreign-RB vote never reaches it")
  void resolvedCountIsTheDenominator() {
    LeiosVoteTally tally = tally();
    byte[] otherRb = new byte[32];
    assertFalse(tally.offer(new DemoLeiosNotify.Vote(otherRb, 0, new byte[48])));
    assertEquals(0, tally.resolvedCount(), "a vote for another RB never reaches a signature check");

    captureOut(
        () -> {
          tally.offer(voteBy(pool(99), 1)); // invalid
          tally.offer(voteBy(pool(2), 0)); // unrecoverable
          tally.offer(voteBy(pool(2), 1)); // accepted, fast path
        });
    assertEquals(3, tally.resolvedCount());
    assertEquals(1, tally.invalidCount());
    assertEquals(1, tally.unrecoverableCount());
    assertEquals(1, tally.collectedCount(), "the honest vote is still accepted, unchanged");
  }
}
