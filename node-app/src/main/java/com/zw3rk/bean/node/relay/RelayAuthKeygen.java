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
import java.security.SecureRandom;
import java.util.HexFormat;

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
   * key) at {@code counter}. The returned {@link Credential#authSecret} is the only secret the
   * producer needs online; the cold key is used here and then stays offline.
   */
  public static Credential mint(byte[] coldSecret, long counter) {
    byte[] authSecret = new byte[Ed25519.SECRET_KEY_SIZE];
    new SecureRandom().nextBytes(authSecret);
    byte[] authVKey = Ed25519.derivePublicKey(authSecret);
    return new Credential(authSecret, RelayAuthCert.issue(coldSecret, authVKey, counter));
  }

  /**
   * Offline CLI: {@code RelayAuthKeygen <coldSecretHex> [counter]} prints the relay-auth secret
   * (hex) and the cert (hex) to stdout. The operator supplies the raw 32-byte cold secret
   * (extracted from the pool cold key, offline); pipe the outputs to files. Hex in/out keeps the
   * tool dependency-free (no key-envelope parsing) and unambiguous.
   */
  public static void main(String[] args) {
    if (args.length < 1 || args.length > 2) {
      System.err.println("usage: RelayAuthKeygen <coldSecretHex(64)> [counter=0]");
      System.exit(2);
      return;
    }
    byte[] coldSecret = HexFormat.of().parseHex(args[0]);
    if (coldSecret.length != Ed25519.SECRET_KEY_SIZE) {
      System.err.println("cold secret must be 32 bytes (64 hex chars)");
      System.exit(2);
      return;
    }
    long counter = args.length == 2 ? Long.parseLong(args[1]) : 0;
    Credential cred = mint(coldSecret, counter);
    HexFormat hex = HexFormat.of();
    System.out.println("relay-auth-secret-hex " + hex.formatHex(cred.authSecret()));
    System.out.println("relay-auth-cert-hex   " + hex.formatHex(cred.cert().encode()));
    System.out.println("relay-auth-vkey-hex   " + hex.formatHex(cred.cert().authVKey()));
  }
}
