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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

/**
 * CBOR-DEPTH: the composite {@link NativeScript} records ({@code All}, {@code Any}, {@code MOf})
 * used the record defaults for {@code equals}/{@code hashCode}/{@code toString}, which recurse into
 * every sub-script. A native script nests one level per 3 bytes, so hashing a {@code Transaction},
 * {@code Output}, {@code UtxoEntry} or {@code NativeScriptWitness} holding a deep script — the
 * replay keys its collateral map by {@code Transaction} — overflowed the stack. The three methods
 * are now iterative.
 *
 * <p>(+) Verdicts and strings match the record defaults, taken from test-local records of the same
 * names and components (whose methods ARE the defaults), on random trees; (-) a 300 000-level tree
 * hashes, compares and prints on a 512 KiB stack.
 */
final class Regression_deep_native_script_record_methods {

  /** Oracle composites: same simple names and components, so the record defaults are the oracle. */
  private record All(List<Object> scripts) {}

  private record Any(List<Object> scripts) {}

  private record MOf(long required, List<Object> scripts) {}

  /** The oracle twin of a tree: composites become the local records, leaves stay themselves. */
  private static Object twin(NativeScript s) {
    return switch (s) {
      case NativeScript.All a -> new All(twins(a.scripts()));
      case NativeScript.Any a -> new Any(twins(a.scripts()));
      case NativeScript.MOf m -> new MOf(m.required(), twins(m.scripts()));
      default -> s;
    };
  }

  private static List<Object> twins(List<NativeScript> scripts) {
    List<Object> out = new ArrayList<>(scripts.size());
    for (NativeScript s : scripts) {
      out.add(twin(s));
    }
    return List.copyOf(out);
  }

  /** Leaves share a small pool so that separately built trees can be equal (byte[] identity). */
  private static NativeScript leaf(Random rnd, List<NativeScript> pool) {
    return pool.get(rnd.nextInt(pool.size()));
  }

  private static List<NativeScript> leafPool(Random rnd) {
    List<NativeScript> pool = new ArrayList<>();
    for (int i = 0; i < 3; i++) {
      byte[] h = new byte[28];
      rnd.nextBytes(h);
      pool.add(new NativeScript.Signature(h));
      pool.add(new NativeScript.RequireGuard(Credential.scriptHash(h)));
    }
    pool.add(new NativeScript.InvalidBefore(7));
    pool.add(new NativeScript.InvalidHereafter(-1));
    return pool;
  }

  private static NativeScript tree(Random rnd, List<NativeScript> pool, int depth) {
    if (depth == 0 || rnd.nextInt(5) == 0) {
      return leaf(rnd, pool);
    }
    int width = rnd.nextInt(4);
    List<NativeScript> kids = new ArrayList<>();
    for (int i = 0; i < width; i++) {
      kids.add(tree(rnd, pool, i == 0 ? depth - 1 : Math.min(depth - 1, 1)));
    }
    return switch (rnd.nextInt(3)) {
      case 0 -> new NativeScript.All(List.copyOf(kids));
      case 1 -> new NativeScript.Any(List.copyOf(kids));
      default -> new NativeScript.MOf(rnd.nextInt(3) - 1, List.copyOf(kids));
    };
  }

  /** (+) equals and toString agree with the record defaults; equal trees hash alike. */
  @Test
  void methodsAgreeWithTheRecordDefaults() {
    Random rnd = new Random(0xC0FFEE);
    List<NativeScript> pool = leafPool(rnd);
    List<NativeScript> trees = new ArrayList<>();
    for (int i = 0; i < 600; i++) {
      trees.add(tree(rnd, pool, rnd.nextInt(8)));
    }
    int equalPairs = 0;
    for (int i = 0; i < trees.size(); i++) {
      NativeScript a = trees.get(i);
      assertEquals(twin(a).toString(), a.toString(), "toString of tree " + i);
      for (int j = 0; j < 60; j++) {
        NativeScript b = trees.get(rnd.nextInt(trees.size()));
        boolean expected = twin(a).equals(twin(b));
        assertEquals(expected, a.equals(b), "equals " + a + " / " + b);
        assertEquals(expected, b.equals(a), "symmetric");
        if (expected) {
          equalPairs++;
          assertEquals(a.hashCode(), b.hashCode(), "equal trees hash alike");
        }
      }
      assertFalse(a.equals(null));
      assertFalse(a.equals("not a script"));
    }
    assertTrue(equalPairs > 600, "the trees share leaves, so many pairs are equal: " + equalPairs);
    // A threshold, a kind or an extra child tells two trees apart.
    NativeScript sig = pool.get(0);
    assertNotEquals(new NativeScript.MOf(1, List.of(sig)), new NativeScript.MOf(2, List.of(sig)));
    assertNotEquals(new NativeScript.All(List.of(sig)), new NativeScript.Any(List.of(sig)));
    assertNotEquals(new NativeScript.All(List.of(sig)), new NativeScript.All(List.of(sig, sig)));
    assertEquals(new NativeScript.All(List.of()), new NativeScript.All(List.of()));
  }

  /** (-) Review F2: a composite refuses a null list or a null sub-script at construction. */
  @Test
  void compositesRefuseNullListsAndNullChildren() {
    NativeScript sig = new NativeScript.Signature(new byte[28]);
    List<NativeScript> withNull = java.util.Arrays.asList(sig, null);
    assertThrows(NullPointerException.class, () -> new NativeScript.All(null));
    assertThrows(NullPointerException.class, () -> new NativeScript.Any(null));
    assertThrows(NullPointerException.class, () -> new NativeScript.MOf(1, null));
    assertThrows(NullPointerException.class, () -> new NativeScript.All(withNull));
    assertThrows(NullPointerException.class, () -> new NativeScript.Any(withNull));
    assertThrows(NullPointerException.class, () -> new NativeScript.MOf(1, withNull));
    // Non-null lists of any implementation are kept as given.
    List<NativeScript> linked = new java.util.LinkedList<>(List.of(sig, sig));
    assertEquals(linked, new NativeScript.All(linked).scripts());
  }

  /** A chain of {@code levels} composites around one shared signature. */
  private static NativeScript chain(int levels, NativeScript.Signature sig) {
    NativeScript s = sig;
    for (int i = 0; i < levels; i++) {
      s =
          switch (i % 3) {
            case 0 -> new NativeScript.All(List.of(s));
            case 1 -> new NativeScript.Any(List.of(s, sig));
            default -> new NativeScript.MOf(1, List.of(s));
          };
    }
    return s;
  }

  private static void onStack(long stackBytes, Runnable body) throws Exception {
    AtomicReference<Throwable> thrown = new AtomicReference<>();
    Thread t =
        new Thread(
            null,
            () -> {
              try {
                body.run();
              } catch (Throwable e) {
                thrown.set(e);
              }
            },
            "deep-native-script-records",
            stackBytes);
    t.start();
    t.join();
    if (thrown.get() instanceof Exception e) {
      throw e;
    }
    if (thrown.get() instanceof Error e) {
      throw e;
    }
  }

  /** (-) 300 000 levels hash, compare and print on a 512 KiB stack, also inside a witness. */
  @Test
  void deepTreesHashCompareAndPrintOnA512KiBStack() throws Exception {
    NativeScript.Signature sig = new NativeScript.Signature(new byte[28]);
    NativeScript a = chain(300_000, sig);
    NativeScript b = chain(300_000, sig);
    NativeScript c = chain(299_999, sig);
    onStack(
        512 * 1024,
        () -> {
          assertEquals(a.hashCode(), b.hashCode());
          assertTrue(a.equals(b));
          assertFalse(a.equals(c));
          assertTrue(a.toString().length() > 300_000 * 4);
          // The records that hold a script: the witness, and a hash set of witnesses.
          WitnessSet.NativeScriptWitness w = new WitnessSet.NativeScriptWitness(new byte[28], a);
          Set<WitnessSet.NativeScriptWitness> set = new HashSet<>();
          set.add(w);
          assertTrue(set.contains(new WitnessSet.NativeScriptWitness(new byte[28], b)));
        });
  }
}
