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

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.Optional;

/**
 * The corrected source for a Mithril signer's epoch-indexed protocol parameters (plan §3 M2, {@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md}; independent review M2, {@code
 * lode/research/mithril/2026-10-04-full-signer-plan-review.md:153-163}): the STM lottery parameters
 * a signer evaluates its lottery against for signing at epoch {@code E}, and the locally-computed
 * {@code next_protocol_parameters} seed part an open message carries before that epoch's first
 * certificate seals, must both come from {@code GET /protocol-configuration/{E-1}} — never from
 * {@code /epoch-settings.signer_registration_protocol}, which names the <b>registration</b> round
 * for {@code E+2} (two epochs too far ahead the moment a parameter change is scheduled; harmless
 * only while mainnet's (k, m, phi_f) stays constant, as it has across epochs 658-660 — {@code
 * data/mithril/mainnet-protocol-configuration_658.json}, {@code _659.json}, {@code _660.json}).
 *
 * <p>This fixes the two read sites the review found (REVIEW M2): {@code
 * MithrilSignerLoop.java:540}'s {@code params = epochSettings.params()} (the lottery parameters
 * {@code signMithrilStakeDistribution}/{@code signCardanoDatabase} evaluate against) and {@code
 * LiveSignerContext.java:294-296}'s {@code computeSeedParts} fallback (the pre-certificate {@code
 * next_protocol_parameters} seed part). Both currently read {@link
 * SignerAggregatorClient.EpochSettings#params()}. <b>Wiring this provider into those two call sites
 * is S2's job</b> (plan §5: no S1 workstream, including this one, edits {@code MithrilSignerLoop}
 * or {@code LiveSignerContext}); this class only supplies the corrected value both sites must
 * eventually read.
 *
 * <h2>A residual indexing nuance for S2 to confirm against upstream before wiring</h2>
 *
 * The review also states upstream's {@code next_protocol_parameters} is "the parameters for signing
 * at E+1", sourced from the aggregator's {@code configuration_for_next_aggregation} = {@code
 * /protocol-configuration/{E}} (not {@code {E-1}}) when {@code E} is the epoch whose aggregation
 * config is being read. This class follows the plan §3 M2 bullet literally — a single {@code
 * protocolConfiguration(signingEpoch - 1)} call feeds <em>both</em> accessors below, keyed on
 * bean's own {@code signingEpoch} (the epoch {@link MithrilSignerLoop#tickInner} is currently
 * processing) — which is the correct index for {@link #lotteryParams} on the review's own math
 * ("the correct [lottery parameters] for signing at E are the ones registered for E, {@code
 * /protocol-configuration/{E-1}}"). Whether {@link #nextProtocolParametersHex}'s call site ({@code
 * LiveSignerContext.computeSeedParts(epoch)}, building the seed part for a certificate that itself
 * represents epoch {@code epoch}'s "next" values) should instead pass {@code epoch} (not {@code
 * epoch - 1}) to land on {@code /protocol-configuration/{epoch}} is NOT re-derived here — S2 must
 * confirm the exact argument at each call site against the upstream citations above before wiring,
 * rather than assume this class's single shared index is correct for both. Not proven either way;
 * flagged, not guessed (owner decision).
 */
final class SeedPartsProvider {

    private final SignerAggregatorClient aggregator;

    SeedPartsProvider(SignerAggregatorClient aggregator) {
        this.aggregator = aggregator;
    }

    /**
     * The {@code (k, m, phi_f)} a signer must evaluate its STM lottery against for signing at
     * {@code signingEpoch}. {@link Optional#empty()} when the aggregator has no {@code
     * protocol-configuration} for {@code signingEpoch - 1} yet (a 404, per {@link
     * SignerAggregatorClient#protocolConfiguration} — never an error, and never a silent fallback
     * to the wrong-epoch {@code /epoch-settings} source).
     */
    Optional<SignerAggregatorClient.ProtocolParams> lotteryParams(long signingEpoch) {
        return protocolParametersAt(signingEpoch - 1);
    }

    /**
     * The local, pre-certificate fallback for an open message's {@code next_protocol_parameters}
     * seed part at signing epoch {@code signingEpoch} — {@link
     * MithrilSeedParts#protocolParametersHashHex} applied to the same source as {@link
     * #lotteryParams}. {@link Optional#empty()} under the same condition (fail safe: this cycle
     * simply has nothing to sign yet, retried next tick).
     */
    Optional<String> nextProtocolParametersHex(long signingEpoch) {
        return protocolParametersAt(signingEpoch - 1)
                .map(p -> MithrilSeedParts.protocolParametersHashHex(p.k(), p.m(), p.phiF()));
    }

    private Optional<SignerAggregatorClient.ProtocolParams> protocolParametersAt(
            long protocolConfigurationEpoch) {
        try {
            return aggregator
                    .protocolConfiguration(protocolConfigurationEpoch)
                    .map(SignerAggregatorClient.ProtocolConfiguration::protocolParameters);
        } catch (IOException e) {
            throw new UncheckedIOException(
                    "mithril: fetching protocol-configuration("
                            + protocolConfigurationEpoch
                            + ") for the signer's protocol parameters",
                    e);
        }
    }
}
