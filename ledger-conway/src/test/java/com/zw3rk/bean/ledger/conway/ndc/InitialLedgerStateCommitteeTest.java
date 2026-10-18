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
import static com.zw3rk.bean.ledger.conway.ndc.SyntheticLedgerFixtures.fixture;
import static com.zw3rk.bean.ledger.conway.ndc.SyntheticLedgerFixtures.paramsRef;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConstitutionalCommitteeState;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.testkit.ledgerrules.LedgerFixture;
import java.io.IOException;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * NDC-4 (committee): the adapter turns the fixture's {@code committee} field into the committee
 * seam. The field is authoritative: absent or empty is a KNOWN state without a committee (fixture
 * 00161 expects {@code VotersDoNotExist}), never "not wired".
 */
final class InitialLedgerStateCommitteeTest {

  private static final String COLD = "11".repeat(28);
  private static final String HOT = "22".repeat(28);
  private static final Credential COLD_CRED =
      Credential.keyHash(java.util.HexFormat.of().parseHex(COLD));
  private static final Credential HOT_CRED =
      Credential.keyHash(java.util.HexFormat.of().parseHex(HOT));

  @TempDir java.nio.file.Path tmp;
  java.nio.file.Path root;

  @BeforeEach
  void setUp() throws IOException {
    root = SyntheticLedgerFixtures.root(tmp);
  }

  private LedgerFixture fixtureOf(String stateJson) {
    return fixture(root, "preprod", 100, ERA_REF, paramsRef(null), stateJson, "84a0");
  }

  private static InitialLedgerState build(LedgerFixture fx) {
    return InitialLedgerState.build(
        fx, fx.params().stakePoolDeposit(), FixtureStateBuilder.build(fx).epochOfSlot());
  }

  private ConstitutionalCommitteeState committeeOf(String stateJson) {
    return build(fixtureOf(stateJson)).certState().committee();
  }

  private static String member(String status, String validUntil) {
    return "{\"committee\":[{\"cold_credential\":\"8200581c"
        + COLD
        + "\""
        + (status == null ? "" : ",\"status\":" + status)
        + ",\"valid_until\":"
        + validUntil
        + "}]}";
  }

  @Test
  void anAbsentCommitteeFieldIsAKnownEmptyCommittee() {
    ConstitutionalCommitteeState c = committeeOf("{}");
    assertTrue(c.known());
    assertTrue(c.members().isEmpty());
    assertTrue(c.authorizations().isEmpty());
    assertTrue(committeeOf("{\"committee\":[]}").known());
  }

  @Test
  void aHexStatusIsTheAuthorisedHotCredentialAndTheTermMakesTheColdCredentialAMember() {
    ConstitutionalCommitteeState c = committeeOf(member("\"8200581c" + HOT + "\"", "200"));
    assertEquals(Optional.of(HOT_CRED), c.authorizations().get(COLD_CRED));
    assertEquals(200L, c.members().get(COLD_CRED));
    assertEquals(Set.of(HOT_CRED), c.authorizedHot());
    assertEquals(Set.of(HOT_CRED), c.authorizedElectedHot());
  }

  @Test
  void theResignedStatusIsTheResignedMarker() {
    ConstitutionalCommitteeState c = committeeOf(member("\"resigned\"", "200"));
    assertTrue(c.isResigned(COLD_CRED));
    assertTrue(c.isMember(COLD_CRED));
    assertTrue(c.authorizedHot().isEmpty());
  }

  @Test
  void aMemberWithNoStatusAuthorisedNothingAndWasNeverResigned() {
    ConstitutionalCommitteeState c = committeeOf(member(null, "200"));
    assertTrue(c.isMember(COLD_CRED));
    assertFalse(c.isResigned(COLD_CRED));
    assertFalse(c.authorizations().containsKey(COLD_CRED));
  }

  /**
   * 00211 / 00212: a member holding no term is "still a state a member can authorize a hot
   * credential from": GOVCERT knows it as the potential future member a tabled UpdateCommittee
   * adds.
   */
  @Test
  void aMemberHoldingNoTermIsTabledAsAPotentialFutureMember() {
    LedgerFixture fx = fixtureOf(member(null, "null"));
    InitialLedgerState st = build(fx);
    assertFalse(st.certState().committee().isMember(COLD_CRED));
    boolean listed =
        st.govState().tabledProposals().values().stream()
            .map(p -> p.action())
            .filter(
                a ->
                    a
                        instanceof
                        com.zw3rk.bean.ledger.conway.Governance.GovAction.UpdateCommittee)
            .map(a -> (com.zw3rk.bean.ledger.conway.Governance.GovAction.UpdateCommittee) a)
            .anyMatch(u -> u.added().stream().anyMatch(m -> m.coldCredential().equals(COLD_CRED)));
    assertTrue(listed);
  }

  /** A member WITH a term is elected, not proposed: no stand-in action is tabled. */
  @Test
  void aMemberWithATermTablesNoStandInAction() {
    assertTrue(build(fixtureOf(member(null, "200"))).govState().tabledProposals().isEmpty());
  }

  /** 00171: an authorised hot credential of a cold credential that holds no term: unelected. */
  @Test
  void aNullTermLeavesTheAuthorisedColdCredentialOutOfTheCommittee() {
    ConstitutionalCommitteeState c = committeeOf(member("\"8200581c" + HOT + "\"", "null"));
    assertFalse(c.isMember(COLD_CRED));
    assertEquals(Set.of(HOT_CRED), c.authorizedHot());
    assertTrue(c.authorizedElectedHot().isEmpty());
  }

  /** 00210 / 00217: resigned and holding no term. */
  @Test
  void aResignedColdCredentialWithNoTermIsResignedAndNotAMember() {
    ConstitutionalCommitteeState c = committeeOf(member("\"resigned\"", "null"));
    assertTrue(c.isResigned(COLD_CRED));
    assertFalse(c.isMember(COLD_CRED));
  }

  @Test
  void theCommitteeIsNoLongerReportedAsUnwired() {
    LedgerFixture fx =
        fixture(
            root,
            "preprod",
            100,
            ERA_REF,
            paramsRef(null),
            member("\"8200581c" + HOT + "\"", "200"),
            "84a0");
    InitialLedgerState st =
        InitialLedgerState.build(
            fx, fx.params().stakePoolDeposit(), FixtureStateBuilder.build(fx).epochOfSlot());
    assertTrue(st.unwired().isEmpty(), st.unwired().toString());
  }
}
