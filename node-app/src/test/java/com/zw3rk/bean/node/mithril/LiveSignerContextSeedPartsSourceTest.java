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

import java.nio.file.Path;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Plan section 9: {@link SeedPartsProvider} is the one source of the locally computed {@code
 * next_protocol_parameters} seed part (protocol-configuration at the signing epoch, M2), with the
 * legacy {@code /epoch-settings} value only as the fallback when the aggregator has none.
 */
final class LiveSignerContextSeedPartsSourceTest {

  private static final long EPOCH = 700;
  private static final SignerAggregatorClient.ProtocolParams LEGACY =
      new SignerAggregatorClient.ProtocolParams(1, 8, 0.9);
  private static final SignerAggregatorClient.ProtocolParams CONFIGURED =
      new SignerAggregatorClient.ProtocolParams(7, 77, 0.5);

  @TempDir Path dir;

  /** No certificate exists, so the seed parts are computed locally from next_signers. */
  private static final class Agg implements SignerAggregatorClient {
    final String partyId = "pool1xxxx";
    final String vkHex;
    boolean configured;

    Agg(String vkHex) {
      this.vkHex = vkHex;
    }

    @Override
    public EpochSettings epochSettings() {
      return new EpochSettings(EPOCH, LEGACY, List.of(), List.of(new SignerEntry(partyId, vkHex)));
    }

    @Override
    public AggregatorFeatures features() {
      throw new UnsupportedOperationException();
    }

    @Override
    public void registerSigner(String jsonBody) {}

    @Override
    public SignatureOutcome registerSignatures(String jsonBody) {
      throw new UnsupportedOperationException();
    }

    @Override
    public RegistrationRound registeredSigners(long epoch) {
      return new RegistrationRound(epoch, epoch + 2, List.of(new Registration(partyId, 700L)));
    }

    @Override
    public Optional<ProtocolConfiguration> protocolConfiguration(long epoch) {
      return configured && epoch == EPOCH
          ? Optional.of(
              new ProtocolConfiguration(
                  CONFIGURED, Optional.empty(), Optional.empty(), List.of("x")))
          : Optional.empty();
    }
  }

  private String nextSignerVkHex(EntityRuntimeHarness h) {
    long label = MithrilSignerLoop.signingKeyLabel(EPOCH + 1);
    byte[] vk = h.custody.verificationKey(label);
    byte[] pop = MithrilBls.proofOfPossession(h.custody.blsSecretKey(label));
    return MithrilSignerWire.verificationKeyHex(vk, pop);
  }

  private String nextParamsPart(Agg agg) {
    LiveSignerContext context =
        new LiveSignerContext(
            null, agg, null, ImmutableChunkInfo.forNetwork("mainnet"), () -> 0L, "00");
    return context
        .openMithrilStakeDistributionMessage(EPOCH)
        .orElseThrow()
        .nextProtocolParametersJson();
  }

  @Test
  void theLocalNextProtocolParametersComeFromProtocolConfigurationAtTheSigningEpoch() {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    Agg agg = new Agg(nextSignerVkHex(h));
    agg.configured = true;

    assertEquals(
        MithrilSeedParts.protocolParametersHashHex(
            CONFIGURED.k(), CONFIGURED.m(), CONFIGURED.phiF()),
        nextParamsPart(agg));
  }

  @Test
  void withNoProtocolConfigurationTheLegacyEpochSettingsValueIsTheFallback() {
    EntityRuntimeHarness h = new EntityRuntimeHarness(dir);
    Agg agg = new Agg(nextSignerVkHex(h));

    assertEquals(
        MithrilSeedParts.protocolParametersHashHex(LEGACY.k(), LEGACY.m(), LEGACY.phiF()),
        nextParamsPart(agg));
  }
}
