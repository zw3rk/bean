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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * An EXPIRED relay-auth cert must be loud at boot.
 *
 * <p>Regression for the 2026-08-04 → 2026-08-19 leios outage. The leios cert expired 2026-08-03 and
 * from the next day the relay rejected every dial-in ({@code failed auth (not our pool's producer)},
 * once per ~6 s for sixteen days). The producer never noticed: {@link RelayEgressAuth#load} already
 * PRINTED {@code expiresAt} in its boot line and already warned on a magic mismatch, but nothing
 * compared the expiry to the clock — so the operative fact was on screen the whole time and read as
 * routine. The only downstream symptom was that blocks stopped being fetched, which surfaces as a
 * slow orphan-rate climb rather than as an error.
 *
 * <p>The warning is deliberately NOT fatal, matching this loader's fail-open contract (RELAY-4): a
 * cert problem must never take down forging, follow or N2C. Refusing to boot on an expiry would turn
 * a degraded egress into a dead producer, which is strictly worse.
 */
final class RelayEgressAuthExpiryTest {

  private static final long MAGIC = 164L;

  /** Mints a real cold-signed cert at {@code expiresAt} and writes the on-disk hex pair. */
  private static Path[] credentialExpiringAt(Path dir, Instant expiresAt) throws Exception {
    byte[] cold = new byte[32];
    new SecureRandom().nextBytes(cold);
    RelayAuthCert.Credential cred =
        RelayAuthCert.mint(cold, MAGIC, /* counter= */ 1L, expiresAt.getEpochSecond());
    HexFormat hex = HexFormat.of();
    Path skey = dir.resolve("relay-auth.skey");
    Path cert = dir.resolve("relay-auth.cert");
    Files.writeString(skey, hex.formatHex(cred.authSecret()) + "\n");
    Files.writeString(cert, hex.formatHex(cred.cert().encode()) + "\n");
    return new Path[] {skey, cert};
  }

  /** Captures stderr across a load, since the warning is an operator-facing side effect. */
  private static String stderrOf(Path skey, Path cert) {
    PrintStream saved = System.err;
    ByteArrayOutputStream captured = new ByteArrayOutputStream();
    try {
      System.setErr(new PrintStream(captured, true, StandardCharsets.UTF_8));
      Optional<RelayEgressAuth> loaded = RelayEgressAuth.load(skey, cert, MAGIC);
      // Fail-open contract: even an expired cert still loads. Egress is attempted and the relay
      // does the rejecting; the node stays up either way.
      assertTrue(loaded.isPresent(), "load must stay fail-open regardless of expiry");
    } finally {
      System.setErr(saved);
    }
    return captured.toString(StandardCharsets.UTF_8);
  }

  @Test
  void anExpiredCertWarnsLoudly(@TempDir Path dir) throws Exception {
    Path[] c = credentialExpiringAt(dir, Instant.now().minus(Duration.ofDays(16)));
    String err = stderrOf(c[0], c[1]);
    assertTrue(err.contains("EXPIRED"), "expected an EXPIRED warning on stderr, got: " + err);
    assertTrue(
        err.contains("REJECT"),
        "the warning must say the relay will reject it, as the magic warning does: " + err);
  }

  @Test
  void aCertExpiringSoonWarnsBeforeItLapses(@TempDir Path dir) throws Exception {
    Path[] c = credentialExpiringAt(dir, Instant.now().plus(Duration.ofDays(3)));
    String err = stderrOf(c[0], c[1]);
    assertTrue(
        err.contains("expires in"),
        "a cert inside the rotation window must warn BEFORE it lapses, got: " + err);
  }

  @Test
  void aHealthyCertIsQuiet(@TempDir Path dir) throws Exception {
    Path[] c = credentialExpiringAt(dir, Instant.now().plus(Duration.ofDays(89)));
    String err = stderrOf(c[0], c[1]);
    assertFalse(err.contains("EXPIRED"), "a valid cert must not warn: " + err);
    assertFalse(err.contains("expires in"), "a cert outside the window must not warn: " + err);
  }
}
