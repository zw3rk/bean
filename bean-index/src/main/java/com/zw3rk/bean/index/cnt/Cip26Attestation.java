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
package com.zw3rk.bean.index.cnt;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import java.util.List;
import java.util.Objects;

/**
 * The <b>CIP-26 attestation digest</b> and its Ed25519 signature verification — the correctness
 * crux of the off-chain Cardano Token Registry ({@code cardano-foundation/cardano-token-registry}).
 * Each attestable property ({@code name}/{@code ticker}/{@code decimals}/{@code url}/{@code
 * logo}/{@code description}) carries a {@code value}, a {@code sequenceNumber}, and a list of
 * {@code {signature, publicKey}} attestations. A property is trustworthy only if its signatures
 * verify over the exact digest the registry tool signs.
 *
 * <h2>Canonicalization — ported byte-for-byte from the reference tool</h2>
 *
 * The digest is defined by {@code token-metadata-creator} (the tool that produces every entry in
 * the registry), module {@code Cardano.Metadata.Types} ({@code attestationDigest}/{@code
 * hashesForAttestation}). It is the Blake2b-256 of the concatenation of four Blake2b-256
 * sub-hashes, each over the <em>canonical CBOR</em> of one input:
 *
 * <pre>
 *   digest = blake2b256(
 *       blake2b256( CBOR.encodeString(subject) )        // subject: base16 policyId‖assetName
 *     ‖ blake2b256( CBOR.encodeString(propertyName) )   // "name" / "ticker" / …
 *     ‖ blake2b256( wellKnownValueCbor(value) )         // property-typed CBOR of the value
 *     ‖ blake2b256( CBOR.encodeWord(sequenceNumber) ) ) // unsigned CBOR of the sequence number
 * </pre>
 *
 * where {@code wellKnownValueCbor} is the property's own CBOR form:
 *
 * <ul>
 *   <li><b>name / ticker / url / description</b> — {@code CBOR.encodeString(value)} (a CBOR text
 *       string); see {@link #textValue};
 *   <li><b>decimals</b> — {@code CBOR.encodeInt(value)} (a canonical CBOR integer); see {@link
 *       #intValue};
 *   <li><b>logo</b> — {@code CBOR.encodeBytes(value)} over the <em>raw</em> (base64-decoded) bytes,
 *       not the base64 text; see {@link #bytesValue}.
 * </ul>
 *
 * The Ed25519 signature is over the 32-byte digest directly (Ed25519 hashes internally). We reuse
 * {@link CborWriter} (canonical shortest-form CBOR, RFC&nbsp;8949 §4.2.1 — byte-identical to the
 * reference {@code cborg} encoder for these inputs), {@link Blake2b} (rule&nbsp;10 BouncyCastle
 * digest), and {@link Ed25519#verify} (rule&nbsp;10 BouncyCastle rfc8032). We never hand-roll a
 * primitive.
 *
 * <p><b>Deferred byte-exact cross-check.</b> The formula and every CBOR sub-encoding are
 * transcribed from the reference source and locked by hand-verifiable CBOR pre-image goldens +
 * synthetic sign→verify round-trips (see {@code Cip26AttestationTest}). A final byte-exact
 * confirmation against a <em>live signed registry entry</em> is deferred — it needs either a
 * network fetch or a build of the Haskell {@code token-metadata-creator}, neither available offline
 * here. The one residual ambiguity is the {@code url} value: the tool signs {@code
 * CBOR.encodeString(show uri)}, and a parsed-then-shown URI can differ from the raw JSON string by
 * trailing-slash / percent-encoding normalization; we encode the raw JSON string, which matches for
 * canonical URLs.
 *
 * @see <a href="https://cips.cardano.org/cip/CIP-26">CIP-26</a>
 * @see <a
 *     href="https://github.com/cardano-foundation/offchain-metadata-tools">offchain-metadata-tools</a>
 */
public final class Cip26Attestation {

  private Cip26Attestation() {}

  /**
   * One attestation: an Ed25519 {@code publicKey} (32B) and its {@code signature} (64B). Both
   * arrays are defensively copied in; the accessors return the internal reference (do not mutate
   * it).
   */
  public record Attestor(byte[] publicKey, byte[] signature) {
    public Attestor {
      publicKey = publicKey == null ? null : publicKey.clone();
      signature = signature == null ? null : signature.clone();
    }
  }

  // ---- value CBOR encoders (one per well-known property type) ----------------------------------

  /** {@code CBOR.encodeString(value)} — for name / ticker / url / description. */
  public static byte[] textValue(String value) {
    return new CborWriter().writeText(Objects.requireNonNull(value, "value")).toByteArray();
  }

  /** {@code CBOR.encodeInt(value)} — for decimals (canonical major-0/1 integer). */
  public static byte[] intValue(long value) {
    return new CborWriter().writeInt(value).toByteArray();
  }

  /** {@code CBOR.encodeBytes(value)} over the raw (base64-decoded) bytes — for logo. */
  public static byte[] bytesValue(byte[] rawValue) {
    return new CborWriter().writeBytes(Objects.requireNonNull(rawValue, "rawValue")).toByteArray();
  }

  // ---- digest + verify -------------------------------------------------------------------------

  /**
   * The 32-byte CIP-26 attestation digest for a property, given the property's already-CBOR-encoded
   * {@code valueCbor} (from one of {@link #textValue}/{@link #intValue}/{@link #bytesValue}).
   */
  public static byte[] digest(
      String subject, String propertyName, byte[] valueCbor, long sequenceNumber) {
    Objects.requireNonNull(subject, "subject");
    Objects.requireNonNull(propertyName, "propertyName");
    Objects.requireNonNull(valueCbor, "valueCbor");
    if (sequenceNumber < 0) {
      throw new IllegalArgumentException("sequenceNumber must be >= 0");
    }
    byte[] hSubject = Blake2b.hash256(new CborWriter().writeText(subject).toByteArray());
    byte[] hProperty = Blake2b.hash256(new CborWriter().writeText(propertyName).toByteArray());
    byte[] hValue = Blake2b.hash256(valueCbor);
    byte[] hSeq = Blake2b.hash256(new CborWriter().writeUInt(sequenceNumber).toByteArray());
    return Blake2b.hash256(concat(hSubject, hProperty, hValue, hSeq));
  }

  /**
   * Whether a property's attestations authenticate its value: there is at least one attestation and
   * <b>every</b> attestation's Ed25519 signature verifies over {@code digest}. A single bad or
   * malformed signature in the list rejects the property (tamper-evident). Verification is
   * cryptographic integrity only — CIP-26 leaves binding the attesting key to the on-chain policy
   * to a deeper authenticity pass; the subject is trusted as the on-chain policy
   * (self-authenticating).
   */
  public static boolean verify(byte[] digest, List<Attestor> attestors) {
    Objects.requireNonNull(digest, "digest");
    Objects.requireNonNull(attestors, "attestors");
    if (attestors.isEmpty()) {
      return false;
    }
    for (Attestor a : attestors) {
      if (!Ed25519.verify(a.publicKey(), digest, a.signature())) {
        return false;
      }
    }
    return true;
  }

  private static byte[] concat(byte[]... parts) {
    int total = 0;
    for (byte[] p : parts) {
      total += p.length;
    }
    byte[] out = new byte[total];
    int off = 0;
    for (byte[] p : parts) {
      System.arraycopy(p, 0, out, off, p.length);
      off += p.length;
    }
    return out;
  }
}
