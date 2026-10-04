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

import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage.PartKey;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.TreeMap;

/**
 * The {@code CardanoStakeDistribution} message builder (plan §3 MW2).
 *
 * <p>Upstream, at mithril {@code 3f6cb73f}:
 *
 * <ul>
 *   <li>Beacon: {@code CardanoStakeDistribution(time_point.epoch - 1)} ({@code
 *       mithril-common/src/entities/signed_entity_config.rs:61-63}).
 *   <li>Parts: {@code cardano_stake_distribution_epoch = e} and {@code
 *       cardano_stake_distribution_merkle_root} ({@code
 *       mithril-common/src/signable_builder/cardano_stake_distribution.rs:64-88}).
 *   <li>Tree: an MMR over leaves {@code UTF-8("{pool_bech32}{stake}")} in {@code BTreeMap} key
 *       order, i.e. byte order of the bech32 id ({@code cardano_stake_distribution.rs:24-36}).
 * </ul>
 *
 * <p>The stake comes from {@link CsdStakeSource}: bean's mark entering epoch {@code e+1}. Verified
 * byte-exact: the MMR over the published CSD(658) is certificate root {@code 64cf7a69...}, and
 * bean's own replayed mark equals that distribution pool for pool.
 */
public final class CsdMessageBuilder implements EntityMessageBuilder {

  private final CsdStakeSource source;

  public CsdMessageBuilder(CsdStakeSource source) {
    this.source = Objects.requireNonNull(source, "source");
  }

  @Override
  public SignedEntityKind kind() {
    return SignedEntityKind.CARDANO_STAKE_DISTRIBUTION;
  }

  @Override
  public Optional<Beacon> beaconFor(TimePoint timePoint) {
    long signedEpoch = timePoint.epoch() - 1;
    if (signedEpoch < 0) {
      return Optional.empty();
    }
    // Polled every tick: only the O(1) probe, never the per-pool aggregation.
    return source.markReady(timePoint.epoch())
        ? Optional.of(new Beacon.CardanoStakeDistribution(signedEpoch))
        : Optional.empty();
  }

  @Override
  public ProtocolMessage entityParts(Beacon beacon) {
    if (!(beacon instanceof Beacon.CardanoStakeDistribution csd)) {
      throw new IllegalArgumentException("not a CardanoStakeDistribution beacon: " + beacon);
    }
    long enteringEpoch = csd.epoch() + 1;
    Map<String, Long> mark =
        source
            .markSnapshot(enteringEpoch)
            .orElseThrow(
                () ->
                    new IllegalStateException(
                        "bean's mark entering epoch "
                            + enteringEpoch
                            + " is not available (ledger moved on or not seeded)"));
    if (mark.isEmpty()) {
      throw new IllegalStateException(
          "bean's mark entering epoch " + enteringEpoch + " has no pool with positive stake");
    }
    EnumMap<PartKey, String> parts = new EnumMap<>(PartKey.class);
    parts.put(PartKey.CARDANO_STAKE_DISTRIBUTION_EPOCH, Long.toString(csd.epoch()));
    parts.put(PartKey.CARDANO_STAKE_DISTRIBUTION_MERKLE_ROOT, rootHex(mark));
    return new ProtocolMessage(parts);
  }

  /** MMR root over the leaves, in bech32 byte order; plain String order is that order. */
  static String rootHex(Map<String, Long> markByPoolHex) {
    TreeMap<String, Long> byBech32 = new TreeMap<>();
    markByPoolHex.forEach((hex, stake) -> byBech32.put(PoolIdBech32.toBech32(hex), stake));
    List<byte[]> leaves = new ArrayList<>(byBech32.size());
    byBech32.forEach((id, stake) -> leaves.add((id + stake).getBytes(StandardCharsets.UTF_8)));
    return HexFormat.of().formatHex(MithrilMmr.computeRoot(leaves));
  }
}
