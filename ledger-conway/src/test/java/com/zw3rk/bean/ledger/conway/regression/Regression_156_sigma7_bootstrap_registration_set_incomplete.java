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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * σ-7, the registration-filter component (#156, task #33) — and <b>why the one-line fix proposed in
 * {@code lode/research/consensus/sigma7-certified-measurement.md} §8 is not safe as stated</b>.
 *
 * <p><b>The rule.</b> cardano-ledger's {@code ActiveStake} holds credentials that are registered
 * <em>and</em> delegated, and {@code ssTotalActiveStake} is its sum — the denominator of every
 * pool's σ. Bean states this rule itself, in {@code LedgerState}'s POOLREAP javadoc. But {@code
 * LedgerState#freezeLiveSnapshot} iterates the delegation map alone, with no registration filter,
 * so a delegated-but-unregistered credential is summed into the denominator. §8 measured 860 such
 * credentials carrying 11 986 228 865 576 lovelace — 18 % of the certified Δtotal — and proposed
 * the fix as "one {@code registeredStake.contains} in the freeze loop".
 *
 * <p><b>Why that would be wrong on its own.</b> {@code seedDelegations} derives the registration
 * set from the delegation map's key set ("Each seeded credential is also a registered staker"), so
 * a credential that was <em>registered before the bootstrap snapshot but not yet delegated</em>
 * never enters {@code registeredStake} — even though the snapshot's DState accounts map, which
 * {@code SnapshotLoader#loadAccounts} already decodes, lists it. When such a credential later
 * submits a plain delegation cert, bean records the delegation but still believes it unregistered.
 *
 * <p>So "delegated ∧ ¬registered" in bean is <b>not</b> evidence of "unregistered on chain": it is
 * also produced by bean's own incomplete seed. Adding the filter without first seeding {@code
 * registeredStake} from the full accounts map would drop genuinely registered, genuinely delegated
 * stake out of σ — an error in the opposite direction, on the same consensus-critical denominator.
 *
 * <p>This test pins that ordering constraint. It does not assert how many of the measured 860 fall
 * on each side: distinguishing them needs the accounts map at the snapshot point, which is the
 * measurement named in the RCA's revised §8.
 */
final class Regression_156_sigma7_bootstrap_registration_set_incomplete {

  private static Credential cred(byte fill) {
    byte[] h = new byte[28];
    java.util.Arrays.fill(h, fill);
    return Credential.keyHash(h);
  }

  private static byte[] poolId(byte fill) {
    byte[] p = new byte[28];
    java.util.Arrays.fill(p, fill);
    return p;
  }

  private static StakeDelegationCerts.TxStakeCerts delegationOnly(Credential staker, byte[] pool) {
    return new StakeDelegationCerts.TxStakeCerts(
        List.of(new StakeDelegationCerts.PoolDelegation(staker, pool)),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        Map.of(),
        List.of());
  }

  @Test
  @DisplayName("(+) a credential delegated at bootstrap is seeded as registered")
  void seededDelegatorCountsAsRegistered() {
    LedgerState ls = new LedgerState();
    Credential delegatedAtSeed = cred((byte) 0x11);
    ls.seedDelegations(Map.of(delegatedAtSeed, poolId((byte) 0xA1)));

    assertTrue(
        ls.isRegistered(delegatedAtSeed),
        "seedDelegations adds every seeded delegator to the registration set");
  }

  @Test
  @DisplayName(
      "(−) a credential registered before the snapshot but delegating after it is never registered"
          + " in bean — so a registration filter on the freeze would drop real stake")
  void registeredBeforeSnapshotButDelegatingAfterIsInvisible() {
    LedgerState ls = new LedgerState();

    // The bootstrap seed only ever carries credentials that were ALREADY delegating. A credential
    // that is registered on chain but undelegated at the snapshot point is simply absent.
    Credential delegatedAtSeed = cred((byte) 0x11);
    Credential registeredButUndelegatedAtSeed = cred((byte) 0x22);
    ls.seedDelegations(Map.of(delegatedAtSeed, poolId((byte) 0xA1)));

    assertFalse(
        ls.isRegistered(registeredButUndelegatedAtSeed),
        "bean cannot know this credential is registered: the seed never saw it, because it was not"
            + " delegating (its registration lives in the DState accounts map, which"
            + " seedDelegations is not given)");

    // It now delegates, exactly as it may on chain — a plain tag-2 delegation cert, valid because
    // the credential IS registered on chain.
    ls.applyStakeCerts(delegationOnly(registeredButUndelegatedAtSeed, poolId((byte) 0xA2)));

    // The defect: bean has it delegated, and still believes it unregistered.
    assertFalse(
        ls.isRegistered(registeredButUndelegatedAtSeed),
        "a plain delegation cert does not register, and nothing else ever will — this credential is"
            + " permanently 'delegated ∧ unregistered' in bean while being registered on chain");

    // freezeLiveSnapshot iterates the delegation map, so this credential IS in σ today. Gating that
    // loop on isRegistered — the §8 one-liner — would silently drop it from ssTotalActiveStake.
    assertTrue(
        ls.isRegistered(delegatedAtSeed) && !ls.isRegistered(registeredButUndelegatedAtSeed),
        "the two credentials are indistinguishable to the freeze loop today, and would be treated"
            + " differently by a naive registration filter — hence: seed registeredStake from"
            + " SnapshotLoader.loadAccounts().keySet() FIRST, then add the filter");
  }
}
