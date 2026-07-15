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
package com.zw3rk.bean.crypto.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Sum6Kes;
import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * E8 / LOWLVL-10 regression. {@code Sum6Kes.update}'s non-crossing branch used to {@code .clone()}
 * the still-unspent right seed on <em>every</em> evolution, multiplying un-wipeable heap copies of
 * live secret seed material. It now carries the right seed (and the public child vkeys) forward by
 * reference, matching the crossing branch.
 *
 * <p>This pins that the change is <b>byte-identical</b>: a KES signature is a pure deterministic
 * function of (seed, period, message), so reference-carry — which changes array sharing, not values
 * — cannot alter a single output byte. The goldens in {@code regression/e8-kes-golden.txt} were
 * captured from the pre-change code and confirmed unchanged by the post-change code (the settled
 * crossing at period 32 and the final period 63 both regenerate from the carried right seed, so a
 * re-clone or a premature wipe would trip them). It also re-asserts forward security across the
 * crossing.
 */
final class Regression_e8_kes_update_seed_clone {

  private static final byte[] MESSAGE = "kes-byte-identity-vector".getBytes(StandardCharsets.UTF_8);
  private static final HexFormat HEX = HexFormat.of();
  private static final int[] PERIODS = {0, 1, 31, 32, 63};

  /** Load {@code KEY=hex} lines from the golden resource. */
  private static Map<String, byte[]> goldens() throws Exception {
    Map<String, byte[]> out = new HashMap<>();
    try (InputStream in =
        Regression_e8_kes_update_seed_clone.class.getResourceAsStream(
            "/regression/e8-kes-golden.txt")) {
      assertNotNull(in, "golden resource /regression/e8-kes-golden.txt present");
      try (BufferedReader r =
          new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
        String line;
        while ((line = r.readLine()) != null) {
          line = line.strip();
          if (line.isEmpty()) {
            continue;
          }
          int eq = line.indexOf('=');
          out.put(line.substring(0, eq), HEX.parseHex(line.substring(eq + 1)));
        }
      }
    }
    return out;
  }

  private static byte[] seed7() {
    byte[] s = new byte[Sum6Kes.SEED_SIZE];
    for (int i = 0; i < s.length; i++) {
      s[i] = (byte) (7 + i);
    }
    return s;
  }

  @Test
  void signaturesAreByteIdenticalToThePreCloneChangeGoldens() throws Exception {
    Map<String, byte[]> g = goldens();
    assertArrayEquals(
        g.get("VK"), Sum6Kes.verificationKey(Sum6Kes.genKey(seed7())), "verification key");

    for (int target : PERIODS) {
      // update() consumes the key, so re-generate a fresh key for each target period.
      Sum6Kes.SignKey key = Sum6Kes.genKey(seed7());
      for (int p = 0; p < target; p++) {
        key = Sum6Kes.update(key, p);
      }
      byte[] sig = Sum6Kes.sign(key, target, MESSAGE);
      assertArrayEquals(
          g.get("SIG" + target),
          sig,
          "signature at period " + target + " must match the pre-change golden (byte-identical)");
    }
  }

  @Test
  void forwardSecurityHoldsAcrossTheReferenceCarry() {
    // Evolving to just past the crossing (period 31 -> 32) exercises the non-crossing carry at the
    // upper levels AND the crossing regeneration at the boundary. The consumed key must not be able
    // to sign a spent period afterwards — reference-carry must not resurrect wiped material.
    byte[] verKey = Sum6Kes.verificationKey(Sum6Kes.genKey(seed7()));
    Sum6Kes.SignKey key = Sum6Kes.genKey(seed7());
    for (int p = 0; p < 32; p++) {
      key = Sum6Kes.update(key, p);
    }
    // The live key signs period 32 validly...
    assertTrue(Sum6Kes.verify(verKey, 32, MESSAGE, Sum6Kes.sign(key, 32, MESSAGE)));
    // ...but signing a spent earlier period with it must not verify (forward security preserved).
    assertFalse(Sum6Kes.verify(verKey, 0, MESSAGE, Sum6Kes.sign(key, 0, MESSAGE)));
    assertFalse(Sum6Kes.verify(verKey, 31, MESSAGE, Sum6Kes.sign(key, 31, MESSAGE)));
  }
}
