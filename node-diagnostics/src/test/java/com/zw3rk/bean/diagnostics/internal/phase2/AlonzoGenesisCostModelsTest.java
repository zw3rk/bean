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
package com.zw3rk.bean.diagnostics.internal.phase2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The PlutusV1 cost-model flattening from {@code alonzo-genesis.json} (the Alonzo HF seed of the
 * chain-derived cost-model fold). The on-chain {@code cost_models} field is a flat, ordered integer
 * list; the alonzo-genesis ships it as a named object (the cardano-node form) — this flattens it
 * into the canonical wire order, mapping the Alonzo-era legacy names ({@code blake2b}, {@code
 * verifySignature}) to their later canonical names.
 */
final class AlonzoGenesisCostModelsTest {

  @Test
  void flattensTheNamedObjectFormIntoCanonicalOrder() {
    // A tiny 3-param named V1 object — the canonical V1 order starts addInteger-cpu-intercept,
    // addInteger-cpu-slope, addInteger-memory-intercept (and continues), so only these three
    // resolve;
    // the rest of the order is absent in this prefix object and is skipped (mirroring upstream
    // zip).
    String json =
        "{ \"costModels\": { \"PlutusV1\": {"
            + " \"addInteger-cpu-arguments-intercept\": 197209,"
            + " \"addInteger-cpu-arguments-slope\": 0,"
            + " \"addInteger-memory-arguments-intercept\": 1 } } }";
    long[] flat = AlonzoGenesisCostModels.plutusV1(json).orElseThrow();
    assertArrayEquals(
        new long[] {197209, 0, 1},
        flat,
        "the named V1 object flattens to the canonical wire order (addInteger first)");
  }

  @Test
  void mapsTheLegacyAlonzoBuiltinNames() {
    // The canonical order has blake2b_256-* / verifyEd25519Signature-*; alonzo-genesis uses the
    // legacy blake2b-* / verifySignature-*. The flattener must resolve the canonical name via its
    // legacy alias. We build a minimal object with ONLY the addInteger head + the legacy blake2b
    // triple, and assert the blake2b values flatten in (proving the alias is applied).
    String json =
        "{ \"costModels\": { \"PlutusV1\": {"
            + " \"addInteger-cpu-arguments-intercept\": 1,"
            + " \"addInteger-cpu-arguments-slope\": 2,"
            + " \"addInteger-memory-arguments-intercept\": 3,"
            + " \"blake2b-cpu-arguments-intercept\": 100,"
            + " \"blake2b-cpu-arguments-slope\": 200,"
            + " \"blake2b-memory-arguments\": 300 } } }";
    long[] flat = AlonzoGenesisCostModels.plutusV1(json).orElseThrow();
    assertEquals(6, flat.length, "all six params resolve (legacy blake2b mapped to canonical)");
    // blake2b_256 appears later than addInteger in the canonical order, so its three values are the
    // tail of the flattened prefix here.
    assertTrue(
        contains(flat, 100) && contains(flat, 200) && contains(flat, 300),
        "the legacy blake2b-* values are present in the flattened vector (alias applied)");
  }

  @Test
  void acceptsTheFlatArrayForm() {
    // Some networks ship the wire (flat array) form directly — it passes through unchanged.
    String json = "{ \"costModels\": { \"PlutusV1\": [197209, 0, 1, 1, 396231] } }";
    assertArrayEquals(
        new long[] {197209, 0, 1, 1, 396231}, AlonzoGenesisCostModels.plutusV1(json).orElseThrow());
  }

  @Test
  void emptyWhenNoCostModels() {
    assertEquals(Optional.empty(), AlonzoGenesisCostModels.plutusV1("{ \"costModels\": {} }"));
    assertEquals(Optional.empty(), AlonzoGenesisCostModels.plutusV1("{ }"));
  }

  private static boolean contains(long[] a, long v) {
    for (long x : a) {
      if (x == v) {
        return true;
      }
    }
    return false;
  }
}
