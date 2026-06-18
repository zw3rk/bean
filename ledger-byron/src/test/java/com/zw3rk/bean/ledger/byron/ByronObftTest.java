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
package com.zw3rk.bean.ledger.byron;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import org.junit.jupiter.api.Test;

/**
 * Byron OBFT block-signature verification (genesis-sync M8.5) on real preprod Byron blocks: the
 * delegate's Ed25519 signature over the reconstructed to-sign verifies (heavyweight delegation),
 * and a wrong protocol magic — which changes the {@code SignBlock} sign-tag — is rejected. The
 * genesis EBB carries no block signature and verifies trivially. preprod's protocol magic is 1.
 */
final class ByronObftTest {

  private static final long PREPROD_MAGIC = 1;

  private static byte[] block(int i) throws IOException {
    try (InputStream in =
        ByronObftTest.class.getResourceAsStream("/byron/preprod-byron-block-" + i + ".cbor")) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: block " + i);
      }
      return in.readAllBytes();
    }
  }

  @Test
  void verifiesRealMainBlockDelegateSignatures() throws IOException {
    for (int i = 1; i <= 4; i++) {
      assertTrue(
          ByronObft.verifyBlockSignature(block(i), PREPROD_MAGIC),
          "main block " + i + " delegate signature must verify");
    }
  }

  @Test
  void treatsTheEbbAsUnsigned() throws IOException {
    assertTrue(
        ByronObft.verifyBlockSignature(block(0), PREPROD_MAGIC),
        "the genesis EBB has no block signature (deterministic boundary block)");
  }

  @Test
  void rejectsAWrongProtocolMagic() throws IOException {
    // The protocol magic is part of the SignBlock tag, so a wrong magic yields a different signed
    // message and the (otherwise valid) signature no longer verifies.
    assertFalse(
        ByronObft.verifyBlockSignature(block(1), 2),
        "a wrong protocol magic must fail signature verification");
  }
}
