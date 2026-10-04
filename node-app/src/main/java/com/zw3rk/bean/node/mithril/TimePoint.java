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

import java.util.Optional;

/**
 * bean's equivalent of the stock Mithril signer's {@code TimePoint} — the three coordinates a
 * signer tick derives once per cycle and maps to a beacon per {@link SignedEntityKind} (interface
 * freeze S0, {@code lode/plan/2026-10-04-mithril-full-signer-implementation.md} §4 I1; research
 * draft §2 item 1, citing {@code internal/mithril-ticker/src/ticker_service.rs:68-98}).
 *
 * <p>Upstream builds this from its {@code ChainObserver}: {@code epoch}, {@code
 * immutable_file_number} (the last <em>completed</em> immutable file), and {@code chain_point} (the
 * volatile tip, block number via {@code GetChainBlockNo}). bean's existing {@link
 * MithrilChainObserver} already answers the first two (as {@link MithrilChainObserver#currentEpoch}
 * and the {@link MithrilBeacon#immutableFileNumber()} half of {@link
 * MithrilChainObserver#beacon()}); {@code volatileTipBlockNumber} is new — nothing in bean's signer
 * wiring reads the volatile tip today (draft §3.2 "Bean today / Missing": {@code tip =
 * Optional::empty}, {@code MithrilSignerService.java:161-163}) — hence {@link Optional#empty()}
 * until a real source is wired (S2).
 *
 * @param epoch the signer's current epoch
 * @param immutableFileNumber the last fully sealed immutable file number — the chunk containing
 *     bean's settled tip minus one, exactly {@link LiveSignerContext#signableBeacon}'s value (not
 *     the chunk containing the settled tip itself); the {@link Beacon.CardanoDatabase} beacon uses
 *     it unchanged, as upstream does ({@code CardanoDbBeacon::new(*time_point.epoch,
 *     time_point.immutable_file_number)}, {@code
 *     mithril-common/src/entities/signed_entity_config.rs:93-95}), whose {@code
 *     immutable_file_number} is itself the last <em>completed</em> file ({@code f.number <
 *     last_number} in {@code list_completed_in_dir}, {@code
 *     internal/cardano-node/mithril-cardano-node-internal-database/src/entities/immutable_file.rs:156-167})
 *     — both @ {@code 3f6cb73f}
 * @param volatileTipBlockNumber the volatile chain's tip block number ({@code GetChainBlockNo}),
 *     used to derive the CardanoTransactions beacon (draft §3.2); empty when no source is wired
 */
public record TimePoint(
    long epoch, long immutableFileNumber, Optional<Long> volatileTipBlockNumber) {

  public TimePoint {
    if (volatileTipBlockNumber == null) {
      throw new IllegalArgumentException("volatileTipBlockNumber must be Optional, not null");
    }
  }

  /** A {@link TimePoint} with no known volatile tip (pre-sync, or the tip source not yet wired). */
  public static TimePoint withoutTip(long epoch, long immutableFileNumber) {
    return new TimePoint(epoch, immutableFileNumber, Optional.empty());
  }
}
