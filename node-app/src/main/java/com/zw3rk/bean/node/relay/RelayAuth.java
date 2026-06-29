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
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Ed25519;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;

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
 */
public final class RelayAuth {

  /** Domain tag for the challenge signature — separates it from the cert signature and all else. */
  private static final byte[] CHALLENGE_DOMAIN =
      "bean-relay-auth-challenge-v1".getBytes(StandardCharsets.US_ASCII);

  /** Nonce length — a full 256-bit random challenge. */
  public static final int NONCE_SIZE = 32;

  private static final SecureRandom RNG = new SecureRandom();

  private RelayAuth() {}

  /** The relay's challenge: a fresh random nonce the producer must sign. */
  public record Challenge(byte[] nonce) {
    public Challenge {
      nonce = nonce.clone();
    }

    public byte[] encode() {
      return new CborWriter().writeBytes(nonce).toByteArray();
    }

    public static Challenge decode(byte[] cbor) {
      return new Challenge(
          new CborReader(MemorySegment.ofArray(cbor))
              .readByteString()
              .toArray(ValueLayout.JAVA_BYTE));
    }
  }

  /** The producer's response: its cert + a signature over the challenge. */
  public record Response(RelayAuthCert cert, byte[] challengeSignature) {
    public Response {
      challengeSignature = challengeSignature.clone();
    }

    public byte[] encode() {
      return new CborWriter()
          .writeArrayHeader(2)
          .writeBytes(cert.encode())
          .writeBytes(challengeSignature)
          .toByteArray();
    }

    public static Response decode(byte[] cbor) {
      CborReader r = new CborReader(MemorySegment.ofArray(cbor));
      long arity = r.readArrayHeader();
      if (arity != 2) {
        throw new IllegalArgumentException(
            "relay-auth response: expected a 2-element array, got " + arity);
      }
      RelayAuthCert cert = RelayAuthCert.decode(r.readByteString().toArray(ValueLayout.JAVA_BYTE));
      byte[] sig = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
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
    return response.cert().verify(coldVKey)
        && Ed25519.verify(
            response.cert().authVKey(),
            challengeSignable(networkMagic, nonce),
            response.challengeSignature());
  }
}
