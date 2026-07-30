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
package com.zw3rk.bean.index.http;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.http.scan.ScanGovApi;
import com.zw3rk.bean.index.http.scan.ScanGovApi.ActionVotingPower;
import com.zw3rk.bean.index.http.scan.ScanGovApi.CommitteeMemberSnapshot;
import com.zw3rk.bean.index.http.scan.ScanGovApi.CommitteeSnapshot;
import com.zw3rk.bean.index.http.scan.ScanGovApi.GovernanceQueryService;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.ActionId;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Rational;
import com.zw3rk.bean.ledger.conway.api.LedgerStateEventProjection.Credential;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * The cardanoscan constitutional-committee reshaper ({@link ScanGovApi#committeeState()}, task
 * #69). Synthetic ground truth: the owner-neutral committee snapshot is defined by construction,
 * so the served members / statuses / threshold are hand-computable and asserted without any
 * oracle.
 */
final class ScanCommitteeStateTest {

  private static final HexFormat HEX = HexFormat.of();

  private final Credential coldA = new Credential(false, Fixtures.hash28(0xA0));
  private final Credential coldB = new Credential(false, Fixtures.hash28(0xB0));
  private final Credential hotA = new Credential(false, Fixtures.hash28(0xA1));

  /** A committee (A, B; term 500, quorum 2/3) with A having authorized its hot credential. */
  private ScanGovApi committeeAt(long epoch) {
    CommitteeSnapshot snapshot =
        new CommitteeSnapshot(
            true,
            OptionalLong.of(epoch),
            new Rational(BigInteger.valueOf(2), BigInteger.valueOf(3)),
            List.of(
                new CommitteeMemberSnapshot(coldA, Optional.of(hotA), 500L, false),
                new CommitteeMemberSnapshot(coldB, Optional.empty(), 500L, false)));
    GovernanceQueryService query =
        new GovernanceQueryService() {
          @Override
          public OptionalLong drepVotingPower(Credential drep) {
            return OptionalLong.empty();
          }

          @Override
          public Optional<ActionVotingPower> actionVotingPower(ActionId action) {
            return Optional.empty();
          }

          @Override
          public Optional<CommitteeSnapshot> committeeState() {
            return Optional.of(snapshot);
          }
        };
    return new ScanGovApi(new LedgerProjection(), query);
  }

  @Test
  void committeeStateServedWhenWired() {
    String json = committeeAt(400L).committeeState();
    assertTrue(json.contains("\"confidence\":true"), json);
    assertTrue(json.contains("\"asOfEpoch\":400"), json);
    assertTrue(json.contains("\"threshold\":{\"numerator\":2,\"denominator\":3}"), json);
    assertTrue(json.contains("\"quorum\":{\"numerator\":2,\"denominator\":3}"), json);
    assertTrue(json.contains("\"memberCount\":2"), json);
    assertTrue(json.contains("\"activeMemberCount\":1"), json);
    // A: authorized + not expired → active, with its hot credential rendered.
    assertTrue(json.contains("\"coldKeyHex\":\"" + HEX.formatHex(coldA.hash()) + "\""), json);
    assertTrue(json.contains("\"hotKeyHex\":\"" + HEX.formatHex(hotA.hash()) + "\""), json);
    assertTrue(json.contains("\"status\":\"active\""), json);
    // B: a member that never authorized a hot credential → notAuthorized, null hot key.
    assertTrue(json.contains("\"status\":\"notAuthorized\""), json);
    assertTrue(json.contains("\"hotKeyHex\":null"), json);
    assertTrue(json.contains("\"termEpoch\":500"), json);
    assertTrue(json.contains("\"expired\":false"), json);
  }

  @Test
  void memberIsExpiredPastItsTermEpoch() {
    String json = committeeAt(600L).committeeState();
    // Past the term end epoch (500), every member is expired and none counts.
    assertTrue(json.contains("\"status\":\"expired\""), json);
    assertTrue(json.contains("\"expired\":true"), json);
    assertTrue(json.contains("\"activeMemberCount\":0"), json);
    assertFalse(json.contains("\"status\":\"active\""), json);
  }
}
