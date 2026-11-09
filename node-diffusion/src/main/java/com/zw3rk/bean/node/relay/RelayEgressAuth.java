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
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.Instant;
import java.util.HexFormat;
import java.util.Optional;

/**
 * The producer's relay-egress auth material — the online relay-auth secret plus its cold-signed
 * {@link RelayAuthCert} (v2, arity-5) — loaded fail-open from the {@code --relay-auth-skey}/{@code
 * --relay-auth-cert} hex files.
 *
 * <p><b>RELAY-4 (robustness).</b> The relay-auth cert gates <em>only</em> relay egress: the
 * producer dialing its relays to serve its chain ({@link RelayUpstreamClient}). It is
 * orthogonal to forging, chain-follow and the N2C surface. So a stale / garbage / legacy-v1 cert —
 * the documented lockstep-deploy footgun, a bundle that needs a v2 cert meeting a v1 cert on disk —
 * must never take the whole producer down. Yet {@link RelayAuthCert#decode} throws on such a cert,
 * and if that escapes {@code startRelayClients} on the boot path it kills forging + follow + N2C,
 * whereupon the crash supervisor crash-loops the node.
 *
 * <p>{@link #load} therefore catches every load/decode/hex/config failure, emits a loud 🔐 ALARM
 * naming the reason, and returns {@link Optional#empty()} rather than throwing — so the caller
 * skips egress and keeps the node up. This mirrors the relay side, which already
 * rejects-and-continues on a bad cert (making the producer side symmetric).
 *
 * <p>The secret is defensively copied on construction and access. It is passed only to the egress
 * serve path and never logged.
 */
public record RelayEgressAuth(byte[] authSecret, RelayAuthCert cert) {

  private static final System.Logger LOG = System.getLogger(RelayEgressAuth.class.getName());

  /** Defensively copy the secret on the way in (the cert is already an immutable value type). */
  public RelayEgressAuth {
    authSecret = authSecret.clone();
  }

  @Override
  public byte[] authSecret() {
    return authSecret.clone();
  }

  /**
   * How long before expiry the loader starts nagging. Certs are minted with a ~90 day TTL, so a
   * fortnight is several restarts' worth of warning without being background noise.
   */
  private static final Duration EXPIRY_WARNING_WINDOW = Duration.ofDays(14);

  /**
   * Load + decode the relay-egress auth material, fail-open.
   *
   * <p>Returns {@link Optional#empty()} (after a 🔐 ALARM) on a missing {@code --relay-auth-*}
   * flag, an unreadable file, malformed hex, or a stale / garbage / legacy-v1 cert — it never
   * throws for those, so the producer keeps forging, following and serving N2C with relay egress
   * simply skipped (RELAY-4). On success it logs the cert's version + magic + expiry + counter boot
   * line, and — if the cert's magic does not match {@code networkMagic}, or the cert has expired
   * or expires within {@link #EXPIRY_WARNING_WINDOW} — a non-fatal warning that the relay will
   * reject it (the relay refuses a wrong-net or expired cert; the node still stays up).
   *
   * @param skeyPath the {@code --relay-auth-skey} file (hex of the online relay-auth secret)
   * @param certPath the {@code --relay-auth-cert} file (hex of the cold-signed v2 cert)
   * @param networkMagic the magic of the network this node dials for
   */
  public static Optional<RelayEgressAuth> load(Path skeyPath, Path certPath, long networkMagic) {
    if (skeyPath == null || certPath == null) {
      LOG.log(
          System.Logger.Level.WARNING,
          "🔐 [relay-auth] ALARM: --relay set but --relay-auth-skey/--relay-auth-cert missing —"
              + " SKIPPING all relay egress; forging + follow + N2C stay up (RELAY-4)");
      return Optional.empty();
    }
    final byte[] authSecret;
    final RelayAuthCert cert;
    try {
      authSecret = HexFormat.of().parseHex(Files.readString(skeyPath).trim());
      // A wrong-length secret would load "successfully" and then fail inside Ed25519.sign on every
      // dial forever: refuse it here, loudly, as part of the fail-open contract (ZD25).
      if (authSecret.length != Ed25519.SECRET_KEY_SIZE) {
        throw new IllegalArgumentException(
            "relay-auth secret must be "
                + Ed25519.SECRET_KEY_SIZE
                + " bytes, got "
                + authSecret.length);
      }
      cert = RelayAuthCert.decode(HexFormat.of().parseHex(Files.readString(certPath).trim()));
    } catch (Exception failed) {
      // Broad by design: an unreadable/mis-hex file (checked IOException) or a stale/garbage/v1
      // cert
      // (unchecked, from decode()) must ALL fail open here — the cert gates only relay egress, so
      // none of them may crash-loop the whole producer. Name the reason, skip egress, stay up.
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🔐 [relay-auth] ALARM: cannot load relay egress auth (skey=%s cert=%s): %s —"
                  + " SKIPPING all relay egress; forging + follow + N2C stay up (RELAY-4)",
              skeyPath, certPath, failed));
      return Optional.empty();
    }
    // Happy path: name the cert version + magic + expiry at boot, so a v1/v2 or wrong-net mismatch
    // is a greppable startup line rather than a netstat hunt. decode() rejected the legacy v1
    // (arity-3) cert above, so a cert here is always the v2 (arity-5) wire form; the load-bearing
    // check is that its networkMagic matches the net we are dialing for.
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🔐 [relay-auth] cert v2 (arity-5) magic=%d expiresAt=%s counter=%d",
            cert.networkMagic(), expiryText(cert.expiresAtEpochSecond()), cert.counter()));
    if (cert.networkMagic() != networkMagic) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🔐 [relay-auth] ⚠ cert magic %d != this node's network magic %d — the relay will"
                  + " REJECT this cert; re-mint a v2 cert for magic %d",
              cert.networkMagic(), networkMagic, networkMagic));
    }
    // An expired cert is the SAME operator error as a wrong magic — the relay rejects the dial-in
    // and egress silently stops — so it gets the same loud treatment. The boot line above already
    // printed expiresAt, and that was not enough: during the 2026-08-04..19 leios outage the date
    // was on screen for sixteen days and read as routine, while the only downstream symptom was a
    // slow orphan-rate climb (blocks nobody fetches adopt ~1.9% of the time, versus ~77% fetched).
    // Compare it to the clock and say so.
    //
    // NOT fatal, by the same RELAY-4 contract that makes this whole loader fail-open: a cert
    // problem must never take down forging, follow or N2C. Refusing to boot would convert degraded
    // egress into a dead producer.
    long secondsLeft = secondsUntil(cert.expiresAtEpochSecond(), Instant.now().getEpochSecond());
    if (secondsLeft <= 0) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🔐 [relay-auth] ⚠ cert EXPIRED %s (%d day(s) ago) — the relay will REJECT this cert"
                  + " and relay egress is DEAD; re-mint with counter > %d (see the"
                  + " relay-auth-keygen runbook)",
              expiryText(cert.expiresAtEpochSecond()),
              Duration.ofSeconds(-secondsLeft).toDays(),
              cert.counter()));
    } else if (secondsLeft <= EXPIRY_WARNING_WINDOW.toSeconds()) {
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🔐 [relay-auth] ⚠ cert expires in %d day(s) (%s) — rotate BEFORE then or relay"
                  + " egress stops silently; re-mint with counter > %d",
              Duration.ofSeconds(secondsLeft).toDays(),
              expiryText(cert.expiresAtEpochSecond()),
              cert.counter()));
    }
    return Optional.of(new RelayEgressAuth(authSecret, cert));
  }

  /**
   * The expiry as an {@link Instant} string, or the raw number when it is outside the range
   * {@link Instant} can hold (the cert field is an unvalidated uint64; ZD105). Never throws.
   */
  static String expiryText(long expiresAtEpochSecond) {
    try {
      return Instant.ofEpochSecond(expiresAtEpochSecond).toString();
    } catch (java.time.DateTimeException outOfRange) {
      return "epochSecond=" + expiresAtEpochSecond;
    }
  }

  /** {@code expires - now}, saturating instead of overflowing on a garbage expiry. */
  private static long secondsUntil(long expiresAtEpochSecond, long nowEpochSecond) {
    try {
      return Math.subtractExact(expiresAtEpochSecond, nowEpochSecond);
    } catch (ArithmeticException overflow) {
      return expiresAtEpochSecond < 0 ? Long.MIN_VALUE + 1 : Long.MAX_VALUE;
    }
  }
}
