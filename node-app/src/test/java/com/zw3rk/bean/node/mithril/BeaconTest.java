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

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * {@link Beacon} wire-shape goldens: every variant's {@link Beacon#entityTypeJson()} is pinned
 * byte-for-byte against the four real shapes observed on the mainnet aggregator (research draft §2
 * item 6, {@code data/mithril/mainnet-certificates.json} and {@code
 * data/mithril/mainnet-cert-csd-658.json}, scratchpad, fetched 2026-10-04), and {@link
 * Beacon#parse} is checked as the exact inverse by round-tripping each golden through {@link
 * DiagnosticsJson#parse}.
 */
final class BeaconTest {

  // The real shapes, verbatim (interface freeze S0 reads the saved aggregator responses directly;
  // MW6 owns the committed shared vectors under src/test/resources/mithril/vectors/*, plan §5).
  // CSD/MSD provenance (REVIEW, corrected twice now): the saved mainnet-certificates.json listing
  // carries no CardanoStakeDistribution and no MithrilStakeDistribution entry — only CDB/CTx — so
  // neither of those is "one of those". CSD is real, from data/mithril/mainnet-cert-csd-658.json
  // (epoch 659's CSD-658 cert). MSD is GET /certificate/{hash} for the certificate_hash the
  // mainnet-artifact_mithril-stake-distributions.json listing's epoch-659 entry names, fetched
  // read-only 2026-10-04 and saved at data/mithril/mainnet-cert-msd-659.json: {"epoch":659,
  // "hash":"5baac7b9f...","signed_entity_type":{"MithrilStakeDistribution":659}}).
  private static final String MSD_WIRE = "{\"MithrilStakeDistribution\":659}";
  private static final String CSD_WIRE = "{\"CardanoStakeDistribution\":658}";
  private static final String CTX_WIRE = "{\"CardanoTransactions\":[659,14022599]}";
  private static final String CDB_WIRE =
      "{\"CardanoDatabase\":{\"epoch\":659,\"immutable_file_number\":9233}}";

  @Test
  void mithrilStakeDistributionWireShape() {
    Beacon b = new Beacon.MithrilStakeDistribution(659);
    assertEquals(SignedEntityKind.MITHRIL_STAKE_DISTRIBUTION, b.kind());
    assertEquals(MSD_WIRE, b.entityTypeJson());
  }

  @Test
  void cardanoStakeDistributionWireShape() {
    Beacon b = new Beacon.CardanoStakeDistribution(658);
    assertEquals(SignedEntityKind.CARDANO_STAKE_DISTRIBUTION, b.kind());
    assertEquals(CSD_WIRE, b.entityTypeJson());
  }

  @Test
  void cardanoTransactionsWireShape() {
    Beacon b = new Beacon.CardanoTransactions(659, 14022599);
    assertEquals(SignedEntityKind.CARDANO_TRANSACTIONS, b.kind());
    assertEquals(CTX_WIRE, b.entityTypeJson());
  }

  @Test
  void cardanoDatabaseWireShape() {
    Beacon b = new Beacon.CardanoDatabase(659, 9233);
    assertEquals(SignedEntityKind.CARDANO_DATABASE, b.kind());
    assertEquals(CDB_WIRE, b.entityTypeJson());
  }

  @Test
  void parseIsTheInverseOfEntityTypeJsonForAllFourRealShapes() {
    assertEquals(
        Optional.of(new Beacon.MithrilStakeDistribution(659)),
        Beacon.parse(DiagnosticsJson.parse(MSD_WIRE)));
    assertEquals(
        Optional.of(new Beacon.CardanoStakeDistribution(658)),
        Beacon.parse(DiagnosticsJson.parse(CSD_WIRE)));
    assertEquals(
        Optional.of(new Beacon.CardanoTransactions(659, 14022599)),
        Beacon.parse(DiagnosticsJson.parse(CTX_WIRE)));
    assertEquals(
        Optional.of(new Beacon.CardanoDatabase(659, 9233)),
        Beacon.parse(DiagnosticsJson.parse(CDB_WIRE)));
  }

  @Test
  void roundTripEveryVariantThroughItsOwnWireShape() {
    for (Beacon b :
        new Beacon[] {
          new Beacon.MithrilStakeDistribution(659),
          new Beacon.CardanoStakeDistribution(658),
          new Beacon.CardanoTransactions(659, 14022599),
          new Beacon.CardanoDatabase(659, 9233)
        }) {
      Object json = DiagnosticsJson.parse(b.entityTypeJson());
      assertEquals(Optional.of(b), Beacon.parse(json), "round-trip of " + b.entityTypeJson());
    }
  }

  @Test
  void parseOfAnUnknownOrOutOfScopeKindIsEmptyNotAThrow() {
    // CardanoImmutableFilesFull is no longer signed on mainnet (plan §1, closes OQ-2);
    // CardanoBlocksTransactions is preprod/preview-only and out of scope (plan §1, §7.7). Beacon
    // deliberately recognises neither, and must not throw when scanning a mixed certificate list.
    assertTrue(
        Beacon.parse(DiagnosticsJson.parse("{\"CardanoImmutableFilesFull\":\"abcd\"}")).isEmpty());
    assertTrue(
        Beacon.parse(DiagnosticsJson.parse("{\"CardanoBlocksTransactions\":[659,100]}")).isEmpty());
    assertTrue(Beacon.parse(DiagnosticsJson.parse("\"not-an-object\"")).isEmpty());
    assertTrue(Beacon.parse(DiagnosticsJson.parse("{}")).isEmpty());
  }
}
