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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Red→green regression for plan §3 M2 / REVIEW M2 (independent review, {@code
 * lode/research/mithril/2026-10-04-full-signer-plan-review.md}): the lottery parameters must come
 * from {@code /protocol-configuration/{signingEpoch-1}} and the locally-computed {@code
 * next_protocol_parameters} seed part from {@code /protocol-configuration/{signingEpoch}} — ONE
 * EPOCH LATER than the lottery index ({@link SeedPartsProvider}'s class Javadoc has the full
 * upstream derivation, {@code 3f6cb73f491eb3195d02318643e40836fb093acc}) — never from {@code
 * /epoch-settings.signer_registration_protocol}, which names the <b>registration</b> round for
 * {@code signingEpoch+2} (two or three epochs too far ahead whenever mainnet schedules a parameter
 * change; harmless only because (k,m,phi_f) has stayed constant at 658-660, {@code
 * data/mithril/mainnet-protocol-configuration_658.json,_659.json,_660.json}).
 *
 * <p>This is the exact bug the review found at two call sites bean does not let MW6 touch ({@code
 * MithrilSignerLoop.java:540}'s lottery {@code params}, {@code LiveSignerContext.java:294-296}'s
 * {@code computeSeedParts} fallback) — both read {@code EpochSettings.params()}. {@link
 * SeedPartsProvider} is the corrected replacement MW6 owns; wiring it into those two call sites is
 * S2's job (plan §5: "nobody edits MithrilSignerLoop, LiveSignerContext ... in S1").
 *
 * <p>The three sources (lottery at {@code E-1}, seed part at {@code E}, epoch-settings at {@code
 * E+2}) disagree only when a parameter change is scheduled, which is never true on the real pinned
 * mainnet data above — so this regression uses a minimal in-test {@link SignerAggregatorClient}
 * that deliberately answers each source with a DIFFERENT (k,m,phi_f) tuple, the only way to observe
 * which one {@link SeedPartsProvider} actually reads, and at which epoch index.
 */
final class Regression_mithril_seed_parts_use_protocol_configuration_e_minus_1 {

  private static final SignerAggregatorClient.ProtocolParams WRONG_E_PLUS_2 =
      new SignerAggregatorClient.ProtocolParams(111, 222, 0.111);
  private static final SignerAggregatorClient.ProtocolParams CORRECT_E_MINUS_1 =
      new SignerAggregatorClient.ProtocolParams(999, 888, 0.999);
  private static final SignerAggregatorClient.ProtocolParams CORRECT_E =
      new SignerAggregatorClient.ProtocolParams(555, 444, 0.555);

  /**
   * A fake that serves {@link #WRONG_E_PLUS_2} from {@code /epoch-settings} (the old fallback
   * source) and, from {@code /protocol-configuration}, whatever {@code
   * protocolConfigurationByEpoch} maps each epoch to — any epoch key not in that map gets {@link
   * Optional#empty()}, so a caller that asks the wrong epoch index is caught, not silently handed a
   * value that happens to match.
   */
  private static final class FakeAggregator implements SignerAggregatorClient {
    private final Map<Long, SignerAggregatorClient.ProtocolParams> protocolConfigurationByEpoch;
    final List<Long> protocolConfigurationCalls = new java.util.ArrayList<>();

    FakeAggregator(Map<Long, SignerAggregatorClient.ProtocolParams> protocolConfigurationByEpoch) {
      this.protocolConfigurationByEpoch = protocolConfigurationByEpoch;
    }

    FakeAggregator(long epoch, SignerAggregatorClient.ProtocolParams params) {
      this(Map.of(epoch, params));
    }

    @Override
    public EpochSettings epochSettings() {
      return new EpochSettings(0, WRONG_E_PLUS_2, List.of(), List.of());
    }

    @Override
    public AggregatorFeatures features() {
      return new AggregatorFeatures("0.1.0", List.of(), "ConcatenationMultiSignature");
    }

    @Override
    public void registerSigner(String jsonBody) {
      throw new UnsupportedOperationException("not exercised by this regression");
    }

    @Override
    public SignatureOutcome registerSignatures(String jsonBody) {
      throw new UnsupportedOperationException("not exercised by this regression");
    }

    @Override
    public RegistrationRound registeredSigners(long epoch) {
      throw new UnsupportedOperationException("not exercised by this regression");
    }

    @Override
    public Optional<ProtocolConfiguration> protocolConfiguration(long epoch) {
      protocolConfigurationCalls.add(epoch);
      SignerAggregatorClient.ProtocolParams params = protocolConfigurationByEpoch.get(epoch);
      if (params == null) {
        return Optional.empty(); // wrong epoch index asked — fail closed, never a stale match
      }
      return Optional.of(
          new ProtocolConfiguration(params, Optional.empty(), Optional.empty(), List.of("x")));
    }
  }

  @Test
  void lotteryParams_readsProtocolConfigurationAtSigningEpochMinusOne_notEpochSettings()
      throws IOException {
    long signingEpoch = 660;
    FakeAggregator aggregator = new FakeAggregator(signingEpoch - 1, CORRECT_E_MINUS_1);
    SeedPartsProvider provider = new SeedPartsProvider(aggregator);

    Optional<SignerAggregatorClient.ProtocolParams> params = provider.lotteryParams(signingEpoch);

    assertTrue(params.isPresent());
    assertEquals(
        CORRECT_E_MINUS_1,
        params.get(),
        "must use protocol-configuration(E-1), not epoch-settings (E+2)");
    assertEquals(List.of(signingEpoch - 1), aggregator.protocolConfigurationCalls);
  }

  /**
   * The blocking fix this round: {@code lotteryParams} and {@code nextProtocolParametersHex} must
   * read DIFFERENT {@code protocol-configuration} epochs, one epoch apart ({@link
   * SeedPartsProvider}'s class Javadoc has the full upstream derivation). A fake that answered the
   * same epoch for both, or that let either accessor fall through to {@code /epoch-settings}, would
   * previously have passed a weaker version of this test — so the fake here serves THREE distinct
   * (k,m,phi_f) tuples (E-1, E, and the epoch-settings E+2 trap) and this test asserts each
   * accessor hits its own epoch, exclusively.
   */
  @Test
  void
      lotteryParamsAndNextProtocolParametersHex_readDifferentProtocolConfigurationEpochs_bothAvoidEpochSettings()
          throws IOException {
    long signingEpoch = 660;
    Map<Long, SignerAggregatorClient.ProtocolParams> byEpoch =
        Map.of(signingEpoch - 1, CORRECT_E_MINUS_1, signingEpoch, CORRECT_E);

    FakeAggregator forLottery = new FakeAggregator(byEpoch);
    Optional<SignerAggregatorClient.ProtocolParams> lottery =
        new SeedPartsProvider(forLottery).lotteryParams(signingEpoch);
    assertTrue(lottery.isPresent());
    assertEquals(
        CORRECT_E_MINUS_1, lottery.get(), "lotteryParams(E) must read protocol-configuration(E-1)");
    assertEquals(
        List.of(signingEpoch - 1),
        forLottery.protocolConfigurationCalls,
        "lotteryParams(E) must ask for E-1 only, never E");

    FakeAggregator forNext = new FakeAggregator(byEpoch);
    Optional<String> nextHex =
        new SeedPartsProvider(forNext).nextProtocolParametersHex(signingEpoch);
    String expectedHex =
        MithrilSeedParts.protocolParametersHashHex(CORRECT_E.k(), CORRECT_E.m(), CORRECT_E.phiF());
    assertTrue(nextHex.isPresent());
    assertEquals(
        expectedHex,
        nextHex.get(),
        "nextProtocolParametersHex(E) must read protocol-configuration(E), ONE EPOCH LATER"
            + " than the lottery's E-1 (REVIEW M2 upstream derivation)");
    assertEquals(
        List.of(signingEpoch),
        forNext.protocolConfigurationCalls,
        "nextProtocolParametersHex(E) must ask for E only, never E-1");

    // Sanity: both correct values must actually differ from the stale epoch-settings (E+2)
    // value — otherwise this regression could pass by accident even if SeedPartsProvider
    // silently fell back to epoch-settings.
    String wrongHex =
        MithrilSeedParts.protocolParametersHashHex(
            WRONG_E_PLUS_2.k(), WRONG_E_PLUS_2.m(), WRONG_E_PLUS_2.phiF());
    assertFalse(
        lottery.get().equals(WRONG_E_PLUS_2),
        "sanity: lottery params must differ from the epoch-settings trap value");
    assertFalse(
        nextHex.get().equals(wrongHex),
        "sanity: next-params hash must differ from the epoch-settings trap value");
  }

  @Test
  void
      bothAccessors_failSafeToEmpty_whenNoProtocolConfigurationExistsForEMinusOne_everNeverFallsBackToEpochSettings()
          throws IOException {
    // epoch 5: FakeAggregator(4) only answers epoch 4, never 5 — so
    // protocolConfiguration(5-1=4)
    // actually exists (fine), but asking for a DIFFERENT signing epoch whose (E-1) is
    // unanswered
    // must fail safe to empty, not silently read epoch-settings (the one path that would always
    // "succeed" with the wrong, too-far-ahead value).
    FakeAggregator aggregator =
        new FakeAggregator(/* correctConfigurationEpoch= */ 4, CORRECT_E_MINUS_1);
    SeedPartsProvider provider = new SeedPartsProvider(aggregator);

    assertTrue(provider.lotteryParams(900).isEmpty(), "protocol-configuration(899) is unanswered");
    assertTrue(provider.nextProtocolParametersHex(900).isEmpty());
  }

  /**
   * Real-data anchor (replaces a prior tautological {@code HashMap} self-check that read no data).
   * {@code k/m/phi_f} are identical across epochs 658-660 on real mainnet, so this cannot by itself
   * distinguish {@code protocol-configuration(E-1)} from {@code protocol-configuration(E)} — the
   * synthetic test above does that. What this DOES prove: the production hash path ({@link
   * SeedPartsProvider#nextProtocolParametersHex} → {@link
   * MithrilSeedParts#protocolParametersHashHex}) reproduces a REAL, sealed mainnet certificate's
   * published {@code next_protocol_parameters} byte-for-byte when fed the committed real {@code
   * protocol-configuration(659)} vector — not a fabricated tuple.
   */
  @Test
  void
      nextProtocolParametersHex_atRealMainnetEpoch659_matchesTheRealCertificatesNextProtocolParameters()
          throws IOException {
    Map<Long, MithrilTestVectors.ProtocolConfigurationVector> real =
        MithrilTestVectors.protocolConfiguration658To660();
    Map<Long, SignerAggregatorClient.ProtocolParams> byEpoch = new HashMap<>();
    for (Map.Entry<Long, MithrilTestVectors.ProtocolConfigurationVector> e : real.entrySet()) {
      byEpoch.put(e.getKey(), e.getValue().protocolParameters());
    }
    FakeAggregator aggregator = new FakeAggregator(byEpoch);
    SeedPartsProvider provider = new SeedPartsProvider(aggregator);

    Optional<String> hex = provider.nextProtocolParametersHex(659);

    assertTrue(hex.isPresent());
    assertEquals(
        "cc6da4edf2228a4bb3650adb42bd598d1778e95325a1b96da173b889f086e578",
        hex.get(),
        "must match mainnet-cert-msd-659.json's real published next_protocol_parameters"
            + " (certificate hash"
            + " 5baac7b9fdbf1908bfbaef70b02526ffb79cd53eea02029e1d9d1006ab00c029)");
  }
}
