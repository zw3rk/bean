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

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.HexFormat;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;

/**
 * <b>CON-9</b>: {@code parseChain}/{@code verifyChain} imposed no maximum certificate count on a
 * persisted {@code certificate-chain.json} (bounded otherwise only by the 64 MiB file cap), and
 * {@link MithrilStmVerifier} capped lottery indices only <i>per signer</i> ({@code <= m + 1})
 * without bounding their sum — a hostile chain or certificate could stall node boot in STM lottery
 * work. Chains are now capped at 20,000 certificates (the aggregator walk cap and {@code
 * CertifiedRoots.MAX_CHAIN}), and each certificate at 1,000,000 total lottery-index evaluations
 * (~500× the largest measured mainnet certificate: 1,956 indexes over 58 signers).
 */
final class Regression_con9_mithril_boot_cpu_bounds {

  private static byte[] resource(String name) throws IOException {
    try (var in =
        Regression_con9_mithril_boot_cpu_bounds.class.getResourceAsStream("/mithril/" + name)) {
      if (in == null) {
        throw new IOException("missing test resource: /mithril/" + name);
      }
      return in.readAllBytes();
    }
  }

  @Test
  void parseChainRefusesAnOversizedChain() {
    // 20,001 array elements; each is JSON null so per-element parsing cannot be blamed — the
    // count cap must fire first. Before the fix this threw "certificate is not a JSON object".
    StringBuilder array = new StringBuilder("[");
    for (int i = 0; i < 20_001; i++) {
      if (i > 0) {
        array.append(',');
      }
      array.append("null");
    }
    array.append(']');
    IllegalArgumentException e =
        assertThrows(
            IllegalArgumentException.class,
            () -> MithrilCertificateChain.parseChain(array.toString().getBytes(UTF_8)));
    assertTrue(
        e.getMessage().contains("exceeds"),
        "the count cap must fire before per-element parsing: " + e.getMessage());
  }

  @Test
  void parseChainStillAcceptsASmallChain() throws IOException {
    String genesisArray =
        "[" + new String(resource("real-preview-genesis-certificate.json"), UTF_8) + "]";
    assertEquals(1, MithrilCertificateChain.parseChain(genesisArray.getBytes(UTF_8)).size());
  }

  /**
   * A real stake-certified certificate inflated to 1,000,006 lottery indexes on one signer (with
   * {@code m} widened so every index is in range and globally unique, and {@code phi_f} set to 1.0
   * so every lottery is won). The Merkle leaves ({@code pk ‖ stake}), the aggregate signature and
   * the signed message are untouched, so without the budget the certificate VERIFIES (every check
   * passes, ~a million winning evaluations); with it the structural pass rejects it with zero
   * lottery calls. The pre-fix TRUE also proves the inflated certificate parses and reaches the
   * lottery loop — the test cannot pass vacuously.
   */
  @Test
  void stmVerifierRejectsAMillionIndexCertificateBeforeAnyLotteryWork() throws IOException {
    String raw = new String(resource("real-preview-prev-certificate.json"), UTF_8);
    StringBuilder inflated = new StringBuilder("[");
    for (int i = 0; i <= 1_000_005; i++) {
      if (i > 0) {
        inflated.append(',');
      }
      inflated.append(i);
    }
    inflated.append(']');
    String multiSig =
        new String(HexFormat.of().parseHex(extractHex(raw, "multi_signature")), UTF_8);
    String widened =
        Pattern.compile("\"indexes\":\\[[^\\]]*\\]")
            .matcher(multiSig)
            .replaceFirst("\"indexes\":" + inflated);
    String mutated =
        raw.replace("\"m\":100", "\"m\":2000000")
            .replace("\"phi_f\":0.7", "\"phi_f\":1.0")
            .replace(
                extractHex(raw, "multi_signature"),
                HexFormat.of().formatHex(widened.getBytes(UTF_8)));

    MithrilCertificate cert = MithrilCertificate.parse(mutated.getBytes(UTF_8));
    MithrilStmVerifier.LOTTERY_CALLS.set(0);
    assertFalse(
        MithrilStmVerifier.verify(cert), "a certificate past the total-index budget must fail");
    assertEquals(
        0L,
        MithrilStmVerifier.LOTTERY_CALLS.get(),
        "the index budget must be enforced before the lottery loop runs");
  }

  @Test
  void stmVerifierStillVerifiesRealCertificates() throws IOException {
    // The valid neighbours: the budget (1M) clears real preview (28 indexes) and mainnet (1,956).
    MithrilStmVerifier.LOTTERY_CALLS.set(0);
    assertTrue(
        MithrilStmVerifier.verify(
            MithrilCertificate.parse(resource("real-preview-prev-certificate.json"))));
    assertTrue(
        MithrilStmVerifier.verify(
            MithrilCertificate.parse(resource("real-mainnet-certificate.json"))));
  }

  private static String extractHex(String certJson, String field) {
    String key = "\"" + field + "\":\"";
    int start = certJson.indexOf(key);
    if (start < 0) {
      throw new IllegalArgumentException("no hex field " + field);
    }
    int end = certJson.indexOf('"', start + key.length());
    return certJson.substring(start + key.length(), end);
  }
}
