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
 * A light-relay <b>upstream-auth certificate</b> (the M58 topology-(i) auth, option 1): the pool's
 * offline <b>cold</b> key authorizes a dedicated online <b>relay-auth</b> Ed25519 key, exactly as a
 * Praos operational certificate authorizes a hot KES key ({@link
 * com.zw3rk.bean.crypto.OperationalCert}) — but the hot key here is plain Ed25519, so there
 * is no KES period / evolution window. The producer presents this when it dials the relay; the
 * relay, configured only with the pool's (public, on-chain, stable) cold vkey, verifies it and then
 * verifies a fresh-nonce challenge signed by the {@code authVKey} — proving the dialer is genuinely
 * this pool's producer without the cold key ever going online and without the relay holding any
 * secret.
 *
 * <p>Durability: the relay embeds only the stable cold vkey; this cert (and the relay-auth key it
 * authorizes) can rotate freely — a new cert just arrives over the wire — so the relay never needs
 * a redeploy on rotation, and KES evolution never touches this at all (it is a separate,
 * non-evolving key). See {@code lode/plan/light-relay-roadmap.md} W1.2.
 *
 * <p>The cold key signs (Ed25519) the bytes {@code DOMAIN ‖ authVKey(32) ‖ word64BE(counter) ‖
 * word64BE(networkMagic) ‖ word64BE(expiresAtEpochSecond)}. The {@code DOMAIN} tag (distinct from
 * {@code OCertSignable}, which is {@code vkey ‖ counter ‖ period}) makes a relay-auth signature
 * unambiguously NOT an operational certificate and vice versa, so the cold key signing one can
 * never be replayed as the other.
 */
public record RelayAuthCert(
    byte[] authVKey,
    long counter,
    long networkMagic,
    long expiresAtEpochSecond,
    byte[] coldSignature) {

  /** A freshly minted online relay-auth secret and its cold-key-authorized certificate. */
  public record Credential(byte[] authSecret, RelayAuthCert cert) {
    public Credential {
      authSecret = authSecret.clone();
    }

    @Override
    public byte[] authSecret() {
      return authSecret.clone();
    }
  }

  /**
   * Domain tag for the cold-key signature — separates this from a KES op-cert (and anything else).
   */
  private static final byte[] DOMAIN =
      "bean-relay-auth-cert-v2".getBytes(StandardCharsets.US_ASCII);

  public RelayAuthCert {
    if (authVKey == null || authVKey.length != 32) {
      throw new IllegalArgumentException(
          "relay-auth vkey must be 32 bytes, got " + (authVKey == null ? "null" : authVKey.length));
    }
    authVKey = authVKey.clone();
    coldSignature = coldSignature.clone();
  }

  @Override
  public byte[] authVKey() {
    return authVKey.clone();
  }

  @Override
  public byte[] coldSignature() {
    return coldSignature.clone();
  }

  /**
   * Compatibility constructor for tests that deliberately build malformed signatures. Production
   * issuance must use {@link #issue(byte[], byte[], long, long, long)}.
   */
  RelayAuthCert(byte[] authVKey, long counter, byte[] coldSignature) {
    this(authVKey, counter, 0L, Long.MAX_VALUE, coldSignature);
  }

  /**
   * The bytes the cold key signs: {@code DOMAIN ‖ authVKey ‖ word64BE(counter) ‖
   * word64BE(networkMagic) ‖ word64BE(expiresAtEpochSecond)}.
   */
  public byte[] signableBytes() {
    return ByteBuffer.allocate(DOMAIN.length + authVKey.length + 3 * Long.BYTES)
        .put(DOMAIN)
        .put(authVKey)
        .putLong(counter) // big-endian by default
        .putLong(networkMagic)
        .putLong(expiresAtEpochSecond)
        .array();
  }

  /** True iff {@code coldVKey} (the pool's cold key) authorized this relay-auth key. */
  public boolean verify(byte[] coldVKey) {
    return Ed25519.verify(coldVKey, signableBytes(), coldSignature);
  }

  /**
   * Issue a cert: the (offline) cold key signs the authorization of {@code authVKey} for exactly
   * one network and until {@code expiresAtEpochSecond}.
   */
  public static RelayAuthCert issue(
      byte[] coldSecretKey,
      byte[] authVKey,
      long counter,
      long networkMagic,
      long expiresAtEpochSecond) {
    RelayAuthCert unsigned =
        new RelayAuthCert(authVKey, counter, networkMagic, expiresAtEpochSecond, new byte[0]);
    return new RelayAuthCert(
        authVKey,
        counter,
        networkMagic,
        expiresAtEpochSecond,
        Ed25519.sign(coldSecretKey, unsigned.signableBytes()));
  }

  /**
   * Mint a fresh relay-auth keypair and authorize it with the offline pool cold key.
   *
   * <p>This cryptographic operation is the reusable auth seam. File parsing, output formatting, and
   * the offline command-line ceremony remain in the Bitgong relay application.
   */
  public static Credential mint(
      byte[] coldSecretKey, long networkMagic, long counter, long expiresAtEpochSecond) {
    byte[] authSecret = new byte[Ed25519.SECRET_KEY_SIZE];
    new SecureRandom().nextBytes(authSecret);
    byte[] authVKey = Ed25519.derivePublicKey(authSecret);
    return new Credential(
        authSecret, issue(coldSecretKey, authVKey, counter, networkMagic, expiresAtEpochSecond));
  }

  /**
   * Wire form: a 5-element CBOR array {@code [authVKey, counter, networkMagic, expiresAt, sig]}.
   */
  public byte[] encode() {
    return new CborWriter()
        .writeArrayHeader(5)
        .writeBytes(authVKey)
        .writeUInt(counter)
        .writeUInt(networkMagic)
        .writeUInt(expiresAtEpochSecond)
        .writeBytes(coldSignature)
        .toByteArray();
  }

  /** Decode the wire form. */
  public static RelayAuthCert decode(byte[] cbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    long arity = r.readArrayHeader();
    if (arity == 3) {
      throw new IllegalArgumentException(
          "relay-auth cert: legacy v1 cert has no network/expiry policy; re-mint a v2 cert");
    }
    if (arity != 5) {
      throw new IllegalArgumentException(
          "relay-auth cert: expected a 5-element array, got " + arity);
    }
    byte[] authVKey = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    long counter = r.readUInt();
    long networkMagic = r.readUInt();
    long expiresAtEpochSecond = r.readUInt();
    byte[] coldSignature = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    return new RelayAuthCert(authVKey, counter, networkMagic, expiresAtEpochSecond, coldSignature);
  }
}
