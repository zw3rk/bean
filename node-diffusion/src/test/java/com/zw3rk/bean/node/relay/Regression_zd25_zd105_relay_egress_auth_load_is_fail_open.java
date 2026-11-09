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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * ZD25 / ZD105: {@link RelayEgressAuth#load} is fail-open (RELAY-4). A wrong-length auth secret is
 * refused at load (it would otherwise fail inside Ed25519.sign on every dial forever), and a
 * decodable cert with an out-of-range expiry must not throw out of the loader.
 */
final class Regression_zd25_zd105_relay_egress_auth_load_is_fail_open {

  private static final long MAGIC = 164L;

  private static Path[] write(Path dir, byte[] skey, long expiresAt) throws Exception {
    byte[] cold = new byte[32];
    new SecureRandom().nextBytes(cold);
    RelayAuthCert.Credential cred = RelayAuthCert.mint(cold, MAGIC, 1L, expiresAt);
    HexFormat hex = HexFormat.of();
    Path skeyPath = dir.resolve("skey");
    Path certPath = dir.resolve("cert");
    Files.writeString(skeyPath, hex.formatHex(skey == null ? cred.authSecret() : skey) + "\n");
    Files.writeString(certPath, hex.formatHex(cred.cert().encode()) + "\n");
    return new Path[] {skeyPath, certPath};
  }

  /** (-) A 31-byte secret is refused with an empty result, not loaded. */
  @Test
  void aWrongLengthSecretIsRefused(@TempDir Path dir) throws Exception {
    Path[] p = write(dir, new byte[31], 4_102_444_800L);
    assertEquals(Optional.empty(), RelayEgressAuth.load(p[0], p[1], MAGIC));
  }

  /** (-) An empty secret is refused. */
  @Test
  void anEmptySecretIsRefused(@TempDir Path dir) throws Exception {
    Path[] p = write(dir, new byte[0], 4_102_444_800L);
    assertEquals(Optional.empty(), RelayEgressAuth.load(p[0], p[1], MAGIC));
  }

  /** (+) A 32-byte secret still loads. */
  @Test
  void aWellFormedSecretLoads(@TempDir Path dir) throws Exception {
    Path[] p = write(dir, null, 4_102_444_800L);
    assertTrue(RelayEgressAuth.load(p[0], p[1], MAGIC).isPresent());
  }

  /** (-) An expiry beyond Instant's range loads (fail-open) instead of throwing. */
  @Test
  void anOutOfRangeExpiryDoesNotThrow(@TempDir Path dir) throws Exception {
    Path[] p = write(dir, null, Long.MAX_VALUE);
    assertTrue(RelayEgressAuth.load(p[0], p[1], MAGIC).isPresent());
  }

  /** (+) The expiry text is the ISO instant when in range, the raw number otherwise. */
  @Test
  void expiryTextFallsBackToTheRawNumber() {
    assertEquals("epochSecond=" + Long.MAX_VALUE, RelayEgressAuth.expiryText(Long.MAX_VALUE));
    assertEquals("1970-01-01T00:00:00Z", RelayEgressAuth.expiryText(0L));
  }
}
