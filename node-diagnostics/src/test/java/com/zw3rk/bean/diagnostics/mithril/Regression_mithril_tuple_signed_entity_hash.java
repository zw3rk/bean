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

import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/**
 * rel-mithril 2026-11-22, found by the historical backtest: every CardanoTransactions certificate
 * failed {@link MithrilCertificate#matchesComputedHash()} on mainnet (43 of 43). Upstream
 * serialises the tuple variants {@code CardanoTransactions(epoch, block_number)} and {@code
 * CardanoBlocksTransactions(epoch, block_number, offset)} as JSON arrays ({@code
 * {"CardanoTransactions":[327,5440589]}}); bean's {@code feedHash} read them as objects with named
 * fields, threw, and left the computed hash null. No boot path is affected (boot chains hold only
 * MithrilStakeDistribution certificates plus the CardanoDatabase tip, and {@link
 * MithrilCertificateChain#verifyChain} does not recompute standard certificates' hashes), but
 * {@link MithrilCertificateChain#verifyStandard} refused every such certificate. Real preprod
 * certificates captured 2026-11-22.
 */
final class Regression_mithril_tuple_signed_entity_hash {

  @Test
  void aCardanoTransactionsCertificateHashReproduces() throws IOException {
    MithrilCertificate cert = MithrilCertificate.parse(resource("real-preprod-cert-ctx.json"));
    assertTrue(cert.matchesComputedHash(), "the recorded hash reproduces from the fields");
  }

  @Test
  void aCardanoBlocksTransactionsCertificateHashReproduces() throws IOException {
    MithrilCertificate cert = MithrilCertificate.parse(resource("real-preprod-cert-cbtx.json"));
    assertTrue(cert.matchesComputedHash(), "the recorded hash reproduces from the fields");
  }

  private static byte[] resource(String name) throws IOException {
    try (InputStream in =
        Regression_mithril_tuple_signed_entity_hash.class.getResourceAsStream("/mithril/" + name)) {
      if (in == null) {
        throw new IOException("missing test resource /mithril/" + name);
      }
      return in.readAllBytes();
    }
  }
}
