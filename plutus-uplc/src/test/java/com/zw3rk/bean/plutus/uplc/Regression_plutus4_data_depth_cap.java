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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * PLUTUS-4 — the two recursive {@code Data} <em>cost measures</em> {@link ExMemory#dataSize} (the
 * default measure for {@code equalsData}/{@code serialiseData}) and {@link ExMemory#dataNodeCount}
 * ({@code unValueData}) must carry the same {@code MAX_DATA_DEPTH} backstop their three structurally
 * identical sibling walkers already have ({@code BuiltinCbor.skipCborValue}, {@code
 * BuiltinCbor.canonicalizeData}, {@code BuiltinData.dataStructEquals}).
 *
 * <p><b>Reachability note (honest).</b> The added cap is <em>defense-in-depth / parity</em>, not a
 * fix for an active StackOverflow: the measures decode each node via {@code
 * decodeCborConstr}/{@code decodeCborList}/{@code decodeCborMap}, which slice their elements through
 * the already-capped {@link BuiltinCbor#skipCborValue}. So a deeply-nested {@code Data} already
 * fails closed <em>in the decoder</em> at the same {@code MAX_DATA_DEPTH}, before the measure's own
 * recursion reaches its cap. This test therefore asserts the end-to-end fail-closed property (an
 * over-depth {@link CekMachine.CekException}, never a {@code StackOverflowError}) and the within-cap
 * measure identity; it is a characterization guard, not a red-first isolation of the measure's own
 * cap (which the decoder pre-empts). Placed in the {@code com.zw3rk.bean.plutus.uplc} package
 * — like the existing {@code Regression_serialiseData_canonical_cbor} — so it can call the
 * package-private measures directly. The over-cap cases run on {@link DeepStack} (128&nbsp;MiB) so
 * the explicit depth cap, not the host stack, is the boundary — exactly as the phase-2 worker runs.
 */
final class Regression_plutus4_data_depth_cap {

  /** An {@code n}-deep single-field Constr-0 Data: {@code (D8 79 81)^n} then integer 0. */
  private static byte[] deepConstrData(int n) {
    byte[] b = new byte[3 * n + 1];
    for (int i = 0; i < n; i++) {
      b[3 * i] = (byte) 0xD8;
      b[3 * i + 1] = (byte) 0x79; // tag 121 = Constr 0
      b[3 * i + 2] = (byte) 0x81; // array of 1 field
    }
    b[3 * n] = 0x00; // innermost field: integer 0
    return b;
  }

  // 100_001 Constr wrappers push the nesting one node past MAX_DATA_DEPTH (100_000).
  private static final int OVER_CAP = BuiltinCbor.MAX_DATA_DEPTH + 1;

  @Test
  @Timeout(60)
  void dataSizeFailsClosedPastTheDepthCap() {
    // A pathologically deep Data measured through ExMemory.dataSize must fail closed with a clean
    // over-depth CekException — never a StackOverflowError (asserting the CekException type already
    // rules out an Error being thrown). Runs on the 128 MiB DeepStack so an explicit depth cap, not
    // the host -Xss, is the boundary.
    byte[] deep = deepConstrData(OVER_CAP);
    CekMachine.CekException ex =
        assertThrows(
            CekMachine.CekException.class,
            () -> DeepStack.run("plutus4-datasize", () -> ExMemory.dataSize(deep)));
    assertTrue(
        ex.getMessage().contains("exceeds " + BuiltinCbor.MAX_DATA_DEPTH),
        "must be an over-depth failure, got: " + ex.getMessage());
  }

  @Test
  @Timeout(60)
  void dataNodeCountFailsClosedPastTheDepthCap() {
    byte[] deep = deepConstrData(OVER_CAP);
    CekMachine.CekException ex =
        assertThrows(
            CekMachine.CekException.class,
            () -> DeepStack.run("plutus4-datanodecount", () -> ExMemory.dataNodeCount(deep)));
    assertTrue(
        ex.getMessage().contains("exceeds " + BuiltinCbor.MAX_DATA_DEPTH),
        "must be an over-depth failure, got: " + ex.getMessage());
  }

  @Test
  void withinCapDataMeasuresIdentically() {
    // Synthetic ground truth (hand-computable): an n-deep single-field Constr chain ending in
    // integer 0 has, per node, dataSize += 4 (each Constr node) and a leaf of 4 + memInteger(0)=5;
    // dataNodeCount = one node per Constr + one leaf. So for depth n (n < cap, no DeepStack needed):
    //   dataSize      = 4*n + 5
    //   dataNodeCount = n + 1
    // The depth threading must not perturb any within-cap value — these are byte-for-byte the
    // pre-fix results, exercising the new dataSize(cbor,0)/dataNodeCount(cbor,0) delegation.
    int n = 1_000; // comfortably under the ~7k default-stack overflow threshold and the 100k cap
    byte[] within = deepConstrData(n);
    assertEquals(4L * n + 5, ExMemory.dataSize(within), "within-cap dataSize must be unchanged");
    assertEquals(
        n + 1L, ExMemory.dataNodeCount(within), "within-cap dataNodeCount must be unchanged");
  }
}
