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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BytesKey;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.OptionalLong;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * {@link NativeScriptMemo}: the memoized verdict is the uncached {@code satisfiedBytes} verdict on
 * every context, and a script shared across a whole Dijkstra hierarchy is evaluated once per
 * projected context — not once per sub-transaction. The oracle is always a direct {@code
 * satisfiedBytes} call on the same script and context (never the memo's own projection logic).
 */
final class NativeScriptMemoTest {

  private static byte[] keyHash(int seed) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) seed);
    h[0] = (byte) (seed >>> 8);
    h[1] = (byte) seed;
    return h;
  }

  private static BytesKey signer(int seed) {
    return BytesKey.of(keyHash(seed));
  }

  private static Credential guard(int seed) {
    return Credential.keyHash(keyHash(seed));
  }

  private static NativeScript sig(int seed) {
    return new NativeScript.Signature(keyHash(seed));
  }

  /** One script per arm, plus composites mixing all of them. */
  private static List<NativeScript> scripts() {
    List<NativeScript> all = new ArrayList<>();
    all.add(sig(1));
    all.add(new NativeScript.All(List.of(sig(1), sig(2))));
    all.add(new NativeScript.Any(List.of(sig(1), sig(2))));
    all.add(new NativeScript.MOf(2, List.of(sig(1), sig(2), sig(3))));
    all.add(new NativeScript.MOf(0, List.of(sig(1))));
    all.add(new NativeScript.MOf(-1, List.of(sig(1))));
    all.add(new NativeScript.InvalidBefore(100));
    all.add(new NativeScript.InvalidHereafter(200));
    all.add(new NativeScript.RequireGuard(guard(7)));
    all.add(new NativeScript.RequireGuard(Credential.scriptHash(keyHash(8))));
    all.add(
        new NativeScript.All(
            List.of(
                new NativeScript.Any(List.of(sig(1), new NativeScript.InvalidBefore(50))),
                new NativeScript.MOf(
                    1, List.of(sig(2), new NativeScript.RequireGuard(guard(7)))))));
    all.add(new NativeScript.All(List.of()));
    all.add(new NativeScript.Any(List.of()));
    all.add(
        new NativeScript.Any(
            List.of(
                new NativeScript.All(
                    List.of(sig(3), new NativeScript.InvalidHereafter(150))),
                sig(1))));
    return all;
  }

  /**
   * Exact equivalence with uncached evaluation over a deterministic context grid: signer subsets,
   * validity starts/ends (absent, tight, loose, exactly at the bound) and guard subsets. Every
   * script is judged through one shared memo (the hierarchy shape), so hits and misses both fire.
   */
  @Test
  void memoizedVerdictEqualsUncachedEvaluationAcrossContextGrid() {
    NativeScriptMemo memo = new NativeScriptMemo();
    List<OptionalLong> starts =
        List.of(
            OptionalLong.empty(),
            OptionalLong.of(0),
            OptionalLong.of(49),
            OptionalLong.of(50),
            OptionalLong.of(99),
            OptionalLong.of(100),
            OptionalLong.of(10_000));
    List<OptionalLong> ends =
        List.of(
            OptionalLong.empty(),
            OptionalLong.of(149),
            OptionalLong.of(150),
            OptionalLong.of(199),
            OptionalLong.of(200),
            OptionalLong.of(201),
            OptionalLong.of(10_000));
    List<Set<BytesKey>> signerSets =
        List.of(
            Set.of(),
            Set.of(signer(1)),
            Set.of(signer(2)),
            Set.of(signer(1), signer(2)),
            Set.of(signer(1), signer(2), signer(3)),
            Set.of(signer(9), signer(10)),
            Set.of(signer(3), signer(9)));
    List<Set<Credential>> guardSets =
        List.of(
            Set.of(),
            Set.of(guard(7)),
            Set.of(Credential.scriptHash(keyHash(8))),
            Set.of(guard(7), Credential.scriptHash(keyHash(8)), guard(11)));
    List<NativeScript> scripts = scripts();
    for (int s = 0; s < scripts.size(); s++) {
      final int scriptIndex = s;
      NativeScript script = scripts.get(s);
      String hash = "grid-script-" + s;
      for (Set<BytesKey> signers : signerSets) {
        for (OptionalLong start : starts) {
          for (OptionalLong end : ends) {
            for (Set<Credential> guards : guardSets) {
              boolean expected = script.satisfiedBytes(signers, start, end, guards);
              boolean actual = memo.satisfied(hash, script, signers, start, end, guards);
              assertEquals(
                  expected,
                  actual,
                  () -> "script " + scriptIndex + " signers=" + signers + " start=" + start + " end=" + end
                      + " guards=" + guards);
            }
          }
        }
      }
    }
    assertTrue(memo.evaluations() > 0, "the grid must have evaluated something");
    assertTrue(memo.hits() > 0, "the grid must have hit the cache");
  }

  /** The analysis sees exactly the inputs each arm reads — nothing projected away is read. */
  @Test
  void analysisNamesExactlyTheInputsEachScriptReads() {
    NativeScriptMemo.Analysis plain = NativeScriptMemo.analyze(sig(1));
    assertFalse(plain.usesValidityStart());
    assertFalse(plain.usesValidityEnd());
    assertEquals(List.of(signer(1)), plain.referencedKeys());
    assertEquals(List.of(), plain.referencedGuards());

    NativeScript composed =
        new NativeScript.All(
            List.of(
                sig(1),
                sig(1),
                new NativeScript.InvalidBefore(5),
                new NativeScript.InvalidHereafter(9),
                new NativeScript.RequireGuard(guard(7)),
                new NativeScript.RequireGuard(guard(7))));
    NativeScriptMemo.Analysis analysis = NativeScriptMemo.analyze(composed);
    assertTrue(analysis.usesValidityStart());
    assertTrue(analysis.usesValidityEnd());
    assertEquals(List.of(signer(1)), analysis.referencedKeys(), "duplicate leaves collapse");
    assertEquals(List.of(guard(7)), analysis.referencedGuards());
  }

  /**
   * Cache-busting contexts that change nothing the script reads must not re-evaluate: varying the
   * validity interval of a timelock-free script, adding irrelevant signers/guards.
   */
  @Test
  void irrelevantContextChangesDoNotReevaluate() {
    NativeScript script =
        new NativeScript.All(
            List.of(sig(1), new NativeScript.RequireGuard(guard(7))));
    NativeScriptMemo memo = new NativeScriptMemo();
    for (int i = 0; i < 50; i++) {
      Set<BytesKey> signers = new HashSet<>(Set.of(signer(1)));
      signers.add(signer(1000 + i)); // irrelevant signer, varies per level
      Set<Credential> guards = new HashSet<>(Set.of(guard(7)));
      guards.add(guard(2000 + i)); // irrelevant guard
      boolean verdict =
          memo.satisfied(
              "bust-proof",
              script,
              signers,
              OptionalLong.of(i * 17L),
              OptionalLong.of(10_000L + i),
              guards);
      assertTrue(verdict);
    }
    assertEquals(1, memo.evaluations(), "one projected context, one evaluation");
    assertEquals(50, memo.lookups());
  }

  /** A change to an input the script does read always re-evaluates and can flip the verdict. */
  @Test
  void relevantContextChangesReevaluateAndFlip() {
    NativeScript timed =
        new NativeScript.All(
            List.of(sig(1), new NativeScript.InvalidBefore(100), new NativeScript.InvalidHereafter(200)));
    NativeScriptMemo memo = new NativeScriptMemo();
    Set<BytesKey> both = Set.of(signer(1));
    assertFalse(
        memo.satisfied("timed", timed, both, OptionalLong.of(99), OptionalLong.of(200), Set.of()));
    assertTrue(
        memo.satisfied("timed", timed, both, OptionalLong.of(100), OptionalLong.of(200), Set.of()));
    assertFalse(
        memo.satisfied("timed", timed, both, OptionalLong.of(100), OptionalLong.of(201), Set.of()));
    assertFalse(
        memo.satisfied("timed", timed, Set.of(), OptionalLong.of(100), OptionalLong.of(200), Set.of()));
    assertTrue(
        memo.satisfied("timed", timed, both, OptionalLong.of(100), OptionalLong.of(200), Set.of()));
    assertEquals(4, memo.evaluations(), "four distinct projected contexts");
  }

  /**
   * The 320-sub-transaction amplification shape: one large shared native script (a wide
   * All/Any/MOf tree over 2,000 signature leaves) judged at 320 hierarchy levels whose contexts
   * differ only in inputs the script does not read (per-level validity bounds, extra irrelevant
   * signers and guards). The memo evaluates it once; the uncached loop is run alongside as the
   * oracle and the cost baseline.
   */
  @Test
  void threeHundredTwentySubTransactionsEvaluateTheSharedScriptOnce() {
    int leaves = 2000;
    List<NativeScript> sigs = new ArrayList<>(leaves);
    for (int i = 0; i < leaves; i++) {
      sigs.add(sig(i + 1));
    }
    NativeScript shared =
        new NativeScript.All(
            List.of(
                new NativeScript.Any(sigs.subList(0, 1000)),
                new NativeScript.MOf(500, sigs.subList(1000, 2000))));
    Set<BytesKey> baseSigners = new HashSet<>();
    for (int i = 1; i <= 500; i++) {
      baseSigners.add(signer(i));
    }
    for (int i = 1001; i <= 1500; i++) {
      baseSigners.add(signer(i));
    }

    NativeScriptMemo memo = new NativeScriptMemo();
    long memoStart = System.nanoTime();
    for (int level = 0; level < 320; level++) {
      Set<BytesKey> signers = new HashSet<>(baseSigners);
      signers.add(signer(9000 + level)); // irrelevant per-level signer
      Set<Credential> guards = Set.of(guard(7000 + level)); // irrelevant per-level guard
      boolean verdict =
          memo.satisfied(
              "shared-320",
              shared,
              signers,
              OptionalLong.of(level * 31L), // irrelevant: no timelock arm
              OptionalLong.of(50_000L + level),
              guards);
      assertTrue(verdict, "level " + level);
    }
    long memoNanos = System.nanoTime() - memoStart;
    assertEquals(1, memo.evaluations(), "320 levels, one evaluation");
    assertEquals(320, memo.lookups());

    long oracleStart = System.nanoTime();
    for (int level = 0; level < 320; level++) {
      Set<BytesKey> signers = new HashSet<>(baseSigners);
      signers.add(signer(9000 + level));
      assertTrue(
          shared.satisfiedBytes(
              signers,
              OptionalLong.of(level * 31L),
              OptionalLong.of(50_000L + level),
              Set.of(guard(7000 + level))));
    }
    long oracleNanos = System.nanoTime() - oracleStart;
    assertTrue(
        memoNanos < 2_000_000_000L,
        "memoized 320-level loop must stay fast, took " + memoNanos + " ns vs oracle " + oracleNanos);
  }

  /** A seeded random walk over contexts agrees with the oracle at every step (hit or miss). */
  @Test
  void seededRandomContextsAgreeWithUncachedEvaluation() {
    Random rng = new Random(0x5EEDL);
    NativeScriptMemo memo = new NativeScriptMemo();
    List<NativeScript> scripts = scripts();
    for (int step = 0; step < 5_000; step++) {
      int s = rng.nextInt(scripts.size());
      NativeScript script = scripts.get(s);
      Set<BytesKey> signers = new HashSet<>();
      for (int i = 0; i < rng.nextInt(5); i++) {
        signers.add(signer(1 + rng.nextInt(6)));
      }
      OptionalLong start =
          rng.nextBoolean() ? OptionalLong.empty() : OptionalLong.of(rng.nextInt(300));
      OptionalLong end =
          rng.nextBoolean() ? OptionalLong.empty() : OptionalLong.of(rng.nextInt(300));
      Set<Credential> guards = new HashSet<>();
      if (rng.nextBoolean()) {
        guards.add(guard(7));
      }
      if (rng.nextBoolean()) {
        guards.add(Credential.scriptHash(keyHash(8)));
      }
      assertEquals(
          script.satisfiedBytes(signers, start, end, guards),
          memo.satisfied("random-" + s, script, signers, start, end, guards));
    }
  }

  /** The memoized path also answers the allocation-free leaf test identically at signer-set size. */
  @Test
  void satisfiedBytesLeafTestMatchesSetMembershipAboveAndBelowTheScanBound() {
    NativeScript script = new NativeScript.Any(List.of(sig(1), sig(2), sig(3)));
    for (int size : new int[] {0, 1, 3, 16, 17, 64}) {
      Set<BytesKey> signers = new HashSet<>();
      for (int i = 0; i < size; i++) {
        signers.add(signer(100 + i));
      }
      assertFalse(script.satisfiedBytes(signers, OptionalLong.empty(), OptionalLong.empty(), Set.of()));
      signers.add(signer(2));
      assertTrue(script.satisfiedBytes(signers, OptionalLong.empty(), OptionalLong.empty(), Set.of()));
    }
  }
}
