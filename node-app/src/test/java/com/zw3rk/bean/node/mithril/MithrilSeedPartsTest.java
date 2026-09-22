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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.diagnostics.mithril.MithrilCertificate;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link MithrilSeedParts}, pinned byte-for-byte against a real mainnet epoch-652 certificate
 * captured live 2026-08-30 ({@code node-app/src/test/resources/mithril/live-652/}) — B3's fix,
 * proving bean can compute the epoch's seed parts locally rather than waiting for the epoch's
 * first certificate (the ~2-minute window {@code openSeedParts}'s certificate-only read almost
 * always misses).
 */
final class MithrilSeedPartsTest {

  private static byte[] resource(String name) throws IOException {
    try (var in = MithrilSeedPartsTest.class.getResourceAsStream("/mithril/" + name)) {
      if (in == null) {
        throw new IOException("missing test resource: /mithril/" + name);
      }
      return in.readAllBytes();
    }
  }

  private static String resourceAsString(String name) throws IOException {
    return new String(resource(name), StandardCharsets.UTF_8);
  }

  @Test
  void protocolParametersHash_matchesLiveMainnetCertificate() {
    // The epoch-652 certificate's OWN protocol parameters (metadata.parameters), captured live —
    // the same (k, m, phi_f) /epoch-settings advertised for that round.
    assertEquals(
        "cc6da4edf2228a4bb3650adb42bd598d1778e95325a1b96da173b889f086e578",
        MithrilSeedParts.protocolParametersHashHex(1944, 16948, 0.2));
  }

  @Test
  void nextAvkPart_matchesLiveMainnetCertificate() throws IOException {
    // The epoch-652 certificate's `next_aggregate_verification_key` is the AVK that will sign
    // epoch 653: epoch-settings-652.json's `next_signers` vkeys, joined with the stakes
    // /signers/registered/651 recorded (651 = registeredDuring(653) — a ROUND index, not a key
    // label; see MithrilSignerLoop.SIGNER_SIGNING_OFFSET).
    SignerAggregatorClient.EpochSettings settings =
        SignerAggregatorClient.EpochSettings.parse(
            DiagnosticsJson.parse(resourceAsString("live-652/epoch-settings-652.json")));
    SignerAggregatorClient.RegistrationRound round =
        SignerAggregatorClient.RegistrationRound.parse(
            DiagnosticsJson.parse(resourceAsString("live-652/reg651.json")));
    assertEquals(653L, round.signingAt(), "round 651 signs at epoch 653 (651 + 2)");

    Map<String, Long> stakeByParty = new HashMap<>();
    for (SignerAggregatorClient.Registration r : round.registrations()) {
      stakeByParty.put(r.partyId(), r.stake());
    }
    List<MithrilAvk.Party> parties = new ArrayList<>();
    for (SignerAggregatorClient.SignerEntry entry : settings.nextSigners()) {
      byte[] vk96 = MithrilSignerWire.verificationKeyFromHex(entry.verificationKeyHex())[0];
      Long stake = stakeByParty.get(entry.partyId());
      if (stake != null) { // every next_signers party is expected in round 651; join-gap ⇒ skip
        parties.add(new MithrilAvk.Party(vk96, stake));
      }
    }
    assertEquals(239, parties.size(), "every next_signers party joins round 651's stakes");

    String computed = MithrilSeedParts.nextAggregateVerificationKeyHex(parties);

    MithrilCertificate cert =
        MithrilCertificate.parse(resource("live-652/cert652-msd.json"));
    String expected =
        cert.protocolMessage()
            .part(ProtocolMessage.PartKey.NEXT_AGGREGATE_VERIFICATION_KEY)
            .orElseThrow();
    assertEquals(
        expected,
        computed,
        "bean's locally-computed next-AVK part must be byte-for-byte the real certificate's");
  }
}
