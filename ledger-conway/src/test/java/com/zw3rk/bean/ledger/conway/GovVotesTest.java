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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Increment 6 step 5: projecting a proposal's votes per voter role into the per-body vote maps. */
final class GovVotesTest {

  private static byte[] filled(int b) {
    byte[] a = new byte[28];
    Arrays.fill(a, (byte) b);
    return a;
  }

  @Test
  void projectsVotesByBody() {
    Map<Voter, Vote> votes = new LinkedHashMap<>();
    votes.put(new Voter(Role.DREP_KEY, filled(0xA1)), Vote.YES);
    votes.put(new Voter(Role.DREP_SCRIPT, filled(0xA2)), Vote.NO);
    votes.put(new Voter(Role.POOL_KEY, filled(0xB1)), Vote.YES);
    votes.put(new Voter(Role.CC_HOT_KEY, filled(0xC1)), Vote.ABSTAIN);
    votes.put(new Voter(Role.CC_HOT_SCRIPT, filled(0xC2)), Vote.YES);

    GovVotes p = GovVotes.project(votes);

    assertEquals(2, p.dRepVotes().size());
    assertEquals(Vote.YES, p.dRepVotes().get(Credential.keyHash(filled(0xA1))));
    assertEquals(Vote.NO, p.dRepVotes().get(Credential.scriptHash(filled(0xA2))));

    assertEquals(1, p.poolVotes().size());
    assertEquals(Vote.YES, p.poolVotes().get(Credential.keyHash(filled(0xB1))));

    assertEquals(2, p.committeeVotes().size());
    assertEquals(Vote.ABSTAIN, p.committeeVotes().get(Credential.keyHash(filled(0xC1))));
    assertEquals(Vote.YES, p.committeeVotes().get(Credential.scriptHash(filled(0xC2))));
  }

  @Test
  void emptyVotesProjectToEmptyMaps() {
    GovVotes p = GovVotes.project(Map.of());
    assertEquals(0, p.dRepVotes().size());
    assertEquals(0, p.poolVotes().size());
    assertEquals(0, p.committeeVotes().size());
  }
}
