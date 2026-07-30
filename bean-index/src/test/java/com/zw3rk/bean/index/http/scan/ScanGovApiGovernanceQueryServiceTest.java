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
package com.zw3rk.bean.index.http.scan;

import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Proposal;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential;
import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The HTTP layer consumes only neutral, absence-preserving query values. */
final class ScanGovApiGovernanceQueryServiceTest {

  private static final Credential DREP = new Credential(false, Fixtures.hash28(0x44));
  private static final ActionId ACTION = new ActionId(Fixtures.txId(0x30), 0);

  @Test
  void presentZeroAndNeutralActionCommitteeValuesRemainPresent() {
    ScanGovApi.GovernanceQueryService service =
        new ScanGovApi.GovernanceQueryService() {
          @Override
          public OptionalLong drepVotingPower(Credential drep) {
            return OptionalLong.of(0);
          }

          @Override
          public Optional<ScanGovApi.ActionVotingPower> actionVotingPower(ActionId action) {
            return Optional.of(
                new ScanGovApi.ActionVotingPower(
                    ratio(1, 2), ratio(2, 3), Optional.of(ratio(3, 4))));
          }

          @Override
          public Optional<ScanGovApi.CommitteeSnapshot> committeeState() {
            return Optional.of(
                new ScanGovApi.CommitteeSnapshot(
                    true,
                    OptionalLong.empty(),
                    ratio(2, 3),
                    List.of(
                        new ScanGovApi.CommitteeMemberSnapshot(
                            new Credential(false, Fixtures.hash28(0x51)),
                            Optional.of(new Credential(true, Fixtures.hash28(0x52))),
                            900,
                            false))));
          }
        };
    ScanGovApi api = new ScanGovApi(ledger(), service);

    String drep = api.drep(DREP).orElseThrow();
    assertTrue(drep.contains("\"votingPower\":0"), drep);
    String action = api.action(ACTION).orElseThrow();
    assertTrue(action.contains("\"drep\":{\"numerator\":1,\"denominator\":2"), action);
    assertTrue(action.contains("\"committee\":{\"numerator\":3,\"denominator\":4"), action);
    String committee = api.committeeState();
    assertTrue(committee.contains("\"asOfEpoch\":null"), committee);
    assertTrue(committee.contains("\"activeMemberCount\":null"), committee);
    assertTrue(committee.contains("\"status\":\"active\""), committee);
    assertTrue(committee.contains("\"expired\":null"), committee);
  }

  @Test
  void absentQueryValuesPreserveEveryHonestNullStub() {
    ScanGovApi.GovernanceQueryService empty =
        new ScanGovApi.GovernanceQueryService() {
          @Override
          public OptionalLong drepVotingPower(Credential drep) {
            return OptionalLong.empty();
          }

          @Override
          public Optional<ScanGovApi.ActionVotingPower> actionVotingPower(ActionId action) {
            return Optional.empty();
          }

          @Override
          public Optional<ScanGovApi.CommitteeSnapshot> committeeState() {
            return Optional.empty();
          }
        };
    ScanGovApi api = new ScanGovApi(ledger(), empty);

    assertTrue(api.drep(DREP).orElseThrow().contains("\"votingPower\":null"));
    assertTrue(api.action(ACTION).orElseThrow().contains("\"votingPower\":null"));
    assertTrue(api.committeeState().contains("\"committeeState\":null"));
  }

  @Test
  void absentNestedCommitteeRatioDoesNotErasePresentDrepAndSpoRatios() {
    ScanGovApi.GovernanceQueryService service =
        new ScanGovApi.GovernanceQueryService() {
          @Override
          public OptionalLong drepVotingPower(Credential drep) {
            return OptionalLong.empty();
          }

          @Override
          public Optional<ScanGovApi.ActionVotingPower> actionVotingPower(ActionId action) {
            return Optional.of(
                new ScanGovApi.ActionVotingPower(ratio(1, 2), ratio(2, 3), Optional.empty()));
          }

          @Override
          public Optional<ScanGovApi.CommitteeSnapshot> committeeState() {
            return Optional.empty();
          }
        };
    String action = new ScanGovApi(ledger(), service).action(ACTION).orElseThrow();

    assertTrue(action.contains("\"drep\":{\"numerator\":1,\"denominator\":2"), action);
    assertTrue(action.contains("\"spo\":{\"numerator\":2,\"denominator\":3"), action);
    assertTrue(action.contains("\"committee\":null"), action);
  }

  private static LedgerProjection ledger() {
    Proposal proposal =
        new Proposal(
            ACTION,
            1_000_000,
            Fixtures.bytes(29, 0x70),
            new LedgerGovernanceProjection.InfoAction(),
            Optional.empty());
    return Fixtures.neutralGovernanceLedger(
        new LedgerProjection.GovernanceState(Map.of(ACTION, proposal), Map.of()), Set.of(DREP));
  }

  private static LedgerGovernanceProjection.Rational ratio(long numerator, long denominator) {
    return new LedgerGovernanceProjection.Rational(
        BigInteger.valueOf(numerator), BigInteger.valueOf(denominator));
  }
}
