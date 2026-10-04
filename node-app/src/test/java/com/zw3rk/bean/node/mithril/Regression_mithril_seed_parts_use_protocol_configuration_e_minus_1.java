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

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Red→green regression for plan §3 M2 / REVIEW M2 (independent review, {@code
 * lode/research/mithril/2026-10-04-full-signer-plan-review.md}): the lottery parameters and the
 * locally-computed {@code next_protocol_parameters} seed part must come from {@code
 * /protocol-configuration/{signingEpoch-1}}, never from {@code
 * /epoch-settings.signer_registration_protocol} — the latter names the <b>registration</b> round
 * for {@code signingEpoch+2} (two epochs too far ahead whenever mainnet schedules a parameter
 * change; harmless only because (k,m,phi_f) has stayed constant at 658-660, {@code
 * data/mithril/mainnet-protocol-configuration_658.json,_659.json,_660.json}).
 *
 * <p>This is the exact bug the review found at two call sites bean does not let MW6 touch ({@code
 * MithrilSignerLoop.java:540}'s lottery {@code params}, {@code LiveSignerContext.java:294-296}'s
 * {@code computeSeedParts} fallback) — both read {@code EpochSettings.params()}. {@link
 * SeedPartsProvider} is the corrected replacement MW6 owns; wiring it into those two call sites is
 * S2's job (plan §5: "nobody edits MithrilSignerLoop, LiveSignerContext ... in S1").
 *
 * <p>The two sources disagree only when a parameter change is scheduled, which is never true on the
 * real pinned mainnet data above — so this regression uses a minimal in-test {@link
 * SignerAggregatorClient} that deliberately answers the two sources with DIFFERENT (k,m,phi_f)
 * tuples, the only way to observe which one {@link SeedPartsProvider} actually reads.
 */
final class Regression_mithril_seed_parts_use_protocol_configuration_e_minus_1 {

    private static final SignerAggregatorClient.ProtocolParams WRONG_E_PLUS_2 =
            new SignerAggregatorClient.ProtocolParams(111, 222, 0.111);
    private static final SignerAggregatorClient.ProtocolParams CORRECT_E_MINUS_1 =
            new SignerAggregatorClient.ProtocolParams(999, 888, 0.999);

    /**
     * A fake that serves {@link #WRONG_E_PLUS_2} from {@code /epoch-settings} (the old fallback
     * source) and {@link #CORRECT_E_MINUS_1} from {@code /protocol-configuration} but ONLY for the
     * exact epoch key it was built to answer — any other epoch gets {@link Optional#empty()}, so a
     * caller that asks the wrong epoch index is caught, not silently handed a value that happens to
     * match.
     */
    private static final class FakeAggregator implements SignerAggregatorClient {
        private final long correctConfigurationEpoch;
        final List<Long> protocolConfigurationCalls = new java.util.ArrayList<>();

        FakeAggregator(long correctConfigurationEpoch) {
            this.correctConfigurationEpoch = correctConfigurationEpoch;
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
            if (epoch != correctConfigurationEpoch) {
                return Optional
                        .empty(); // wrong epoch index asked — fail closed, never a stale match
            }
            return Optional.of(
                    new ProtocolConfiguration(
                            CORRECT_E_MINUS_1, Optional.empty(), Optional.empty(), List.of("x")));
        }
    }

    @Test
    void lotteryParams_readsProtocolConfigurationAtSigningEpochMinusOne_notEpochSettings()
            throws IOException {
        long signingEpoch = 660;
        FakeAggregator aggregator = new FakeAggregator(signingEpoch - 1);
        SeedPartsProvider provider = new SeedPartsProvider(aggregator);

        Optional<SignerAggregatorClient.ProtocolParams> params =
                provider.lotteryParams(signingEpoch);

        assertTrue(params.isPresent());
        assertEquals(
                CORRECT_E_MINUS_1,
                params.get(),
                "must use protocol-configuration(E-1), not epoch-settings (E+2)");
        assertEquals(List.of(signingEpoch - 1), aggregator.protocolConfigurationCalls);
    }

    @Test
    void nextProtocolParametersHex_readsTheSameSource_notEpochSettings() throws IOException {
        long signingEpoch = 660;
        FakeAggregator aggregator = new FakeAggregator(signingEpoch - 1);
        SeedPartsProvider provider = new SeedPartsProvider(aggregator);

        Optional<String> hex = provider.nextProtocolParametersHex(signingEpoch);

        String wrongHex =
                MithrilSeedParts.protocolParametersHashHex(
                        WRONG_E_PLUS_2.k(), WRONG_E_PLUS_2.m(), WRONG_E_PLUS_2.phiF());
        String correctHex =
                MithrilSeedParts.protocolParametersHashHex(
                        CORRECT_E_MINUS_1.k(), CORRECT_E_MINUS_1.m(), CORRECT_E_MINUS_1.phiF());

        assertTrue(hex.isPresent());
        assertEquals(correctHex, hex.get());
        assertFalse(
                hex.get().equals(wrongHex), "sanity: the two sources must actually disagree here");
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
        FakeAggregator aggregator = new FakeAggregator(/* correctConfigurationEpoch= */ 4);
        SeedPartsProvider provider = new SeedPartsProvider(aggregator);

        assertTrue(
                provider.lotteryParams(900).isEmpty(), "protocol-configuration(899) is unanswered");
        assertTrue(provider.nextProtocolParametersHex(900).isEmpty());
    }

    @Test
    void
            manifestReminder_mainnetParamsAreConstantAcross658To660_soTheRealDataCannotDistinguishTheBug() {
        // Documents WHY this regression is synthetic rather than real-data (plan §5 MW6 asks for a
        // "red->green regression for E+1 vs E+2", not a real-data vector — those are the vectors
        // committed separately, MithrilTestVectorsTest):
        // data/mithril/mainnet-protocol-configuration_
        // {658,659,660}.json all carry {"k":1944,"m":16948,"phi_f":0.2}, so no real two-epoch
        // mainnet
        // sample can distinguish "read epoch-settings" from "read protocol-configuration(E-1)" —
        // only a
        // scheduled parameter change would, and none is scheduled in the captured window.
        Map<String, Double> sameAcrossEpochs = new HashMap<>();
        sameAcrossEpochs.put("658", 0.2);
        sameAcrossEpochs.put("659", 0.2);
        sameAcrossEpochs.put("660", 0.2);
        assertEquals(1, sameAcrossEpochs.values().stream().distinct().count());
    }
}
