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

import com.zw3rk.bean.ledger.conway.Governance.Role;
import com.zw3rk.bean.ledger.conway.Governance.Vote;
import com.zw3rk.bean.ledger.conway.Governance.Voter;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Projects a governance action's votes ({@code voter → vote}, as accumulated in {@link GovState})
 * into the three per-body vote maps the tally consumes — the bridge from the accumulated gov-state
 * to {@link VoteTally}. Part of increment 6 step 5 (assembling the RATIFY inputs).
 *
 * <p>A {@link Voter} carries a {@link Role} + a 28-byte hash; the role selects the body and whether
 * the hash is a key- or script-credential ({@code DREP_KEY}/{@code DREP_SCRIPT} → DReps, {@code
 * CC_HOT_KEY}/{@code CC_HOT_SCRIPT} → the committee, {@code POOL_KEY} → SPOs). DRep and committee
 * votes are keyed by {@link Credential}; pool votes by the pool's key-hash wrapped as a key-{@link
 * Credential} (a value-equal byte-key — pools have no script form).
 */
public record GovVotes(
    Map<Credential, Vote> dRepVotes,
    Map<Credential, Vote> poolVotes,
    Map<Credential, Vote> committeeVotes) {

  /** Project the {@code voter → vote} map of one action into per-body vote maps. */
  public static GovVotes project(Map<Voter, Vote> votes) {
    Map<Credential, Vote> dReps = new LinkedHashMap<>();
    Map<Credential, Vote> pools = new LinkedHashMap<>();
    Map<Credential, Vote> committee = new LinkedHashMap<>();
    votes.forEach(
        (voter, vote) -> {
          switch (voter.role()) {
            case DREP_KEY -> dReps.put(Credential.keyHash(voter.hash()), vote);
            case DREP_SCRIPT -> dReps.put(Credential.scriptHash(voter.hash()), vote);
            case POOL_KEY -> pools.put(Credential.keyHash(voter.hash()), vote);
            case CC_HOT_KEY -> committee.put(Credential.keyHash(voter.hash()), vote);
            case CC_HOT_SCRIPT -> committee.put(Credential.scriptHash(voter.hash()), vote);
          }
        });
    return new GovVotes(dReps, pools, committee);
  }
}
