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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * A stake pool's signing material, loaded from cardano-node "TextEnvelope" files (the cardano-cli
 * {@code kes.skey} / {@code vrf.skey} / {@code vrf.vkey} / {@code opcert.cert} / {@code cold.vkey}
 * format), so cardano-bean can forge as a pool the ledger already knows. The byte-exact interop of
 * each format is what makes this work — see {@code Sum6Kes.deserialize} (the 608-byte SumKES key)
 * and the draft-03 VRF secret key (64 bytes, used as-is by {@code Vrf}).
 *
 * <p>A TextEnvelope is JSON {@code {"type":…,"description":…,"cborHex":HEX}}; the {@code cborHex}
 * is a CBOR item — a byte string for the keys, and for {@code opcert.cert} the array {@code
 * [[hot_kes_vkey, counter, kes_period, cold_signature], cold_vkey]}. (We extract {@code cborHex}
 * with a regex rather than pull in a JSON dependency — rule 10 keeps runtime deps to crypto only.)
 *
 * <p><strong>Minimal three-file contract:</strong> a stock {@code cardano-node} operator only ever
 * hands out three <em>secrets</em> — {@code kes.skey}, {@code vrf.skey}, {@code opcert.cert} (e.g.
 * agenix-managed symlinks) — because the two verification keys are not secrets at all: they are
 * recoverable from the secrets. {@link #loadFrom} therefore treats {@code vrf.vkey} and {@code
 * cold.vkey} as <em>optional</em>, deriving each when its file is absent:
 *
 * <ul>
 *   <li>{@code vrf.vkey} ← the trailing 32 bytes of {@code vrf.skey} (the draft-03 VRF secret key
 *       is {@code seed(32) ‖ publicKey(32)}; see {@code Vrf#keypairFromSeed}).
 *   <li>{@code cold.vkey} ← the trailing element of {@code opcert.cert}'s outer array (the CBOR
 *       shape above already carries it — it was previously parsed and discarded).
 * </ul>
 *
 * When a verification-key file <em>is</em> present, it is loaded and cross-checked against the
 * value derived from the corresponding secret; a mismatch is a hard {@link IOException} — a stale
 * or wrong vkey file must never silently win over (or alongside) the secret it claims to pair with.
 */
public record PoolKeys(
    Sum6Kes.SignKey kes,
    byte[] vrfSecretKey,
    byte[] vrfVerificationKey,
    OperationalCert opcert,
    byte[] coldVerificationKey) {

  private static final Pattern CBOR_HEX = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"");

  /**
   * Load the keys from a directory of cardano-cli pool key files.
   *
   * <p>Requires {@code kes.skey}, {@code vrf.skey}, and {@code opcert.cert} (the three secrets —
   * missing any of these fails with a clear {@link IOException}). {@code vrf.vkey} and {@code
   * cold.vkey} are optional: when absent, the verification key is derived from the paired secret;
   * when present, it is cross-checked against the derived value and a mismatch is a hard error. See
   * the class Javadoc for the derivation.
   */
  public static PoolKeys loadFrom(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.deserialize(byteString(dir.resolve("kes.skey")));
    byte[] vrfSecretKey = byteString(dir.resolve("vrf.skey"));
    byte[] vrfVerificationKey =
        loadOrDerive(
            dir.resolve("vrf.vkey"),
            deriveVrfVerificationKey(vrfSecretKey),
            "vrf.vkey",
            "vrf.skey");

    OpcertFile opcertFile = readOpcert(dir.resolve("opcert.cert"));
    OperationalCert opcert = opcertFile.opcert();

    byte[] coldVerificationKey =
        loadOrDerive(
            dir.resolve("cold.vkey"), opcertFile.coldVerificationKey(), "cold.vkey", "opcert.cert");

    return new PoolKeys(kes, vrfSecretKey, vrfVerificationKey, opcert, coldVerificationKey);
  }

  /**
   * Load the keys a producer will KES-sign with, and refuse a set that cannot produce a valid block
   * (C-KESOC). On top of {@link #loadFrom} it checks the two bindings a header depends on:
   *
   * <ol>
   *   <li>{@code kes.skey}'s verification key equals the op-cert's hot KES key. The forge signs
   *       with {@code kes.skey} but the header carries {@code opcert.hotKesVKey()}, so a mismatch
   *       makes every forged block fail {@code InvalidKesSignatureOCERT}. A Sum-KES verification
   *       key is the root hash of the key tree, so it is the same at every period: an evolved key
   *       still matches.
   *   <li>The op-cert's cold signature verifies under the pool's cold key over {@code hotKesVKey ‖
   *       counter ‖ kesPeriod} — the check every peer runs on every header ({@code
   *       HeaderValidator}).
   * </ol>
   *
   * <p>A failure is a hard {@link IOException}, the same class as a mismatched {@code vrf.vkey}, so
   * the producer disables that pool loudly instead of forging blocks nobody accepts. Consumers that
   * never KES-sign (the leadership-schedule emitter, the Mithril and Leios tools) keep using the
   * permissive {@link #loadFrom}.
   */
  public static PoolKeys loadForForging(Path dir) throws IOException {
    PoolKeys keys = loadFrom(dir);
    keys.requireForgeBinding(dir);
    return keys;
  }

  private void requireForgeBinding(Path dir) throws IOException {
    byte[] kesVerificationKey = Sum6Kes.verificationKey(kes);
    if (!Arrays.equals(kesVerificationKey, opcert.hotKesVKey())) {
      throw new IOException(
          "kes.skey does not match opcert.cert in "
              + dir
              + ": the op-cert authorizes hot KES key "
              + HexFormat.of().formatHex(opcert.hotKesVKey())
              + " but kes.skey is "
              + HexFormat.of().formatHex(kesVerificationKey)
              + " — every block forged with this pair would fail InvalidKesSignatureOCERT."
              + " Re-issue the op-cert for this kes.skey (or restore the matching kes.skey).");
    }
    // Verified with the BouncyCastle backend directly, not Ed25519.verify: the public verify
    // latches
    // the process-wide consensus backend on first use (CRY-1), and a key load must not decide which
    // verifier the node's header validation will use. For a signature the operator's own cold key
    // made, the backends agree; they differ only on adversarial small-order signatures.
    if (!opcertSignatureVerifies(opcert, coldVerificationKey)) {
      throw new IOException(
          "opcert.cert in "
              + dir
              + ": the cold signature does not verify under the pool's cold key (counter "
              + opcert.counter()
              + ", KES period "
              + opcert.kesPeriod()
              + ") — the network would reject every header carrying it. Re-issue the op-cert"
              + " with this pool's cold key.");
    }
  }

  /**
   * True iff {@code coldVerificationKey} signed {@code opcert}. Uses the BouncyCastle backend
   * directly rather than {@code Ed25519.verify}; see {@link #loadForForging}. Package-private so
   * the regression can run it over real cardano-cli op-certs.
   */
  static boolean opcertSignatureVerifies(OperationalCert opcert, byte[] coldVerificationKey) {
    return coldVerificationKey.length == Ed25519.PUBLIC_KEY_SIZE
        && opcert.coldSignature().length == Ed25519.SIGNATURE_SIZE
        && Ed25519.BOUNCY_CASTLE.verify(
            coldVerificationKey, opcert.signableBytes(), opcert.coldSignature());
  }

  /**
   * Load {@code file} if present and cross-check it against {@code derived} (already recovered from
   * the paired secret). When {@code file} is absent, {@code derived} is returned directly — the
   * minimal three-secret-file contract. When present, a mismatch is a hard error: a stale or wrong
   * verification-key file must never silently win.
   */
  private static byte[] loadOrDerive(
      Path file, byte[] derived, String fileLabel, String sourceLabel) throws IOException {
    if (!Files.exists(file)) {
      return derived;
    }
    byte[] loaded = byteString(file);
    if (!Arrays.equals(loaded, derived)) {
      throw new IOException(
          fileLabel
              + " does not match the key derived from "
              + sourceLabel
              + " ("
              + file
              + ") — refusing to load mismatched pool keys");
    }
    return loaded;
  }

  /**
   * Derive the VRF verification key from a draft-03 VRF secret key. {@code
   * crypto_vrf_ietfdraft03_keypair_from_seed} (cardano-base's {@code Cardano.Crypto.VRF.Praos},
   * bound in-repo by {@code Vrf}) lays the secret key out as {@code seed(32) ‖ publicKey(32)} — the
   * same convention libsodium uses for Ed25519 — so the trailing 32 bytes ARE the verification key;
   * no native call is needed to recover it.
   */
  private static byte[] deriveVrfVerificationKey(byte[] vrfSecretKey) throws IOException {
    if (vrfSecretKey.length != 64) {
      throw new IOException(
          "vrf.skey must be 64 bytes (seed(32) ‖ publicKey(32)), got " + vrfSecretKey.length);
    }
    return Arrays.copyOfRange(vrfSecretKey, 32, 64);
  }

  /** An {@code opcert.cert} file: the certificate and the cold verification key it carries. */
  record OpcertFile(OperationalCert opcert, byte[] coldVerificationKey) {}

  /**
   * Read an {@code opcert.cert} TextEnvelope: {@code [[hot_kes_vkey, counter, kes_period,
   * cold_signature], cold_vkey]}.
   */
  static OpcertFile readOpcert(Path file) throws IOException {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor(file)));
    r.readArrayHeader();
    r.readArrayHeader();
    byte[] hotKesVkey = CborSegments.bytes(r.readByteString());
    long counter = r.readUInt();
    long kesPeriod = r.readUInt();
    byte[] coldSignature = CborSegments.bytes(r.readByteString());
    OperationalCert opcert = new OperationalCert(hotKesVkey, counter, kesPeriod, coldSignature);
    return new OpcertFile(opcert, CborSegments.bytes(r.readByteString()));
  }

  /** The CBOR bytes of a TextEnvelope's {@code cborHex}. */
  private static byte[] cbor(Path file) throws IOException {
    Matcher m = CBOR_HEX.matcher(Files.readString(file));
    if (!m.find()) {
      throw new IOException("no cborHex in TextEnvelope " + file);
    }
    return HexFormat.of().parseHex(m.group(1));
  }

  /** The contents of an envelope whose {@code cborHex} is a single CBOR byte string. */
  private static byte[] byteString(Path file) throws IOException {
    return CborSegments.bytes(new CborReader(MemorySegment.ofArray(cbor(file))).readByteString());
  }
}
