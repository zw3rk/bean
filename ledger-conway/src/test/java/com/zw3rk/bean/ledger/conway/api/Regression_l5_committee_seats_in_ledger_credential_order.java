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
package com.zw3rk.bean.ledger.conway.api;

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.GovernanceEnactment.CommitteeState;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * L5: the committee a RATIFY tally sees is listed in the ledger's {@code Map Credential} order (a
 * script before a key hash, then the hash bytes), not in the iteration order of a hash map, which
 * differs from one JVM run to the next. Two insertion orders of the same seats give the same list.
 */
final class Regression_l5_committee_seats_in_ledger_credential_order {

  private static final String GENESIS =
      """
      {"committee": {"members": {}, "threshold": {"numerator": 1, "denominator": 2}}}
      """;

  private static Credential cred(boolean script, int b) {
    byte[] h = new byte[28];
    Arrays.fill(h, (byte) b);
    return new Credential(script, h);
  }

  private static Credential hotOf(Credential cold) {
    return cred(false, cold.hashReadOnly()[0] ^ 0x55);
  }

  /** The seats as the state keeps them: cold to (hot, term, resigned), in the given order. */
  private static Map<Credential, LedgerAccountingGovernanceState.Member> seats(
      List<Credential> order) {
    Map<Credential, LedgerAccountingGovernanceState.Member> m = new LinkedHashMap<>();
    for (Credential c : order) {
      m.put(c, new LedgerAccountingGovernanceState.Member(Optional.of(hotOf(c)), 100L, false));
    }
    return m;
  }

  @Test
  void twoInsertionOrdersGiveTheSameCommitteeInLedgerOrder() {
    List<Credential> cold =
        List.of(
            cred(false, 0x91),
            cred(true, 0xF2),
            cred(false, 0x12),
            cred(true, 0x07),
            cred(false, 0xE3),
            cred(false, 0x44));
    LedgerAccountingGovernanceState state = LedgerAccountingGovernanceState.fromGenesis(GENESIS);

    List<Credential> ascending = new ArrayList<>(cold);
    ascending.sort(Credential.LEDGER_ORDER);
    List<Credential> shuffled = new ArrayList<>(cold);
    Collections.shuffle(shuffled, new Random(7));
    List<Credential> reversed = new ArrayList<>(ascending);
    Collections.reverse(reversed);

    CommitteeState fromAscending = state.committeeState(seats(ascending), 1L, 0L);
    CommitteeState fromShuffled = state.committeeState(seats(shuffled), 1L, 0L);
    CommitteeState fromReversed = state.committeeState(seats(reversed), 1L, 0L);

    assertEquals(fromAscending, fromShuffled, "insertion order must not reach the committee");
    assertEquals(fromAscending, fromReversed);
    List<Optional<Credential>> expectedHots = new ArrayList<>();
    for (Credential c : ascending) {
      expectedHots.add(Optional.of(hotOf(c)));
    }
    List<Optional<Credential>> hots = new ArrayList<>();
    fromReversed.members().forEach(member -> hots.add(member.hotCredential()));
    assertEquals(expectedHots, hots, "scripts before key hashes, then the hash bytes ascending");
    assertEquals(true, ascending.getFirst().isScript(), "the fixture puts a script first");
  }
}
