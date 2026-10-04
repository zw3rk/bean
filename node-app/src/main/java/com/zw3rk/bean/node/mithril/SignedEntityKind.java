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

/**
 * The four Mithril {@code SignedEntityType} kinds the mainnet aggregator opens today (interface
 * freeze S0, {@code lode/plan/2026-10-04-mithril-full-signer-implementation.md} §4 I1). {@code
 * CardanoImmutableFilesFull} is no longer signed on mainnet (plan §1, closes the upstream OQ-2) and
 * is intentionally absent; {@code CardanoBlocksTransactions} is preprod/preview-only and out of
 * scope for this plan (§1, §7.7).
 *
 * <p><b>Declaration order is load-bearing.</b> It mirrors upstream's {@code SignedEntityType}
 * enum-variant order exactly — {@code MithrilStakeDistribution < CardanoStakeDistribution <
 * CardanoDatabase < CardanoTransactions} (research draft §2 item 1, citing {@code
 * mithril-common/src/entities/signed_entity_type.rs:62-77} @ {@code 3f6cb73f}) — because the stock
 * signer picks "the first remaining [allowed, open, unsigned] type in enum order" every cycle
 * (draft §2 item 1, {@code mithril-signer/src/services/certifier.rs:85-122}). A future signer loop
 * that iterates {@link #values()} to reproduce that tie-break depends on this ordinal order; do not
 * reorder these constants without re-deriving that dependency.
 */
public enum SignedEntityKind {
  /** Signed every epoch; bean's only entity type in production today. */
  MITHRIL_STAKE_DISTRIBUTION("MithrilStakeDistribution"),
  /** Signed once per epoch, beacon = the previous epoch (plan §4 I1, draft §3.1). */
  CARDANO_STAKE_DISTRIBUTION("CardanoStakeDistribution"),
  /** Signed once per sealed immutable file, beacon = (epoch, immutableFileNumber) (draft §3.3). */
  CARDANO_DATABASE("CardanoDatabase"),
  /** Signed every {@code step} blocks, beacon = (epoch, blockNumber) (draft §3.2). */
  CARDANO_TRANSACTIONS("CardanoTransactions");

  private final String wireTag;

  SignedEntityKind(String wireTag) {
    this.wireTag = wireTag;
  }

  /**
   * The serde external-tag name this kind uses in every {@code signed_entity_type} / {@code
   * entity_type} JSON value (e.g. the outer key of {@code {"CardanoDatabase":{...}}}) — draft §2
   * item 6.
   */
  public String wireTag() {
    return wireTag;
  }

  /** The kind whose {@link #wireTag()} is {@code tag}, or empty if none matches. */
  public static java.util.Optional<SignedEntityKind> fromWireTag(String tag) {
    for (SignedEntityKind k : values()) {
      if (k.wireTag.equals(tag)) {
        return java.util.Optional.of(k);
      }
    }
    return java.util.Optional.empty();
  }
}
