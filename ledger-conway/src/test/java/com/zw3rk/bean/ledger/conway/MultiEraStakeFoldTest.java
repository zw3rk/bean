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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolDelegation;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.PoolRegistration;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts.TxStakeCerts;
import java.lang.foreign.MemorySegment;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Increment 1 of the from-genesis staking ledger (lode/plan/staking-ledger-from-genesis.md):
 * {@link LedgerState#applyStakeCerts} and the {@link StakeDelegationCerts} decoder must fold a
 * <b>pre-Conway (Shelley-style)</b> stake/delegation/pool lifecycle from an <em>empty</em> {@code
 * LedgerState}, exactly as for Conway. The fold itself is era-neutral (register → delegate →
 * pool-reg → pool-retire → dereg, no era branch); these tests regression-guard that neutrality so
 * the later driver gate-removal (LedgerStateTracker `isConway()`) is safe.
 *
 * <p>The distinctly pre-Conway encoding is the <b>tag-0 stake registration without a deposit</b>
 * (Conway uses tag 7 with an explicit deposit coin); we assert it decodes as a registration.
 */
final class MultiEraStakeFoldTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** credential = [type, hash] (0 = key, 1 = script). */
  private static void cred(CborWriter w, int type, byte[] hash) {
    w.writeArrayHeader(2).writeUInt(type).writeBytes(hash);
  }

  private static PoolParameters params() {
    // Minimal pre-Conway pool params: pledge, cost, margin 1/50, a key reward account, one owner.
    return new PoolParameters(
        1_000_000L,
        340L,
        Ratio.of(1, 50),
        Credential.keyHash(filled(28, 0x44)),
        List.of(Credential.keyHash(filled(28, 0x88))));
  }

  // ---- positive: era-neutral fold of a Shelley-style lifecycle --------------------------------

  @Test
  void foldsStakeDelegPoolLifecycleFromEmpty() {
    LedgerState ls = new LedgerState();
    Credential staker = Credential.keyHash(filled(28, 0x11));
    byte[] poolId = filled(28, 0xAA);
    String poolHex = HEX.formatHex(poolId);

    // A Shelley-style sequence: register the stake key, register the pool, delegate to it.
    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(staker, poolId)),
            List.of(staker),
            List.of(),
            List.of(new PoolRegistration(poolId, filled(32, 0xBB), params())),
            List.of()));

    assertTrue(ls.isRegistered(staker), "stake key registered");
    assertTrue(ls.isPoolRegistered(poolHex), "pool registered");
    assertEquals(Optional.of(poolHex), ls.delegatedPool(staker), "credential delegates to the pool");
    assertEquals(1, ls.delegationCount());
    assertEquals(1, ls.registeredPoolCount());
    assertTrue(ls.poolParametersOf(poolHex).isPresent(), "pool params recorded");
    assertEquals(340L, ls.poolParametersOf(poolHex).get().cost());
  }

  // ---- negative: deregistration drops the delegation ------------------------------------------

  @Test
  void deregistrationDropsDelegation() {
    LedgerState ls = new LedgerState();
    Credential staker = Credential.keyHash(filled(28, 0x11));
    byte[] poolId = filled(28, 0xAA);

    ls.applyStakeCerts(
        new TxStakeCerts(
            List.of(new PoolDelegation(staker, poolId)),
            List.of(staker),
            List.of(),
            List.of(new PoolRegistration(poolId, filled(32, 0xBB), params())),
            List.of()));
    // A later tx deregisters the credential.
    ls.applyStakeCerts(
        new TxStakeCerts(List.of(), List.of(), List.of(staker), List.of(), List.of()));

    assertFalse(ls.isRegistered(staker), "credential deregistered");
    assertEquals(Optional.empty(), ls.delegatedPool(staker), "deregistered credential no longer delegates");
    assertEquals(0, ls.delegationCount());
    assertTrue(ls.isPoolRegistered(HEX.formatHex(poolId)), "pool stays registered after delegator leaves");
  }

  // ---- decode: the distinctly pre-Conway tag-0 register (no deposit) ---------------------------

  @Test
  void decodesPreConwayStakeRegistrationWithoutDeposit() {
    // certificates = [ (0, [0, staker]) ] — Shelley registration: tag 0, two-element array, no coin.
    byte[] staker = filled(28, 0x11);
    CborWriter w = new CborWriter().writeArrayHeader(1).writeArrayHeader(2).writeUInt(0);
    cred(w, 0, staker);

    TxStakeCerts c =
        StakeDelegationCerts.decodeCertificates(new CborReader(MemorySegment.ofArray(w.toByteArray())));
    assertEquals(1, c.stakeRegistrations().size(), "tag-0 decodes as a registration");
    assertEquals(Credential.keyHash(staker), c.stakeRegistrations().get(0));
    assertTrue(c.poolDelegations().isEmpty());
    assertTrue(c.stakeDeregistrations().isEmpty());
  }
}
