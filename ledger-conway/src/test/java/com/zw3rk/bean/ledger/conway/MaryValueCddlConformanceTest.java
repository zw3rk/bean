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

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.testkit.CddlSupport;
import java.math.BigInteger;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

/**
 * CDDL conformance gate (G8 hardening) for the Conway ledger wire format: bean's {@link
 * MaryValueEncoder} output — the consensus-critical {@code value} that appears in every transaction
 * output — must conform to the vendored ledger grammar ({@code cddl/specs/conway-value.cddl}),
 * validated with the RFC-8610 {@code cddl} tool. Catches a value encoder drifting from the
 * canonical encoding (e.g. emitting an array for ada-only, or a zero asset quantity) before it
 * reaches the wire. Skipped when {@code cddl} is unavailable. Shared plumbing lives in {@link
 * CddlSupport}.
 *
 * <p>Both arms of {@code value = coin / [coin, multiasset<positive_coin>]} are exercised: an
 * ada-only value (bare {@code coin}) and a multiasset value (the {@code [coin, multiasset]} array).
 */
final class MaryValueCddlConformanceTest {

  private static final String SPEC = "conway-value.cddl";

  @Test
  void adaOnlyValueConformsToConwayValueCddl() throws Exception {
    // ada-only must encode as a bare coin (uint), never a [coin, {}] array.
    byte[] cbor = MaryValueEncoder.encode(Transaction.Value.ada(2_000_000L));
    assertConforms("ada-only value", cbor);
  }

  @Test
  void multiAssetValueConformsToConwayValueCddl() throws Exception {
    // A 28-byte policy id, a non-empty asset name (<=32 bytes), a positive quantity.
    byte[] policyId = filled(28, (byte) 0x11);
    byte[] assetName = "BEAN".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    Map<AssetId, BigInteger> quantities = new LinkedHashMap<>();
    quantities.put(new AssetId(policyId, assetName), BigInteger.valueOf(42));
    Transaction.Value value = new Transaction.Value(5_000_000L, new MultiAsset(quantities));

    byte[] cbor = MaryValueEncoder.encode(value);
    assertConforms("multiasset value", cbor);
  }

  /** Validate one encoded value against conway-value.cddl, skipping cleanly if cddl is absent. */
  private static void assertConforms(String what, byte[] cbor) throws Exception {
    CddlSupport.Result result;
    try {
      result = CddlSupport.validate(SPEC, cbor);
    } catch (CddlSupport.CddlUnavailable e) {
      Assumptions.abort(e.getMessage());
      return;
    }
    Assumptions.assumeFalse(
        result.toolFailedToLoad(),
        "cddl tool failed to load (environment); skipping:\n" + result.output());
    assertTrue(
        result.conforms(),
        "bean's MaryValueEncoder output ("
            + what
            + ") must conform to "
            + SPEC
            + "; cddl said:\n"
            + result.output());
  }

  private static byte[] filled(int len, byte b) {
    byte[] a = new byte[len];
    java.util.Arrays.fill(a, b);
    return a;
  }
}
