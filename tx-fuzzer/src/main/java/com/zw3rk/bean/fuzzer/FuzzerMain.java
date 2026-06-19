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
package com.zw3rk.bean.fuzzer;

import com.zw3rk.bean.fuzzer.N2cBlaster.BlastResult;
import com.zw3rk.bean.fuzzer.N2cBlaster.Verdict;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import java.util.Random;

/**
 * Runnable adversarial blaster: fires the {@link ConwayTxFuzzer} corpus and {@code --count} random
 * mutations at a running bean node's N2C {@code LocalTxSubmission} socket and reports any
 * misbehaviour (lode/research/fuzzing/).
 *
 * <p>Usage: {@code FuzzerMain [--socket <path>] [--magic <n>] [--count <n>] [--seed <n>]
 * [--timeout-ms <n>]}. With no {@code --socket} it dry-runs (prints what it would send, no node
 * needed). The invariants it enforces against a live node — true regardless of the node's ledger
 * state — are: it never hangs, never drops the connection on a bad tx, and never accepts a
 * fundamentally-invalid (REJECT_ANY) transaction. Exits non-zero if any is violated.
 */
public final class FuzzerMain {

  private FuzzerMain() {}

  public static void main(String[] args) throws Exception {
    Path socket = null;
    long magic = 2L; // Preview
    int count = 0;
    long seed = 1L;
    long timeoutMs = 5_000L;
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--socket" -> socket = Path.of(args[++i]);
        case "--magic" -> magic = Long.parseLong(args[++i]);
        case "--count" -> count = Integer.parseInt(args[++i]);
        case "--seed" -> seed = Long.parseLong(args[++i]);
        case "--timeout-ms" -> timeoutMs = Long.parseLong(args[++i]);
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }

    List<AdversarialTx> corpus = ConwayTxFuzzer.corpus();
    long rejectAny =
        corpus.stream().filter(t -> t.expect() == AdversarialTx.Expect.REJECT_ANY).count();

    if (socket == null) {
      System.out.printf(
          "🫘 tx-fuzzer dry run — would blast %d corpus cases (%d fundamentally-invalid) + %d "
              + "random mutations.%n   Pass --socket <path> to blast a running node.%n%n",
          corpus.size(), rejectAny, count);
      for (AdversarialTx t : corpus) {
        System.out.printf("  %-26s %-16s %-16s %s%n", t.name(), t.layer(), t.expect(), t.note());
      }
      return;
    }

    System.out.printf(
        "🫘 tx-fuzzer: blasting %s (magic %d) — %d corpus + %d random, %dms timeout%n",
        socket, magic, corpus.size(), count, timeoutMs);
    Duration timeout = Duration.ofMillis(timeoutMs);
    int submitted = 0;
    int accepted = 0;
    int rejected = 0;
    var misbehaviours = new java.util.ArrayList<String>();

    try (N2cBlaster blaster = N2cBlaster.connect(socket, magic)) {
      // 1) The by-construction corpus: REJECT_ANY items must never be accepted.
      for (AdversarialTx t : corpus) {
        BlastResult r = blaster.submit(N2cBlaster.wrapGenTx(t.cbor()), timeout);
        submitted++;
        if (r.verdict() == Verdict.ACCEPTED) {
          accepted++;
        } else if (r.verdict() == Verdict.REJECTED) {
          rejected++;
        }
        if (r.verdict() == Verdict.HANG || r.verdict() == Verdict.DROPPED) {
          misbehaviours.add(t.name() + ": " + r.verdict() + " — " + r.detail());
          break;
        }
        if (t.expect() == AdversarialTx.Expect.REJECT_ANY && r.verdict() == Verdict.ACCEPTED) {
          misbehaviours.add(t.name() + ": ACCEPTED a fundamentally-invalid tx — " + t.note());
        }
      }

      // 2) High-volume random mutations: the node must never hang/drop on any of them.
      Random rng = new Random(seed);
      for (int i = 0; i < count && misbehaviours.isEmpty(); i++) {
        BlastResult r =
            blaster.submit(N2cBlaster.wrapGenTx(ConwayTxFuzzer.nextRandom(rng)), timeout);
        submitted++;
        if (r.verdict() == Verdict.ACCEPTED) {
          accepted++;
        } else if (r.verdict() == Verdict.REJECTED) {
          rejected++;
        } else {
          misbehaviours.add(
              "random #" + i + " (seed " + seed + "): " + r.verdict() + " — " + r.detail());
        }
      }
    }

    System.out.printf(
        "%n— submitted %d · accepted %d · rejected %d · misbehaviours %d —%n",
        submitted, accepted, rejected, misbehaviours.size());
    if (misbehaviours.isEmpty()) {
      System.out.println(
          "✅ no misbehaviour: the node rejected every fundamentally-invalid tx and "
              + "never hung/dropped.");
    } else {
      System.out.println("❌ MISBEHAVIOUR DETECTED:");
      misbehaviours.forEach(m -> System.out.println("   • " + m));
      System.exit(1);
    }
  }
}
