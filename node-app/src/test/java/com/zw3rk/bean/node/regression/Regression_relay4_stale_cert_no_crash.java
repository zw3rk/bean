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
package com.zw3rk.bean.node.regression;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.node.relay.RelayAuthCert;
import com.zw3rk.bean.node.relay.RelayEgressAuth;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression (RELAY-4): a stale / garbage / legacy-v1 relay-auth cert must NOT crash the whole
 * producer.
 *
 * <p>The relay-auth cert gates <b>only</b> relay egress (the producer dialing its fly relays to
 * serve its chain). Before the fix, {@code startRelayClients} decoded the cert inline with {@link
 * RelayAuthCert#decode}, which <em>throws</em> on a legacy-v1 (arity-3) or otherwise-malformed
 * cert. That exception escaped {@code startRelayClients} on the boot path, killing forging,
 * chain-follow and the whole N2C surface — and the crash supervisor then crash-loops the node. This
 * is the documented lockstep-deploy footgun: a bundle that needs a v2 cert meeting a v1 cert on
 * disk.
 *
 * <p>The fix routes cert loading through the fail-open {@link RelayEgressAuth#load}: it decodes +
 * magic-checks the cert and, on <b>any</b> failure, emits a 🔐 ALARM and returns {@link
 * Optional#empty()} instead of throwing — so the caller simply skips egress and the node stays up.
 * These tests pin that: the raw decoder still throws on the bad certs (the crash source), but the
 * loader tames it to an empty result without throwing, while a valid v2 cert still loads.
 *
 * <p>See the 2026-07-13 deep review (RELAY-4).
 */
final class Regression_relay4_stale_cert_no_crash {

  private static final long PREVIEW_MAGIC = 2L;

  /** Write {@code bytes} as lowercase hex (the on-disk form {@code RelayEgressAuth.load} reads). */
  private static Path writeHex(Path path, byte[] bytes) throws IOException {
    Files.writeString(path, HexFormat.of().formatHex(bytes));
    return path;
  }

  @Test
  void garbageCertSkipsEgressWithoutCrashing(@TempDir Path tmp) throws IOException {
    Path skey = writeHex(tmp.resolve("relay.skey"), new byte[32]); // Ed25519 secret is 32 bytes
    // A truncated 5-element array header: the decoder reads arity 5 then underflows.
    byte[] garbage = {(byte) 0x85};
    Path cert = writeHex(tmp.resolve("relay.cert"), garbage);

    // The raw decoder throws on this garbage — the exact source of the RELAY-4 crash-loop.
    assertThrows(RuntimeException.class, () -> RelayAuthCert.decode(garbage));

    // The fail-open loader tames it: no throw, empty result -> caller skips egress, node stays up.
    Optional<RelayEgressAuth> auth =
        assertDoesNotThrow(() -> RelayEgressAuth.load(skey, cert, PREVIEW_MAGIC));
    assertTrue(auth.isEmpty(), "a garbage cert must yield empty egress auth, not a crash");
  }

  @Test
  void legacyV1CertSkipsEgressWithoutCrashing(@TempDir Path tmp) throws IOException {
    Path skey = writeHex(tmp.resolve("relay.skey"), new byte[32]); // Ed25519 secret is 32 bytes
    // The retired v1 wire form: a 3-element array [authVKey, counter, sig] with no network/expiry.
    byte[] v1 =
        new CborWriter()
            .writeArrayHeader(3)
            .writeBytes(new byte[32])
            .writeUInt(1)
            .writeBytes(new byte[64])
            .toByteArray();
    Path cert = writeHex(tmp.resolve("relay.cert"), v1);

    // decode() rejects the legacy v1 (arity-3) cert outright — pre-fix, this killed the node.
    assertThrows(RuntimeException.class, () -> RelayAuthCert.decode(v1));

    Optional<RelayEgressAuth> auth =
        assertDoesNotThrow(() -> RelayEgressAuth.load(skey, cert, PREVIEW_MAGIC));
    assertTrue(auth.isEmpty(), "a legacy v1 cert must yield empty egress auth, not a crash");
  }

  @Test
  void missingCertFileSkipsEgressWithoutCrashing(@TempDir Path tmp) throws IOException {
    Path skey = writeHex(tmp.resolve("relay.skey"), new byte[32]); // Ed25519 secret is 32 bytes
    Path cert = tmp.resolve("does-not-exist.cert");

    Optional<RelayEgressAuth> auth =
        assertDoesNotThrow(() -> RelayEgressAuth.load(skey, cert, PREVIEW_MAGIC));
    assertTrue(auth.isEmpty(), "an unreadable cert file must yield empty egress auth, not a crash");
  }

  @Test
  void missingConfigFlagsSkipEgressWithoutCrashing() {
    Optional<RelayEgressAuth> auth =
        assertDoesNotThrow(() -> RelayEgressAuth.load(null, null, PREVIEW_MAGIC));
    assertTrue(auth.isEmpty(), "absent --relay-auth-skey/cert must yield empty egress auth");
  }

  @Test
  void validV2CertLoads(@TempDir Path tmp) throws IOException {
    // The loader decodes + magic-checks the cert; it does not verify the cold signature (that is
    // the relay's job against the on-chain cold vkey), so any well-formed v2 cert loads here.
    RelayAuthCert good =
        new RelayAuthCert(new byte[32], 7L, PREVIEW_MAGIC, 4_102_444_800L, new byte[64]);
    Path skey = writeHex(tmp.resolve("relay.skey"), new byte[32]); // Ed25519 secret is 32 bytes
    Path cert = writeHex(tmp.resolve("relay.cert"), good.encode());

    Optional<RelayEgressAuth> auth = RelayEgressAuth.load(skey, cert, PREVIEW_MAGIC);
    assertTrue(auth.isPresent(), "a well-formed v2 cert must load");
    assertEquals(PREVIEW_MAGIC, auth.get().cert().networkMagic());
    assertEquals(7L, auth.get().cert().counter());
  }
}
