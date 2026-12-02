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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.AbstractList;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Standard certificates must pass hash validation before chain traversal or STM work. */
final class MithrilCertificateChainHashRegressionTest {

  @Test
  void rejectsMutatedMetadata() throws IOException {
    Map<String, Object> json = certificateJson();
    @SuppressWarnings("unchecked")
    Map<String, Object> metadata = (Map<String, Object>) json.get("metadata");
    metadata.put("network", metadata.get("network") + "-tampered");
    assertRejectedBeforeTraversal(MithrilCertificate.fromJson(json));
  }

  @Test
  void rejectsMutatedRecordedHash() throws IOException {
    Map<String, Object> json = certificateJson();
    json.put("hash", "00".repeat(32));
    assertRejectedBeforeTraversal(MithrilCertificate.fromJson(json));
  }

  @Test
  void rejectsMutatedPreviousHash() throws IOException {
    Map<String, Object> json = certificateJson();
    json.put("previous_hash", "00".repeat(32));
    assertRejectedBeforeTraversal(MithrilCertificate.fromJson(json));
  }

  @Test
  void unchangedCertificatePassesPreflightAndReachesPredecessor() throws IOException {
    MithrilCertificate certificate = MithrilCertificate.fromJson(certificateJson());
    assertTrue(certificate.matchesComputedHash());
    assertThrows(
        PredecessorReached.class,
        () -> MithrilCertificateChain.verifyChain(new PreflightChain(certificate), new byte[32]));
  }

  private static void assertRejectedBeforeTraversal(MithrilCertificate certificate) {
    assertFalse(certificate.matchesComputedHash());
    assertTrue(certificate.signedMessage().equals(certificate.protocolMessage().computeHash()));
    // A broken/incomplete ordinary chain could be rejected for an unrelated reason even before
    // this fix. The guarded predecessor makes failure to enforce the certificate hash observable.
    assertFalse(
        MithrilCertificateChain.verifyChain(new PreflightChain(certificate), new byte[32]));
    assertFalse(MithrilCertificateChain.verifyStandard(certificate));
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> certificateJson() throws IOException {
    try (var in =
        MithrilCertificateChainHashRegressionTest.class.getResourceAsStream(
            "/mithril/real-preview-certificate.json")) {
      if (in == null) {
        throw new IOException("missing real-preview-certificate.json");
      }
      return (Map<String, Object>)
          DiagnosticsJson.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
    }
  }

  private static final class PreflightChain extends AbstractList<MithrilCertificate> {
    private final MithrilCertificate certificate;

    private PreflightChain(MithrilCertificate certificate) {
      this.certificate = certificate;
    }

    @Override
    public MithrilCertificate get(int index) {
      if (index == 0) {
        return certificate;
      }
      throw new PredecessorReached();
    }

    @Override
    public int size() {
      return 2;
    }
  }

  private static final class PredecessorReached extends RuntimeException {}
}
