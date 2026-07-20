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
package com.zw3rk.bean.wallet.reg;

import com.zw3rk.bean.cbor.CborReader;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Reads a cardano-cli <b>text-envelope</b> file — the JSON wrapper cardano-cli writes for keys and
 * certificates:
 *
 * <pre>{@code
 * { "type": "...", "description": "...", "cborHex": "5820abc..." }
 * }</pre>
 *
 * <p>The {@code cborHex} field holds the item's CBOR. For a signing key it is a CBOR byte string
 * ({@code 5820 ‖ 32-byte ed25519 seed}); for a certificate it is the certificate CBOR itself.
 *
 * <p>Deliberately dependency-free: bean-wallet has no JSON library on the classpath, and the file
 * shape is fixed, so a single field extraction is more robust than pulling in a parser.
 */
public final class TextEnvelope {

  private static final HexFormat HEX = HexFormat.of();

  /** Matches {@code "cborHex" : "<hex>"} allowing arbitrary whitespace around the colon. */
  private static final Pattern CBOR_HEX = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"");

  private TextEnvelope() {}

  /** The raw CBOR bytes from a text-envelope file's {@code cborHex} field. */
  public static byte[] cborBytes(Path file) throws IOException {
    String json = Files.readString(file);
    Matcher m = CBOR_HEX.matcher(json);
    if (!m.find()) {
      throw new IOException("no cborHex field in text-envelope: " + file);
    }
    return HEX.parseHex(m.group(1));
  }

  /**
   * The 32-byte ed25519 secret key (seed) from a cardano-cli signing-key file. The {@code cborHex}
   * is a CBOR byte string wrapping the 32-byte seed; we decode the byte string and require exactly
   * 32 bytes so a malformed / extended-key file fails loudly rather than signing with garbage.
   */
  public static byte[] ed25519SecretKey(Path skeyFile) throws IOException {
    return raw32(skeyFile, "secret key");
  }

  /**
   * The 32-byte ed25519 public key from a cardano-cli verification-key file (e.g. a {@code
   * stake.vkey}). Same text-envelope / CBOR-byte-string shape as {@link #ed25519SecretKey} —
   * cardano-cli wraps signing and verification keys identically, only the JSON {@code type} field
   * differs (unchecked here, matching {@link #ed25519SecretKey}'s existing behaviour). Used by the
   * {@code rewards} CLI verb's {@code --stake-vkey}: hash the returned key with {@code
   * Blake2b.hash224} to get the stake credential.
   */
  public static byte[] ed25519VerificationKey(Path vkeyFile) throws IOException {
    return raw32(vkeyFile, "verification key");
  }

  /** Shared body for {@link #ed25519SecretKey} / {@link #ed25519VerificationKey}. */
  private static byte[] raw32(Path file, String what) throws IOException {
    byte[] cbor = cborBytes(file);
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    byte[] key = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    if (key.length != 32) {
      throw new IOException(
          "expected a 32-byte ed25519 " + what + " in " + file + ", got " + key.length);
    }
    return key;
  }
}
