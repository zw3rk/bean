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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.mithril.MithrilCertificate;
import com.zw3rk.bean.diagnostics.mithril.MithrilCertificateChain;
import com.zw3rk.bean.node.mithril.AncillaryManifest;
import com.zw3rk.bean.node.mithril.MithrilVerificationException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * <b>F4</b>, the count before the flip (owner ruling 2026-10-14, "count first, then flip"; {@code
 * bean-agent-work/grok/reports/f4-pinned-roots-count.md}), kept as an offline regression.
 *
 * <p>The pin decides which genesis certificate may root a Mithril certificate chain: the genesis
 * key verifies only the genesis certificate's {@code genesis_signature}, and every later
 * certificate is linked to it by its stake-certified multi-signature. On 2026-10-14 the 20 newest
 * certificates of every network, and all 60 published cardano-database snapshots, chained back to
 * one genesis certificate per network. Those three certificates are the fixtures here, as the
 * aggregator served them ({@code GET /certificate/<hash>}):
 *
 * <ul>
 *   <li>mainnet {@code 25acfcfe76db231c…}, epoch 539, sealed 2025-02-13;
 *   <li>preprod {@code 69bc3bdfff0bb134…}, epoch 196, sealed 2025-02-09;
 *   <li>preview {@code d6b8be9f69f9a4c3…}, epoch 1129, sealed 2025-11-27.
 * </ul>
 *
 * Each must verify under Bean's bundled genesis key for its network, and not under another key. A
 * pin that stopped verifying its network's genesis certificate would refuse every genuine snapshot
 * of that network once pinning is on. When Mithril re-genesises with a new key, the pin and the
 * fixture change together.
 *
 * <p>No cardano-ledger rule governs this: Mithril snapshot trust is outside the ledger. Upstream's
 * only Mithril code, {@code scripts/mithril-download.sh:68} (cardano-ledger {@code a8202cd7f3} and
 * {@code cardano-ledger-conway-1.22.1.0}, identical), takes the genesis key from Mithril's
 * configuration for the network, as Bean's bundled pin does.
 */
final class Regression_f4_public_genesis_certificates_verify_under_the_pins {

  private static final Map<String, String> GENESIS_HASH =
      Map.of(
          "mainnet", "25acfcfe76db231ca9fb394937e9ebde07ba3608cffd51e3a164413bb83bf641",
          "preprod", "69bc3bdfff0bb134675396e83b301f43e763d576d4b85856f6b3cb806af7ad59",
          "preview", "d6b8be9f69f9a4c304ddaadba8c7ba18b98faf88aa1bc7c372cfc24b34c35c69");

  /** The count's control key: {@code 0x5a ^ i}, in place of a genuine root. */
  private static byte[] attackerKey() {
    byte[] key = new byte[32];
    for (int i = 0; i < key.length; i++) {
      key[i] = (byte) (0x5a ^ i);
    }
    return key;
  }

  @Test
  void eachNetworksGenesisCertificateVerifiesUnderItsPinnedKey() throws Exception {
    for (String network : List.of("mainnet", "preprod", "preview")) {
      MithrilCertificate genesis = genesisCertificate(network);
      byte[] pin = bundled(network, "genesis.vkey");

      assertEquals(GENESIS_HASH.get(network), genesis.hash(), network);
      assertTrue(genesis.isGenesis(), network);
      assertTrue(MithrilCertificateChain.verifyGenesis(genesis, pin), network);
      assertTrue(MithrilCertificateChain.verifyChain(List.of(genesis), pin), network);
      assertDoesNotThrow(
          () -> MithrilSnapshotVerification.requirePinnedRoot(pin, network, "genesis.vkey"));
    }
  }

  @Test
  void aGenesisCertificateDoesNotVerifyUnderAnotherKey() throws Exception {
    for (String network : List.of("mainnet", "preprod", "preview")) {
      MithrilCertificate genesis = genesisCertificate(network);

      assertFalse(MithrilCertificateChain.verifyGenesis(genesis, attackerKey()), network);
      for (String other : List.of("mainnet", "preprod", "preview")) {
        if (!other.equals(network) && !samePin(network, other)) {
          assertFalse(
              MithrilCertificateChain.verifyGenesis(genesis, bundled(other, "genesis.vkey")),
              network + " under the " + other + " pin");
        }
      }
    }
  }

  @Test
  void anotherKeyInPlaceOfEitherRootIsRefusedAtThePin() {
    for (String network : List.of("mainnet", "preprod", "preview")) {
      for (String root : List.of("genesis.vkey", "ancillary.vkey")) {
        MithrilVerificationException e =
            assertThrows(
                MithrilVerificationException.class,
                () -> MithrilSnapshotVerification.requirePinnedRoot(attackerKey(), network, root));
        assertTrue(
            e.getMessage().contains("does not equal Bean's bundled " + network + " trust root"),
            e.getMessage());
      }
    }
  }

  /** Mithril publishes the same test keys for preprod and preview (the bundled files agree). */
  private static boolean samePin(String a, String b) throws Exception {
    return java.util.Arrays.equals(bundled(a, "genesis.vkey"), bundled(b, "genesis.vkey"));
  }

  private static MithrilCertificate genesisCertificate(String network) throws Exception {
    String resource = "/mithril/f4-count/genesis-certificates/" + network + ".json";
    try (InputStream in =
        Regression_f4_public_genesis_certificates_verify_under_the_pins.class.getResourceAsStream(
            resource)) {
      assertNotNull(in, resource);
      return MithrilCertificate.parse(in.readAllBytes());
    }
  }

  private static byte[] bundled(String network, String root) throws Exception {
    String resource = "/mithril/vkeys/" + network + "/" + root;
    try (InputStream in =
        Regression_f4_public_genesis_certificates_verify_under_the_pins.class.getResourceAsStream(
            resource)) {
      assertNotNull(in, resource);
      return AncillaryManifest.decodeProtocolKeyHex(
          new String(in.readAllBytes(), StandardCharsets.UTF_8).trim(), 32);
    }
  }
}
