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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.index.Fixtures;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Role;
import com.zw3rk.bean.ledger.conway.api.LedgerGovernanceProjection.Voter;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * ScanGovApi DRep-vote matching (task #39): a DRep vote is matched by the credential <b>type</b>
 * (key vs script), not the 28-byte hash alone — a key-hash DRep and a script-hash DRep can share a
 * hash yet be distinct voters.
 */
final class ScanGovVoteMatchTest {

  private static byte[] hash(int b) {
    byte[] a = new byte[28];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void keyDrepMatchesOnlyKeyVoteWithSameHash() {
    Credential keyDrep = Credential.keyHash(hash(0xAA));
    assertTrue(
        ScanGovApi.matchesDrep(
            new Voter(Role.DREP_KEY, hash(0xAA)), Fixtures.registryCredential(keyDrep)));
    // Same hash, but a SCRIPT-role vote — the bug was a hash-only match that wrongly included it.
    assertFalse(
        ScanGovApi.matchesDrep(
            new Voter(Role.DREP_SCRIPT, hash(0xAA)), Fixtures.registryCredential(keyDrep)));
    // Different hash → no match.
    assertFalse(
        ScanGovApi.matchesDrep(
            new Voter(Role.DREP_KEY, hash(0xBB)), Fixtures.registryCredential(keyDrep)));
  }

  @Test
  void scriptDrepMatchesOnlyScriptVoteWithSameHash() {
    Credential scriptDrep = Credential.scriptHash(hash(0xAA));
    assertTrue(
        ScanGovApi.matchesDrep(
            new Voter(Role.DREP_SCRIPT, hash(0xAA)), Fixtures.registryCredential(scriptDrep)));
    assertFalse(
        ScanGovApi.matchesDrep(
            new Voter(Role.DREP_KEY, hash(0xAA)), Fixtures.registryCredential(scriptDrep)));
  }

  @Test
  void nonDrepVotersNeverMatch() {
    Credential keyDrep = Credential.keyHash(hash(0xAA));
    assertFalse(
        ScanGovApi.matchesDrep(
            new Voter(Role.POOL_KEY, hash(0xAA)), Fixtures.registryCredential(keyDrep)));
    assertFalse(
        ScanGovApi.matchesDrep(
            new Voter(Role.CC_HOT_KEY, hash(0xAA)), Fixtures.registryCredential(keyDrep)));
    assertFalse(
        ScanGovApi.matchesDrep(
            new Voter(Role.CC_HOT_SCRIPT, hash(0xAA)), Fixtures.registryCredential(keyDrep)));
  }
}
