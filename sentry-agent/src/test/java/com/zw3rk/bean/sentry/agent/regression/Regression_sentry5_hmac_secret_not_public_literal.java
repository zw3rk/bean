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
package com.zw3rk.bean.sentry.agent;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Properties;
import org.junit.jupiter.api.Test;

/**
 * SENTRY-5 (2026-07-13 deep review §E): a missing HMAC secret must not silently fall back to a
 * publicly-known literal. It did — {@code "bean-sentry-default-secret"} — which defeats peer-id
 * anonymisation fleet-wide: anyone who knows the literal can HMAC any IP and de-anonymise the
 * published {@code peer_id_hmac}. The fix fails closed on the security property: an unset (or
 * explicitly-default) secret yields a random per-boot secret instead (privacy preserved; cross-
 * sensor correlation degrades gracefully until a shared secret is set), and an explicitly configured
 * secret is honoured verbatim.
 */
final class Regression_sentry5_hmac_secret_not_public_literal {

  private static final byte[] PUBLIC_LITERAL =
      "bean-sentry-default-secret".getBytes(StandardCharsets.UTF_8);

  @Test
  void unsetSecretDoesNotFallBackToTheKnownLiteral() {
    var c1 = SentryConfig.fromProperties(new Properties());
    assertFalse(
        Arrays.equals(PUBLIC_LITERAL, c1.hmacSecret()),
        "an unset hmac.secret must NOT use the publicly-known default literal");
    assertEquals(32, c1.hmacSecret().length, "a random per-boot secret is 32 bytes");

    var c2 = SentryConfig.fromProperties(new Properties());
    assertFalse(
        Arrays.equals(c1.hmacSecret(), c2.hmacSecret()),
        "unset ⇒ a fresh random secret per boot, not a shared constant");
  }

  @Test
  void explicitlyTheOldDefaultAlsoRegenerates() {
    Properties p = new Properties();
    p.setProperty("hmac.secret", "bean-sentry-default-secret");
    assertFalse(
        Arrays.equals(PUBLIC_LITERAL, SentryConfig.fromProperties(p).hmacSecret()),
        "the known-insecure literal is refused even when set explicitly");
  }

  @Test
  void explicitSecretIsHonoured() {
    Properties p = new Properties();
    p.setProperty("hmac.secret", "shared-fleet-secret-2026-07");
    assertArrayEquals(
        "shared-fleet-secret-2026-07".getBytes(StandardCharsets.UTF_8),
        SentryConfig.fromProperties(p).hmacSecret(),
        "a real configured secret flows through verbatim");
  }
}
