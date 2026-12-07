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
package com.zw3rk.bean.node.genesis;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * GEN14-1 follow-up: {@code DiagnosticsJson.number()} returns {@code BigDecimal} for fractional
 * JSON numbers, so every caller that pattern-matched {@code instanceof Double} must accept {@code
 * Number}. Covers the three repaired call sites — the pool-margin path in {@code
 * ShelleyGenesisInjection}, {@code asLong}/{@code asDouble} in {@code SignerAggregatorClient}, and
 * {@code doubleOf} in {@code MithrilTestVectors} — with {@code BigDecimal} inputs as the JSON layer
 * now produces them, alongside the {@code Long}/{@code Double} spellings that keep working.
 */
final class Regression_gen14_1_number_callers_accept_bigdecimal {

  private static final String ACCOUNT_HEX = "00".repeat(28);

  private static Map<String, Object> poolParams(Object margin) {
    Map<String, Object> params = new HashMap<>();
    params.put("pledge", 1L);
    params.put("cost", 2L);
    params.put("margin", margin);
    params.put("rewardAccount", Map.of("credential", Map.of("keyHash", ACCOUNT_HEX)));
    params.put("owners", List.of());
    return params;
  }

  @SuppressWarnings("unchecked")
  private static Optional<PoolParameters> poolParameters(Map<String, Object> params)
      throws Exception {
    Method m = ShelleyGenesisInjection.class.getDeclaredMethod("poolParameters", Map.class);
    m.setAccessible(true);
    return (Optional<PoolParameters>) m.invoke(null, params);
  }

  @Test
  void poolMarginAcceptsBigDecimalDoubleAndLong() throws Exception {
    // (+) the JSON layer's spelling: a parsed fractional margin is a BigDecimal.
    Object parsed = DiagnosticsJson.parse("{\"margin\": 0.05}");
    assertTrue(
        ((Map<?, ?>) parsed).get("margin") instanceof BigDecimal,
        "fractional JSON numbers parse as BigDecimal, the input the caller must accept");
    Optional<PoolParameters> fromJson =
        poolParameters(poolParams(((Map<?, ?>) parsed).get("margin")));
    assertTrue(fromJson.isPresent(), "BigDecimal margin yields pool parameters");
    assertEquals(Ratio.of(1, 20), fromJson.orElseThrow().margin(), "0.05 is exactly 1/20");

    // The exact decimal the JSON wrote, not the double: 0.1 is 1/10, not 3602879701896397/...
    Optional<PoolParameters> tenth = poolParameters(poolParams(new BigDecimal("0.1")));
    assertEquals(Ratio.of(1, 10), tenth.orElseThrow().margin());

    // Neighbours that keep working: whole-number Long and legacy Double.
    assertEquals(
        Ratio.of(1, 1), poolParameters(poolParams(1L)).orElseThrow().margin(), "Long margin");
    assertEquals(
        new Ratio(BigInteger.valueOf(5), BigInteger.valueOf(100)),
        poolParameters(poolParams(0.05d)).orElseThrow().margin(),
        "Double margin keeps its decimal spelling");
  }

  private static Object invokeMithril(String method, Object value, String field) throws Exception {
    Class<?> client = Class.forName("com.zw3rk.bean.node.mithril.SignerAggregatorClient");
    Method m = client.getDeclaredMethod(method, Object.class, String.class);
    m.setAccessible(true);
    try {
      return m.invoke(null, value, field);
    } catch (java.lang.reflect.InvocationTargetException e) {
      throw e.getCause() instanceof Exception ex ? ex : new RuntimeException(e.getCause());
    }
  }

  @Test
  void aggregatorAsLongAcceptsExactIntegersOnly() throws Exception {
    assertEquals(5L, invokeMithril("asLong", 5L, "epoch"), "Long");
    assertEquals(5L, invokeMithril("asLong", new BigDecimal("5"), "epoch"), "integral BigDecimal");
    // CN137 (owner-approved): serde u64 refuses a decimal spelling even when the value is whole.
    assertThrows(
        IllegalArgumentException.class, () -> invokeMithril("asLong", 5.0d, "epoch"));
    assertThrows(
        IllegalArgumentException.class,
        () -> invokeMithril("asLong", new BigDecimal("200.0"), "epoch"));
    // (-) fractional values are still refused.
    assertThrows(
        IllegalArgumentException.class,
        () -> invokeMithril("asLong", new BigDecimal("5.5"), "epoch"));
  }

  @Test
  void aggregatorAsDoubleAcceptsEveryNumber() throws Exception {
    assertEquals(5.0d, invokeMithril("asDouble", 5L, "x"), "Long");
    assertEquals(5.5d, invokeMithril("asDouble", 5.5d, "x"), "Double");
    assertEquals(
        0.05d,
        (double) invokeMithril("asDouble", new BigDecimal("0.05"), "x"),
        1e-12,
        "BigDecimal");
  }

  @Test
  void mithrilTestVectorsDoubleOfAcceptsEveryNumber() throws Exception {
    Class<?> vectors = Class.forName("com.zw3rk.bean.node.mithril.MithrilTestVectors");
    Method m = vectors.getDeclaredMethod("doubleOf", Map.class, String.class);
    m.setAccessible(true);
    assertEquals(
        1.5d, (double) m.invoke(null, Map.of("k", new BigDecimal("1.5")), "k"), "BigDecimal");
    assertEquals(2.0d, (double) m.invoke(null, Map.of("k", 2L), "k"), "Long");
    assertEquals(2.5d, (double) m.invoke(null, Map.of("k", 2.5d), "k"), "Double");
  }
}
