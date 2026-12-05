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
package com.zw3rk.bean.node.wallet;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Read cardano-cli {@code TextEnvelope} key files: JSON {@code {"type":…, "description":…,
 * "cborHex": HEX}} whose {@code cborHex} is a single CBOR byte string carrying the raw key bytes.
 * The same regex discipline as {@code PoolKeys} — no JSON dependency (node-app keeps runtime deps
 * to crypto only). The expected {@code type} prefix is checked so a KES key can never be mistaken
 * for a VRF key by filename confusion.
 */
final class TextEnvelopes {

  private TextEnvelopes() {}

  private static final Pattern CBOR_HEX = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"");
  private static final Pattern TYPE = Pattern.compile("\"type\"\\s*:\\s*\"([^\"]+)\"");

  /**
   * The raw key bytes of a TextEnvelope file whose {@code type} starts with {@code expectedType},
   * of exactly {@code expected} bytes.
   */
  static byte[] keyBytes(Path file, String what, int expected) throws IOException {
    String json;
    try {
      json = Files.readString(file);
    } catch (IOException unreadable) {
      throw new IOException("cannot read " + what + " file " + file + ": " + unreadable);
    }
    Matcher type = TYPE.matcher(json);
    if (!type.find()) {
      throw new IOException("no type in TextEnvelope " + file);
    }
    String actualType = type.group(1);
    if (!actualType.startsWith(expectedTypePrefix(what))) {
      throw new IOException(
          what + " file " + file + " has type \"" + actualType + "\", not the expected key type");
    }
    Matcher cborHex = CBOR_HEX.matcher(json);
    if (!cborHex.find()) {
      throw new IOException("no cborHex in TextEnvelope " + file);
    }
    byte[] cbor = HexFormat.of().parseHex(cborHex.group(1));
    byte[] raw;
    try {
      raw = CborSegments.bytes(new CborReader(MemorySegment.ofArray(cbor)).readByteString());
    } catch (RuntimeException malformed) {
      throw new IOException(
          what + " file " + file + " cborHex is not a byte string: " + malformed.getMessage());
    }
    if (raw.length != expected) {
      throw new IOException(
          what + " file " + file + " carries " + raw.length + " bytes, not " + expected);
    }
    return raw;
  }

  private static String expectedTypePrefix(String what) {
    return switch (what) {
      case "cold-verification-key" -> "StakePoolVerificationKey";
      case "vrf-verification-key" -> "VrfVerificationKey";
      case "stake-verification-key" -> "StakeVerificationKey";
      case "payment-signing-key" -> "PaymentSigningKey";
      case "cold-signing-key" -> "StakePoolSigningKey";
      case "stake-signing-key" -> "StakeSigningKey";
      default -> throw new IllegalArgumentException("unknown key kind: " + what);
    };
  }

  /**
   * The CBOR bytes of a TextEnvelope holding a certificate (type {@code Certificate} — what both
   * {@code cardano-cli} and this wallet write for one).
   */
  static byte[] certBytes(Path file) throws IOException {
    String json;
    try {
      json = Files.readString(file);
    } catch (IOException unreadable) {
      throw new IOException("cannot read certificate file " + file + ": " + unreadable);
    }
    Matcher type = TYPE.matcher(json);
    if (!type.find() || !type.group(1).contains("Certificate")) {
      throw new IOException("certificate file " + file + " is not a Certificate TextEnvelope");
    }
    Matcher cborHex = CBOR_HEX.matcher(json);
    if (!cborHex.find()) {
      throw new IOException("no cborHex in TextEnvelope " + file);
    }
    return HexFormat.of().parseHex(cborHex.group(1));
  }
}
