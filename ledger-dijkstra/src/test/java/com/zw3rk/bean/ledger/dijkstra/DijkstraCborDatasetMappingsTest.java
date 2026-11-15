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
package com.zw3rk.bean.ledger.dijkstra;

import static com.zw3rk.bean.ledger.dijkstra.DijkstraDatasetWrappers.*;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.testkit.cbordataset.EraContext;
import com.zw3rk.bean.testkit.cbordataset.RuleMapping;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import org.junit.jupiter.api.Test;

/**
 * The Dijkstra mappings of the CBOR dataset on hand-built bytes (no dataset byte is used): every
 * rule is mapped, each mapping accepts a minimal well-formed item of its rule and rejects a
 * malformed one with a declared rejection or the wrapper's own {@code WrapperRefusal} (a CRASH at
 * the harness, never a silent accept), so a mapping whose wrapper rejects everything or accepts
 * everything is caught here and not recorded as a bean divergence. The hand-built items are written
 * from the CDDL ({@code dijkstra.cddl} at ledger {@code 6176e413}), not from a corpus sample.
 */
class DijkstraCborDatasetMappingsTest {

  private static final Set<String> CORPUS_RULES =
      Set.of(
          "%constr<plutus_data>",
          "%multiasset<positive_coin>",
          "account_balance_interval",
          "account_balance_intervals",
          "addr_keyhash",
          "address",
          "alonzo_transaction_output",
          "anchor",
          "asset_name",
          "auxiliary_data",
          "auxiliary_data_array",
          "auxiliary_data_hash",
          "auxiliary_data_map",
          "auxiliary_scripts",
          "babbage_transaction_output",
          "big_int",
          "block",
          "block_body",
          "block_number",
          "bootstrap_witness",
          "bounded_bytes",
          "certificate",
          "coin",
          "committee_cold_credential",
          "committee_hot_credential",
          "constitution",
          "cost_models",
          "credential",
          "data",
          "datum_option",
          "dns_name",
          "drep",
          "drep_credential",
          "drep_voting_thresholds",
          "eb_announcement",
          "epoch",
          "ex_unit_prices",
          "ex_units",
          "gov_action",
          "gov_action_id",
          "guardrails_script_hash",
          "hash28",
          "hash32",
          "header",
          "header_body",
          "ipv4",
          "ipv6",
          "kes_period",
          "kes_vkey",
          "language",
          "major_protocol_version",
          "metadata",
          "metadatum",
          "mint",
          "native_script",
          "network_id",
          "nonnegative_interval",
          "nonzero_int64",
          "operational_cert",
          "plutus_data",
          "plutus_v1_script",
          "plutus_v2_script",
          "plutus_v3_script",
          "policy_id",
          "pool_keyhash",
          "pool_metadata",
          "pool_voting_thresholds",
          "positive_coin",
          "proposal_procedure",
          "protocol_param_update",
          "protocol_version",
          "redeemers",
          "relay",
          "reward_account",
          "script",
          "script_data_hash",
          "script_hash",
          "signature",
          "slot",
          "stake_credential",
          "sub_transaction_body",
          "transaction",
          "transaction_body",
          "transaction_id",
          "transaction_input",
          "transaction_output",
          "transaction_witness_set",
          "unit_interval",
          "url",
          "value",
          "vkey",
          "vkeywitness",
          "vote",
          "voter",
          "voting_procedure",
          "voting_procedures",
          "vrf_keyhash",
          "vrf_vkey",
          "withdrawals");

  private static final Map<String, RuleMapping> RULES = new TreeMap<>();

  static {
    for (RuleMapping m :
        DijkstraCborDatasetMappings.rules(new EraContext("dijkstra", "12.0", "hand-built"))) {
      assertEquals(null, RULES.put(m.rule(), m), "one mapping per rule: " + m.rule());
    }
  }

  // ---- hand-built items ----------------------------------------------------------------------

  /** A map header promising one entry, then the key and no value: not one CBOR item. */
  private static final byte[] TRUNCATED = {(byte) 0xa1, 0x00};

  private static byte[] headerBody() {
    return arr(
        uint(1), // block_number
        uint(2), // slot
        NIL, // prev_hash
        bstr(fill(32, 0x41)), // issuer_vkey
        bstr(fill(32, 0x42)), // vrf_vkey
        arr(bstr(fill(64, 0x43)), bstr(fill(80, 0x44))), // vrf_cert
        uint(1), // block_body_size
        bstr(fill(32, 0x45)), // block_body_hash
        arr(bstr(fill(32, 0x46)), uint(0), uint(0), bstr(fill(64, 0x47))), // operational_cert
        arr(uint(12), uint(0)), // protocol_version
        new byte[] {(byte) 0xf4}, // block_body_contains_leios_cert = false
        NIL); // eb_announcement
  }

  private static byte[] header() {
    return arr(headerBody(), bstr(fill(448, 0x48)));
  }

  private static byte[] blockBody() {
    return arr(NIL, EMPTY_ARRAY, NIL, NIL); // invalid_transactions, transactions, leios, peras
  }

  private static byte[] cert() {
    return arr(uint(2), keyHashCredential(), bstr(H28)); // delegation_to_stake_pool_cert
  }

  private static byte[] proposal() {
    return arr(uint(0), bstr(H29), arr(uint(6)), anchor()); // info_action
  }

  private static byte[] vote() {
    return arr(uint(0), NIL);
  }

  /** The two items of each rule: a well-formed one and a malformed one. */
  private static byte[][] items(String rule) {
    byte[] unknownTag = arr(uint(9));
    byte[] rat01 = new byte[] {(byte) 0xd8, 0x1e, (byte) 0x82, 0x00, 0x01};
    return switch (rule) {
      case "%constr<plutus_data>" ->
          new byte[][] {concat(new byte[] {(byte) 0xd8, 0x79}, EMPTY_ARRAY), uint(0)};
      case "%multiasset<positive_coin>" ->
          new byte[][] {
            map(bstr(H28), map(bstr(new byte[] {0x61}), uint(1))),
            map(bstr(H28), map(bstr(new byte[] {0x61}), uint(0)))
          };
      case "account_balance_interval" -> new byte[][] {arr(uint(1), NIL), arr(NIL, NIL)};
      case "account_balance_intervals" ->
          new byte[][] {map(bstr(H29), arr(uint(1), NIL)), EMPTY_MAP};
      case "addr_keyhash", "guardrails_script_hash", "hash28", "policy_id", "pool_keyhash",
          "script_hash" ->
          new byte[][] {bstr(H28), bstr(H32)};
      case "address" ->
          new byte[][] {bstr(concat(new byte[] {0x60}, H28)), bstr(H28)};
      case "reward_account" -> new byte[][] {bstr(H29), bstr(H28)};
      case "alonzo_transaction_output" ->
          new byte[][] {arr(bstr(ADDR29), uint(0)), map(uint(0), bstr(ADDR29), uint(1), uint(0))};
      case "anchor" -> new byte[][] {anchor(), arr(text("a"), bstr(H28))};
      case "pool_metadata" -> new byte[][] {anchor(), EMPTY_ARRAY};
      case "asset_name" -> new byte[][] {bstr(new byte[] {0x61}), bstr(fill(33, 0x61))};
      case "auxiliary_data" -> new byte[][] {EMPTY_MAP, uint(1)};
      case "auxiliary_data_array" ->
          new byte[][] {arr(EMPTY_MAP, EMPTY_ARRAY), EMPTY_MAP};
      case "auxiliary_data_hash", "hash32", "kes_vkey", "script_data_hash", "transaction_id",
          "vkey", "vrf_keyhash", "vrf_vkey" ->
          new byte[][] {bstr(H32), bstr(H28)};
      case "auxiliary_data_map" ->
          new byte[][] {concat(new byte[] {(byte) 0xd9, 0x01, 0x03}, EMPTY_MAP), EMPTY_MAP};
      case "auxiliary_scripts" -> new byte[][] {EMPTY_ARRAY, uint(0)};
      case "babbage_transaction_output" ->
          new byte[][] {map(uint(0), bstr(ADDR29), uint(1), uint(0)), arr(bstr(ADDR29), uint(0))};
      case "big_int" -> new byte[][] {uint(0), EMPTY_MAP};
      case "block" -> new byte[][] {arr(header(), blockBody()), uint(1)};
      case "block_body" -> new byte[][] {blockBody(), uint(1)};
      case "block_number", "coin", "epoch", "kes_period", "slot" ->
          new byte[][] {uint(0), EMPTY_MAP};
      case "bootstrap_witness" ->
          new byte[][] {
            arr(bstr(H32), bstr(fill(64, 0x41)), bstr(H32), bstr(new byte[] {(byte) 0xa0})),
            EMPTY_ARRAY
          };
      case "bounded_bytes" -> new byte[][] {bstr(new byte[] {0x01}), bstr(fill(65, 0x01))};
      case "certificate" -> new byte[][] {cert(), arr(uint(0), keyHashCredential())};
      case "committee_cold_credential", "committee_hot_credential", "credential", "drep_credential",
          "stake_credential" ->
          new byte[][] {keyHashCredential(), arr(uint(2), bstr(H28))};
      case "voter" -> new byte[][] {keyHashCredential(), arr(uint(5), bstr(H28))};
      case "constitution" -> new byte[][] {arr(anchor(), NIL), EMPTY_ARRAY};
      case "cost_models" ->
          new byte[][] {map(uint(0), arr(uint(1))), TRUNCATED};
      case "data" -> new byte[][] {cborInCbor(uint(0)), uint(0)};
      case "datum_option" -> new byte[][] {arr(uint(0), bstr(H32)), arr(uint(2), bstr(H32))};
      case "dns_name", "url" -> new byte[][] {text("a"), uint(0)};
      case "drep" -> new byte[][] {arr(uint(2)), unknownTag};
      case "drep_voting_thresholds" ->
          new byte[][] {
            arr(rat01, rat01, rat01, rat01, rat01, rat01, rat01, rat01, rat01, rat01), EMPTY_ARRAY
          };
      case "eb_announcement" -> new byte[][] {arr(bstr(H32), uint(1)), NIL};
      case "ex_unit_prices" -> new byte[][] {arr(rat01, rat01), EMPTY_ARRAY};
      case "ex_units" -> new byte[][] {arr(uint(0), uint(0)), arr(uint(0))};
      case "gov_action" -> new byte[][] {arr(uint(6)), arr(uint(7))};
      case "gov_action_id", "transaction_input" ->
          new byte[][] {arr(bstr(H32), uint(0)), arr(bstr(H28), uint(0))};
      case "header" -> new byte[][] {header(), uint(1)};
      case "header_body" -> new byte[][] {headerBody(), uint(1)};
      case "ipv4" -> new byte[][] {bstr(fill(4, 1)), bstr(fill(3, 1))};
      case "ipv6" -> new byte[][] {bstr(fill(16, 1)), bstr(fill(15, 1))};
      case "language", "network_id", "vote" -> new byte[][] {uint(0), uint(99)};
      case "major_protocol_version" -> new byte[][] {uint(12), uint(99)};
      case "metadata" -> new byte[][] {EMPTY_MAP, EMPTY_ARRAY};
      case "metadatum" -> new byte[][] {uint(0), bstr(fill(65, 1))};
      case "mint" ->
          new byte[][] {map(bstr(H28), map(bstr(new byte[0]), uint(1))), map(bstr(H28), EMPTY_MAP)};
      case "native_script" -> new byte[][] {arr(uint(0), bstr(H28)), unknownTag};
      case "nonnegative_interval", "unit_interval" ->
          new byte[][] {rat01, ZERO_DENOMINATOR_RATIONAL};
      case "nonzero_int64" -> new byte[][] {uint(1), uint(0)};
      case "operational_cert" ->
          new byte[][] {arr(bstr(H32), uint(0), uint(0), bstr(fill(64, 0x47))), EMPTY_ARRAY};
      case "plutus_data" -> new byte[][] {uint(1), concat(uint(1), uint(2))};
      case "plutus_v1_script", "plutus_v2_script", "plutus_v3_script" ->
          new byte[][] {bstr(new byte[] {0x01}), uint(0)};
      case "pool_voting_thresholds" ->
          new byte[][] {arr(rat01, rat01, rat01, rat01, rat01), EMPTY_ARRAY};
      case "positive_coin" -> new byte[][] {uint(1), uint(0)};
      case "proposal_procedure" ->
          new byte[][] {proposal(), arr(uint(0), bstr(H29), arr(uint(7)), anchor())};
      case "protocol_param_update" ->
          new byte[][] {map(uint(0), uint(1)), TRUNCATED};
      case "protocol_version" -> new byte[][] {arr(uint(12), uint(0)), arr(uint(99), uint(0))};
      case "redeemers" ->
          new byte[][] {
            map(arr(uint(0), uint(0)), arr(uint(1), arr(uint(0), uint(0)))), EMPTY_ARRAY
          };
      case "relay" -> new byte[][] {arr(uint(2), text("a")), arr(uint(2), uint(1))};
      case "script" ->
          new byte[][] {
            arr(uint(0), arr(uint(0), bstr(H28))),
            concat(arr(uint(0), arr(uint(0), bstr(H28))), uint(0))
          };
      case "signature" -> new byte[][] {bstr(fill(64, 0x41)), bstr(H32)};
      case "sub_transaction_body" ->
          new byte[][] {
            map(uint(0), EMPTY_ARRAY, uint(1), EMPTY_ARRAY),
            map(uint(0), EMPTY_ARRAY, uint(1), EMPTY_ARRAY, uint(2), uint(0)) // fee is forbidden
          };
      case "transaction" -> new byte[][] {txWithBody(body()), arr(body())};
      case "transaction_body" -> new byte[][] {body(), EMPTY_MAP};
      case "transaction_output" -> new byte[][] {arr(bstr(ADDR29), uint(0)), arr(uint(0))};
      case "transaction_witness_set" -> new byte[][] {EMPTY_MAP, map(uint(99), EMPTY_ARRAY)};
      case "value" -> new byte[][] {uint(5), text("a")};
      case "vkeywitness" -> new byte[][] {arr(bstr(H32), bstr(fill(64, 0x41))), EMPTY_ARRAY};
      case "voting_procedure" -> new byte[][] {vote(), arr(uint(3), NIL)};
      case "voting_procedures" ->
          new byte[][] {
            map(arr(uint(0), bstr(H28)), map(arr(bstr(H32), uint(0)), vote())), uint(1)
          };
      case "withdrawals" -> new byte[][] {map(bstr(H29), uint(0)), uint(0)};
      default -> throw new AssertionError("no hand-built items for " + rule);
    };
  }

  // ---- tests ---------------------------------------------------------------------------------

  @Test
  void everyCorpusRuleHasExactlyOneMappingAndNoneIsUnmapped() {
    assertEquals(CORPUS_RULES, RULES.keySet());
    List<String> unmapped =
        RULES.values().stream()
            .filter(m -> m.state() == RuleMapping.State.UNMAPPED)
            .map(RuleMapping::rule)
            .toList();
    assertTrue(unmapped.isEmpty(), "CBD-D maps all 31 rules; still unmapped: " + unmapped);
  }

  @Test
  void everyMappedRuleCitesAFileAndLineAndADecodeOnlyOneStatesItsReason() {
    for (RuleMapping m : RULES.values()) {
      assertTrue(m.entryPoint().matches("(?s).*\\.java:\\d+.*"), m.rule() + ": " + m.entryPoint());
      if (m.state() == RuleMapping.State.DECODE_ONLY) {
        assertTrue(m.reason().length() > 20, m.rule() + ": reason");
      }
    }
  }

  @Test
  void aWellFormedItemOfEveryRuleIsAcceptedAndReEncodedWhereTheRuleRoundTrips() throws Throwable {
    for (RuleMapping m : RULES.values()) {
      byte[] good = items(m.rule())[0];
      byte[] again;
      try {
        again = m.codec().run(good);
      } catch (Throwable t) {
        throw new AssertionError(m.rule() + ": a well-formed item was refused: " + t, t);
      }
      if (m.state() == RuleMapping.State.ROUND_TRIP) {
        assertNotNull(again, m.rule() + ": a ROUND_TRIP codec returns bytes");
      } else {
        assertEquals(null, again, m.rule() + ": a DECODE_ONLY codec returns null");
      }
      if (m.hashed() && m.state() == RuleMapping.State.ROUND_TRIP) {
        assertArrayEquals(good, again, m.rule() + ": a hashed rule keeps the exact bytes");
      }
    }
  }

  @Test
  void aMalformedItemOfEveryRuleIsRefusedByTheDecoderOrTheWrapperNeverAnUnexpectedCrash() {
    for (RuleMapping m : RULES.values()) {
      byte[] bad = items(m.rule())[1];
      Throwable t = assertThrows(Throwable.class, () -> m.codec().run(bad), m.rule());
      assertTrue(
          m.isDeclaredRejection(t) || t instanceof DijkstraDatasetWrappers.WrapperRefusal,
          m.rule() + ": a declared rejection or a wrapper refusal, got " + t);
    }
  }

  @Test
  void aSampleWithBytesAfterTheItemIsRefused() {
    for (RuleMapping m : RULES.values()) {
      byte[] good = items(m.rule())[0];
      byte[] trailing = concat(good, uint(0));
      Throwable t = assertThrows(Throwable.class, () -> m.codec().run(trailing), m.rule());
      assertTrue(
          m.isDeclaredRejection(t) || t instanceof DijkstraDatasetWrappers.WrapperRefusal,
          m.rule() + ": a declared rejection or a wrapper refusal, got " + t);
    }
  }

  @Test
  void theMappingsAreNotOneMappingRunTwice() {
    // A mapping that ignored its wrapper (say, always decoding the same transaction) would accept
    // the malformed item of every rule; the test above proves it does not, and this one proves the
    // codecs differ: an item of one rule is refused by another rule's mapping.
    Set<String> refused = new HashSet<>();
    byte[] certificate = items("certificate")[0];
    for (RuleMapping m : RULES.values()) {
      try {
        m.codec().run(certificate);
      } catch (Throwable t) {
        refused.add(m.rule());
      }
    }
    assertNotEquals(0, refused.size());
    assertTrue(refused.size() < RULES.size(), "a certificate is accepted by its own rule");
  }

  // ---- the block rules: the Dijkstra decoder judges what the Conway decoder refuses ------------

  /** {@code {0: [input], 1: [output]}}: a {@code sub_transaction_body}. */
  private static byte[] subBody() {
    return map(
        uint(0),
        arr(arr(bstr(H32), uint(0))),
        uint(1),
        arr(map(uint(0), bstr(concat(new byte[] {0x00}, fill(56, 0))), uint(1), uint(1))));
  }

  /** A top-level body with {@code 23: [[sub_body, {}, nil]]}, which only the Dijkstra era has. */
  private static byte[] hierarchyBody() {
    return map(
        uint(0),
        EMPTY_ARRAY,
        uint(1),
        EMPTY_ARRAY,
        uint(2),
        uint(0),
        uint(23),
        arr(arr(subBody(), EMPTY_MAP, NIL)));
  }

  /** A prototype-2026w35 body of one {@code [body, {}, nil]}. */
  private static byte[] blockBodyOf(byte[] transactionBody) {
    return arr(NIL, arr(arr(transactionBody, EMPTY_MAP, NIL)), NIL, NIL);
  }

  /**
   * A block whose transaction the Conway decoder refuses and the Dijkstra decoder reads is one the
   * node keeps, so both block rules ACCEPT it. The mappings pass the judge the node arms ({@code
   * DijkstraTxLevels.INSTANCE}); under the default of a process that armed none ({@code
   * TxLevelProjection.CONWAY}) the Conway refusal would stand and every valid sample with a {@code
   * sub_transactions} hierarchy would read as a refusal the node does not make.
   */
  @Test
  void aBlockWhoseHierarchyTheDijkstraDecoderReadsIsAcceptedByBothBlockRules() throws Throwable {
    byte[] body = blockBodyOf(hierarchyBody());
    assertEquals(null, RULES.get("block_body").codec().run(body), "block_body");
    assertEquals(null, RULES.get("block").codec().run(arr(header(), body)), "block");
  }

  /**
   * A transaction neither decoder reads refuses the block, as the Haskell decoder fails the whole
   * body (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/BlockBody/Internal.hs:198-201}): the mapping
   * reports a declared rejection, not an accepted block with a transaction left undecoded.
   */
  @Test
  void aBlockWithATransactionNoDecoderReadsIsRefusedByBothBlockRules() {
    // body key 99: no era assigns it
    byte[] body = blockBodyOf(bodyWith(99, uint(0)));
    for (String rule : List.of("block_body", "block")) {
      RuleMapping m = RULES.get(rule);
      byte[] sample = rule.equals("block") ? arr(header(), body) : body;
      Throwable t = assertThrows(Throwable.class, () -> m.codec().run(sample), rule);
      assertTrue(m.isDeclaredRejection(t), rule + ": a declared rejection, got " + t);
    }
  }

  // ---- CBD-D round 2: verdict from the wire path, production re-encoders, rethrown failures ----

  private static final byte[] ZERO_DENOMINATOR_RATIONAL =
      concat(new byte[] {(byte) 0xd8, 0x1e}, arr(uint(1), uint(0)));

  @Test
  void protocolParamUpdateTakesItsVerdictFromTheWirePathAndTheWirePathTypesTheUpdate()
      throws Throwable {
    // Key 10 (rho) with a zero denominator: DecCBOR (PParamsUpdate era) refuses it while the body
    // is decoded (Plain.hs:159-168 / DecCBOR.hs:263-272). The grammar walk types the update
    // (PParamUpdateGrammar, T2-I), so the wire path refuses it, as the Haskell decoder does.
    byte[] update = map(uint(10), ZERO_DENOMINATOR_RATIONAL);
    assertThrows(Throwable.class, () -> RULES.get("protocol_param_update").codec().run(update));
  }

  @Test
  void protocolParamUpdateAndCostModelsRoundTripThroughAProductionEncoder() {
    assertEquals(
        RuleMapping.State.ROUND_TRIP, RULES.get("protocol_param_update").state(), "ppu state");
    assertEquals(RuleMapping.State.ROUND_TRIP, RULES.get("cost_models").state(), "cost_models");
  }

  @Test
  void costModelsAreEmbeddedAsKey18OfAParameterChangeAndTheVerdictIsTheWirePath() throws Throwable {
    // A cost model whose parameter is not an Int64 is refused while the update is decoded
    // (CostModels.hs:302-316, Map Word8 [Int64]); the grammar walk types key 18 (T2-I), so the wire
    // path refuses it.
    byte[] notIntegers = map(uint(0), arr(text("a")));
    RuleMapping m = RULES.get("cost_models");
    assertThrows(Throwable.class, () -> m.codec().run(notIntegers));
    assertThrows(Throwable.class, () -> m.codec().run(TRUNCATED));
  }

  @Test
  void theFiveRulesWithAProductionStockEncoderRoundTrip() throws Throwable {
    for (String rule :
        List.of("credential", "gov_action", "proposal_procedure", "relay", "transaction_output")) {
      RuleMapping m = RULES.get(rule);
      assertEquals(RuleMapping.State.ROUND_TRIP, m.state(), rule);
      assertNotNull(m.codec().run(items(rule)[0]), rule);
    }
    assertArrayEquals(
        keyHashCredential(), RULES.get("credential").codec().run(keyHashCredential()));
  }

  @Test
  void theWrapperRefusingASampleIsACrashNeverARejection() {
    RuleMapping m = RULES.get("script");
    for (byte[] bad : new byte[][] {new byte[] {(byte) 0x82, 0x01}, new byte[] {0x01, 0x02}}) {
      Throwable t =
          assertThrows(
              Throwable.class, () -> DijkstraDatasetWrappers.oneItem(bad), "wrapper refusal");
      assertTrue(t instanceof DijkstraDatasetWrappers.WrapperRefusal, "got " + t);
      assertTrue(!m.isDeclaredRejection(t), "a wrapper refusal must not count as a REJECT");
    }
    assertArrayEquals(keyHashCredential(), DijkstraDatasetWrappers.oneItem(keyHashCredential()));
  }

  @Test
  void theMappingsRefuseAProtocolMajorOtherThanTwelve() {
    assertThrows(
        IllegalArgumentException.class,
        () -> DijkstraCborDatasetMappings.rules(new EraContext("dijkstra", "11.0", "hand-built")));
  }
}
