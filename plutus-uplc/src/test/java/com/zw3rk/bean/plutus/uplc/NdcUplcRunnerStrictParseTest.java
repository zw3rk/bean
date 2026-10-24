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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * NDC-14: {@code -Dndc.uplc.strictParse=true} switches the NDC uplc runner's textual reading to
 * {@link UplcParser#parse(String, PlutusRules)} with {@link PlutusRules#LEGACY_1_68}; unset it is
 * the canonicalising {@link UplcParser#parse(String)}. Opt-in only, the default is unchanged.
 */
final class NdcUplcRunnerStrictParseTest {

  /** Currency symbols out of order: refused by plutus 1.68, canonicalised by {@code 252301cb}. */
  private static final String UNORDERED =
      "(program 1.0.0 (con value [(#bb, [(#aa, 1)]), (#aa, [(#aa, 1)])]))";

  private static final String CANONICAL =
      "(program 1.0.0 (con value [(#aa, [(#aa, 1)]), (#bb, [(#aa, 1)])]))";

  /** Run {@code body} with the property set to {@code value} (or cleared), then restore it. */
  private static void withProperty(String value, Runnable body) {
    String saved = System.getProperty(NdcUplcRunner.STRICT_PARSE_PROPERTY);
    try {
      if (value == null) {
        System.clearProperty(NdcUplcRunner.STRICT_PARSE_PROPERTY);
      } else {
        System.setProperty(NdcUplcRunner.STRICT_PARSE_PROPERTY, value);
      }
      body.run();
    } finally {
      if (saved == null) {
        System.clearProperty(NdcUplcRunner.STRICT_PARSE_PROPERTY);
      } else {
        System.setProperty(NdcUplcRunner.STRICT_PARSE_PROPERTY, saved);
      }
    }
  }

  /** (+) Unset, the default reading canonicalises: the unordered literal parses. */
  @Test
  void theDefaultIsTheCanonicalisingReading() {
    withProperty(
        null,
        () -> {
          assertFalse(NdcUplcRunner.strictParse());
          assertDoesNotThrow(() -> NdcUplcRunner.parseText(UNORDERED));
          assertDoesNotThrow(() -> NdcUplcRunner.parseText(CANONICAL));
          assertFalse(NdcUplcReport.notes().stream().anyMatch(n -> n.contains("Strict")));
        });
  }

  /** (-) Any value but "true" leaves the default. */
  @Test
  void aValueThatIsNotTrueKeepsTheDefault() {
    withProperty(
        "false",
        () -> {
          assertFalse(NdcUplcRunner.strictParse());
          assertDoesNotThrow(() -> NdcUplcRunner.parseText(UNORDERED));
        });
  }

  /** (-) Set, the unordered literal is a parse error, as in plutus 1.68. */
  @Test
  void strictRefusesANonCanonicalValueLiteral() {
    withProperty(
        "true",
        () -> {
          assertTrue(NdcUplcRunner.strictParse());
          assertThrows(IllegalArgumentException.class, () -> NdcUplcRunner.parseText(UNORDERED));
        });
  }

  /** (+) Set, a canonical literal still parses, and the report says the run was strict. */
  @Test
  void strictAcceptsACanonicalLiteralAndTheReportSaysSo() {
    withProperty(
        "true",
        () -> {
          assertDoesNotThrow(() -> NdcUplcRunner.parseText(CANONICAL));
          assertTrue(NdcUplcReport.notes().stream().anyMatch(n -> n.contains("Strict")));
        });
  }
}
