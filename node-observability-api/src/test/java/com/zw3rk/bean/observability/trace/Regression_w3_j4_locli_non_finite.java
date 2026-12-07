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
package com.zw3rk.bean.observability.trace;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

/** AD193: non-finite floats render as JSON {@code null}, not bare NaN/Infinity tokens. */
final class Regression_w3_j4_locli_non_finite {

  private static String render(Object v) {
    StringBuilder sb = new StringBuilder();
    LocliTraceEmitter.appendValue(sb, v);
    return sb.toString();
  }

  // AD193 (+): finite values are unchanged.
  @Test
  void finiteValuesAreUnchanged() {
    assertEquals("0.987", render(0.987));
    assertEquals("1.5", render(1.5f));
  }

  // AD193 (-/regression): NaN and both infinities are valid JSON.
  @Test
  void nonFiniteValuesRenderAsNull() {
    assertEquals("null", render(Double.NaN));
    assertEquals("null", render(Double.POSITIVE_INFINITY));
    assertEquals("null", render(Double.NEGATIVE_INFINITY));
    assertEquals("null", render(Float.NaN));
    assertEquals("null", render(Float.NEGATIVE_INFINITY));
  }
}
