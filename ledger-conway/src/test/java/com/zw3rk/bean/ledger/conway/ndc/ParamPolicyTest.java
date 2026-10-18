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

import static com.zw3rk.bean.ledger.conway.ndc.SyntheticLedgerFixtures.ERA_REF;
import static com.zw3rk.bean.ledger.conway.ndc.SyntheticLedgerFixtures.PARAMS;
import static com.zw3rk.bean.ledger.conway.ndc.SyntheticLedgerFixtures.fixture;
import static com.zw3rk.bean.ledger.conway.ndc.SyntheticLedgerFixtures.paramsRef;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.ndc.FixtureStateBuilder.UnsupportedFixture;
import com.zw3rk.bean.ledger.conway.ndc.ParamPolicy.Entry;
import com.zw3rk.bean.ledger.conway.ndc.ParamPolicy.Kind;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture;
import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.Collectors;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * NDC-R3: the decision for every fixture parameter bean does not apply. Positive: the shared preset
 * (which carries values bean does not apply) runs, and the tolerated keys are reported. Negative:
 * an override of such a key, a nonzero {@code min_utxo_deposit_constant} and a key without a
 * decision fail closed. Inputs are hand-built; no pragma byte is used.
 */
final class ParamPolicyTest {

  @TempDir Path tmp;
  Path root;

  @BeforeEach
  void setUp() throws IOException {
    root = SyntheticLedgerFixtures.root(tmp);
  }

  private LedgerFixture ref(String override) {
    return fixture(root, "preprod", 0, ERA_REF, paramsRef(override));
  }

  /** The shared era history with the given {@code $override} (null for none), preset parameters. */
  private LedgerFixture eraRef(String override) {
    return fixture(
        root,
        "preprod",
        0,
        "{\"$ref\":\"common/era-history/e.json\""
            + (override == null ? "" : ",\"$override\":" + override)
            + "}",
        paramsRef(null));
  }

  private LedgerFixture inline(String params) {
    return fixture(root, "preprod", 0, ERA_REF, params);
  }

  private static UnsupportedFixture refused(Runnable r, String fragment) {
    UnsupportedFixture e = assertThrows(UnsupportedFixture.class, r::run);
    assertTrue(e.getMessage().contains(fragment), e.getMessage());
    return e;
  }

  /** A valid JSON value for each tolerated key, for the override tests. */
  private static final Map<String, String> SAMPLE = samples();

  private static Map<String, String> samples() {
    String ratio = "{\"numerator\":1,\"denominator\":2}";
    String pool =
        "{\"motion_no_confidence\":R,\"committee_normal\":R,\"committee_no_confidence\":R,"
            + "\"hard_fork_initiation\":R,\"security_voting_threshold\":R}";
    String drep =
        "{\"motion_no_confidence\":R,\"committee_normal\":R,\"committee_no_confidence\":R,"
            + "\"update_constitution\":R,\"hard_fork_initiation\":R,\"pp_network_group\":R,"
            + "\"pp_economic_group\":R,\"pp_technical_group\":R,\"pp_governance_group\":R,"
            + "\"treasury_withdrawal\":R}";
    Map<String, String> m = new LinkedHashMap<>();
    m.put("max_block_header_size", "1");
    m.put("stake_pool_pledge_influence", ratio);
    m.put("desired_number_of_stake_pools", "1");
    m.put("monetary_expansion", ratio);
    m.put("treasury_expansion", ratio);
    m.put("stake_pool_voting_thresholds", pool.replace("R", ratio));
    m.put("delegate_representative_voting_thresholds", drep.replace("R", ratio));
    m.put("constitutional_committee_min_size", "1");
    m.put("constitutional_committee_max_term_length", "1");
    m.put("governance_action_lifetime", "1");
    m.put("delegate_representative_max_idle_time", "1");
    return m;
  }

  // ---- the table is complete -----------------------------------------------------------------

  @Test
  void theTableDecidesExactlyTheModelsParametersAndTheStabilityWindow() {
    Set<String> expected = new TreeSet<>(ParamPolicy.modelKeys());
    expected.add(ParamPolicy.STABILITY_WINDOW);
    assertEquals(expected, new TreeSet<>(ParamPolicy.TABLE.keySet()));
    assertEquals(33, ParamPolicy.modelKeys().size(), "the 32 schema keys and the extra constant");
    for (Entry e : ParamPolicy.TABLE.values()) {
      assertEquals(e.key(), ParamPolicy.TABLE.get(e.key()).key());
      assertNotNull(e.reason());
      assertFalse(e.reason().isBlank(), e.key());
    }
  }

  /**
   * NDC-4: {@code min_stake_pool_cost} is applied (ProtocolParams.minPoolCost), so no parameter
   * names a missing transaction-level rule any more.
   */
  @Test
  void theMinimumPoolCostIsAppliedAndNoEntryNamesAnNdcGap() {
    Entry cost = ParamPolicy.TABLE.get("min_stake_pool_cost");
    assertEquals(Kind.APPLIED, cost.kind());
    assertTrue(cost.reason().contains("StakePoolCostTooLowPOOL"));
    for (Entry e : ParamPolicy.TABLE.values()) {
      assertNull(e.gap(), e.key());
    }
  }

  /** The preset's 340,000,000 reaches ProtocolParams, and an override of it is applied. */
  @Test
  void theBuiltProtocolParamsCarryTheFixturesMinimumPoolCost() {
    assertEquals(340_000_000L, FixtureStateBuilder.build(ref(null)).pparams().minPoolCost());
    assertEquals(
        1L, FixtureStateBuilder.build(ref("{\"min_stake_pool_cost\":1}")).pparams().minPoolCost());
    assertEquals(
        List.of(),
        ParamPolicy.requireSupported(ref("{\"min_stake_pool_cost\":1}")).stream()
            .filter(e -> e.key().equals("min_stake_pool_cost"))
            .toList(),
        "an applied key is not reported as unapplied");
  }

  // ---- positive: the preset's unapplied values are tolerated and reported --------------------

  @Test
  void thePresetRunsAndEveryUnappliedValueItCarriesIsReported() {
    List<Entry> carried = ParamPolicy.requireSupported(ref(null));
    Set<String> keys =
        carried.stream().map(Entry::key).collect(Collectors.toCollection(TreeSet::new));
    Set<String> tolerated = new TreeSet<>(SAMPLE.keySet());
    tolerated.add(ParamPolicy.STABILITY_WINDOW);
    assertEquals(tolerated, keys);
    // The same fixture builds.
    FixtureStateBuilder.build(ref(null));
  }

  @Test
  void everyToleratedParameterHasAnOverrideSample() {
    Set<String> tolerated =
        ParamPolicy.TABLE.values().stream()
            .filter(e -> e.kind() == Kind.TOLERATED)
            .map(Entry::key)
            .filter(k -> !k.equals(ParamPolicy.STABILITY_WINDOW))
            .collect(Collectors.toCollection(TreeSet::new));
    assertEquals(tolerated, new TreeSet<>(SAMPLE.keySet()));
  }

  @Test
  void appliedOverridesStayAllowed() {
    ParamPolicy.requireSupported(ref("{\"max_transaction_size\":200}"));
    ParamPolicy.requireSupported(ref("{\"version\":{\"major\":11,\"minor\":0}}"));
  }

  // ---- negative: an override of an unapplied key is refused ----------------------------------

  @Test
  void anOverrideOfAnyUnappliedKeyIsRefusedAndNamed() {
    for (Map.Entry<String, String> s : SAMPLE.entrySet()) {
      LedgerFixture fx = ref("{\"" + s.getKey() + "\":" + s.getValue() + "}");
      refused(() -> ParamPolicy.requireSupported(fx), "$override of " + s.getKey());
      refused(() -> FixtureStateBuilder.build(fx), s.getKey());
    }
  }

  // ---- the era history's own $override (the stability_window) --------------------------------

  @Test
  void anEraHistoryOverrideOfTheStabilityWindowIsRefusedAndNamed() {
    LedgerFixture fx = eraRef("{\"stability_window\":1}");
    assertEquals(Set.of("stability_window"), fx.eraHistoryOverrides());
    assertEquals(Set.of(), fx.paramOverrides());
    refused(() -> ParamPolicy.requireSupported(fx), "$override of stability_window");
    refused(() -> FixtureStateBuilder.build(fx), "stability_window");
    // Overriding it to the preset's own value is still an override of an unapplied key: refused.
    refused(
        () -> ParamPolicy.requireSupported(eraRef("{\"stability_window\":129600}")),
        "$override of stability_window");
  }

  @Test
  void anEraHistoryOverrideReachesTheReportAsUnsupportedNeverAPass() {
    LedgerFixture fx = eraRef("{\"stability_window\":1}");
    FixtureRunner.Observed o = FixtureRunner.run(fx);
    assertEquals(FixtureRunner.Outcome.UNSUPPORTED, o.outcome());
    PredicateMapping.Named named = PredicateMapping.name(o, PredicateMapping.Facts.NONE);
    assertEquals("bean:Unsupported", named.full());
    assertFalse(PredicateMapping.matches(fx.expected(), o.outcome(), named));
  }

  @Test
  void aParameterOverrideDoesNotCountAsAnEraHistoryOverrideNorTheOtherWayRound() {
    // An applied parameter override and the untouched preset's tolerated stability window run.
    ParamPolicy.requireSupported(ref("{\"max_transaction_size\":200}"));
    assertTrue(
        ParamPolicy.requireSupported(eraRef(null)).stream()
            .anyMatch(e -> e.key().equals(ParamPolicy.STABILITY_WINDOW)));
    // A tolerated parameter override is refused although the era history is not overridden.
    refused(
        () -> ParamPolicy.requireSupported(ref("{\"max_block_header_size\":1}")),
        "$override of max_block_header_size");
  }

  @Test
  void anEraHistoryOverrideOfTheErasIsAppliedNotRefused() {
    // bean reads the eras (epoch geometry, horizon); conwayEra still limits them to one open Conway
    // era.
    String eras =
        "{\"eras\":[{\"start\":{\"time\":0,\"slot\":0,\"epoch\":0},\"end\":null,"
            + "\"params\":{\"epoch_size_slots\":100,\"slot_length\":1000,\"era_name\":\"Conway\"}}]}";
    LedgerFixture fx = eraRef(eras);
    assertEquals(Set.of("eras"), fx.eraHistoryOverrides());
    ParamPolicy.requireSupported(fx);
    assertEquals(100, fx.eraHistory().eras().get(0).epochSizeSlots());
    FixtureStateBuilder.build(fx);
    // Both keys overridden: the unapplied one is still refused.
    refused(
        () ->
            ParamPolicy.requireSupported(
                eraRef(eras.replace("{\"eras\"", "{\"stability_window\":1,\"eras\""))),
        "$override of stability_window");
  }

  @Test
  void theRefusalNamesTheFixtureAndTheKey() {
    UnsupportedFixture e =
        refused(
            () -> ParamPolicy.requireSupported(ref("{\"max_block_header_size\":1}")),
            "max_block_header_size");
    assertTrue(e.getMessage().contains("fixture 00001"), e.getMessage());
  }

  // ---- negative: min_utxo_deposit_constant ---------------------------------------------------

  private static String withConstant(String value) {
    return PARAMS.replace(
        "\"min_fee_constant\": 155381,",
        "\"min_fee_constant\": 155381, \"min_utxo_deposit_constant\": " + value + ",");
  }

  @Test
  void aNonzeroMinUtxoDepositConstantIsRefused() {
    LedgerFixture fx = inline(withConstant("5"));
    refused(() -> ParamPolicy.requireSupported(fx), "min_utxo_deposit_constant 5 != 0");
    refused(() -> FixtureStateBuilder.build(fx), "min_utxo_deposit_constant 5");
    // Through an override of the shared preset as well.
    refused(
        () -> ParamPolicy.requireSupported(ref("{\"min_utxo_deposit_constant\":1}")),
        "min_utxo_deposit_constant 1");
  }

  @Test
  void aZeroOrAbsentMinUtxoDepositConstantRuns() {
    List<Entry> zero = ParamPolicy.requireSupported(inline(withConstant("0")));
    assertTrue(zero.stream().anyMatch(e -> e.key().equals("min_utxo_deposit_constant")));
    FixtureStateBuilder.build(inline(withConstant("0")));
    List<Entry> absent = ParamPolicy.requireSupported(inline(PARAMS));
    assertFalse(absent.stream().anyMatch(e -> e.key().equals("min_utxo_deposit_constant")));
  }

  // ---- negative: a key without a decision ----------------------------------------------------

  @Test
  void aKeyWithoutADecisionIsRefused() {
    for (String missing : List.of("max_value_size", "monetary_expansion", "stability_window")) {
      Map<String, Entry> table = new LinkedHashMap<>(ParamPolicy.TABLE);
      table.remove(missing);
      refused(() -> ParamPolicy.requireSupported(ref(null), table), missing);
    }
  }

  // ---- the refusal reaches the report as a non-pass --------------------------------------------

  @Test
  void aRefusedFixtureIsRunAsUnsupportedAndNeverCountsAsAPass() {
    // The synthetic fixture expects Pass; a refused one must still not pass.
    for (LedgerFixture fx :
        List.of(inline(withConstant("5")), ref("{\"governance_action_lifetime\":1}"))) {
      FixtureRunner.Observed o = FixtureRunner.run(fx);
      assertEquals(FixtureRunner.Outcome.UNSUPPORTED, o.outcome());
      PredicateMapping.Named named = PredicateMapping.name(o, PredicateMapping.Facts.NONE);
      assertEquals("bean:Unsupported", named.full());
      assertFalse(PredicateMapping.matches(fx.expected(), o.outcome(), named));
    }
    // The same fixture without the refused value is run by the adapter, not refused.
    assertFalse(FixtureRunner.run(ref(null)).outcome() == FixtureRunner.Outcome.UNSUPPORTED);
  }

  // ---- no tolerated key is a missing rule any more -------------------------------------------

  private static Cert.PoolRegister pool(long cost) {
    return new Cert.PoolRegister(
        new byte[28], new byte[32], null, 0L, cost, 0.0, new byte[29], List.of(), List.of());
  }

  @Test
  void aParameterWithNoGapAffectsNoFixture() {
    LedgerFixture fx = ref(null);
    for (Entry e : ParamPolicy.TABLE.values()) {
      if (e.gap() == null) {
        assertFalse(ParamPolicy.affects(e, fx, List.of(pool(1))), e.key());
      }
    }
  }
}
