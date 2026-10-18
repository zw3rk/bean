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

import static com.zw3rk.bean.ledger.conway.CertStateBatchFoldTest.KEY_DEPOSIT;
import static com.zw3rk.bean.ledger.conway.CertStateBatchFoldTest.POOL_DEPOSIT;
import static com.zw3rk.bean.ledger.conway.CertStateBatchFoldTest.certs;
import static com.zw3rk.bean.ledger.conway.CertStateBatchFoldTest.cred;
import static com.zw3rk.bean.ledger.conway.CertStateBatchFoldTest.randomBase;
import static com.zw3rk.bean.ledger.conway.CertStateBatchFoldTest.randomCertificates;
import static com.zw3rk.bean.ledger.conway.CertStateBatchFoldTest.reference;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * NDC-4 (PLAN 6.16, NDC-C3): {@link CertState.Accumulator}, the in-place fold a mempool pass keeps
 * so that folding N held transactions costs N writes and not N copies of the state. The live view
 * must be exactly the state an immutable fold would have produced after every step, must never
 * write through to its base, and must not let a second accumulator or a fold from it see later
 * writes. The folds themselves are pinned by {@code CertStateBatchFoldTest}; this file reuses its
 * INDEPENDENT reference.
 */
final class CertStateAccumulatorTest {

  /**
   * The live view equals the independent reference after EVERY transaction of 200 random sequences,
   * including empty ones, and equals it in both directions (record equality, hash code and the wire
   * encoding).
   */
  @Test
  void theLiveViewEqualsTheReferenceAfterEveryTransaction() {
    Random random = new Random(0xACC0L);
    for (int round = 0; round < 200; round++) {
      CertState base = randomBase(random);
      CertState.Accumulator acc = new CertState.Accumulator(base);
      CertState live = acc.state();
      assertEquals(base, live, "before any write, round " + round);
      List<Certificates> applied = new ArrayList<>();
      int txs = 1 + random.nextInt(12);
      for (int i = 0; i < txs; i++) {
        Certificates c = randomCertificates(random);
        acc.apply(c, KEY_DEPOSIT, POOL_DEPOSIT, 0L);
        applied.add(c);
        CertState expected = reference(base, applied);
        assertEquals(expected, live, "round " + round + " after tx " + i);
        assertEquals(live, expected, "symmetric, round " + round + " after tx " + i);
        assertEquals(expected.hashCode(), live.hashCode(), "hash, round " + round);
        assertArrayEquals(expected.encode(), live.encode(), "wire encoding, round " + round);
        assertSame(live, acc.state(), "the view is one object for the whole pass");
      }
    }
  }

  /** The live view is the contract: a reference held across an apply sees the later effect. */
  @Test
  void aHeldReferenceSeesTheLaterEffects() {
    CertState.Accumulator acc = new CertState.Accumulator(CertState.EMPTY);
    CertState held = acc.state();
    Credential stake = cred(0x51);
    assertFalse(held.isStakeRegistered(stake));
    acc.apply(
        certs(new Cert.RegStaking(stake, OptionalLong.of(KEY_DEPOSIT))),
        KEY_DEPOSIT,
        POOL_DEPOSIT,
        0L);
    assertTrue(held.isStakeRegistered(stake), "the view reads the accumulator's current maps");
    assertEquals(OptionalLong.of(KEY_DEPOSIT), held.stakeDeposit(stake));
    assertTrue(held.isLive());
    assertFalse(CertState.EMPTY.isLive(), "an ordinary state is not live");
  }

  /** (-) The view is read-only, and the base is never written through. */
  @Test
  void theViewCannotBeWrittenAndTheBaseIsUntouched() {
    Credential stake = cred(0x52);
    CertState base = CertState.EMPTY.registerStakeKey(stake, KEY_DEPOSIT);
    CertState snapshot =
        new CertState(
            base.stakeDeposits(),
            base.delegations(),
            base.poolDeposits(),
            base.drepDeposits(),
            base.voteDelegations());
    CertState.Accumulator acc = new CertState.Accumulator(base);
    acc.apply(
        certs(new Cert.UnRegStaking(stake, OptionalLong.of(KEY_DEPOSIT))),
        KEY_DEPOSIT,
        POOL_DEPOSIT,
        0L);
    assertFalse(acc.state().isStakeRegistered(stake));
    assertEquals(snapshot, base, "the base changed under the accumulator");
    assertTrue(base.isStakeRegistered(stake));
    assertThrows(
        UnsupportedOperationException.class,
        () -> acc.state().stakeDeposits().put(cred(0x53), 1L),
        "the view is not a way to write");
    assertThrows(
        UnsupportedOperationException.class,
        () -> acc.state().stakeDeposits().entrySet().clear(),
        "nor are its bulk views");
  }

  /** A fold FROM the live view copies: the result is a value, the view is unchanged. */
  @Test
  void aFoldFromTheLiveViewIsAValueAndLeavesTheViewAlone() {
    CertState.Accumulator acc = new CertState.Accumulator(CertState.EMPTY);
    Credential a = cred(0x54);
    Credential b = cred(0x55);
    acc.apply(
        certs(new Cert.RegStaking(a, OptionalLong.of(KEY_DEPOSIT))), KEY_DEPOSIT, POOL_DEPOSIT, 0L);
    CertState folded =
        acc.state()
            .applyCertificates(
                certs(new Cert.RegStaking(b, OptionalLong.of(KEY_DEPOSIT))),
                KEY_DEPOSIT,
                POOL_DEPOSIT,
                0L);
    assertTrue(folded.isStakeRegistered(a) && folded.isStakeRegistered(b));
    assertFalse(folded.isLive(), "the fold's result is an immutable value");
    assertFalse(acc.state().isStakeRegistered(b), "the view did not take the speculative write");
    acc.apply(
        certs(new Cert.UnRegStaking(a, OptionalLong.of(KEY_DEPOSIT))),
        KEY_DEPOSIT,
        POOL_DEPOSIT,
        0L);
    assertTrue(folded.isStakeRegistered(a), "and the value did not take the later write either");
  }

  /** An accumulator over another accumulator's view is detached from it, both ways. */
  @Test
  void anAccumulatorOverALiveViewIsDetached() {
    Credential a = cred(0x56);
    Credential b = cred(0x57);
    CertState.Accumulator first = new CertState.Accumulator(CertState.EMPTY);
    first.apply(
        certs(new Cert.RegStaking(a, OptionalLong.of(KEY_DEPOSIT))), KEY_DEPOSIT, POOL_DEPOSIT, 0L);
    CertState.Accumulator second = new CertState.Accumulator(first.state());
    first.apply(
        certs(new Cert.RegStaking(b, OptionalLong.of(KEY_DEPOSIT))), KEY_DEPOSIT, POOL_DEPOSIT, 0L);
    assertTrue(second.state().isStakeRegistered(a), "it started from the first's state");
    assertFalse(second.state().isStakeRegistered(b), "and does not see the first's later write");
    second.apply(
        certs(new Cert.UnRegStaking(a, OptionalLong.of(KEY_DEPOSIT))),
        KEY_DEPOSIT,
        POOL_DEPOSIT,
        0L);
    assertTrue(first.state().isStakeRegistered(a), "its writes do not reach the first either");
  }
}
