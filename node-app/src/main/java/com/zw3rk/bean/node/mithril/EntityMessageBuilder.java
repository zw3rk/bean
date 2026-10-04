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
import java.util.Optional;

/**
 * The interface every per-entity message builder implements (interface freeze S0, {@code
 * lode/plan/2026-10-04-mithril-full-signer-implementation.md} §4 I1 / §5 "Architecture" diagram:
 * {@code MsdMessageBuilder}, {@code CsdMessageBuilder}, {@code CtxMessageBuilder}, {@code
 * CdbMessageBuilder}). S1's per-entity workstreams (MW2 CSD, MW3 CTx, MW5 CDB) each implement this
 * once their entity's data source exists; this interface is the frozen contract they implement
 * against, and the only thing S0 defines — no implementation ships here.
 *
 * <p>Kept deliberately narrow: a builder answers "is there a beacon to sign right now" and "what
 * are this beacon's entity-specific message parts" — nothing about seed parts (the loop merges
 * those separately via {@code SeedPartsProvider}, draft §5 architecture diagram), nothing about
 * HTTP, nothing about eligibility/lottery (entity-independent, draft §2 item 7). This keeps every
 * implementation a pure function of its entity's already-settled state, directly unit-testable
 * against real-data vectors (plan §5 MW2/MW3/MW5 "key tests" column) without a mock aggregator.
 */
public interface EntityMessageBuilder {

  /** Which {@link SignedEntityKind} this builder answers for. */
  SignedEntityKind kind();

  /**
   * The beacon this builder would sign for the given {@link TimePoint}, or {@link Optional#empty()}
   * if this entity has nothing to sign right now (e.g. the required upstream data is unavailable,
   * or — for a snapshot-booted node before backfill — the beacon is simply not computable). Never
   * throws for a merely-not-ready state; a thrown exception is reserved for a programming error
   * (e.g. a {@code null} argument).
   */
  Optional<Beacon> beaconFor(TimePoint timePoint);

  /**
   * This entity's message parts for {@code beacon} — e.g. {@code
   * cardano_stake_distribution_merkle_root} for {@link Beacon.CardanoStakeDistribution} — built
   * from bean's own settled state. Does <b>not</b> include the seed parts ({@code
   * next_aggregate_verification_key}, {@code next_protocol_parameters}, {@code current_epoch}); the
   * signer loop merges those in separately so every builder stays agnostic of the aggregator round
   * that supplies them (draft §2 item 2).
   *
   * @throws IllegalArgumentException if {@code beacon.kind() != this.kind()}
   */
  ProtocolMessage entityParts(Beacon beacon);
}
