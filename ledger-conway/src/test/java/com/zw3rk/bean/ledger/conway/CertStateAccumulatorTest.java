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
import static com.zw3rk.bean.ledger.conway.CertStateBatchFoldTest.poolRegister;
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
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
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

  /**
   * A fold FROM the live view copies EVERY map, not only the one the fold wrote: the result is a
   * value, the view is unchanged, and the maps the fold did not touch do not follow the
   * accumulator's later writes either. (Before the fix the untouched maps stayed live views, so a
   * fold that wrote {@code stakeDeposits} produced a value whose {@code delegations}, {@code
   * poolDeposits} and {@code voteDelegations} silently followed the accumulator while {@code
   * isLive()} said false; this is the test that caught nothing then.)
   */
  @Test
  void aFoldFromTheLiveViewIsAValueAndLeavesTheViewAlone() {
    CertState.Accumulator acc = new CertState.Accumulator(CertState.EMPTY);
    Credential a = cred(0x54);
    Credential b = cred(0x55);
    byte[] pool = CertStateBatchFoldTest.bytes(28, 0x5A);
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
    Map<Credential, String> delegationsBefore = Map.copyOf(folded.delegations());
    Map<String, Long> poolsBefore = Map.copyOf(folded.poolDeposits());
    Map<Credential, Cert.DRep> votesBefore = Map.copyOf(folded.voteDelegations());
    // Later writes to the accumulator, one per map the fold above did NOT touch.
    acc.apply(
        certs(
            new Cert.UnRegStaking(a, OptionalLong.of(KEY_DEPOSIT)),
            poolRegister(pool, CertStateBatchFoldTest.bytes(32, 0x5B)),
            new Cert.DelegStaking(b, new Cert.Delegatee.Stake(pool)),
            new Cert.DelegStaking(b, new Cert.Delegatee.Vote(new Cert.DRep.AlwaysAbstain()))),
        KEY_DEPOSIT,
        POOL_DEPOSIT,
        0L);
    assertTrue(folded.isStakeRegistered(a), "the value did not take the later stake write");
    assertFalse(
        folded.isPoolRegistered(HexFormat.of().formatHex(pool)),
        "the value's pool map does not follow the accumulator");
    assertTrue(folded.delegationOf(b).isEmpty(), "nor does its delegation map");
    assertEquals(delegationsBefore, folded.delegations());
    assertEquals(poolsBefore, folded.poolDeposits());
    assertEquals(votesBefore, folded.voteDelegations());
    assertTrue(acc.state().isPoolRegistered(HexFormat.of().formatHex(pool)), "the view does");
  }

  /**
   * The same from the other side: a fold from the live view that touches only {@code delegations}
   * is not live, and its {@code stakeDeposits} (untouched by the fold) does not follow a later
   * registration in the accumulator. {@code isLive()} inspects {@code stakeDeposits}, so this is
   * the case a one-map check would get wrong.
   */
  @Test
  void aFoldTouchingOnlyDelegationsIsAValueWhoseStakeMapDoesNotFollow() {
    CertState.Accumulator acc = new CertState.Accumulator(CertState.EMPTY);
    Credential a = cred(0x5C);
    Credential later = cred(0x5D);
    byte[] pool = CertStateBatchFoldTest.bytes(28, 0x5E);
    acc.apply(
        certs(new Cert.RegStaking(a, OptionalLong.of(KEY_DEPOSIT))), KEY_DEPOSIT, POOL_DEPOSIT, 0L);
    CertState folded =
        acc.state()
            .applyCertificates(
                certs(new Cert.DelegStaking(a, new Cert.Delegatee.Stake(pool))),
                KEY_DEPOSIT,
                POOL_DEPOSIT,
                0L);
    assertFalse(folded.isLive());
    assertEquals(HexFormat.of().formatHex(pool), folded.delegationOf(a).orElseThrow());
    acc.apply(
        certs(new Cert.RegStaking(later, OptionalLong.of(KEY_DEPOSIT))),
        KEY_DEPOSIT,
        POOL_DEPOSIT,
        0L);
    assertFalse(folded.isStakeRegistered(later), "the value's stake map does not follow");
    assertTrue(acc.state().isStakeRegistered(later), "the view does");
    // The single-map immutable folds are values too, whatever map they write.
    CertState one = acc.state().delegate(later, HexFormat.of().formatHex(pool));
    assertFalse(one.isLive());
    acc.apply(
        certs(new Cert.UnRegStaking(a, OptionalLong.of(KEY_DEPOSIT))),
        KEY_DEPOSIT,
        POOL_DEPOSIT,
        0L);
    assertTrue(one.isStakeRegistered(a), "a registerStakeKey/delegate result does not follow");
    assertFalse(acc.state().isStakeRegistered(a));
  }

  /** Only {@code Accumulator.state()} is live; a state rebuilt from a live view's maps is not. */
  @Test
  void onlyTheAccumulatorsViewIsLive() {
    CertState.Accumulator acc = new CertState.Accumulator(CertState.EMPTY);
    Credential a = cred(0x5F);
    acc.apply(
        certs(new Cert.RegStaking(a, OptionalLong.of(KEY_DEPOSIT))), KEY_DEPOSIT, POOL_DEPOSIT, 0L);
    CertState view = acc.state();
    CertState rebuilt =
        new CertState(
            view.stakeDeposits(),
            Map.of(),
            view.poolDeposits(),
            view.drepDeposits(),
            view.voteDelegations(),
            view.poolVrfKeyHashes(),
            view.poolFutureVrfKeyHashes());
    assertTrue(view.isLive());
    assertFalse(rebuilt.isLive(), "a mix of live and plain maps is detached, not half-live");
    acc.apply(
        certs(new Cert.UnRegStaking(a, OptionalLong.of(KEY_DEPOSIT))),
        KEY_DEPOSIT,
        POOL_DEPOSIT,
        0L);
    assertTrue(rebuilt.isStakeRegistered(a));
    assertFalse(view.isStakeRegistered(a));
  }

  /** NDC-C10: {@code detached()} on a value is the value itself. */
  @Test
  void detachedOnAValueIsTheValue() {
    CertState value = CertState.EMPTY.registerStakeKey(cred(0x58), KEY_DEPOSIT);
    assertFalse(value.isLive());
    assertSame(value, value.detached());
  }

  /**
   * NDC-C10: {@code detached()} on a live accumulator view is an immutable snapshot: it carries
   * what was applied so far and never follows the accumulator's later folds.
   */
  @Test
  void detachedOnALiveViewIsAnIsolatedSnapshot() {
    Credential a = cred(0x59);
    Credential b = cred(0x5A);
    CertState.Accumulator acc = new CertState.Accumulator(CertState.EMPTY);
    acc.apply(
        certs(new Cert.RegStaking(a, OptionalLong.of(KEY_DEPOSIT))), KEY_DEPOSIT, POOL_DEPOSIT, 0L);
    CertState held = acc.state();
    assertTrue(held.isLive());
    CertState detached = held.detached();
    assertFalse(detached.isLive(), "a detached state is a value");
    assertTrue(detached.isStakeRegistered(a), "it carries what was applied so far");
    acc.apply(
        certs(new Cert.RegStaking(b, OptionalLong.of(KEY_DEPOSIT))), KEY_DEPOSIT, POOL_DEPOSIT, 0L);
    assertTrue(held.isStakeRegistered(b), "the live view follows the later fold");
    assertFalse(
        detached.isStakeRegistered(b), "the detached snapshot does not follow it across passes");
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
