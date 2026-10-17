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

import static com.zw3rk.bean.testkit.ledgerrules.SyntheticFixtures.fixture;
import static com.zw3rk.bean.testkit.ledgerrules.SyntheticFixtures.obj;
import static com.zw3rk.bean.testkit.ledgerrules.SyntheticFixtures.toJson;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.DecodingFailure;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.Fail;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture.Pass;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** The loader on hand-built fixtures: shapes, {@code $ref}/{@code $override}, hex, strictness. */
class FixtureLoaderTest {

  @TempDir Path tmp;
  Path root;

  @BeforeEach
  void setUp() throws IOException {
    root = SyntheticFixtures.root(tmp);
  }

  private LedgerFixture load(Map<String, Object> f) {
    return FixtureLoader.parse("00001", toJson(f), root);
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> sub(Map<String, Object> m, String k) {
    return (Map<String, Object>) m.get(k);
  }

  private FixtureFormatException rejects(Map<String, Object> f, String fragment) {
    FixtureFormatException e = assertThrows(FixtureFormatException.class, () -> load(f));
    assertTrue(
        e.getMessage().contains(fragment),
        "message '" + e.getMessage() + "' lacks '" + fragment + "'");
    assertEquals("00001", e.fixtureId());
    return e;
  }

  // ---- the happy path and the typed model ----

  @Test
  void loadsAMinimalInlineFixture() {
    LedgerFixture fx = load(fixture());
    assertEquals("00001", fx.id());
    assertEquals("synthetic", fx.title());
    assertNull(fx.description());
    assertNull(fx.category());
    assertEquals("preprod", fx.network());
    assertNull(fx.paramsRef());
    assertNull(fx.eraHistoryRef());
    assertEquals(Set.of(), fx.paramOverrides());
    assertEquals(Set.of(), fx.eraHistoryOverrides());
    assertArrayEquals(new byte[] {(byte) 0x84, (byte) 0xa0}, fx.transaction());
    assertEquals(new Pass(), fx.expected());
    assertEquals(7, fx.point().slot());
    assertEquals(0, fx.point().txIndex());
    assertTrue(fx.initialState().utxo().isEmpty());
    assertEquals(0, fx.initialState().treasury());
    assertEquals(0, fx.initialState().reserves());
    assertNull(fx.initialState().guardrail());
    assertFalse(fx.initialState().dormantEpochs().isPresent());
  }

  @Test
  void mapsEveryProtocolParameter() {
    LedgerFixture.Params p = load(fixture()).params();
    assertEquals(44, p.minFeeCoefficient());
    assertEquals(155381, p.minFeeConstant());
    assertEquals(25600, p.minFeeReferenceScripts().range());
    assertEquals(new LedgerFixture.Ratio(15, 1), p.minFeeReferenceScripts().base());
    assertEquals(new LedgerFixture.Ratio(12, 10), p.minFeeReferenceScripts().multiplier());
    assertEquals(4310, p.minUtxoDepositCoefficient());
    assertFalse(p.minUtxoDepositConstant().isPresent());
    assertEquals(90112, p.maxBlockBodySize());
    assertEquals(1100, p.maxBlockHeaderSize());
    assertEquals(16384, p.maxTransactionSize());
    assertEquals(5000, p.maxValueSize());
    assertEquals(204800, p.maxReferenceScriptsSize());
    assertEquals(2_000_000, p.stakeCredentialDeposit());
    assertEquals(500_000_000, p.stakePoolDeposit());
    assertEquals(18, p.stakePoolRetirementEpochBound());
    assertEquals(new LedgerFixture.Ratio(3, 10), p.stakePoolPledgeInfluence());
    assertEquals(340_000_000, p.minStakePoolCost());
    assertEquals(500, p.desiredNumberOfStakePools());
    assertEquals(new LedgerFixture.Ratio(3, 1000), p.monetaryExpansion());
    assertEquals(new LedgerFixture.Ratio(2, 10), p.treasuryExpansion());
    assertEquals(150, p.collateralPercentage());
    assertEquals(3, p.maxCollateralInputs());
    assertArrayEquals(new long[] {1, 2, -3}, p.plutusCostModels().v1());
    assertArrayEquals(new long[] {4, 5}, p.plutusCostModels().v2());
    assertArrayEquals(new long[] {6}, p.plutusCostModels().v3());
    assertEquals(new LedgerFixture.Ratio(577, 10000), p.scriptExecutionPrices().memPrice());
    assertEquals(new LedgerFixture.Ratio(721, 10_000_000), p.scriptExecutionPrices().stepPrice());
    assertEquals(
        new LedgerFixture.ExUnits(14_000_000, 10_000_000_000L),
        p.maxExecutionUnitsPerTransaction());
    assertEquals(
        new LedgerFixture.ExUnits(62_000_000, 20_000_000_000L), p.maxExecutionUnitsPerBlock());
    assertEquals(
        new LedgerFixture.Ratio(51, 100), p.stakePoolVotingThresholds().motionNoConfidence());
    assertEquals(
        new LedgerFixture.Ratio(75, 100),
        p.delegateRepresentativeVotingThresholds().ppGovernanceGroup());
    assertEquals(7, p.constitutionalCommitteeMinSize());
    assertEquals(146, p.constitutionalCommitteeMaxTermLength());
    assertEquals(6, p.governanceActionLifetime());
    assertEquals(100_000_000_000L, p.governanceActionDeposit());
    assertEquals(500_000_000, p.delegateRepresentativeDeposit());
    assertEquals(20, p.delegateRepresentativeMaxIdleTime());
    assertEquals(new LedgerFixture.ProtocolVersion(10, 0), p.version());
  }

  @Test
  void aCostModelLanguageMayBeAbsent() {
    Map<String, Object> f = fixture();
    Map<String, Object> cm = sub(sub(f, "protocol_parameters"), "plutus_cost_models");
    cm.remove("plutus_v2");
    LedgerFixture.PlutusCostModels m = load(f).params().plutusCostModels();
    assertNull(m.v2());
    assertArrayEquals(new long[] {6}, m.v3());
  }

  @Test
  void theExtraMinUtxoDepositConstantIsAccepted() {
    Map<String, Object> f = fixture();
    sub(f, "protocol_parameters").put("min_utxo_deposit_constant", 0L);
    assertEquals(0, load(f).params().minUtxoDepositConstant().getAsLong());
  }

  @Test
  void decodesEraHistory() {
    LedgerFixture.EraHistory h = load(fixture()).eraHistory();
    assertEquals(30, h.stabilityWindow());
    assertEquals(1, h.eras().size());
    LedgerFixture.Era e = h.eras().get(0);
    assertEquals("Conway", e.eraName());
    assertEquals(100, e.epochSizeSlots());
    assertEquals(1000, e.slotLengthMs());
    assertNull(e.end());
    assertEquals(new LedgerFixture.Bound(0, 0, 0), e.start());
  }

  // ---- $ref / $override ----

  @Test
  void resolvesRefsAndShallowMergesTheOverride() {
    Map<String, Object> f = fixture();
    f.put("era_history", obj("{\"$ref\":\"common/era-history/e.json\"}"));
    f.put(
        "protocol_parameters",
        obj(
            "{\"$ref\":\"common/protocol-parameters/p.json\","
                + "\"$override\":{\"max_transaction_size\":200,\"version\":{\"major\":11,\"minor\":2}}}"));
    LedgerFixture fx = load(f);
    assertEquals("common/era-history/e.json", fx.eraHistoryRef());
    assertEquals("common/protocol-parameters/p.json", fx.paramsRef());
    assertEquals(Set.of("max_transaction_size", "version"), fx.paramOverrides());
    assertEquals(200, fx.params().maxTransactionSize());
    assertEquals(new LedgerFixture.ProtocolVersion(11, 2), fx.params().version());
    // Untouched keys come from the shared document.
    assertEquals(44, fx.params().minFeeCoefficient());
  }

  @Test
  void anOverrideReplacesANestedObjectWholesale() {
    // Shallow merge: overriding a nested object does not merge into it, so the missing
    // sub-keys make the document invalid.
    Map<String, Object> f = fixture();
    f.put(
        "protocol_parameters",
        obj(
            "{\"$ref\":\"common/protocol-parameters/p.json\","
                + "\"$override\":{\"version\":{\"major\":11}}}"));
    rejects(f, "version.minor");
  }

  @Test
  void theEraHistoryOverrideKeysAreKeptApartFromTheParameterOnes() {
    Map<String, Object> f = fixture();
    f.put(
        "era_history",
        obj("{\"$ref\":\"common/era-history/e.json\",\"$override\":{\"stability_window\":7}}"));
    f.put("protocol_parameters", obj("{\"$ref\":\"common/protocol-parameters/p.json\"}"));
    LedgerFixture fx = load(f);
    assertEquals(Set.of("stability_window"), fx.eraHistoryOverrides());
    assertEquals(Set.of(), fx.paramOverrides());
    assertEquals(7, fx.eraHistory().stabilityWindow());
    // Only the era history is overridden, and the parameters' own override set stays separate.
    f.put("era_history", obj("{\"$ref\":\"common/era-history/e.json\"}"));
    f.put(
        "protocol_parameters",
        obj(
            "{\"$ref\":\"common/protocol-parameters/p.json\",\"$override\":{\"max_value_size\":9}}"));
    LedgerFixture g = load(f);
    assertEquals(Set.of(), g.eraHistoryOverrides());
    assertEquals(Set.of("max_value_size"), g.paramOverrides());
  }

  @Test
  void aRefWithoutOverrideHasNoOverriddenKeys() {
    Map<String, Object> f = fixture();
    f.put("protocol_parameters", obj("{\"$ref\":\"common/protocol-parameters/p.json\"}"));
    assertEquals(Set.of(), load(f).paramOverrides());
  }

  @Test
  void rejectsBadRefs() {
    for (String bad :
        new String[] {
          "protocol-parameters/p.json",
          "common/",
          "common/../escape.json",
          "common/protocol-parameters/../../x.json",
          "common//etc/passwd",
          "common/scenarios/00001-x.json",
          "common/protocol-parameters/missing.json",
          "common/protocol-parameters/p.txt"
        }) {
      Map<String, Object> f = fixture();
      Map<String, Object> ref = new LinkedHashMap<>();
      ref.put("$ref", bad);
      f.put("protocol_parameters", ref);
      rejects(f, "$ref");
    }
  }

  @Test
  void rejectsMalformedRefObjects() throws IOException {
    Map<String, Object> f = fixture();
    f.put("protocol_parameters", obj("{\"$ref\":\"common/protocol-parameters/p.json\",\"x\":1}"));
    rejects(f, "unexpected key 'x'");

    f = fixture();
    f.put("protocol_parameters", obj("{\"$override\":{\"version\":{}}}"));
    rejects(f, "$override without $ref");

    f = fixture();
    f.put(
        "protocol_parameters",
        obj("{\"$ref\":\"common/protocol-parameters/p.json\",\"$override\":[]}"));
    rejects(f, "$override: expected an object");

    f = fixture();
    f.put("protocol_parameters", obj("{\"$ref\":5}"));
    rejects(f, "$ref: expected a string");

    Files.writeString(
        root.resolve("protocol-parameters/nest.json"), "{\"$ref\":\"common/x.json\"}");
    f = fixture();
    f.put("protocol_parameters", obj("{\"$ref\":\"common/protocol-parameters/nest.json\"}"));
    rejects(f, "nested $ref");

    Files.writeString(root.resolve("protocol-parameters/arr.json"), "[]");
    f = fixture();
    f.put("protocol_parameters", obj("{\"$ref\":\"common/protocol-parameters/arr.json\"}"));
    rejects(f, "not an object");
  }

  @Test
  void aSymlinkOutOfTheRootIsRejected() throws IOException {
    Path other = Files.createTempDirectory("ndc-outside");
    Path target = other.resolve("t.json");
    Files.writeString(target, toJson(SyntheticFixtures.params()));
    try {
      Files.createSymbolicLink(root.resolve("protocol-parameters/link.json"), target);
    } catch (UnsupportedOperationException | IOException e) {
      return; // no symlinks on this file system
    }
    Map<String, Object> f = fixture();
    f.put("protocol_parameters", obj("{\"$ref\":\"common/protocol-parameters/link.json\"}"));
    rejects(f, "outside the data root");
  }

  // ---- hex ----

  @Test
  void hexIsCaseInsensitive() {
    Map<String, Object> f = fixture();
    f.put("transaction", "84A0Ff");
    assertArrayEquals(new byte[] {(byte) 0x84, (byte) 0xa0, (byte) 0xff}, load(f).transaction());
  }

  @Test
  void rejectsBadHex() {
    for (String bad : new String[] {"", "8", "84a", "zz", "84 a0", "0x84"}) {
      Map<String, Object> f = fixture();
      f.put("transaction", bad);
      rejects(f, "transaction");
    }
    Map<String, Object> f = fixture();
    f.put("transaction", 5L);
    rejects(f, "expected a hex string");
  }

  // ---- expected ----

  @Test
  void decodesEveryExpectedShape() {
    Map<String, Object> f = fixture();
    f.put("expected", obj("{\"predicate\":\"FeeTooSmallUTxO\"}"));
    assertEquals(new Fail("FeeTooSmallUTxO", null), load(f).expected());

    f.put(
        "expected",
        obj("{\"predicate\":\"ValidationTagMismatch\",\"description\":\"PassedUnexpectedly\"}"));
    assertEquals(new Fail("ValidationTagMismatch", "PassedUnexpectedly"), load(f).expected());

    f.put("expected", obj("{\"decoding_failure\":true}"));
    assertEquals(new DecodingFailure(), load(f).expected());
  }

  @Test
  void rejectsBadExpected() {
    Map<String, Object> f = fixture();
    f.put("expected", "Fail");
    rejects(f, "unknown string");
    f.put("expected", obj("{\"decoding_failure\":false}"));
    rejects(f, "must be true");
    f.put("expected", obj("{\"decoding_failure\":true,\"predicate\":\"X\"}"));
    rejects(f, "unknown key");
    f.put("expected", obj("{\"predicate\":\"ValidationTagMismatch\"}"));
    rejects(f, "required for ValidationTagMismatch");
    f.put("expected", obj("{\"predicate\":\"X\",\"description\":\"Nope\"}"));
    rejects(f, "PassedUnexpectedly|FailedUnexpectedly");
    f.put("expected", obj("{}"));
    rejects(f, "predicate");
    f.put("expected", 1L);
    rejects(f, "expected");
  }

  // ---- strictness ----

  @Test
  void rejectsAnUnknownTopLevelKey() {
    Map<String, Object> f = fixture();
    f.put("surprise", 1L);
    rejects(f, "unknown key(s) [surprise]");
  }

  @Test
  void rejectsAnUnknownParameterKey() {
    Map<String, Object> f = fixture();
    sub(f, "protocol_parameters").put("made_up", 1L);
    rejects(f, "made_up");
  }

  @Test
  void rejectsEveryMissingRequiredTopLevelKey() {
    for (String k :
        new String[] {
          "network",
          "era_history",
          "protocol_parameters",
          "initial_state",
          "point",
          "transaction",
          "expected"
        }) {
      Map<String, Object> f = fixture();
      f.remove(k);
      rejects(f, k);
    }
  }

  @Test
  void rejectsEveryMissingRequiredParameter() {
    for (String k : SyntheticFixtures.params().keySet()) {
      Map<String, Object> f = fixture();
      sub(f, "protocol_parameters").remove(k);
      rejects(f, k);
    }
  }

  @Test
  void rejectsOutOfRangeAndMistypedNumbers() {
    Map<String, Object> f = fixture();
    sub(f, "protocol_parameters").put("min_fee_coefficient", -1L);
    rejects(f, "min_fee_coefficient");

    f = fixture();
    sub(f, "protocol_parameters").put("max_block_header_size", 65536L);
    rejects(f, "max_block_header_size");

    f = fixture();
    sub(f, "protocol_parameters").put("min_fee_coefficient", "44");
    rejects(f, "expected an integer");

    f = fixture();
    sub(f, "protocol_parameters")
        .put("min_fee_coefficient", new java.math.BigInteger("18446744073709551616"));
    rejects(f, "64 bits");

    f = fixture();
    sub(sub(f, "protocol_parameters"), "monetary_expansion").put("denominator", 0L);
    rejects(f, "denominator");
  }

  @Test
  void rejectsBadNetworkAndPoint() {
    for (String n : new String[] {"mainet", "testnet_", "testnet_x", "Preprod"}) {
      Map<String, Object> f = fixture();
      f.put("network", n);
      rejects(f, "network");
    }
    for (String n : new String[] {"mainnet", "preview", "testnet_42"}) {
      Map<String, Object> f = fixture();
      f.put("network", n);
      assertEquals(n, load(f).network());
    }
    Map<String, Object> f = fixture();
    f.put("point", obj("{\"slot\":1}"));
    rejects(f, "transaction_index");
  }

  @Test
  void rejectsBadEraHistory() {
    Map<String, Object> f = fixture();
    sub(f, "era_history").put("eras", new java.util.ArrayList<>());
    rejects(f, "at least one era");

    f = fixture();
    sub(firstEra(f), "params").put("era_name", "Dijkstra");
    rejects(f, "unknown era");

    f = fixture();
    sub(firstEra(f), "params").put("epoch_size_slots", 0L);
    rejects(f, "at least 1");
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> firstEra(Map<String, Object> f) {
    return (Map<String, Object>)
        ((java.util.List<Object>) sub(f, "era_history").get("eras")).get(0);
  }

  @Test
  void rejectsNonContiguousEras() {
    String twoEras =
        "{\"stability_window\":1,\"eras\":["
            + "{\"start\":{\"time\":0,\"slot\":0,\"epoch\":0},\"end\":{\"time\":10,\"slot\":10,\"epoch\":1},"
            + "\"params\":{\"epoch_size_slots\":10,\"slot_length\":1000,\"era_name\":\"Babbage\"}},"
            + "{\"start\":{\"time\":11,\"slot\":11,\"epoch\":1},\"end\":null,"
            + "\"params\":{\"epoch_size_slots\":10,\"slot_length\":1000,\"era_name\":\"Conway\"}}]}";
    Map<String, Object> f = fixture();
    f.put("era_history", obj(twoEras));
    rejects(f, "does not end where");
    f.put("era_history", obj(twoEras.replace("\"slot\":11", "\"slot\":10")));
    assertEquals(2, load(f).eraHistory().eras().size());
  }

  @Test
  void rejectsInvalidJson() {
    FixtureFormatException e =
        assertThrows(
            FixtureFormatException.class,
            () -> FixtureLoader.parse("00009", "{\"a\":1,\"a\":2}", root));
    assertTrue(e.getMessage().contains("duplicate JSON key"));
    assertThrows(FixtureFormatException.class, () -> FixtureLoader.parse("00009", "[1]", root));
    assertThrows(FixtureFormatException.class, () -> FixtureLoader.parse("00009", "{\"a\":", root));
  }

  // ---- initial state ----

  @Test
  void decodesTheInitialState() {
    String h28 = "ab".repeat(28);
    String h32 = "cd".repeat(32);
    Map<String, Object> f = fixture();
    f.put(
        "initial_state",
        obj(
            "{"
                + "\"utxo\":[{\"input\":\"8200\",\"output\":\"A1\"}],"
                + "\"pools\":[\""
                + h28
                + "\"],"
                + "\"accounts\":["
                + "{\"credential\":\"820000\",\"deposit\":2000000},"
                + "{\"credential\":\"820100\",\"deposit\":2000000,\"rewards\":5,"
                + "\"pool\":{\"id\":\""
                + h28
                + "\",\"delegated_at\":{\"transaction\":{\"slot\":1,"
                + "\"transaction_index\":0},\"certificate_index\":0}},"
                + "\"drep\":{\"id\":\"8102\",\"delegated_at\":{\"transaction\":{\"slot\":1,"
                + "\"transaction_index\":0},\"certificate_index\":1}}}],"
                + "\"dreps\":[{\"credential\":\"820000\",\"deposit\":500,\"registered_at\":{\"transaction\":"
                + "{\"slot\":1,\"transaction_index\":0},\"certificate_index\":0},\"valid_until\":9}],"
                + "\"committee\":["
                + "{\"cold_credential\":\"820000\",\"status\":\"8200581c00\",\"valid_until\":10},"
                + "{\"cold_credential\":\"820001\",\"status\":\"resigned\",\"valid_until\":11},"
                + "{\"cold_credential\":\"820002\",\"status\":null,\"valid_until\":null},"
                + "{\"cold_credential\":\"820003\"}],\"proposals\":[[{\"transaction_id\":\""
                + h32
                + "\",\"proposal_index\":2},"
                + "\"HardFork(10.1)\",14]],"
                + "\"proposals_roots\":{\"hard_fork\":{\"transaction_id\":\""
                + h32
                + "\",\"proposal_index\":0}},"
                + "\"governance_activity\":{\"consecutive_dormant_epochs\":3},"
                + "\"pots\":{\"treasury\":100,\"reserves\":200},"
                + "\"guardrail_script\":\""
                + h28
                + "\""
                + "}"));
    LedgerFixture.InitialState s = load(f).initialState();
    assertEquals(1, s.utxo().size());
    assertArrayEquals(new byte[] {(byte) 0xa1}, s.utxo().get(0).outputCbor());
    assertEquals(1, s.pools().size());
    assertEquals(28, s.pools().get(0).length);

    assertEquals(2, s.accounts().size());
    LedgerFixture.Account plain = s.accounts().get(0);
    assertEquals(0, plain.rewards());
    assertNull(plain.poolId());
    assertNull(plain.drepCbor());
    LedgerFixture.Account deleg = s.accounts().get(1);
    assertEquals(5, deleg.rewards());
    assertEquals(28, deleg.poolId().length);
    assertArrayEquals(new byte[] {(byte) 0x81, 0x02}, deleg.drepCbor());

    assertEquals(9, s.dreps().get(0).validUntil());
    assertEquals(500, s.dreps().get(0).deposit());

    assertEquals(4, s.committee().size());
    assertEquals(10, s.committee().get(0).validUntil().getAsLong());
    assertEquals(5, s.committee().get(0).hotCbor().length);
    assertFalse(s.committee().get(0).resigned());
    assertTrue(s.committee().get(1).resigned());
    assertNull(s.committee().get(1).hotCbor());
    assertNull(s.committee().get(2).hotCbor());
    assertFalse(s.committee().get(2).resigned());
    assertFalse(s.committee().get(2).validUntil().isPresent());
    assertNull(s.committee().get(3).hotCbor());

    LedgerFixture.Proposal p = s.proposals().get(0);
    assertEquals("HardFork(10.1)", p.kind());
    assertEquals(2, p.id().index());
    assertEquals(32, p.id().txId().length);
    assertEquals(14, p.expiresAfter());
    assertEquals(Set.of("hard_fork"), s.roots().keySet());
    assertEquals(3, s.dormantEpochs().getAsLong());
    assertEquals(100, s.treasury());
    assertEquals(200, s.reserves());
    assertEquals(28, s.guardrail().length);
  }

  @Test
  void anAbsentOrNullGuardrailIsNull() {
    Map<String, Object> f = fixture();
    sub(f, "initial_state").put("guardrail_script", null);
    assertNull(load(f).initialState().guardrail());
  }

  @Test
  void rejectsBadInitialState() {
    String h28 = "ab".repeat(28);
    Object[][] cases = {
      {"{\"utxo\":[{\"input\":\"82\"}]}", "output"},
      {"{\"utxo\":[{\"input\":\"82\",\"output\":\"a1\",\"x\":1}]}", "unknown key"},
      {"{\"pools\":[\"abcd\"]}", "expected 28 bytes"},
      {"{\"accounts\":[{\"credential\":\"8200\"}]}", "deposit"},
      {
        "{\"accounts\":[{\"credential\":\"8200\",\"deposit\":1,\"pool\":{\"id\":\""
            + h28
            + "\"}}]}",
        "delegated_at"
      },
      {"{\"guardrail_script\":\"abcd\"}", "expected 28 bytes"},
      {"{\"guardrail_script\":5}", "expected a hex string"},
      {"{\"proposals\":[[1,2]]}", "triple"},
      {
        "{\"proposals\":[[{\"transaction_id\":\"abcd\",\"proposal_index\":0},\"Orphan\",1]]}",
        "expected 32 bytes"
      },
      {"{\"proposals_roots\":{\"nope\":{}}}", "unknown key"},
      {"{\"committee\":[{\"cold_credential\":\"8200\",\"status\":7}]}", "hex string or"},
      {"{\"pots\":{\"treasury\":-1}}", "treasury"},
      {"{\"governance_activity\":{}}", "consecutive_dormant_epochs"},
      {"{\"wat\":[]}", "unknown key"}
    };
    for (Object[] c : cases) {
      Map<String, Object> f = fixture();
      f.put("initial_state", obj((String) c[0]));
      rejects(f, (String) c[1]);
    }
    Map<String, Object> f = fixture();
    f.put(
        "initial_state",
        obj(
            "{\"proposals\":[[{\"transaction_id\":\""
                + "cd".repeat(32)
                + "\",\"proposal_index\":0},\"Bogus\",1]]}"));
    rejects(f, "not a proposal kind");
  }

  @Test
  void acceptsEveryProposalKind() {
    String id = "{\"transaction_id\":\"" + "cd".repeat(32) + "\",\"proposal_index\":0}";
    for (String k :
        new String[] {
          "ProtocolParameters",
          "ProtocolParameters(security-group)",
          "HardFork(10.0)",
          "ConstitutionalCommittee",
          "Constitution",
          "Orphan",
          "Information",
          "TreasuryWithdrawals"
        }) {
      Map<String, Object> f = fixture();
      f.put("initial_state", obj("{\"proposals\":[[" + id + ",\"" + k + "\",3]]}"));
      assertEquals(k, load(f).initialState().proposals().get(0).kind());
    }
  }

  // ---- files ----

  @Test
  void loadsAllSortedFromFiles() throws IOException {
    Map<String, Object> f = fixture();
    f.put("era_history", obj("{\"$ref\":\"common/era-history/e.json\"}"));
    Files.writeString(root.resolve("scenarios/00002-b.json"), toJson(f));
    Files.writeString(root.resolve("scenarios/00001-a.json"), toJson(f));
    Files.writeString(root.resolve("scenarios/ignored.txt"), "x");
    java.util.List<LedgerFixture> all = FixtureLoader.loadAll(root);
    assertEquals(2, all.size());
    assertEquals("00001", all.get(0).id());
    assertEquals("00002", all.get(1).id());
  }

  @Test
  void aFileNameWithoutAFiveDigitIdIsRejected() throws IOException {
    Files.writeString(root.resolve("scenarios/abc.json"), toJson(fixture()));
    assertThrows(FixtureFormatException.class, () -> FixtureLoader.loadAll(root));
  }

  @Test
  void aMissingCacheNamesTheFetchTarget() {
    IllegalStateException e =
        assertThrows(IllegalStateException.class, () -> FixtureRoot.under(tmp.resolve("nowhere")));
    assertTrue(e.getMessage().contains("make ndc-fetch"));
  }
}
