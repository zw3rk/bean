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
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@link SignedEntityKind}'s declaration order and wire tags, pinned to upstream's enum order
 * (research draft §2 item 1, {@code mithril-common/src/entities/signed_entity_type.rs:62-77} @
 * {@code 3f6cb73f}) and the real wire tags observed on the mainnet aggregator (draft §2 item 6).
 */
final class SignedEntityKindTest {

  @Test
  void declarationOrderMatchesUpstreamEnumOrder() {
    // Upstream: MithrilStakeDistribution < CardanoStakeDistribution < CardanoDatabase <
    // CardanoTransactions — this is the order the stock signer iterates for its "first remaining
    // allowed/open/unsigned type" tie-break (draft §2 item 1). A future loop depends on this
    // ordinal
    // order; this test is the guard against an accidental reorder.
    assertEquals(
        List.of(
            SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION,
            SignedEntityKind.CARDANO_STAKE_DISTRIBUTION,
            SignedEntityKind.CARDANO_DATABASE,
            SignedEntityKind.CARDANO_TRANSACTIONS),
        List.of(SignedEntityKind.values()));
  }

  @Test
  void wireTagsMatchRealMainnetShapes() {
    // data/mithril/mainnet-certificates.json (scratchpad, fetched 2026-10-04): the outer JSON key
    // of every observed signed_entity_type.
    assertEquals("MithrilStakeDistribution", SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION.wireTag());
    assertEquals("CardanoStakeDistribution", SignedEntityKind.CARDANO_STAKE_DISTRIBUTION.wireTag());
    assertEquals("CardanoDatabase", SignedEntityKind.CARDANO_DATABASE.wireTag());
    assertEquals("CardanoTransactions", SignedEntityKind.CARDANO_TRANSACTIONS.wireTag());
  }

  @Test
  void fromWireTagIsTheInverseOfWireTag() {
    for (SignedEntityKind k : SignedEntityKind.values()) {
      assertEquals(Optional.of(k), SignedEntityKind.fromWireTag(k.wireTag()));
    }
    assertTrue(SignedEntityKind.fromWireTag("CardanoImmutableFilesFull").isEmpty());
    assertTrue(SignedEntityKind.fromWireTag("CardanoBlocksTransactions").isEmpty());
  }
}
