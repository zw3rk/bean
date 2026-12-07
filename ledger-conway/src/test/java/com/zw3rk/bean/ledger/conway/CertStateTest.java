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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** The B2.1 CertState skeleton: an immutable, deposit-recording fold of the core cert types. */
final class CertStateTest {

  private static Credential keyCred(int b) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) b);
    return new Credential(false, hash);
  }

  @Test
  void foldsRegistrationDelegationAndDeposits() {
    Credential staker = keyCred(0x01);
    Credential drep = keyCred(0x02);
    String pool = "a0".repeat(28); // 28-byte hex pool id

    CertState s =
        CertState.EMPTY
            .registerPool(pool, 500_000_000L)
            .registerStakeKey(staker, 2_000_000L)
            .delegate(staker, pool)
            .registerDRep(drep, 500_000_000L);

    assertTrue(s.isPoolRegistered(pool));
    assertEquals(500_000_000L, s.poolDeposit(pool).orElseThrow(), "pool deposit recorded as paid");
    assertTrue(s.isStakeRegistered(staker));
    assertEquals(2_000_000L, s.stakeDeposit(staker).orElseThrow(), "key deposit recorded as paid");
    assertEquals(pool, s.delegationOf(staker).orElseThrow(), "delegation recorded");
    assertTrue(s.isDRepRegistered(drep));
  }

  @Test
  void unregisterStakeKeyRemovesDepositAndDelegation() {
    Credential staker = keyCred(0x03);
    String pool = "b1".repeat(28);
    CertState s = CertState.EMPTY.registerStakeKey(staker, 2_000_000L).delegate(staker, pool);
    CertState after = s.unregisterStakeKey(staker);

    assertFalse(after.isStakeRegistered(staker), "stake credential gone");
    assertTrue(after.delegationOf(staker).isEmpty(), "its delegation gone");
    assertTrue(after.stakeDeposit(staker).isEmpty(), "its deposit record gone");
    // The original value is unchanged — folds are immutable.
    assertTrue(s.isStakeRegistered(staker), "the prior value is not mutated");
  }

  @Test
  void poolRetirementAndDrepUnregistration() {
    String pool = "c2".repeat(28);
    Credential drep = keyCred(0x04);
    CertState s = CertState.EMPTY.registerPool(pool, 500_000_000L).registerDRep(drep, 2_000_000L);
    assertFalse(s.retirePool(pool).isPoolRegistered(pool), "retired pool removed");
    assertFalse(s.unregisterDRep(drep).isDRepRegistered(drep), "unregistered DRep removed");
  }

  @Test
  void foldsDecodedCertificates() {
    // HE-B2.2: fold a transaction's decoded Certificates into the state. RegStaking without an
    // explicit deposit uses the keyDeposit pparam default; DelegStaking sets the pool; PoolRegister
    // records the pool + its deposit; RegDRep registers the DRep.
    Credential staker = keyCred(0x05);
    Credential drep = keyCred(0x06);
    byte[] poolId = new byte[28];
    Arrays.fill(poolId, (byte) 0xAB);
    String poolHex = HexFormat.of().formatHex(poolId);

    Certificates certs =
        new Certificates(
            0,
            0,
            false,
            0,
            0,
            List.of(
                new Cert.RegStaking(staker, OptionalLong.empty()),
                new Cert.DelegStaking(staker, new Cert.Delegatee.Stake(poolId)),
                new Cert.PoolRegister(poolId, new byte[32], null),
                new Cert.RegDRep(drep, 500_000_000L)));

    CertState s = CertState.EMPTY.applyCertificates(certs, 2_000_000L, 500_000_000L, 500_000_000L);

    assertTrue(s.isStakeRegistered(staker));
    assertEquals(
        2_000_000L, s.stakeDeposit(staker).orElseThrow(), "RegStaking w/o deposit uses keyDeposit");
    assertEquals(poolHex, s.delegationOf(staker).orElseThrow(), "delegation folded");
    assertTrue(s.isPoolRegistered(poolHex));
    assertEquals(500_000_000L, s.poolDeposit(poolHex).orElseThrow(), "pool deposit recorded");
    assertTrue(s.isDRepRegistered(drep));

    // A scheduled pool retirement is a no-op on the registered set (applied at the boundary, B2.7).
    assertTrue(
        s.applyCert(new Cert.PoolRetire(poolId, 999), 0, 0, 0).isPoolRegistered(poolHex),
        "retirement does not immediately deregister the pool");
  }

  @Test
  void emptyHasNothingRegistered() {
    assertFalse(CertState.EMPTY.isStakeRegistered(keyCred(0x09)));
    assertTrue(CertState.EMPTY.poolDeposit("d3".repeat(28)).isEmpty());
  }

  @Test
  void encodeDecodeRoundTrips() {
    // HE-B2.6: a saved snapshot must carry the cert state so a follower can resume without
    // re-folding from genesis. The codec is deterministic — re-encoding a decoded state is
    // byte-identical — and covers both key- and script-credential variants.
    Credential keyStaker = new Credential(false, fill(0x11));
    Credential scriptStaker = new Credential(true, fill(0x22));
    Credential drep = new Credential(false, fill(0x33));
    String poolA = "aa".repeat(28);
    String poolB = "bb".repeat(28);

    Credential drepCred = new Credential(false, fill(0x44));
    CertState s =
        CertState.EMPTY
            .registerPool(poolA, 500_000_000L)
            .registerPool(poolB, 400_000_000L)
            .registerStakeKey(keyStaker, 2_000_000L)
            .registerStakeKey(scriptStaker, 2_000_000L)
            .delegate(keyStaker, poolA)
            .delegate(scriptStaker, poolB)
            .registerDRep(drep, 500_000_000L)
            // HE-B1: vote delegations — all three DRep kinds round-trip.
            .delegateVote(keyStaker, new Cert.DRep.Cred(drepCred))
            .delegateVote(scriptStaker, new Cert.DRep.AlwaysAbstain());

    byte[] enc = s.encode();
    CertState back = CertState.decode(enc);

    // Round-trips every field.
    assertTrue(back.isStakeRegistered(keyStaker));
    assertTrue(back.isStakeRegistered(scriptStaker), "script credential preserved");
    assertEquals(2_000_000L, back.stakeDeposit(keyStaker).orElseThrow());
    assertEquals(poolA, back.delegationOf(keyStaker).orElseThrow());
    assertEquals(poolB, back.delegationOf(scriptStaker).orElseThrow());
    assertTrue(back.isPoolRegistered(poolA));
    assertEquals(500_000_000L, back.poolDeposit(poolA).orElseThrow());
    assertEquals(400_000_000L, back.poolDeposit(poolB).orElseThrow());
    assertTrue(back.isDRepRegistered(drep));
    assertEquals(
        new Cert.DRep.Cred(drepCred),
        back.voteDelegationOf(keyStaker).orElseThrow(),
        "credential vote delegation round-trips");
    assertEquals(
        new Cert.DRep.AlwaysAbstain(),
        back.voteDelegationOf(scriptStaker).orElseThrow(),
        "predefined-DRep vote delegation round-trips");

    // Deterministic: re-encoding the decoded state yields identical bytes.
    assertArrayEquals(enc, back.encode(), "codec is deterministic");
  }

  @Test
  void foldsVoteDelegationFromCertificates() {
    // HE-B1: a vote-only delegation (Delegatee.Vote) and a combined stake+vote delegation
    // (Delegatee.StakeVote) both record the DRep target — the live DRep-stake foundation.
    Credential voter = keyCred(0x51);
    Credential bothDelegator = keyCred(0x52);
    byte[] poolId = new byte[28];
    Arrays.fill(poolId, (byte) 0xCD);
    Credential drepCred = keyCred(0x53);

    CertState s =
        CertState.EMPTY
            .applyCert(
                new Cert.DelegStaking(voter, new Cert.Delegatee.Vote(new Cert.DRep.Cred(drepCred))),
                0,
                0,
                0)
            .applyCert(
                new Cert.DelegStaking(
                    bothDelegator,
                    new Cert.Delegatee.StakeVote(poolId, new Cert.DRep.AlwaysNoConfidence())),
                0,
                0,
                0);

    assertEquals(new Cert.DRep.Cred(drepCred), s.voteDelegationOf(voter).orElseThrow());
    assertEquals(
        new Cert.DRep.AlwaysNoConfidence(), s.voteDelegationOf(bothDelegator).orElseThrow());
    assertEquals(
        HexFormat.of().formatHex(poolId),
        s.delegationOf(bothDelegator).orElseThrow(),
        "StakeVote also records the pool delegation");
  }

  @Test
  void emptyStateRoundTrips() {
    byte[] enc = CertState.EMPTY.encode();
    CertState back = CertState.decode(enc);
    assertFalse(back.isStakeRegistered(keyCred(0x01)));
    assertArrayEquals(enc, back.encode());
  }

  private static byte[] fill(int b) {
    byte[] hash = new byte[28];
    Arrays.fill(hash, (byte) b);
    return hash;
  }

  // AD78: an indefinite-length array in a persisted cert state fails closed instead of reloading
  // as an empty map.
  @Test
  void ad78_indefiniteOuterArrayRejected() {
    assertThrows(IllegalStateException.class, () -> CertState.decode(new byte[] {(byte) 0x9f, 0x02, (byte) 0xff}));
  }

  @Test
  void ad78_indefiniteMapRejected() {
    // arity 6, version 2, then an indefinite-length stake map (9f ff) that used to read as empty.
    assertThrows(
        IllegalStateException.class,
        () -> CertState.decode(new byte[] {(byte) 0x86, 0x02, (byte) 0x9f, (byte) 0xff}));
  }

  @Test
  void ad78_definiteRoundTripStillDecodes() {
    CertState empty = CertState.EMPTY;
    assertArrayEquals(empty.encode(), CertState.decode(empty.encode()).encode());
  }
}
