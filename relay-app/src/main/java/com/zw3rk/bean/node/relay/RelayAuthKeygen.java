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

import com.zw3rk.bean.crypto.Ed25519;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The offline key/cert <b>ceremony</b> for topology (i) option (1) (M58, W1d): mint a fresh,
 * dedicated relay-auth Ed25519 key and have the pool <b>cold</b> key authorize it with a {@link
 * RelayAuthCert}. Run once, offline, where the cold key lives; the cold key never goes online.
 *
 * <p>Outputs two artifacts: the relay-auth <b>secret</b> key (kept on the producer, used to sign
 * each relay's challenge — see {@link RelayUpstreamClient}) and the <b>cert</b> (presented over the
 * wire; carries the relay-auth vkey + counter + the cold signature). The relay is configured only
 * with the pool's <b>public</b> cold vkey ({@code --pool-cold-vkey}). Rotation = mint a new cert
 * with a higher counter; no relay redeploy (the relay verifies the new cert against the same stable
 * cold vkey).
 */
public final class RelayAuthKeygen {

  private RelayAuthKeygen() {}

  /** A minted relay-auth credential: the producer's secret key + the cold-signed cert. */
  public record Credential(byte[] authSecret, RelayAuthCert cert) {
    public Credential {
      authSecret = authSecret.clone();
    }
  }

  /**
   * Mint a fresh relay-auth keypair and authorize it with {@code coldSecret} (the offline pool cold
   * key) at {@code counter}, for exactly {@code networkMagic}, until {@code expiresAtEpochSecond}.
   * The returned {@link Credential#authSecret} is the only secret the producer needs online; the
   * cold key is used here and then stays offline.
   */
  public static Credential mint(
      byte[] coldSecret, long networkMagic, long counter, long expiresAtEpochSecond) {
    byte[] authSecret = new byte[Ed25519.SECRET_KEY_SIZE];
    new SecureRandom().nextBytes(authSecret);
    byte[] authVKey = Ed25519.derivePublicKey(authSecret);
    return new Credential(
        authSecret,
        RelayAuthCert.issue(coldSecret, authVKey, counter, networkMagic, expiresAtEpochSecond));
  }

  /**
   * Extract the 32-byte Ed25519 cold secret from a pool cold-signing-key file: a cardano
   * text-envelope ({@code {"type":"StakePoolSigningKey_ed25519",..,"cborHex":"5820<seed>"}}) or a
   * file holding the raw hex (with or without the {@code 5820} CBOR {@code bstr(32)} prefix).
   * Reading the key from a FILE keeps the secret off the command line (out of {@code ps} / shell
   * history).
   */
  static byte[] extractColdSecret(String fileContent) {
    String hex;
    Matcher m = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"").matcher(fileContent);
    if (m.find()) {
      hex = m.group(1); // cardano text-envelope
    } else {
      hex = fileContent.trim(); // a plain hex file
    }
    // A non-extended Ed25519 signing key is CBOR bstr(32) = 5820 ‖ seed(32); strip the prefix.
    if (hex.length() == 68 && hex.regionMatches(true, 0, "5820", 0, 4)) {
      hex = hex.substring(4);
    }
    byte[] secret = HexFormat.of().parseHex(hex);
    if (secret.length != Ed25519.SECRET_KEY_SIZE) {
      throw new IllegalArgumentException(
          "expected a 32-byte Ed25519 pool cold secret (got "
              + secret.length
              + " bytes) — an EXTENDED (bip32) pool key is not supported");
    }
    return secret;
  }

  /**
   * Offline CLI: {@code RelayAuthKeygen <cold.skey-file> <network-magic> [counter=0] [ttl-days=30]}
   * reads the pool cold signing key (cardano text-envelope or raw hex), mints a relay-auth key +
   * cold-signed cert, and prints the deployment artifacts to stdout — the relay-auth secret (→
   * producer {@code --relay-auth-skey}), the cert (→ producer {@code --relay-auth-cert}), and the
   * pool cold vkey (→ relay {@code --pool-cold-vkey}). Run OFFLINE where the cold key lives;
   * redirect to files. See {@code lode/runbooks/relay-auth-keygen.md}.
   */
  public static void main(String[] args) throws IOException {
    if (args.length < 2 || args.length > 4) {
      System.err.println(
          "usage: RelayAuthKeygen <cold.skey-file> <network-magic> [counter=0] [ttl-days=30]");
      System.err.println("  reads the pool cold signing key (cardano envelope or raw 64-hex) and");
      System.err.println(
          "  mints a network-bound, expiring relay-auth cert. Run OFFLINE; see the runbook.");
      System.exit(2);
      return;
    }
    byte[] coldSecret = extractColdSecret(Files.readString(Path.of(args[0])));
    long networkMagic = Long.parseLong(args[1]);
    long counter = args.length >= 3 ? Long.parseLong(args[2]) : 0;
    long ttlDays = args.length == 4 ? Long.parseLong(args[3]) : 30;
    long expiresAt = Instant.now().plus(Duration.ofDays(ttlDays)).getEpochSecond();
    Credential cred = mint(coldSecret, networkMagic, counter, expiresAt);
    HexFormat hex = HexFormat.of();
    System.out.println("relay-auth-secret-hex " + hex.formatHex(cred.authSecret()));
    System.out.println("relay-auth-cert-hex   " + hex.formatHex(cred.cert().encode()));
    System.out.println(
        "pool-cold-vkey-hex    " + hex.formatHex(Ed25519.derivePublicKey(coldSecret)));
    System.out.println("relay-auth-vkey-hex   " + hex.formatHex(cred.cert().authVKey()));
    System.out.println("relay-auth-network    " + networkMagic);
    System.out.println("relay-auth-counter    " + counter);
    System.out.println("relay-auth-expires-at " + expiresAt);
  }
}
