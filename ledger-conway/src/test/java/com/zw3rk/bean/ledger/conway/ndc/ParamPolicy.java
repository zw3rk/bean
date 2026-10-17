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

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ndc.FixtureStateBuilder.UnsupportedFixture;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture;
import java.lang.reflect.RecordComponent;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Which fixture parameters bean applies, which it does not, and what that costs. Every key of the
 * fixture's protocol parameters (and the era history's {@code stability_window}) has one entry. An
 * {@code $override} is read from the document it overrides: the protocol parameters' keys from
 * {@link LedgerFixture#paramOverrides()}, the era history's from {@link
 * LedgerFixture#eraHistoryOverrides()}.
 *
 * <ul>
 *   <li>{@link Kind#APPLIED}: bean's ledger inputs carry the value.
 *   <li>{@link Kind#TOLERATED}: bean does not apply the value, the fixture is still run, and the
 *       report says so (reason, NDC gap, fixtures affected). Only the preset's value is tolerated:
 *       a fixture that {@code $override}s such a key is refused, because the author changed that
 *       parameter to provoke a rule bean does not have.
 *   <li>{@link Kind#ZERO_ONLY}: bean has no such term, so only the value 0 (identical to its
 *       absence) is tolerated; any other value is refused.
 * </ul>
 *
 * Anything not in the table, an override of a tolerated key, and a nonzero {@code
 * min_utxo_deposit_constant} make the fixture fail closed ({@link UnsupportedFixture}, reported as
 * {@code bean:Unsupported}); nothing is ever silently dropped. The table is checked against the
 * fixture model's own parameter components by {@code ParamPolicyTest}, so a key added to the model
 * without a decision here fails that test and, at run time, the fixtures that carry it.
 */
final class ParamPolicy {

  /** What bean does with a parameter. */
  enum Kind {
    APPLIED,
    TOLERATED,
    ZERO_ONLY
  }

  /**
   * One parameter's decision.
   *
   * @param key the JSON key
   * @param kind what bean does with it
   * @param reason why that is sound (for a tolerated key: why the verdict does not read it, or what
   *     rule is missing)
   * @param gap the NDC item for the missing rule, null when no tx-level rule reads the key
   */
  record Entry(String key, Kind kind, String reason, String gap) {}

  /** The era history key, which is not a protocol parameter. */
  static final String STABILITY_WINDOW = "stability_window";

  /**
   * The era history's other key. Bean applies it (epoch geometry and forecast horizon, constrained
   * to one open Conway era by {@link FixtureStateBuilder#conwayEra}), so overriding it is allowed.
   */
  static final String ERAS = "eras";

  private static final String NO_TX_RULE =
      "no verdict of a transaction-level rule (UTXO, UTXOW, UTXOS, LEDGER, CERTS, POOL, DELEG, GOV,"
          + " GOVCERT) depends on it at cardano-ledger a8202cd7f3 or"
          + " cardano-ledger-conway-1.22.1.0; ";

  /** The decision for every key, in a stable order. */
  static final Map<String, Entry> TABLE = table();

  private ParamPolicy() {}

  private static Map<String, Entry> table() {
    Map<String, Entry> t = new LinkedHashMap<>();
    for (String k :
        List.of(
            "min_fee_coefficient",
            "min_fee_constant",
            "min_utxo_deposit_coefficient",
            "max_block_body_size",
            "max_transaction_size",
            "max_value_size",
            "stake_credential_deposit",
            "stake_pool_deposit",
            "stake_pool_retirement_epoch_bound",
            "collateral_percentage",
            "max_collateral_inputs",
            "plutus_cost_models",
            "script_execution_prices",
            "max_execution_units_per_transaction",
            "max_execution_units_per_block",
            "governance_action_deposit",
            "delegate_representative_deposit")) {
      t.put(k, new Entry(k, Kind.APPLIED, "carried into ProtocolParams", null));
    }
    t.put(
        "min_fee_reference_scripts",
        new Entry(
            "min_fee_reference_scripts",
            Kind.APPLIED,
            "base is the per-byte price; range and multiplier must equal bean's fixed tier,"
                + " otherwise the fixture is refused (FixtureStateBuilder.protocolParams)",
            null));
    t.put(
        "max_reference_scripts_size",
        new Entry(
            "max_reference_scripts_size",
            Kind.APPLIED,
            "must equal the 204800 cap bean applies, otherwise the fixture is refused",
            null));
    t.put(
        "version",
        new Entry(
            "version",
            Kind.APPLIED,
            "major drives the protocol-version gates; minor is read by no rule",
            null));

    t.put(
        "min_stake_pool_cost",
        new Entry(
            "min_stake_pool_cost",
            Kind.TOLERATED,
            "bean has no minPoolCost (ProtocolParams has no field; the snapshot loader skips"
                + " index 13), so the POOL rule StakePoolCostTooLowPOOL (Pool.hs:252-256 at"
                + " a8202cd7f3, :256-260 at 1.22.1.0) does not exist. A pool registration below the"
                + " preset's cost is accepted: the NDC-4 gap behind 00110 and 00111",
            "NDC-4"));
    t.put(
        "min_utxo_deposit_constant",
        new Entry(
            "min_utxo_deposit_constant",
            Kind.ZERO_ONLY,
            "bean's minimum output value is coinsPerUtxoByte * (160 + size) with no constant term,"
                + " so 0 is identical to bean's rule and any other value is refused",
            null));
    tolerated(
        t,
        "max_block_header_size",
        "block-header rule (BHEAD), outside the single-transaction fixtures");
    tolerated(
        t,
        "stake_pool_pledge_influence",
        "reward calculation at the epoch boundary; POOL checks cost, deposit and retirement only");
    tolerated(t, "desired_number_of_stake_pools", "reward calculation at the epoch boundary");
    tolerated(t, "monetary_expansion", "reserve-to-reward movement at the epoch boundary");
    tolerated(t, "treasury_expansion", "treasury cut at the epoch boundary");
    tolerated(
        t,
        "stake_pool_voting_thresholds",
        "ratification at the epoch boundary; GOV only records votes");
    tolerated(
        t,
        "delegate_representative_voting_thresholds",
        "ratification at the epoch boundary; GOV only records votes");
    tolerated(
        t, "constitutional_committee_min_size", "ratification and enactment at the epoch boundary");
    tolerated(
        t,
        "constitutional_committee_max_term_length",
        "ratification and enactment at the epoch boundary");
    tolerated(
        t,
        "governance_action_lifetime",
        "only sets the expiry stored with a submitted proposal (Gov.hs:562 at a8202cd7f3, :574 at"
            + " 1.22.1.0), which is state");
    tolerated(
        t,
        "delegate_representative_max_idle_time",
        "only sets a DRep's stored expiry (GovCert.hs:189,290,292, Certs.hs:249, Ledger.hs:406 at"
            + " a8202cd7f3; :192,293,295, :245, :420 at 1.22.1.0), which is state");
    t.put(
        STABILITY_WINDOW,
        new Entry(
            STABILITY_WINDOW,
            Kind.TOLERATED,
            "era-history key, not a protocol parameter; bean takes its forecast horizon from the"
                + " era history's epoch geometry (FixtureStateBuilder.build). "
                + NO_TX_RULE
                + "Shelley Deleg.hs:344,439 (:309,402 at 1.22.1.0) reads it for the"
                + " genesis-delegation certificate, which Conway has none of",
            null));
    return Collections.unmodifiableMap(t);
  }

  private static void tolerated(Map<String, Entry> t, String key, String why) {
    t.put(key, new Entry(key, Kind.TOLERATED, NO_TX_RULE + why, null));
  }

  /**
   * The JSON keys of the fixture model's protocol parameters, derived from the record components of
   * {@link LedgerFixture.Params} ({@code minFeeCoefficient} to {@code min_fee_coefficient}).
   */
  static List<String> modelKeys() {
    List<String> keys = new ArrayList<>();
    for (RecordComponent c : LedgerFixture.Params.class.getRecordComponents()) {
      keys.add(snake(c.getName()));
    }
    return keys;
  }

  private static String snake(String camel) {
    StringBuilder sb = new StringBuilder();
    for (char ch : camel.toCharArray()) {
      if (Character.isUpperCase(ch)) {
        sb.append('_').append(Character.toLowerCase(ch));
      } else {
        sb.append(ch);
      }
    }
    return sb.toString();
  }

  /**
   * Refuse a fixture bean cannot run faithfully, using the shipped {@link #TABLE}.
   *
   * @return the unapplied keys this fixture carries (tolerated, or a zero constant); empty when
   *     none
   * @throws UnsupportedFixture on an unclassified key, an override of an unapplied key, or a
   *     nonzero {@code min_utxo_deposit_constant}
   */
  static List<Entry> requireSupported(LedgerFixture fx) {
    return requireSupported(fx, TABLE);
  }

  /** As {@link #requireSupported(LedgerFixture)} with an explicit table, for tests. */
  static List<Entry> requireSupported(LedgerFixture fx, Map<String, Entry> table) {
    String id = fx.id();
    List<Entry> carried = new ArrayList<>();
    Set<String> keys = new LinkedHashSet<>(modelKeys());
    // The constant is optional in the model: it is a key of the fixture only when present.
    if (fx.params().minUtxoDepositConstant().isEmpty()) {
      keys.remove("min_utxo_deposit_constant");
    }
    keys.add(STABILITY_WINDOW);
    for (String k : keys) {
      Entry e = table.get(k);
      if (e == null) {
        throw new UnsupportedFixture(
            id, "parameter " + k + " has no decision in the adapter's parameter table");
      }
      // The era history's key is overridden in the era history document, not in the parameters.
      boolean overridden =
          (k.equals(STABILITY_WINDOW) ? fx.eraHistoryOverrides() : fx.paramOverrides()).contains(k);
      switch (e.kind()) {
        case APPLIED:
          break;
        case ZERO_ONLY:
          if (fx.params().minUtxoDepositConstant().orElse(0L) != 0L) {
            throw new UnsupportedFixture(
                id,
                "min_utxo_deposit_constant "
                    + fx.params().minUtxoDepositConstant().getAsLong()
                    + " != 0, a term bean's minimum output value does not have");
          }
          carried.add(e);
          break;
        case TOLERATED:
          if (overridden) {
            throw new UnsupportedFixture(
                id,
                "$override of "
                    + k
                    + ", which bean does not apply ("
                    + (e.gap() != null ? e.gap() + " gap" : "read by no rule bean has")
                    + ")");
          }
          carried.add(e);
          break;
        default:
          throw new IllegalStateException(e.kind().name());
      }
    }
    // An era-history override of any other key is refused unless bean applies it: a key the table
    // does not decide has no decision, and a tolerated one is not applied.
    for (String k : fx.eraHistoryOverrides()) {
      if (k.equals(ERAS) || k.equals(STABILITY_WINDOW)) {
        continue; // eras: applied; stability_window: decided in the loop above
      }
      throw new UnsupportedFixture(
          id,
          "$override of era history key " + k + ", which has no decision in the parameter table");
    }
    return carried;
  }

  /**
   * Whether an unapplied key changes this fixture's verdict, that is whether the rule bean lacks
   * would fire for it. Only {@code min_stake_pool_cost} can: a pool registration whose cost is
   * below the fixture's minimum. {@code certs} are the transaction's own certificates.
   */
  static boolean affects(Entry e, LedgerFixture fx, List<Cert> certs) {
    if (e.gap() == null) {
      return false;
    }
    if (e.key().equals("min_stake_pool_cost")) {
      long min = fx.params().minStakePoolCost();
      for (Cert c : certs) {
        if (c instanceof Cert.PoolRegister p && p.cost() < min) {
          return true;
        }
      }
      return false;
    }
    throw new IllegalStateException("no affect rule for " + e.key());
  }
}
