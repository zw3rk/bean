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

import com.zw3rk.bean.index.CommitteeStateTracker;
import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.LedgerProjection;
import com.zw3rk.bean.index.http.scan.ScanGovApi;
import com.zw3rk.bean.index.http.scan.ScanStubs;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Ratio;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The cardanoscan constitutional-committee reshaper ({@link ScanGovApi#committeeState()}, task
 * #69). Synthetic ground truth: the seed committee + folded certs are defined by construction, so
 * the served members / statuses / threshold are hand-computable and asserted without any oracle.
 */
final class ScanCommitteeStateTest {

  private static final HexFormat HEX = HexFormat.of();

  private final Credential coldA = Credential.keyHash(Fixtures.hash28(0xA0));
  private final Credential coldB = Credential.keyHash(Fixtures.hash28(0xB0));
  private final Credential hotA = Credential.keyHash(Fixtures.hash28(0xA1));

  /** A committee (A, B; term 500, quorum 2/3) with A having authorized its hot credential. */
  private CommitteeStateTracker committee() {
    Map<Credential, Long> members = new LinkedHashMap<>();
    members.put(coldA, 500L);
    members.put(coldB, 500L);
    CommitteeStateTracker t = new CommitteeStateTracker(members, Ratio.of(2, 3));
    t.apply(
        new IngestBlock(
            Fixtures.point(100, 0x11),
            1,
            List.of(Fixtures.btxCerts(true, new Cert.AuthHotCommittee(coldA, hotA)))));
    return t;
  }

  @Test
  void committeeStateServedWhenWired() {
    LedgerProjection ledger = new LedgerProjection();
    ScanGovApi api =
        new ScanGovApi(
            ledger,
            Fixtures.legacyGovernanceQueries(ledger, null, null, committee(), () -> 400L, null));
    String json = api.committeeState();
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
    LedgerProjection ledger = new LedgerProjection();
    ScanGovApi api =
        new ScanGovApi(
            ledger,
            Fixtures.legacyGovernanceQueries(ledger, null, null, committee(), () -> 600L, null));
    String json = api.committeeState();
    // Past the term end epoch (500), every member is expired and none counts.
    assertTrue(json.contains("\"status\":\"expired\""), json);
    assertTrue(json.contains("\"expired\":true"), json);
    assertTrue(json.contains("\"activeMemberCount\":0"), json);
    assertFalse(json.contains("\"status\":\"active\""), json);
  }

  @Test
  void committeeStateIsNullWhenTrackerAbsent() {
    // No committee tracker wired → the field is the honest null stub (never omitted).
    ScanGovApi api = new ScanGovApi(new LedgerProjection());
    assertTrue(api.committeeState().contains("\"committeeState\":null"), api.committeeState());
  }

  @Test
  void stubRegistryDocumentsCommitteeStateServedWithEnactmentEnforceGated() {
    // The key stays registered (so a client's schema is stable + the golden test skips it), but its
    // reason now documents it as SERVED-when-wired with enactment WIRED (#80) and monitor→enforce
    // gated (#75), not "not derivable" and no longer "enactment gated on the ratify wiring".
    assertTrue(ScanStubs.registeredKeys().contains("governance.committeeState"));
    String reason = ScanStubs.reason("governance.committeeState");
    assertTrue(reason.contains("/governance/committee"), reason);
    assertTrue(reason.contains("CommitteeStateTracker"), reason);
    assertTrue(reason.contains("#80"), reason); // enactment is now wired (task #80)
    assertTrue(reason.contains("-Dcardano.bean.ratify.enact"), reason); // monitor→enforce gate
    assertFalse(reason.contains("not the enacted committee"), reason); // old "unavailable" wording
  }
}
