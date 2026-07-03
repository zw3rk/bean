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

import com.zw3rk.bean.crypto.Ed25519;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;

/**
 * Test-only builder for validly-signed CIP-26 registry mapping JSON — synthetic ground truth for
 * the registry source tests. Each property is signed with the given Ed25519 seed over the exact
 * digest {@link Cip26Attestation} verifies, so a valid mapping round-trips through the source and
 * any tamper (done by the test) is rejected. No oracle, no network.
 */
public final class Cip26SignedMappings {

  private static final HexFormat HEX = HexFormat.of();

  private Cip26SignedMappings() {}

  /** A signed property: its name, the JSON literal of its value, and the CBOR the digest hashes. */
  public record Prop(String name, String valueJson, byte[] valueCbor, long seq) {}

  public static byte[] seed(int fill) {
    byte[] s = new byte[Ed25519.SECRET_KEY_SIZE];
    java.util.Arrays.fill(s, (byte) fill);
    return s;
  }

  public static Prop text(String name, String value, long seq) {
    return new Prop(name, quote(value), Cip26Attestation.textValue(value), seq);
  }

  public static Prop decimals(int value, long seq) {
    return new Prop("decimals", Integer.toString(value), Cip26Attestation.intValue(value), seq);
  }

  public static Prop logo(byte[] rawPng, long seq) {
    String base64 = Base64.getEncoder().encodeToString(rawPng);
    return new Prop("logo", quote(base64), Cip26Attestation.bytesValue(rawPng), seq);
  }

  /** Build a full mapping JSON for {@code subject} with each property signed by {@code sk}. */
  public static String mapping(String subject, byte[] sk, Prop... props) {
    byte[] pk = Ed25519.derivePublicKey(sk);
    StringBuilder sb = new StringBuilder();
    sb.append("{\"subject\":").append(quote(subject));
    for (Prop p : props) {
      byte[] digest = Cip26Attestation.digest(subject, p.name(), p.valueCbor(), p.seq());
      byte[] sig = Ed25519.sign(sk, digest);
      sb.append(',')
          .append(quote(p.name()))
          .append(":{\"value\":")
          .append(p.valueJson())
          .append(",\"sequenceNumber\":")
          .append(p.seq())
          .append(",\"signatures\":[{\"signature\":")
          .append(quote(HEX.formatHex(sig)))
          .append(",\"publicKey\":")
          .append(quote(HEX.formatHex(pk)))
          .append("}]}");
    }
    return sb.append('}').toString();
  }

  /** The distinct subjects, for convenience. */
  public static List<String> subjects(String... s) {
    return new ArrayList<>(List.of(s));
  }

  private static String quote(String s) {
    return '"' + s.replace("\\", "\\\\").replace("\"", "\\\"") + '"';
  }
}
