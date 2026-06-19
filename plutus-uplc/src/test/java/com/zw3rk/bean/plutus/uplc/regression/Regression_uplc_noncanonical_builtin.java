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
package com.zw3rk.bean.plutus.uplc.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.plutus.uplc.UplcAst;
import com.zw3rk.bean.plutus.uplc.UplcFlatDecoder;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Regression (U-3, lode/research/fuzzing/uplc-attack-surface.md): the five non-canonical {@code
 * *_AGGREGATE} BLS builtins carry sentinel flat tags (≥200) and have NO cost-model entry (so they
 * cost ZERO budget). They were resolvable from a wire builtin index, so a flat script could invoke
 * one and run an expensive BLS pairing for free — a DoS — while cardano-node rejects those tags at
 * script decode (a consensus divergence). They must NOT resolve from a flat/on-chain builtin index
 * (they stay addressable by name for the textual parser).
 */
final class Regression_uplc_noncanonical_builtin {

  @Test
  void sentinelBuiltinTagsDoNotResolveOnChain() {
    for (int idx = 200; idx <= 204; idx++) {
      int i = idx;
      assertThrows(
          IllegalArgumentException.class,
          () -> UplcAst.BuiltinFunction.byIndex(i),
          "non-canonical sentinel builtin tag " + idx + " must not resolve");
    }
  }

  @Test
  void canonicalBuiltinTagsStillResolve() {
    // A spread of canonical DefaultFun tags must still work (no over-rejection).
    for (int idx : new int[] {0, 51, 92, 100}) { // addInteger, serialiseData, G1 MSM, scaleValue
      int i = idx;
      assertDoesNotThrow(() -> UplcAst.BuiltinFunction.byIndex(i));
    }
  }

  @Test
  void flatScriptUsingASentinelBuiltinFailsToDecode() {
    // (program 1.0.0 (builtin <tag 200>)): BUILTIN term tag 7, then the 7-bit escape 127 + natural
    // 73 (= 127 + 73 = 200). Must be rejected at decode, not silently accepted.
    W w = new W();
    w.natural(1);
    w.natural(0);
    w.natural(0); // version 1.0.0
    w.bits(7, 4); // BUILTIN term
    w.bits(127, 7); // builtin-tag escape
    w.natural(73); // 127 + 73 = 200
    w.filler();
    assertThrows(IllegalArgumentException.class, () -> UplcFlatDecoder.decode(w.done()));
  }

  /** Minimal MSB-first flat bit writer (matches FlatReader.readBit). */
  private static final class W {
    final List<Byte> out = new ArrayList<>();
    int cur, n;

    void bit(int b) {
      cur = (cur << 1) | (b & 1);
      if (++n == 8) {
        out.add((byte) cur);
        cur = 0;
        n = 0;
      }
    }

    void bits(int v, int k) {
      for (int i = k - 1; i >= 0; i--) bit((v >> i) & 1);
    }

    void natural(long v) {
      do {
        long chunk = v & 0x7f;
        v >>>= 7;
        bit(v != 0 ? 1 : 0);
        bits((int) chunk, 7);
      } while (v != 0);
    }

    void filler() {
      while (n != 7) bit(0);
      bit(1);
    }

    byte[] done() {
      if (n > 0) {
        cur <<= (8 - n);
        out.add((byte) cur);
      }
      byte[] a = new byte[out.size()];
      for (int i = 0; i < a.length; i++) a[i] = out.get(i);
      return a;
    }
  }
}
