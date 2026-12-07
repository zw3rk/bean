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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.network.mux.MuxChannel;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * The light relay's upstream-auth handshake (M58 topology-(i), option 1): a one-round-trip
 * challenge-response that proves a dialing producer is genuinely this pool's, before the relay
 * follows it.
 *
 * <ol>
 *   <li>The relay sends a fresh random {@link Challenge} nonce.
 *   <li>The producer replies with a {@link Response}: its {@link RelayAuthCert} (cold-key-signed)
 *       and an Ed25519 signature over {@code DOMAIN ‖ word64BE(networkMagic) ‖ nonce} made with the
 *       relay-auth key the cert authorizes.
 *   <li>The relay {@link #verify verifies} the cert under its configured pool cold vkey AND the
 *       challenge signature under the cert's {@code authVKey}.
 * </ol>
 *
 * Fresh nonce per connection ⇒ no replay; the {@code DOMAIN} tag separates the signed challenge
 * from anything else the relay-auth key signs. The relay holds only the public cold vkey (no
 * secret), and the producer never exposes its cold key (that signed the cert offline, once).
 *
 * <p><b>Known limitation — no channel binding (RELAY-8).</b> The signature covers {@code DOMAIN ‖
 * magic ‖ nonce} only, not the underlying transport. An <em>on-path</em> attacker could therefore
 * proxy our challenge to the real producer, relay the producer's valid response, and then inject
 * its own bytes on the (plaintext) mux — a diffusion-DoS window, though peers still validate every
 * header/block so no unvalidated chain is ever adopted. Practical risk is low (it needs an on-path
 * position on the producer↔relay link), and this is consistent with the design note.
 *
 * <p><b>Why there is no minimal fix (do not ship a placebo).</b> Folding the TCP 4-tuple (or any
 * endpoint address) into {@code challengeSignable} does <em>not</em> close this: an on-path
 * attacker controls those bytes and an anycast balancer or NAT rewrites them, so it is spoofable —
 * a false sense of security, not a binding. A real fix needs a cryptographic channel value, which
 * the plaintext mux does not have. The only genuine closures are: (a) run the producer↔relay link
 * over an authenticated channel (TLS/Noise) and fold its exporter / {@code tls-unique} value into
 * {@code challengeSignable}; (b) derive a session MAC key from the exchange and authenticate every
 * subsequent mux frame; or (c) a private overlay (WireGuard). All three are a <b>breaking wire
 * change</b>: the producer's {@link #respond} and the relay's {@link #verify} must change the
 * signable in lockstep (an un-upgraded producer signs the old payload and fails the new verify), so
 * closing RELAY-8 requires a <b>coordinated producer+relay deploy gated behind a cert/version
 * bump</b> — never a one-sided relay change. Deferred on that basis (P2 security note): low live
 * risk, no minimal fix, and the real fix is a coordinated breaking change out of a backlog sweep's
 * scope.
 */
public final class RelayAuth {

  /** Domain tag for the challenge signature — separates it from the cert signature and all else. */
  private static final byte[] CHALLENGE_DOMAIN =
      "bean-relay-auth-challenge-v1".getBytes(StandardCharsets.US_ASCII);

  /** Nonce length — a full 256-bit random challenge. */
  public static final int NONCE_SIZE = 32;

  // A per-message deadline: traffic on other mux channels must not keep auth alive.
  private static final long AUTH_RECEIVE_TIMEOUT_NANOS = 5_000_000_000L;

  private static final SecureRandom RNG = new SecureRandom();
  private static final HexFormat HEX = HexFormat.of();

  private RelayAuth() {}

  /**
   * Relay-side certificate acceptance policy beyond signature correctness: a minimum cert counter
   * (rotation floor), explicit auth-key revocations, and a testable clock. {@code nowEpochSecond <
   * 0} means "use the current wall clock at verification time", so long-running relays do not keep
   * accepting a cert that expired after process start.
   */
  public record Policy(long minCounter, Set<String> revokedAuthVKeys, long nowEpochSecond) {
    public Policy {
      revokedAuthVKeys = Set.copyOf(revokedAuthVKeys);
    }

    public static Policy defaults() {
      return new Policy(configuredMinCounter(), configuredRevokedAuthVKeys(), -1);
    }

    public static Policy at(long nowEpochSecond) {
      return new Policy(0, Set.of(), nowEpochSecond);
    }

    boolean accepts(RelayAuthCert cert, long networkMagic) {
      long now = nowEpochSecond >= 0 ? nowEpochSecond : Instant.now().getEpochSecond();
      return cert.networkMagic() == networkMagic
          && cert.expiresAtEpochSecond() > now
          && cert.counter() >= minCounter
          && !revokedAuthVKeys.contains(HEX.formatHex(cert.authVKey()));
    }

    private static long configuredMinCounter() {
      String raw =
          firstNonBlank(
              System.getProperty("bean.relayAuth.minCounter"),
              System.getenv("BEAN_RELAY_AUTH_MIN_COUNTER"));
      return raw == null ? 0L : Long.parseLong(raw);
    }

    private static Set<String> configuredRevokedAuthVKeys() {
      String raw =
          firstNonBlank(
              System.getProperty("bean.relayAuth.revokedAuthVKeys"),
              System.getenv("BEAN_RELAY_AUTH_REVOKED_VKEYS"));
      if (raw == null) {
        return Set.of();
      }
      LinkedHashSet<String> out = new LinkedHashSet<>();
      for (String token : raw.split("[,\\s]+")) {
        if (!token.isBlank()) {
          out.add(token.toLowerCase(Locale.ROOT));
        }
      }
      return out;
    }

    private static String firstNonBlank(String a, String b) {
      if (a != null && !a.isBlank()) {
        return a.trim();
      }
      if (b != null && !b.isBlank()) {
        return b.trim();
      }
      return null;
    }
  }

  /** The relay's challenge: a fresh random nonce the producer must sign. */
  public record Challenge(byte[] nonce) {
    public Challenge {
      nonce = nonce.clone();
    }

    @Override
    public byte[] nonce() {
      return nonce.clone();
    }

    public byte[] encode() {
      return new CborWriter().writeBytes(nonce).toByteArray();
    }

    public static Challenge decode(byte[] cbor) {
      return decodeFrom(new CborReader(MemorySegment.ofArray(cbor)));
    }

    /** Decode from a mux {@code receive} reader (a {@code CborDecoder}). */
    public static Challenge decodeFrom(CborReader r) {
      byte[] nonce = CborSegments.bytes(r.readByteString());
      // AD163: the protocol's nonce is exactly NONCE_SIZE bytes; the producer signs it verbatim, so
      // an attacker-chosen length must not reach respond().
      if (nonce.length != NONCE_SIZE) {
        throw new IllegalArgumentException(
            "relay-auth challenge: expected a " + NONCE_SIZE + "-byte nonce, got " + nonce.length);
      }
      return new Challenge(nonce);
    }
  }

  /** The producer's response: its cert + a signature over the challenge. */
  public record Response(RelayAuthCert cert, byte[] challengeSignature) {
    public Response {
      challengeSignature = challengeSignature.clone();
    }

    @Override
    public byte[] challengeSignature() {
      return challengeSignature.clone();
    }

    public byte[] encode() {
      return new CborWriter()
          .writeArrayHeader(2)
          .writeBytes(cert.encode())
          .writeBytes(challengeSignature)
          .toByteArray();
    }

    public static Response decode(byte[] cbor) {
      return decodeFrom(new CborReader(MemorySegment.ofArray(cbor)));
    }

    /** Decode from a mux {@code receive} reader (a {@code CborDecoder}). */
    public static Response decodeFrom(CborReader r) {
      long arity = r.readArrayHeader();
      if (arity != 2) {
        throw new IllegalArgumentException(
            "relay-auth response: expected a 2-element array, got " + arity);
      }
      RelayAuthCert cert = RelayAuthCert.decode(CborSegments.bytes(r.readByteString()));
      byte[] sig = CborSegments.bytes(r.readByteString());
      return new Response(cert, sig);
    }
  }

  /** A fresh challenge (the relay calls this on each upstream connection). */
  public static Challenge newChallenge() {
    byte[] nonce = new byte[NONCE_SIZE];
    RNG.nextBytes(nonce);
    return new Challenge(nonce);
  }

  /** The bytes the relay-auth key signs: {@code DOMAIN ‖ word64BE(networkMagic) ‖ nonce}. */
  public static byte[] challengeSignable(long networkMagic, byte[] nonce) {
    return ByteBuffer.allocate(CHALLENGE_DOMAIN.length + Long.BYTES + nonce.length)
        .put(CHALLENGE_DOMAIN)
        .putLong(networkMagic) // big-endian by default
        .put(nonce)
        .array();
  }

  /**
   * The producer side: sign the relay's challenge with the relay-auth key + present {@code cert}.
   */
  public static Response sign(
      byte[] authSecretKey, RelayAuthCert cert, long networkMagic, byte[] nonce) {
    return new Response(cert, Ed25519.sign(authSecretKey, challengeSignable(networkMagic, nonce)));
  }

  /**
   * The relay side: true iff the response's cert is authorized by {@code coldVKey} (our pool) AND
   * the challenge signature is valid under the cert's relay-auth key for this nonce + magic.
   */
  public static boolean verify(
      byte[] coldVKey, long networkMagic, byte[] nonce, Response response) {
    return verify(coldVKey, networkMagic, nonce, response, Policy.defaults());
  }

  /**
   * The relay side with an explicit acceptance policy: true iff the response's cert is authorized
   * by {@code coldVKey}, accepted by {@code policy}, and the challenge signature is valid under the
   * cert's relay-auth key for this nonce + magic.
   */
  public static boolean verify(
      byte[] coldVKey, long networkMagic, byte[] nonce, Response response, Policy policy) {
    return response.cert().verify(coldVKey)
        && policy.accepts(response.cert(), networkMagic)
        && Ed25519.verify(
            response.cert().authVKey(),
            challengeSignable(networkMagic, nonce),
            response.challengeSignature());
  }

  /**
   * The RELAY side over the mux: send a fresh challenge on {@code authChannel}, read the producer's
   * response, and verify it under {@code coldVKey}. Returns true iff the dialer is our genuine
   * producer.
   */
  public static boolean challengeAndVerify(
      MuxChannel authChannel, byte[] coldVKey, long networkMagic) {
    return challengeAndVerify(authChannel, coldVKey, networkMagic, Policy.defaults());
  }

  /**
   * As {@link #challengeAndVerify(MuxChannel, byte[], long)}, but applying the supplied cert policy
   * after the cold-key signature verifies.
   */
  public static boolean challengeAndVerify(
      MuxChannel authChannel, byte[] coldVKey, long networkMagic, Policy policy) {
    Challenge challenge = newChallenge();
    authChannel.send(challenge.encode());
    Response response = authChannel.receive(Response::decodeFrom, AUTH_RECEIVE_TIMEOUT_NANOS);
    return verify(coldVKey, networkMagic, challenge.nonce(), response, policy);
  }

  /**
   * The PRODUCER side over the mux: read the relay's challenge on {@code authChannel}, sign it with
   * the relay-auth key, and send back the {@link Response} ({@code cert} + signature).
   */
  public static void respond(
      MuxChannel authChannel, byte[] authSecretKey, RelayAuthCert cert, long networkMagic) {
    Challenge challenge = authChannel.receive(Challenge::decodeFrom, AUTH_RECEIVE_TIMEOUT_NANOS);
    authChannel.send(sign(authSecretKey, cert, networkMagic, challenge.nonce()).encode());
  }
}
