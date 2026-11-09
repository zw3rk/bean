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
package com.zw3rk.bean.diagnostics.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/**
 * ZD218: a missing or non-numeric metadata {@code phi_f} is an {@link IllegalArgumentException}
 * like every other malformed certificate field, not a raw NPE / ClassCastException.
 */
final class Regression_zd218_mithril_phi_f_is_illegal_argument {

  private static String certJson() throws IOException {
    try (var in =
        Regression_zd218_mithril_phi_f_is_illegal_argument.class.getResourceAsStream(
            "/mithril/real-preview-certificate.json")) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }

  private static byte[] bytes(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  /** (-) A missing phi_f is refused as a malformed certificate. */
  @Test
  void aMissingPhiFIsRefused() throws IOException {
    String tampered = certJson().replace("\"phi_f\":0.7", "\"phi_x\":0.7");
    assertThrows(IllegalArgumentException.class, () -> MithrilCertificate.parse(bytes(tampered)));
  }

  /** (-) A non-numeric phi_f is refused as a malformed certificate. */
  @Test
  void aNonNumericPhiFIsRefused() throws IOException {
    String tampered = certJson().replace("\"phi_f\":0.7", "\"phi_f\":\"0.7\"");
    assertThrows(IllegalArgumentException.class, () -> MithrilCertificate.parse(bytes(tampered)));
  }

  /** (+) The real certificate still parses. */
  @Test
  void theRealCertificateStillParses() throws IOException {
    assertEquals(1329, MithrilCertificate.parse(bytes(certJson())).epoch());
  }
}
