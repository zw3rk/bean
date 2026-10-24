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
package com.zw3rk.bean.ledger.conway.ndc;

import com.zw3rk.bean.testkit.ledgerrules.FixtureLoader;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Hand-built ledger-rules fixtures for the adapter's unit tests. The shared documents and the
 * parameter values are made up for the tests (the numbers equal the well-known preprod values only
 * so assertions read naturally); no pragma file or byte is used.
 */
final class SyntheticLedgerFixtures {

  static final String ERA =
      """
      {"stability_window": 129600,
       "eras": [{"start": {"time": 0, "slot": 0, "epoch": 0}, "end": null,
                 "params": {"epoch_size_slots": 432000, "slot_length": 1000, "era_name": "Conway"}}]}
      """;

  static final String PARAMS =
      """
      {
        "min_fee_coefficient": 44, "min_fee_constant": 155381,
        "min_fee_reference_scripts": {"range": 25600,
          "base": {"numerator": 15, "denominator": 1},
          "multiplier": {"numerator": 12, "denominator": 10}},
        "min_utxo_deposit_coefficient": 4310,
        "max_block_body_size": 90112, "max_block_header_size": 1100,
        "max_transaction_size": 16384, "max_value_size": 5000,
        "max_reference_scripts_size": 204800,
        "stake_credential_deposit": 2000000, "stake_pool_deposit": 500000000,
        "stake_pool_retirement_epoch_bound": 18,
        "stake_pool_pledge_influence": {"numerator": 3, "denominator": 10},
        "min_stake_pool_cost": 340000000, "desired_number_of_stake_pools": 500,
        "monetary_expansion": {"numerator": 3, "denominator": 1000},
        "treasury_expansion": {"numerator": 2, "denominator": 10},
        "collateral_percentage": 150, "max_collateral_inputs": 3,
        "plutus_cost_models": {"plutus_v1": [1, 2, 3], "plutus_v2": [4, 5], "plutus_v3": [6]},
        "script_execution_prices": {
          "mem_price": {"numerator": 577, "denominator": 10000},
          "step_price": {"numerator": 721, "denominator": 10000000}},
        "max_execution_units_per_transaction": {"mem": 14000000, "steps": 10000000000},
        "max_execution_units_per_block": {"mem": 62000000, "steps": 20000000000},
        "stake_pool_voting_thresholds": {
          "motion_no_confidence": {"numerator": 51, "denominator": 100},
          "committee_normal": {"numerator": 51, "denominator": 100},
          "committee_no_confidence": {"numerator": 51, "denominator": 100},
          "hard_fork_initiation": {"numerator": 51, "denominator": 100},
          "security_voting_threshold": {"numerator": 51, "denominator": 100}},
        "constitutional_committee_min_size": 7,
        "constitutional_committee_max_term_length": 146,
        "governance_action_lifetime": 6, "governance_action_deposit": 100000000000,
        "delegate_representative_voting_thresholds": {
          "motion_no_confidence": {"numerator": 51, "denominator": 100},
          "committee_normal": {"numerator": 67, "denominator": 100},
          "committee_no_confidence": {"numerator": 67, "denominator": 100},
          "update_constitution": {"numerator": 6, "denominator": 10},
          "hard_fork_initiation": {"numerator": 75, "denominator": 100},
          "pp_network_group": {"numerator": 6, "denominator": 10},
          "pp_economic_group": {"numerator": 67, "denominator": 100},
          "pp_technical_group": {"numerator": 67, "denominator": 100},
          "pp_governance_group": {"numerator": 75, "denominator": 100},
          "treasury_withdrawal": {"numerator": 67, "denominator": 100}},
        "delegate_representative_deposit": 500000000, "delegate_representative_max_idle_time": 20,
        "version": {"major": 10, "minor": 0}
      }
      """;

  private SyntheticLedgerFixtures() {}

  /** A data root holding {@code era-history/e.json} and {@code protocol-parameters/p.json}. */
  static Path root(Path dir) throws IOException {
    Files.createDirectories(dir.resolve("era-history"));
    Files.createDirectories(dir.resolve("protocol-parameters"));
    Files.writeString(dir.resolve("era-history/e.json"), ERA);
    Files.writeString(dir.resolve("protocol-parameters/p.json"), PARAMS);
    return dir;
  }

  /**
   * A fixture at {@code slot} on {@code network} with the given era-history and protocol-parameter
   * JSON (inline documents or {@code $ref} objects).
   */
  static LedgerFixture fixture(
      Path root, String network, long slot, String eraJson, String paramsJson) {
    return fixture(root, network, slot, eraJson, paramsJson, "{}", "84a0");
  }

  /** As above, with an {@code initial_state} object and the transaction hex. */
  static LedgerFixture fixture(
      Path root,
      String network,
      long slot,
      String eraJson,
      String paramsJson,
      String initialStateJson,
      String txHex) {
    String json =
        "{\"network\":\""
            + network
            + "\",\"era_history\":"
            + eraJson
            + ",\"protocol_parameters\":"
            + paramsJson
            + ",\"initial_state\":"
            + initialStateJson
            + ",\"point\":{\"slot\":"
            + slot
            + ",\"transaction_index\":0},\"transaction\":\""
            + txHex
            + "\",\"expected\":\"Pass\"}";
    return FixtureLoader.parse("00001", json, root);
  }

  static final String ERA_REF = "{\"$ref\":\"common/era-history/e.json\"}";

  static String paramsRef(String overrideJson) {
    return "{\"$ref\":\"common/protocol-parameters/p.json\""
        + (overrideJson == null ? "" : ",\"$override\":" + overrideJson)
        + "}";
  }
}
