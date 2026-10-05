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
 * a signer evaluates its lottery against for signing at epoch {@code E} come from {@code GET
 * /protocol-configuration/{E-1}} ({@link #lotteryParams}), and the locally-computed {@code
 * next_protocol_parameters} seed part an open message carries before epoch {@code E}'s first
 * certificate seals come from {@code GET /protocol-configuration/{E}} ({@link
 * #nextProtocolParametersHex}) — ONE EPOCH LATER than the lottery index, never from {@code
 * /epoch-settings.signer_registration_protocol}, which names the <b>registration</b> round for
 * {@code E+2} (three epochs ahead of the lottery index {@code E-1} and two ahead of the seed-part
 * index {@code E}, upstream @ 3f6cb73f {@code
 * mithril-aggregator/src/services/network_configuration_provider.rs:98-101}; so wrong the moment a
 * parameter change is scheduled; harmless only while mainnet's (k, m, phi_f) stays constant, as it
 * has across epochs 658-660 — {@code data/mithril/mainnet-protocol-configuration_658.json}, {@code
 * _659.json}, {@code _660.json}).
 *
 * <h2>Why the two accessors read different epochs (upstream-verified at {@code 3f6cb73f})</h2>
 *
 * {@code GET /protocol-configuration/{X}} answers with exactly the epoch-settings recorded at epoch
 * {@code X}, no offset applied by the route itself ({@code
 * mithril-aggregator/src/services/message.rs:219-243}, {@code get_protocol_configuration_message}:
 * {@code self.epoch_settings_storer.get_epoch_settings(epoch)} verbatim). The one-epoch gap between
 * the lottery and the seed part is applied by the CALLER, on both sides of the protocol:
 *
 * <ul>
 *   <li>Aggregator side — {@code
 *       mithril-aggregator/src/services/network_configuration_provider.rs:98-104}: given the
 *       aggregator's own current epoch {@code epoch}, {@code aggregation_epoch =
 *       epoch.offset_to_signer_retrieval_epoch_saturating()} ({@code epoch - 1}, {@code
 *       SIGNER_RETRIEVAL_OFFSET = -1}) indexes the configuration used to build the signing round's
 *       {@code protocol_multi_signer} (the lottery), while {@code next_aggregation_epoch =
 *       epoch.offset_to_next_signer_retrieval_epoch()} ({@code epoch + 0}, {@code
 *       NEXT_SIGNER_RETRIEVAL_OFFSET = 0} — {@code
 *       mithril-common/src/entities/epoch.rs:26-30,75-77}) indexes the configuration used to build
 *       {@code next_protocol_multi_signer} — one epoch later than the lottery index. {@code
 *       mithril-aggregator/src/services/epoch_service.rs:413-427} confirms the pairing: {@code
 *       protocol_multi_signer} is built from {@code configuration_for_aggregation} (the {@code
 *       aggregation_epoch} value), {@code next_protocol_multi_signer} from {@code
 *       configuration_for_next_aggregation} (the {@code next_aggregation_epoch} value).
 *   <li>Signer side, independently — {@code
 *       mithril-signer/src/services/signable_builder/signable_seed_builder.rs:149-163}'s {@code
 *       compute_next_protocol_parameters} fetches the protocol initializer at {@code
 *       epoch.offset_to_next_signer_retrieval_epoch()} (the SAME {@code epoch + 0} offset), where
 *       {@code epoch = epoch_of_current_data()} is the epoch the signer currently holds data for —
 *       bean's {@code signingEpoch}. So, for a signer currently signing at {@code E}, {@code
 *       next_protocol_parameters} is keyed one offset step ahead of the lottery's {@code E-1}.
 * </ul>
 *
 * Translating both offsets to bean's own {@code signingEpoch} (the epoch {@link
 * MithrilSignerLoop#tickInner} is currently processing, equal to upstream's {@code epoch} / {@code
 * epoch_of_current_data()} above) gives exactly {@link #lotteryParams}'s {@code signingEpoch - 1}
 * and {@link #nextProtocolParametersHex}'s {@code signingEpoch} — matching this interface's own
 * freeze-time Javadoc too ({@link SignerAggregatorClient#protocolConfiguration}: "{@code
 * protocol-configuration(epoch)} ... for signing at {@code epoch + 1}" — {@code
 * protocol-configuration(E-1)} serves signing-at-{@code E} (the lottery), {@code
 * protocol-configuration(E)} serves signing-at-{@code E+1} (the "next" seed part a certificate
 * signing at {@code E} carries)).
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
 */
final class SeedPartsProvider {

  private final SignerAggregatorClient aggregator;

  SeedPartsProvider(SignerAggregatorClient aggregator) {
    this.aggregator = aggregator;
  }

  /**
   * The {@code (k, m, phi_f)} a signer must evaluate its STM lottery against for signing at {@code
   * signingEpoch}. {@link Optional#empty()} when the aggregator has no {@code
   * protocol-configuration} for {@code signingEpoch - 1} yet (a 404, per {@link
   * SignerAggregatorClient#protocolConfiguration} — never an error, and never a silent fallback to
   * the wrong-epoch {@code /epoch-settings} source).
   */
  Optional<SignerAggregatorClient.ProtocolParams> lotteryParams(long signingEpoch) {
    return protocolParametersAt(signingEpoch - 1);
  }

  /**
   * The local, pre-certificate fallback for an open message's {@code next_protocol_parameters} seed
   * part at signing epoch {@code signingEpoch} — {@link MithrilSeedParts#protocolParametersHashHex}
   * applied to {@code protocol-configuration(signingEpoch)}, ONE EPOCH LATER than {@link
   * #lotteryParams}'s {@code signingEpoch - 1} (see the class Javadoc's upstream citations for why
   * the two indices differ). {@link Optional#empty()} when the aggregator has no {@code
   * protocol-configuration} for {@code signingEpoch} yet (a 404 — never an error, and never a
   * silent fallback to the wrong-epoch {@code /epoch-settings} source).
   */
  Optional<String> nextProtocolParametersHex(long signingEpoch) {
    return protocolParametersAt(signingEpoch)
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
