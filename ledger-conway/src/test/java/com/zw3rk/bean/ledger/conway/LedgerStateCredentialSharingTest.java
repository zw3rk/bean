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
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The bulk seed paths keep one {@link Credential} instance per credential across the maps. */
class LedgerStateCredentialSharingTest {

  private static Credential cred(int i) {
    byte[] h = new byte[28];
    h[0] = (byte) i;
    return Credential.keyHash(h);
  }

  @Test
  void seedsShareOneInstancePerCredentialAndKeepValues() {
    LedgerState ls = new LedgerState();
    Map<Credential, Long> rewards = new HashMap<>();
    Map<Credential, byte[]> deleg = new HashMap<>();
    rewards.put(cred(1), 5L);
    deleg.put(cred(1), new byte[28]); // an equal, distinct instance
    ls.seedRewards(rewards);
    ls.seedDelegations(deleg);
    assertEquals(5L, ls.rewardBalancesView().get(cred(1)));
    assertSame(
        ls.rewardBalancesView().keySet().iterator().next(),
        ls.delegationsView().keySet().iterator().next());
  }
}
