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

import com.zw3rk.bean.crypto.BlsVote;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/**
 * L-VFLOOD measurement harness — NOT a gate. Wall-clock and pairing-check cost per offered vote on
 * a {@link LeiosVoteTally}, by vote class, for committee sizes named in {@code BEAN_BENCH_VFLOOD}
 * (comma-separated, e.g. {@code 110,900}; magic-164 seats ~110 pools today, the governed cap is
 * 900). Off unless the variable is set. Results go to stdout (the JUnit XML {@code system-out})
 * and, line by line as they are measured, to the file named by {@code BEAN_BENCH_VFLOOD_OUT}:
 *
 * <pre>VFLOOD-BENCH n=&lt;N&gt; class=&lt;c&gt; votes=&lt;k&gt; us/vote=&lt;t&gt; checks/vote=&lt;c&gt; accepted=&lt;a&gt;</pre>
 *
 * <ul>
 *   <li>{@code legit-fast}: every seat votes with its own key at its own seat.
 *   <li>{@code legit-recovered}: every seat votes, but adjacent near-equal-stake pairs are swapped
 *       (the WP16 σ-drift permutation) so every vote needs identity recovery.
 *   <li>{@code junk-random}: 48 random bytes (almost never a valid G1 point).
 *   <li>{@code junk-validpoint}: a real committee signature over a DIFFERENT RB — a valid G1
 *       point no key verifies for this RB, the cheapest worst case for an attacker; {@code
 *       -marginal} repeats the batch on the same tally, so it excludes one-time per-tally work.
 *   <li>{@code junk-replay}: the last seat's real signature re-stamped at other seats.
 * </ul>
 */
@EnabledIfEnvironmentVariable(named = "BEAN_BENCH_VFLOOD", matches = ".+")
final class LeiosVoteFloodCostBench {

  private static byte[] pid(int n) {
    byte[] b = new byte[28];
    b[0] = (byte) (n >>> 8);
    b[1] = (byte) n;
    b[27] = 0x42;
    return b;
  }

  private static byte[] rb(int seed) {
    byte[] b = new byte[32];
    new Random(seed).nextBytes(b);
    return b;
  }

  private static byte[] sign(LeiosCommittee c, int seat, byte[] rb) {
    BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(c.member(seat).orElseThrow().poolId());
    return BlsVote.signDemoVote(sk, LeiosVoteTally.preimage(rb));
  }

  @Test
  void measure() {
    System.setProperty("cardano.bean.leios.recovery.log", "false");
    for (String n : System.getenv("BEAN_BENCH_VFLOOD").split(",")) {
      run(Integer.parseInt(n.trim()));
    }
  }

  private static void run(int n) {
    List<PoolStake> dist = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      dist.add(new PoolStake(pid(i), 1_000_000L + i)); // the dense ~1M cluster, all within 1%
    }
    LeiosCommittee c = LeiosCommittee.select(dist, 1, 1);
    List<byte[]> keys = new ArrayList<>();
    for (LeiosCommittee.Member m : c.members()) {
      keys.add(BlsVote.publicKey(BlsVote.demoVoteSecretKeyFromPoolId(m.poolId())));
    }
    byte[] rb = rb(1);
    int junk = Math.max(10, 4000 / n);

    // warm-up (JIT + native lib)
    LeiosVoteTally warm = new LeiosVoteTally(c, keys, rb, 3, 4);
    for (int s = 0; s < Math.min(n, 20); s++) {
      warm.offer(new CastVote(rb, s, sign(c, s, rb)));
    }

    List<CastVote> fast = new ArrayList<>();
    List<CastVote> recovered = new ArrayList<>();
    for (int s = 0; s < n; s++) {
      fast.add(new CastVote(rb, s, sign(c, s, rb)));
      int signer = (s ^ 1) < n ? s ^ 1 : s;
      recovered.add(new CastVote(rb, s, sign(c, signer, rb)));
    }
    report(n, "legit-fast", new LeiosVoteTally(c, keys, rb, 3, 4), fast);
    // Recovery costs O(seat) pairings per vote, so at n=900 the whole committee is ~400k pairings;
    // an evenly spaced sample of at most 120 seats measures the same per-vote mean.
    List<CastVote> recoveredSample = new ArrayList<>();
    int stride = Math.max(1, n / 120);
    for (int s = 0; s < n; s += stride) {
      recoveredSample.add(recovered.get(s));
    }
    report(n, "legit-recovered", new LeiosVoteTally(c, keys, rb, 3, 4), recoveredSample);

    Random r = new Random(7);
    List<CastVote> random = new ArrayList<>();
    List<CastVote> validPoint = new ArrayList<>();
    List<CastVote> replay = new ArrayList<>();
    byte[] foreign = sign(c, 0, rb(2));
    byte[] last = sign(c, n - 1, rb);
    for (int i = 0; i < junk; i++) {
      byte[] sig = new byte[48];
      r.nextBytes(sig);
      random.add(new CastVote(rb, i % n, sig));
      validPoint.add(new CastVote(rb, i % n, foreign));
      replay.add(new CastVote(rb, i % (n - 1), last));
    }
    report(n, "junk-random", new LeiosVoteTally(c, keys, rb, 3, 4), random);
    LeiosVoteTally validPointTally = new LeiosVoteTally(c, keys, rb, 3, 4);
    report(n, "junk-validpoint", validPointTally, validPoint);
    // The MARGINAL cost: a second batch on the same tally, after any one-time per-tally work.
    report(n, "junk-validpoint-marginal", validPointTally, validPoint);
    LeiosVoteTally replayTally = new LeiosVoteTally(c, keys, rb, 3, 4);
    replayTally.offer(new CastVote(rb, n - 1, last)); // the genuine vote lands first
    report(n, "junk-replay", replayTally, replay);
  }

  private static void report(int n, String kind, LeiosVoteTally t, List<CastVote> votes) {
    long checks0 = t.signatureCheckCount();
    int accepted = 0;
    long t0 = System.nanoTime();
    for (CastVote v : votes) {
      if (t.offer(v)) {
        accepted++;
      }
    }
    long dt = System.nanoTime() - t0;
    String line =
        String.format(
            "VFLOOD-BENCH n=%d class=%s votes=%d us/vote=%.1f checks/vote=%.2f accepted=%d quorum=%b",
        n,
        kind,
        votes.size(),
        dt / 1e3 / votes.size(),
        (double) (t.signatureCheckCount() - checks0) / votes.size(),
        accepted,
            t.hasQuorum());
    System.out.println(line);
    String out = System.getenv("BEAN_BENCH_VFLOOD_OUT");
    if (out != null) {
      try {
        java.nio.file.Files.writeString(
            java.nio.file.Path.of(out),
            line + System.lineSeparator(),
            java.nio.file.StandardOpenOption.CREATE,
            java.nio.file.StandardOpenOption.APPEND);
      } catch (java.io.IOException e) {
        throw new java.io.UncheckedIOException(e);
      }
    }
  }
}
