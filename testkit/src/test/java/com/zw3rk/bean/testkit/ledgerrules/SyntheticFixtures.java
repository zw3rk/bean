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
package com.zw3rk.bean.testkit.ledgerrules;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Hand-built fixture JSON for the loader tests: a minimal valid fixture as a mutable map tree, a
 * serializer, and a temp data root holding two shared documents. No pragma file or byte is used;
 * every value here is made up for the test.
 */
final class SyntheticFixtures {

  private SyntheticFixtures() {}

  @SuppressWarnings("unchecked")
  static Map<String, Object> obj(String json) {
    return (Map<String, Object>) Json.parse(json);
  }

  static Map<String, Object> ratio(long n, long d) {
    return obj("{\"numerator\":" + n + ",\"denominator\":" + d + "}");
  }

  /** Inline protocol parameters with every one of the schema's 32 keys. */
  static Map<String, Object> params() {
    return obj(
        """
        {
          "min_fee_coefficient": 44,
          "min_fee_constant": 155381,
          "min_fee_reference_scripts": {
            "range": 25600,
            "base": {"numerator": 15, "denominator": 1},
            "multiplier": {"numerator": 12, "denominator": 10}
          },
          "min_utxo_deposit_coefficient": 4310,
          "max_block_body_size": 90112,
          "max_block_header_size": 1100,
          "max_transaction_size": 16384,
          "max_value_size": 5000,
          "max_reference_scripts_size": 204800,
          "stake_credential_deposit": 2000000,
          "stake_pool_deposit": 500000000,
          "stake_pool_retirement_epoch_bound": 18,
          "stake_pool_pledge_influence": {"numerator": 3, "denominator": 10},
          "min_stake_pool_cost": 340000000,
          "desired_number_of_stake_pools": 500,
          "monetary_expansion": {"numerator": 3, "denominator": 1000},
          "treasury_expansion": {"numerator": 2, "denominator": 10},
          "collateral_percentage": 150,
          "max_collateral_inputs": 3,
          "plutus_cost_models": {"plutus_v1": [1, 2, -3], "plutus_v2": [4, 5], "plutus_v3": [6]},
          "script_execution_prices": {
            "mem_price": {"numerator": 577, "denominator": 10000},
            "step_price": {"numerator": 721, "denominator": 10000000}
          },
          "max_execution_units_per_transaction": {"mem": 14000000, "steps": 10000000000},
          "max_execution_units_per_block": {"mem": 62000000, "steps": 20000000000},
          "stake_pool_voting_thresholds": {
            "motion_no_confidence": {"numerator": 51, "denominator": 100},
            "committee_normal": {"numerator": 51, "denominator": 100},
            "committee_no_confidence": {"numerator": 51, "denominator": 100},
            "hard_fork_initiation": {"numerator": 51, "denominator": 100},
            "security_voting_threshold": {"numerator": 51, "denominator": 100}
          },
          "constitutional_committee_min_size": 7,
          "constitutional_committee_max_term_length": 146,
          "governance_action_lifetime": 6,
          "governance_action_deposit": 100000000000,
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
            "treasury_withdrawal": {"numerator": 67, "denominator": 100}
          },
          "delegate_representative_deposit": 500000000,
          "delegate_representative_max_idle_time": 20,
          "version": {"major": 10, "minor": 0}
        }
        """);
  }

  /** An inline one-era (Conway) history starting at slot 0, epochs of 100 slots. */
  static Map<String, Object> eraHistory() {
    return obj(
        """
        {
          "stability_window": 30,
          "eras": [{
            "start": {"time": 0, "slot": 0, "epoch": 0},
            "end": null,
            "params": {"epoch_size_slots": 100, "slot_length": 1000, "era_name": "Conway"}
          }]
        }
        """);
  }

  /** A minimal valid fixture: inline history and parameters, empty state, expected Pass. */
  static Map<String, Object> fixture() {
    Map<String, Object> f = new LinkedHashMap<>();
    f.put("title", "synthetic");
    f.put("network", "preprod");
    f.put("era_history", eraHistory());
    f.put("protocol_parameters", params());
    f.put("initial_state", new LinkedHashMap<String, Object>());
    f.put("point", obj("{\"slot\": 7, \"transaction_index\": 0}"));
    f.put("transaction", "84a0");
    f.put("expected", "Pass");
    return f;
  }

  /** Serialize a map/list/scalar tree built from {@link Json} values to JSON text. */
  static String toJson(Object o) {
    StringBuilder b = new StringBuilder();
    write(b, o);
    return b.toString();
  }

  private static void write(StringBuilder b, Object o) {
    if (o == null) {
      b.append("null");
    } else if (o instanceof String s) {
      b.append(Json.quote(s));
    } else if (o instanceof Map<?, ?> m) {
      b.append('{');
      boolean first = true;
      for (Map.Entry<?, ?> e : m.entrySet()) {
        if (!first) {
          b.append(',');
        }
        first = false;
        b.append(Json.quote((String) e.getKey())).append(':');
        write(b, e.getValue());
      }
      b.append('}');
    } else if (o instanceof List<?> l) {
      b.append('[');
      for (int i = 0; i < l.size(); i++) {
        if (i > 0) {
          b.append(',');
        }
        write(b, l.get(i));
      }
      b.append(']');
    } else {
      b.append(o);
    }
  }

  /** A data root with {@code era-history/e.json} and {@code protocol-parameters/p.json}. */
  static Path root(Path dir) throws java.io.IOException {
    Files.createDirectories(dir.resolve("era-history"));
    Files.createDirectories(dir.resolve("protocol-parameters"));
    Files.createDirectories(dir.resolve("scenarios"));
    Files.writeString(dir.resolve("era-history/e.json"), toJson(eraHistory()));
    Files.writeString(dir.resolve("protocol-parameters/p.json"), toJson(params()));
    return dir;
  }

  static List<Object> list(Object... xs) {
    return new ArrayList<>(List.of(xs));
  }
}
