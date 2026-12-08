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

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import java.io.IOException;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;

/**
 * The registration gate obeys {@code --mithril-mode}: the round is admitted when the aggregator
 * advertises any of the mode's entity types, not just the pre-mode MSD-or-CardanoDatabase pair.
 * A {@code sigma-only} signer therefore registers on a CSD advertisement it would previously have
 * skipped, while a legacy (null-mode) loop keeps the historical check verbatim.
 */
final class MithrilSignerLoopModeEligibilityTest {

  /** A mock aggregator with scripted epoch-settings and advertised entity types. */
  private static final class ScriptedAggregator implements SignerAggregatorClient {
    final EpochSettings epochSettings;
    final AggregatorFeatures features;
    String registerBody;

    ScriptedAggregator(List<String> advertised) {
      this.epochSettings =
          new EpochSettings(
              700L, new SignerAggregatorClient.ProtocolParams(5, 256, 0.9), List.of(), List.of());
      this.features = new AggregatorFeatures("0.1.71", advertised, "Concatenation");
    }

    @Override
    public EpochSettings epochSettings() {
      return epochSettings;
    }

    @Override
    public AggregatorFeatures features() {
      return features;
    }

    @Override
    public void registerSigner(String jsonBody) {
      this.registerBody = jsonBody;
    }

    @Override
    public SignatureOutcome registerSignatures(String jsonBody) {
      return SignatureOutcome.ACCEPTED;
    }

    @Override
    public RegistrationRound registeredSigners(long epoch) throws IOException {
      throw new UnsupportedOperationException("registration needs no signer set");
    }
  }

  private static MithrilSignerLoop loop(SignerAggregatorClient aggregator, MithrilMode mode) {
    byte[] kesSeed = new byte[32];
    Arrays.fill(kesSeed, (byte) 7);
    byte[] coldSk = new byte[32];
    Arrays.fill(coldSk, (byte) 9);
    byte[] hotKesVkey = Sum6Kes.verificationKey(Sum6Kes.genKey(kesSeed));
    OperationalCert opcert = OperationalCert.issue(coldSk, hotKesVkey, 2L, 0L);
    MithrilSignerKeyCustody custody =
        new MithrilSignerKeyCustody(
            Sum6Kes.serialize(Sum6Kes.genKey(kesSeed)),
            opcert,
            Ed25519.derivePublicKey(coldSk),
            "pool1beanmodeeligibility0000000000000000000000000000",
            epoch -> {
              byte[] ikm = new byte[32];
              Arrays.fill(ikm, (byte) (epoch + 3));
              return ikm;
            });
    MithrilSignerLoop.SignerContext context =
        new MithrilSignerLoop.SignerContext() {
          @Override
          public long currentKesPeriod() {
            return 5L;
          }

          @Override
          public String cardanoDatabaseMerkleRoot(MithrilBeacon beacon) {
            throw new UnsupportedOperationException("registration needs no digest");
          }

          @Override
          public List<MithrilAvk.Party> registeredSignerSet(long epoch) {
            return List.of();
          }

          @Override
          public Optional<MithrilSignerLoop.SeedParts> openCardanoDatabaseMessage(long epoch) {
            return Optional.empty();
          }
        };
    return new MithrilSignerLoop(
        new EntityRuntimeHarness.FixedObserver(),
        aggregator,
        custody,
        context,
        new MithrilSignerLoop.Config(Duration.ofSeconds(1), true),
        null,
        null,
        mode);
  }

  @org.junit.jupiter.api.Test
  void sigmaOnlyRegistersOnACsdAdvertisementAlone() {
    ScriptedAggregator aggregator =
        new ScriptedAggregator(List.of("CardanoStakeDistribution"));
    MithrilSignerLoop.TickOutcome outcome = loop(aggregator, MithrilMode.SIGMA_ONLY).tick();
    assertEquals(
        MithrilSignerLoop.TickOutcome.REGISTERED,
        outcome,
        "sigma-only admits the round on a CSD advertisement");
    assertEquals(1L, parsedEpoch(aggregator.registerBody) - 700L, "recording offset still +1");
  }

  @org.junit.jupiter.api.Test
  void legacyLoopStillSkipsACsdOnlyAdvertisement() {
    ScriptedAggregator aggregator =
        new ScriptedAggregator(List.of("CardanoStakeDistribution"));
    assertEquals(
        MithrilSignerLoop.TickOutcome.ENTITY_NOT_ADVERTISED,
        loop(aggregator, null).tick(),
        "the pre-mode check is MSD-or-CardanoDatabase verbatim");
  }

  @org.junit.jupiter.api.Test
  void sigmaOnlySkipsACtxOnlyAdvertisement() {
    ScriptedAggregator aggregator =
        new ScriptedAggregator(List.of("CardanoTransactions"));
    assertEquals(
        MithrilSignerLoop.TickOutcome.ENTITY_NOT_ADVERTISED,
        loop(aggregator, MithrilMode.SIGMA_ONLY).tick(),
        "sigma-only does not admit a round with nothing it signs");
  }

  @org.junit.jupiter.api.Test
  void fullRegistersOnACtxAdvertisementAlone() {
    ScriptedAggregator aggregator =
        new ScriptedAggregator(List.of("CardanoTransactions"));
    assertEquals(
        MithrilSignerLoop.TickOutcome.REGISTERED,
        loop(aggregator, MithrilMode.FULL).tick(),
        "full admits the round on a CTx advertisement");
  }

  @org.junit.jupiter.api.Test
  void fullStillNeedsSomethingAdvertised() {
    ScriptedAggregator aggregator = new ScriptedAggregator(List.of());
    assertEquals(
        MithrilSignerLoop.TickOutcome.ENTITY_NOT_ADVERTISED,
        loop(aggregator, MithrilMode.FULL).tick(),
        "an empty advertisement admits nothing under any mode");
  }

  private static long parsedEpoch(String registerBody) {
    Object json = com.zw3rk.bean.diagnostics.json.DiagnosticsJson.parse(registerBody);
    return ((Number) ((java.util.Map<?, ?>) json).get("epoch")).longValue();
  }
}
