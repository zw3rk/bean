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
package com.zw3rk.bean.diagnostics.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/**
 * CON8-1: Mithril JSON integers are exact. The parser keeps integral numbers as {@link Long} and
 * fractional ones as {@link Double}; the verifiers used to truncate any {@link Number} via {@code
 * longValue()}/{@code doubleValue()}, so a fractional epoch, parameter or lottery index silently
 * verified as its truncation and a byte value of {@code 256} as byte {@code 0}. Integral fields now
 * require {@link Long} and byte arrays require {@code 0..255}.
 */
final class Regression_con8_1_mithril_json_integer_and_byte_bounds {

  private static byte[] resource(String name) throws IOException {
    try (var in =
        Regression_con8_1_mithril_json_integer_and_byte_bounds.class.getResourceAsStream(
            "/mithril/" + name)) {
      if (in == null) {
        throw new IOException("missing test resource: /mithril/" + name);
      }
      return in.readAllBytes();
    }
  }

  private static String certJson() throws IOException {
    return new String(resource("real-preview-certificate.json"), StandardCharsets.UTF_8);
  }

  /** (+) The real certificate still parses and verifies end to end. */
  @Test
  void realCertificateStillVerifies() throws IOException {
    MithrilCertificate cert = MithrilCertificate.parse(resource("real-preview-certificate.json"));
    assertEquals(1329, cert.epoch());
    assertTrue(
        MithrilStmVerifier.verify(cert), "the real certificate must keep verifying end to end");
  }

  /** (−) A fractional top-level epoch is refused. Pre-fix it truncated to 1329 and parsed. */
  @Test
  void fractionalEpochIsRefused() throws IOException {
    String tampered = certJson().replaceFirst("\"epoch\":1329", "\"epoch\":1329.5");
    assertThrows(
        IllegalArgumentException.class,
        () -> MithrilCertificate.parse(tampered.getBytes(StandardCharsets.UTF_8)));
  }

  /** (−) A fractional {@code k} is refused. Pre-fix it truncated to 5 and parsed. */
  @Test
  void fractionalKIsRefused() throws IOException {
    String tampered = certJson().replace("\"k\":5,", "\"k\":5.5,");
    assertThrows(
        IllegalArgumentException.class,
        () -> MithrilCertificate.parse(tampered.getBytes(StandardCharsets.UTF_8)));
  }

  /** (−) A fractional {@code m} is refused. Pre-fix it truncated to 100 and parsed. */
  @Test
  void fractionalMIsRefused() throws IOException {
    String tampered = certJson().replace("\"m\":100", "\"m\":100.5");
    assertThrows(
        IllegalArgumentException.class,
        () -> MithrilCertificate.parse(tampered.getBytes(StandardCharsets.UTF_8)));
  }

  /** (−) A fractional beacon epoch is refused. Pre-fix it truncated and the beacon parsed. */
  @Test
  void fractionalBeaconEpochIsRefused() throws IOException {
    String tampered =
        certJson()
            .replace(
                "\"CardanoDatabase\":{\"epoch\":1329", "\"CardanoDatabase\":{\"epoch\":1329.5");
    assertThrows(
        IllegalArgumentException.class,
        () -> MithrilCertificate.parse(tampered.getBytes(StandardCharsets.UTF_8)));
  }

  /**
   * Splice a mutated hex-of-JSON blob (the aggregate key or the multi-signature, both opaque to
   * {@link MithrilCertificate#parse}) back into the certificate.
   */
  private static String withMutatedHexField(String cert, String field, String from, String to) {
    String key = "\"" + field + "\":\"";
    int start = cert.indexOf(key);
    if (start < 0) {
      throw new IllegalStateException("certificate has no " + field);
    }
    start += key.length();
    String hex = cert.substring(start, cert.indexOf('"', start));
    String decoded = new String(HexFormat.of().parseHex(hex), StandardCharsets.UTF_8);
    if (!decoded.contains(from)) {
      throw new IllegalStateException("fixture changed, cannot find " + from);
    }
    String mutatedHex =
        HexFormat.of().formatHex(decoded.replace(from, to).getBytes(StandardCharsets.UTF_8));
    return cert.replace(hex, mutatedHex);
  }

  /**
   * (−) A fractional {@code nr_leaves} is refused. Pre-fix it truncated to 16 and the certificate
   * verified.
   */
  @Test
  void fractionalNrLeavesIsRefused() throws IOException {
    String tampered =
        withMutatedHexField(
            certJson(), "aggregate_verification_key", "\"nr_leaves\":16", "\"nr_leaves\":16.5");
    MithrilCertificate cert = MithrilCertificate.parse(tampered.getBytes(StandardCharsets.UTF_8));
    // verify() is fail-closed by contract (any malformed input ⇒ false, never throws).
    assertTrue(
        !MithrilStmVerifier.verify(cert),
        "a fractional nr_leaves must not verify — pre-fix it truncated to 16 and verified");
  }

  /**
   * (−) A fractional {@code total_stake} is refused. Pre-fix it truncated to the same stake and the
   * certificate verified.
   */
  @Test
  void fractionalTotalStakeIsRefused() throws IOException {
    String tampered =
        withMutatedHexField(
            certJson(),
            "aggregate_verification_key",
            "\"total_stake\":1685634488843776",
            "\"total_stake\":1685634488843776.5");
    MithrilCertificate cert = MithrilCertificate.parse(tampered.getBytes(StandardCharsets.UTF_8));
    assertTrue(
        !MithrilStmVerifier.verify(cert),
        "a fractional total_stake must not verify — pre-fix it truncated and verified");
  }

  /**
   * (−) A fractional batch index is refused. Pre-fix it truncated to 11 and the certificate
   * verified.
   */
  @Test
  void fractionalBatchIndexIsRefused() throws IOException {
    String tampered =
        withMutatedHexField(
            certJson(), "multi_signature", "\"indices\":[11]", "\"indices\":[11.5]");
    MithrilCertificate cert = MithrilCertificate.parse(tampered.getBytes(StandardCharsets.UTF_8));
    assertTrue(
        !MithrilStmVerifier.verify(cert),
        "a fractional batch index must not verify — pre-fix it truncated to 11 and verified");
  }

  /**
   * A root byte of 256 is explicitly rejected by the codec bound (pre-fix it wrapped to byte 0 and
   * was then rejected downstream by the Merkle mismatch, so this guards the bound rather than
   * discriminating the truncation: both reject, but only the fix rejects for the right reason).
   */
  @Test
  void outOfRangeAvkRootByteIsRejected() throws IOException {
    String tampered =
        withMutatedHexField(
            certJson(), "aggregate_verification_key", "\"root\":[135,", "\"root\":[256,");
    MithrilCertificate cert = MithrilCertificate.parse(tampered.getBytes(StandardCharsets.UTF_8));
    assertTrue(!MithrilStmVerifier.verify(cert), "a 256 root byte must not verify");
  }
}
