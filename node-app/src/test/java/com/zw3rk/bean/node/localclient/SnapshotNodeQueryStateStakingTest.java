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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.ChainReader.ServedHeader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * The {@link SnapshotNodeQueryState} staking-read glue (n2c-staking-queries I1/I2): reading the
 * live {@link LedgerState} into the {@code GetStakePools} / {@code
 * GetFilteredDelegationsAndRewardAccounts} / {@code GetStakeDelegDeposits} replies. Positive
 * (registered/delegated cred → its pool, reward and deposit) and negative (unregistered cred →
 * absent; empty set → empty maps; no ledger bound → empty) cases. The byte-exact wire shapes are
 * pinned by {@link StakingQueryCodecTest}; here we assert the <em>contents</em> by decoding.
 */
final class SnapshotNodeQueryStateStakingTest {

  private static final long KEY_DEPOSIT = 2_000_000L;

  /** A 28-byte hash whose bytes are all {@code b}. */
  private static byte[] h28(int b) {
    byte[] out = new byte[28];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  /** A 15-field Conway PParams positional array whose idx-5 keyDeposit is {@link #KEY_DEPOSIT}. */
  private static byte[] pparamsWithKeyDeposit() {
    CborWriter w = new CborWriter().writeArrayHeader(15);
    for (int i = 0; i < 15; i++) {
      w.writeUInt(i == 5 ? KEY_DEPOSIT : 0); // idx 5 = keyDeposit
    }
    return w.toByteArray();
  }

  /** A ChainReader whose tip is unused by the staking queries. */
  private static ChainReader stubReader() {
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(Point.ORIGIN, 0);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }
    };
  }

  /** A query-state bound to {@code ledger} (or to no ledger when {@code ledger} is null). */
  private static SnapshotNodeQueryState queryState(LedgerState ledger) {
    SnapshotNodeQueryState s =
        new SnapshotNodeQueryState(pparamsWithKeyDeposit(), null, stubReader(), true);
    if (ledger != null) {
      s.bindLedgerState(() -> ledger);
    }
    return s;
  }

  /** A ledger with pool h28(0x07) registered and keyHash(0xaa) registered+delegated to it. */
  private static LedgerState populatedLedger() {
    LedgerState ls = new LedgerState();
    ls.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(
                new StakeDelegationCerts.PoolDelegation(Credential.keyHash(h28(0xaa)), h28(0x07))),
            List.of(Credential.keyHash(h28(0xaa))), // stake registrations
            List.of(), // deregistrations
            List.of(
                new StakeDelegationCerts.PoolRegistration(
                    h28(0x07), h28(0x99), poolParams())), // pool registration
            List.of())); // retirements
    ls.seedRewards(Map.of(Credential.keyHash(h28(0xaa)), 1_000_000L));
    return ls;
  }

  /** A throwaway PoolParameters — only its presence matters for registeredPoolIds(). */
  private static com.zw3rk.bean.ledger.conway.PoolParameters poolParams() {
    return new com.zw3rk.bean.ledger.conway.PoolParameters(
        0, // pledge
        0, // cost
        new com.zw3rk.bean.ledger.conway.Ratio(
            java.math.BigInteger.ZERO, java.math.BigInteger.ONE), // margin
        Credential.keyHash(h28(0x55)), // rewardAccount
        List.of()); // owners
  }

  // ---- I1: GetStakePools --------------------------------------------------------------------

  @Test
  void stakePoolsNullWhenNoLedgerBound() {
    assertNull(
        queryState(null).stakePoolsCbor(), "unsynced node answers null → dispatcher empties");
  }

  @Test
  void stakePoolsReturnsRegisteredPool() {
    byte[] cbor = queryState(populatedLedger()).stakePoolsCbor();
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(258, r.readTag(), "encodeSet 258 tag"); // d90102
    long n = r.readArrayHeader();
    assertEquals(1, n);
    assertArrayEquals(
        h28(0x07), r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
  }

  // ---- I2: Delegations+Rewards --------------------------------------------------------------

  @Test
  void delegationsAndRewardsNullWhenNoLedgerBound() {
    assertNull(queryState(null).delegationsAndRewardsCbor(credSet(Credential.keyHash(h28(0xaa)))));
  }

  @Test
  void delegationsAndRewardsForRegisteredDelegatedCred() {
    byte[] cbor =
        queryState(populatedLedger())
            .delegationsAndRewardsCbor(credSet(Credential.keyHash(h28(0xaa))));
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(2, r.readArrayHeader()); // [delegations, rewards]
    // delegations: { keyHash(0xaa) -> pool h28(0x07) }
    assertEquals(1, r.readMapHeader());
    readCredential(r); // key
    assertArrayEquals(
        h28(0x07), r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE));
    // rewards: { keyHash(0xaa) -> 1_000_000 }
    assertEquals(1, r.readMapHeader());
    readCredential(r);
    assertEquals(1_000_000L, r.readUInt());
  }

  @Test
  void delegationsAndRewardsOmitsUnregisteredCred() {
    // Query an unregistered cred → both maps empty.
    byte[] cbor =
        queryState(populatedLedger())
            .delegationsAndRewardsCbor(credSet(Credential.keyHash(h28(0xbb))));
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(2, r.readArrayHeader());
    assertEquals(0, r.readMapHeader()); // no delegations
    assertEquals(0, r.readMapHeader()); // no rewards
  }

  @Test
  void delegationsAndRewardsEmptyForEmptyCredSet() {
    byte[] cbor = queryState(populatedLedger()).delegationsAndRewardsCbor(credSet());
    assertArrayEquals(
        new CborWriter().writeArrayHeader(2).writeMapHeader(0).writeMapHeader(0).toByteArray(),
        cbor);
  }

  // ---- I2: StakeDelegDeposits ---------------------------------------------------------------

  @Test
  void depositsNullWhenNoLedgerBound() {
    assertNull(queryState(null).stakeDelegDepositsCbor(credSet(Credential.keyHash(h28(0xaa)))));
  }

  @Test
  void depositsKeyDepositForRegisteredCred() {
    byte[] cbor =
        queryState(populatedLedger())
            .stakeDelegDepositsCbor(credSet(Credential.keyHash(h28(0xaa))));
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(1, r.readMapHeader());
    readCredential(r);
    assertEquals(
        KEY_DEPOSIT,
        r.readUInt(),
        "no explicit deposit recorded (tag-0-style reg) ⇒ keyDeposit fallback");
  }

  @Test
  void depositsRetainedActualDepositOverridesKeyDeposit() {
    // A cred registered via a Conway reg cert that paid a deposit DIFFERENT from the current
    // keyDeposit (e.g. registered before a governance keyDeposit change). The query must serve the
    // ACTUAL deposit it paid — byte-exact lookupDepositDState — NOT the current keyDeposit pparam.
    long paidDeposit = 400_000L; // != KEY_DEPOSIT (2_000_000)
    LedgerState ls = new LedgerState();
    Credential cred = Credential.keyHash(h28(0xaa));
    ls.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(),
            List.of(cred), // registered
            List.of(),
            List.of(),
            List.of(),
            Map.of(cred, paidDeposit))); // the explicit deposit the reg cert carried
    byte[] cbor = queryState(ls).stakeDelegDepositsCbor(credSet(cred));
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(1, r.readMapHeader());
    readCredential(r);
    assertEquals(paidDeposit, r.readUInt(), "the actual paid deposit, not the keyDeposit pparam");
  }

  @Test
  void depositsServesSeededBootstrapDepositForPreSnapshotCred() {
    // A credential registered BEFORE the snapshot (its reg cert never folded), seeded with its
    // actual deposit from the snapshot DState. The deposit differs from the current keyDeposit (a
    // governance keyDeposit change since registration). The query must serve the SEEDED deposit,
    // not
    // keyDeposit — closing residual 1.
    long bootstrapDeposit = 1_700_000L; // != KEY_DEPOSIT (2_000_000)
    LedgerState ls = new LedgerState();
    Credential cred = Credential.keyHash(h28(0xaa));
    ls.seedStakeDeposits(Map.of(cred, bootstrapDeposit));
    ls.seedDelegations(Map.of(cred, h28(0x07))); // registers the credential (pre-snapshot)
    byte[] cbor = queryState(ls).stakeDelegDepositsCbor(credSet(cred));
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(1, r.readMapHeader());
    readCredential(r);
    assertEquals(
        bootstrapDeposit, r.readUInt(), "the seeded snapshot deposit, not the keyDeposit pparam");
  }

  @Test
  void depositsOmitsUnregisteredCred() {
    byte[] cbor =
        queryState(populatedLedger())
            .stakeDelegDepositsCbor(credSet(Credential.keyHash(h28(0xbb))));
    assertArrayEquals(new CborWriter().writeMapHeader(0).toByteArray(), cbor);
  }

  @Test
  void depositsEmptyCredSetServesEveryRegisteredCredsDeposit() {
    // WS82 (owner approval 2026-10-02): cardano-ledger a8202cd7f3 queryAccountsDeposits ("Empty Set
    // returns all registered credentials", Account.hs:20-34) — an empty queried set answers every
    // registered credential's deposit, not the empty map.
    byte[] cbor = queryState(populatedLedger()).stakeDelegDepositsCbor(credSet());
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(1, r.readMapHeader());
    readCredential(r);
    assertEquals(KEY_DEPOSIT, r.readUInt(), "the only registered credential's deposit");
  }

  // ---- I3: GetStakePoolParams + GetPoolState ------------------------------------------------

  /** A 32-byte hash whose bytes are all {@code b}. */
  private static byte[] h32(int b) {
    byte[] out = new byte[32];
    java.util.Arrays.fill(out, (byte) b);
    return out;
  }

  /**
   * A ledger with pool h28(0x07) registered with full params (vrf, pledge, cost, margin, relays).
   */
  private static LedgerState ledgerWithFullPool() {
    LedgerState ls = new LedgerState();
    com.zw3rk.bean.ledger.conway.PoolParameters params =
        new com.zw3rk.bean.ledger.conway.PoolParameters(
            1_000_000L, // pledge
            340L, // cost
            new com.zw3rk.bean.ledger.conway.Ratio(
                java.math.BigInteger.ONE, java.math.BigInteger.valueOf(50)), // margin 1/50
            Credential.keyHash(h28(0x55)), // rewardAccount
            List.of(Credential.keyHash(h28(0xaa))), // owners
            List.of(
                new com.zw3rk.bean.ledger.conway.Relay.Host("relay.bean", 3001))); // relays
    ls.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            List.of(new StakeDelegationCerts.PoolRegistration(h28(0x07), h32(0x99), params)),
            List.of()));
    return ls;
  }

  @Test
  void poolParamsNullWhenNoLedgerBound() {
    assertNull(queryState(null).poolParamsCbor(poolIdSet(h28(0x07))));
  }

  @Test
  void poolParamsEmptyForUnknownPool() {
    assertArrayEquals(
        new CborWriter().writeMapHeader(0).toByteArray(),
        queryState(ledgerWithFullPool()).poolParamsCbor(poolIdSet(h28(0x09))));
  }

  @Test
  void poolParamsReturnsNineFieldArray() {
    byte[] cbor = queryState(ledgerWithFullPool()).poolParamsCbor(poolIdSet(h28(0x07)));
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(1, r.readMapHeader());
    assertArrayEquals(h28(0x07), readBytes(r), "map key = pool id");
    assertEquals(9, r.readArrayHeader(), "value is a 9-element StakePoolParams array");
    assertArrayEquals(h28(0x07), readBytes(r), "field 0 poolId");
    assertArrayEquals(h32(0x99), readBytes(r), "field 1 vrf");
    assertEquals(1_000_000L, r.readUInt(), "field 2 pledge");
    assertEquals(340L, r.readUInt(), "field 3 cost");
    r.readTag(); // field 4 margin #6.30
    r.readArrayHeader();
    assertEquals(1L, r.readUInt());
    assertEquals(50L, r.readUInt());
    // field 5 rewardAccount = 29-byte address, header 0xE0 (key, testnet net 0) + 28-byte hash.
    byte[] reward = readBytes(r);
    assertEquals(29, reward.length, "rewardAccount is 29 bytes");
    assertEquals((byte) 0xe0, reward[0], "key-hash + testnet header");
  }

  @Test
  void poolStateNullWhenNoLedgerBound() {
    assertNull(queryState(null).poolStateCbor(null)); // null inner Maybe ⇒ "all pools"
  }

  @Test
  void poolStateWrapsFourElementResultForAllPools() {
    // null filter (Maybe Nothing) ⇒ all registered pools. The GetCBOR result is #6.24(bstr).
    byte[] cbor = queryState(ledgerWithFullPool()).poolStateCbor(null);
    CborReader outer = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(24, outer.readTag(), "GetCBOR result is CBOR tag 24");
    assertEquals(2, outer.peekMajorType(), "then a byte string");
    byte[] inner = readBytes(outer);
    CborReader r = new CborReader(MemorySegment.ofArray(inner));
    assertEquals(4, r.readArrayHeader(), "[registered, future, retiring, deposits]");
    assertEquals(1, r.readMapHeader()); // registered
    assertArrayEquals(h28(0x07), readBytes(r));
    r.skipValue(); // the 9-field params
    assertEquals(0, r.readMapHeader(), "future empty");
    assertEquals(0, r.readMapHeader(), "no pending retirement");
    assertEquals(1, r.readMapHeader()); // deposits
    assertArrayEquals(h28(0x07), readBytes(r));
    r.readUInt(); // poolDeposit (0 in this pparams)
  }

  /**
   * WS47: a followed re-registration is staged in {@code futureStakePools} until POOLREAP (WS40) —
   * {@code GetPoolState} field 1 must serve it, matching upstream's {@code psFutureStakePoolParams}
   * (cardano-ledger {@code a8202cd7f3} {@code CertState.hs:235-239}). Before WS47 field 1 was always
   * emitted empty regardless of what was staged.
   */
  @Test
  void poolStateServesStagedReRegistrationInFutureMap() {
    LedgerState ls = ledgerWithFullPool(); // pool 0x07, vrf 0x99, margin 1/50, live
    com.zw3rk.bean.ledger.conway.PoolParameters reRegistered =
        new com.zw3rk.bean.ledger.conway.PoolParameters(
            1_000_000L,
            340L,
            new com.zw3rk.bean.ledger.conway.Ratio(
                java.math.BigInteger.ONE, java.math.BigInteger.valueOf(5)), // NEW margin 1/5
            Credential.keyHash(h28(0x55)),
            List.of(Credential.keyHash(h28(0xaa))),
            List.of(new com.zw3rk.bean.ledger.conway.Relay.Host("relay.bean", 3001)));
    ls.applyStakeCerts(
        new StakeDelegationCerts.TxStakeCerts(
            List.of(),
            List.of(),
            List.of(),
            // same pool id already registered ⇒ a RE-registration, staged not applied (WS40).
            List.of(new StakeDelegationCerts.PoolRegistration(h28(0x07), h32(0x99), reRegistered)),
            List.of()));

    byte[] cbor = queryState(ls).poolStateCbor(null);
    CborReader outer = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(24, outer.readTag(), "GetCBOR result is CBOR tag 24");
    byte[] inner = readBytes(outer);
    CborReader r = new CborReader(MemorySegment.ofArray(inner));
    assertEquals(4, r.readArrayHeader(), "[registered, future, retiring, deposits]");
    assertEquals(1, r.readMapHeader(), "registered: the pre-activation row, untouched");
    assertArrayEquals(h28(0x07), readBytes(r));
    assertEquals(9, r.readArrayHeader());
    for (int i = 0; i < 9; i++) {
      r.skipValue(); // don't care about the live (pre-activation) values here
    }
    assertEquals(1, r.readMapHeader(), "the staged re-registration must appear in the future map");
    assertArrayEquals(h28(0x07), readBytes(r), "future map key = pool id");
    assertEquals(9, r.readArrayHeader(), "future value is a 9-element StakePoolParams too");
    assertArrayEquals(h28(0x07), readBytes(r), "field 0 poolId");
    assertArrayEquals(h32(0x99), readBytes(r), "field 1 vrf (unchanged by this re-registration)");
    r.readUInt(); // pledge
    r.readUInt(); // cost
    r.readTag(); // margin #6.30
    r.readArrayHeader();
    assertEquals(1L, r.readUInt());
    assertEquals(5L, r.readUInt(), "future margin is the staged 1/5, not the live 1/50");
  }

  // ---- I4: GetStakeSnapshots + GetStakeDistribution2 ----------------------------------------

  /**
   * Seed pool 0x07 into mark/set/go with one delegator each (for GetStakeSnapshots), plus the live
   * total-stake-fraction inputs GetStakeDistribution2 needs: the delegation of credential 0xaa to
   * pool 0x07, that credential's incremental UTxO stake (90) + reward balance (10) = 100 active
   * stake, and the pots (so circulation = maxLovelaceSupply − reserves is defined).
   */
  private static LedgerState ledgerWithSnapshots() {
    LedgerState ls = ledgerWithFullPool();
    var stake = Map.of(Credential.keyHash(h28(0xaa)), 100L);
    var deleg = Map.of(Credential.keyHash(h28(0xaa)), h28(0x07));
    com.zw3rk.bean.ledger.conway.StakeSnapshot snap =
        new com.zw3rk.bean.ledger.conway.StakeSnapshot(stake, deleg);
    ls.seedSnapshots(snap, snap, snap, 42L);
    // Live total-stake-fraction inputs: delegation + incremental stake + reward + pots.
    ls.seedDelegations(Map.of(Credential.keyHash(h28(0xaa)), h28(0x07)));
    ls.seedIncrementalStakeByCredential(Map.of(Credential.keyHash(h28(0xaa)), 90L));
    ls.seedRewards(Map.of(Credential.keyHash(h28(0xaa)), 10L));
    // reserves so circulation = 45e15 − reserves = 1000 (a small denominator for an exact
    // assertion).
    long reserves = 45_000_000_000_000_000L - 1000L;
    ls.seedPots(new com.zw3rk.bean.ledger.conway.Pots(0L, reserves, 0L));
    return ls;
  }

  @Test
  void stakeSnapshotsNullWhenNoLedgerBound() {
    assertNull(queryState(null).stakeSnapshotsCbor(null));
  }

  @Test
  void stakeSnapshotsNullWhenSnapshotsUnseeded() {
    assertNull(queryState(ledgerWithFullPool()).stakeSnapshotsCbor(null), "snapshots not seeded");
  }

  @Test
  void stakeSnapshotsWrapsPerPoolTripleAndTotals() {
    byte[] cbor = queryState(ledgerWithSnapshots()).stakeSnapshotsCbor(null);
    CborReader outer = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(24, outer.readTag(), "GetCBOR result is #6.24(bstr)");
    byte[] inner = readBytes(outer); // GetCBOR tag-24-wrapped bytestring
    CborReader r = new CborReader(MemorySegment.ofArray(inner));
    assertEquals(4, r.readArrayHeader()); // [perPool, markTotal, setTotal, goTotal]
    assertEquals(1, r.readMapHeader());
    assertArrayEquals(h28(0x07), readBytes(r));
    assertEquals(3, r.readArrayHeader()); // [mark, set, go]
    assertEquals(100L, r.readUInt());
    assertEquals(100L, r.readUInt());
    assertEquals(100L, r.readUInt());
    assertEquals(100L, r.readUInt(), "markTotal");
    assertEquals(100L, r.readUInt(), "setTotal");
    assertEquals(100L, r.readUInt(), "goTotal");
  }

  @Test
  void stakeDistributionNullWhenNoLedgerBound() {
    assertNull(queryState(null).stakeDistributionCbor());
  }

  @Test
  void stakeDistributionNullWhenUnseeded() {
    assertNull(queryState(ledgerWithFullPool()).stakeDistributionCbor(), "no distribution");
  }

  @Test
  void stakeDistributionForCurrentEpoch() {
    // poolsByTotalStakeFraction: pool 0x07's active stake = inc(90) + reward(10) = 100; circulation
    // =
    // 45e15 − reserves = 1000; relative stake = 100/1000 reduced to 1/10; totalStake field = 100;
    // pdTotalActiveStake = 100.
    byte[] cbor = queryState(ledgerWithSnapshots()).stakeDistributionCbor();
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(2, r.readArrayHeader()); // [map<poolId, IndividualPoolStake>, pdTotalActiveStake]
    assertEquals(1, r.readMapHeader());
    assertArrayEquals(h28(0x07), readBytes(r));
    assertEquals(3, r.readArrayHeader()); // IndividualPoolStake [ratio, totalStake, vrf]
    r.readTag(); // #6.30 ratio
    r.readArrayHeader();
    assertEquals(1L, r.readUInt(), "ratio numerator = activeStake/circulation reduced");
    assertEquals(10L, r.readUInt(), "ratio denominator = circulation reduced");
    assertEquals(100L, r.readUInt(), "individualTotalPoolStake = absolute active stake");
    assertArrayEquals(h32(0x99), readBytes(r), "vrf key hash");
    assertEquals(100L, r.readUInt(), "pdTotalActiveStake");
  }

  // ---- I5: GetFilteredVoteDelegatees + GetProposals -----------------------------------------

  @Test
  void voteDelegateesNullWhenNoDelegationSourceBound() {
    // No GovernanceTracker bound (or no ledger) → the query answers null → dispatcher empties.
    assertNull(
        queryState(populatedLedger()).voteDelegateesCbor(credSet(Credential.keyHash(h28(0xaa)))),
        "no vote-deleg source bound → null");
    assertNull(queryState(null).voteDelegateesCbor(credSet()));
  }

  @Test
  void voteDelegateesServesTheRealStakerToDRepMap() {
    // With the GovernanceTracker's VoteDelegationState bound, GetFilteredVoteDelegatees serves the
    // real staker → DRep map, domain-restricted to the queried creds. A queried cred with no
    // delegation is absent.
    Credential delegated = Credential.keyHash(h28(0xaa));
    Credential undelegated = Credential.keyHash(h28(0xbb));
    com.zw3rk.bean.ledger.conway.VoteDelegationState vds =
        com.zw3rk.bean.ledger.conway.VoteDelegationState.EMPTY.applyTx(
            new com.zw3rk.bean.ledger.conway.DelegationCerts.TxDelegations(
                List.of(
                    new com.zw3rk.bean.ledger.conway.DelegationCerts.VoteDelegation(
                        delegated,
                        new com.zw3rk.bean.ledger.conway.DelegationCerts.DRep.Abstain())),
                List.of(),
                List.of()));
    SnapshotNodeQueryState s =
        new SnapshotNodeQueryState(pparamsWithKeyDeposit(), null, stubReader(), true);
    s.bindVoteDelegation(() -> vds);

    byte[] cbor = s.voteDelegateesCbor(credSet(delegated, undelegated));
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    assertEquals(1, r.readMapHeader(), "only the delegated cred is in the map");
    readCredential(r);
    assertEquals(1, r.readArrayHeader(), "DRepAlwaysAbstain → single-element array [2]");
    assertEquals(2, r.readUInt());
  }

  @Test
  void proposalsNullWhenNoProposalsBound() {
    // No snapshot proposals bound → the query answers null → dispatcher emits the empty Seq [].
    assertNull(
        queryState(populatedLedger())
            .proposalsCbor(new CborWriter().writeArrayHeader(0).toByteArray()),
        "no snapshot proposals bound → null");
    assertNull(queryState(null).proposalsCbor(null));
  }

  @Test
  void proposalsServesSnapshotGovActionStatesVerbatimFilteredToLiveTabled() {
    // The snapshot carries two GovActionStates (byte-exact verbatim); the live fold has since
    // enacted/removed the second. GetProposals must serve only the first, byte-identically.
    byte[] gasA =
        new byte[] {(byte) 0x87, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07}; // 7-array stub
    byte[] gasB = new byte[] {(byte) 0x87, 0x11, 0x12, 0x13, 0x14, 0x15, 0x16, 0x17};
    GovActionId idA = new GovActionId(h28(0xaa), 0); // distinct ids (txId 28-byte, index)
    GovActionId idB = new GovActionId(h28(0xbb), 1);
    java.util.LinkedHashMap<GovActionId, byte[]> snap = new java.util.LinkedHashMap<>();
    snap.put(idA, gasA);
    snap.put(idB, gasB);

    SnapshotNodeQueryState s =
        new SnapshotNodeQueryState(pparamsWithKeyDeposit(), null, stubReader(), true);
    // WS80: the snapshot's DRep pulser holds idA only (idB was tabled after the boundary), and a
    // stock node serves the pulser (Api/State/Query.hs:417-432 at a8202cd7f3).
    java.util.LinkedHashMap<GovActionId, byte[]> pulser = new java.util.LinkedHashMap<>();
    pulser.put(idA, gasA);
    s.bindProposals(snap, () -> java.util.Set.of(idA));
    s.bindSnapshotPulser(0, pulser);
    s.bindPulserProposals(epoch -> Optional.empty(), slot -> 0L);

    byte[] cbor = s.proposalsCbor(new CborWriter().writeArrayHeader(0).toByteArray());
    // Seq of one GovActionState (gasA verbatim): definite array header 0x81 then gasA bytes.
    byte[] expected = new byte[1 + gasA.length];
    expected[0] = (byte) 0x81;
    System.arraycopy(gasA, 0, expected, 1, gasA.length);
    assertArrayEquals(expected, cbor, "byte-exact verbatim GovActionState, stale one filtered out");
  }

  @Test
  void proposalsAppendsPostSnapshotProposalByteExact() {
    // Residual 2: a proposal tabled by a FOLLOWED block after the snapshot is served byte-exactly,
    // appended after the snapshot proposals, re-serialised from the live GovState meta.
    // WS80: a snapshot GovActionState in the stock form (no votes), so the pulser freeze rebuilds
    // it byte-identically from its procedure and epochs.
    GovActionId snapId = new GovActionId(h28(0xaa), 0);
    byte[] snapGasBytes =
        new CborWriter()
            .writeArrayHeader(7)
            .writeArrayHeader(2)
            .writeBytes(h28(0xaa))
            .writeUInt(0)
            .writeMapHeader(0)
            .writeMapHeader(0)
            .writeMapHeader(0)
            .writeEncoded(stockProcedure(1_000_000L))
            .writeUInt(290)
            .writeUInt(320)
            .toByteArray();
    java.util.LinkedHashMap<GovActionId, byte[]> snap = new java.util.LinkedHashMap<>();
    snap.put(snapId, snapGasBytes);

    // The followed-block proposal: id, verbatim procedure, epochs, plus one DRep-key Yes vote.
    byte[] txId = h28(0xbb);
    GovActionId liveId = new GovActionId(txId, 0);
    byte[] procedure = stockProcedure(1_000_000L);
    byte[] drepKey = h28(0xcc);
    var gov =
        new com.zw3rk.bean.ledger.conway.Governance.TxGovernance(
            List.of(
                new com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure(
                    1_000_000L,
                    new byte[29],
                    new com.zw3rk.bean.ledger.conway.Governance.GovAction.InfoAction())),
            Map.of(
                new com.zw3rk.bean.ledger.conway.Governance.Voter(
                    com.zw3rk.bean.ledger.conway.Governance.Role.DREP_KEY, drepKey),
                Map.of(liveId, com.zw3rk.bean.ledger.conway.Governance.Vote.YES)));
    com.zw3rk.bean.ledger.conway.GovState live =
        com.zw3rk.bean.ledger.conway.GovState.seeded(
                Map.of(
                    snapId,
                    new com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure(
                        1_000_000L,
                        new byte[29],
                        new com.zw3rk.bean.ledger.conway.Governance.GovAction.InfoAction())),
                Map.of())
            .applyAll(
                List.of(
                    new com.zw3rk.bean.ledger.conway.GovState.TxGov(
                        txId, gov, List.of(procedure), 305, 30)));

    SnapshotNodeQueryState s =
        new SnapshotNodeQueryState(pparamsWithKeyDeposit(), null, stubReader(), true);
    s.bindProposals(snap, () -> java.util.Set.of(snapId), () -> live);
    // WS80: after the boundary into epoch 306 the RATIFY monitor's pulser freeze holds both.
    s.bindPulserProposals(epoch -> Optional.of(live), slot -> 306L);

    byte[] cbor = s.proposalsCbor(new CborWriter().writeArrayHeader(0).toByteArray());

    // Expected: Seq of 2 — the snapshot GAS verbatim, then the live GAS re-serialised byte-exact.
    byte[] expectedLiveGas =
        StakingQueryCodec.encodeGovActionState(
            new StakingQueryCodec.GovActionStateView(
                liveId,
                new java.util.LinkedHashMap<>(), // no committee votes
                new java.util.LinkedHashMap<>(
                    Map.of(
                        Credential.keyHash(drepKey),
                        com.zw3rk.bean.ledger.conway.Governance.Vote.YES)),
                new java.util.LinkedHashMap<>(), // no pool votes
                procedure,
                305,
                335));
    byte[] expected = StakingQueryCodec.encodeProposals(List.of(snapGasBytes, expectedLiveGas));
    assertArrayEquals(expected, cbor, "snapshot proposal then byte-exact post-snapshot proposal");
  }

  @Test
  void proposalsServesOnlyPostSnapshotWhenNoSnapshotProposals() {
    // A fresh/empty-snapshot node that follows a block tabling a proposal still serves it
    // byte-exact.
    byte[] txId = h28(0xdd);
    GovActionId liveId = new GovActionId(txId, 0);
    byte[] procedure = stockProcedure(2_000_000L);
    var gov =
        new com.zw3rk.bean.ledger.conway.Governance.TxGovernance(
            List.of(
                new com.zw3rk.bean.ledger.conway.Governance.ProposalProcedure(
                    2_000_000L,
                    new byte[29],
                    new com.zw3rk.bean.ledger.conway.Governance.GovAction.InfoAction())),
            Map.of());
    com.zw3rk.bean.ledger.conway.GovState live =
        com.zw3rk.bean.ledger.conway.GovState.EMPTY.applyAll(
            List.of(
                new com.zw3rk.bean.ledger.conway.GovState.TxGov(
                    txId, gov, List.of(procedure), 300, 30)));

    SnapshotNodeQueryState s =
        new SnapshotNodeQueryState(pparamsWithKeyDeposit(), null, stubReader(), true);
    s.bindProposals(new java.util.LinkedHashMap<>(), () -> java.util.Set.of(), () -> live);
    // WS80: after the boundary into epoch 301 the RATIFY monitor's pulser freeze holds it.
    s.bindPulserProposals(epoch -> Optional.of(live), slot -> 301L);

    byte[] cbor = s.proposalsCbor(new CborWriter().writeArrayHeader(0).toByteArray());
    byte[] expectedGas =
        StakingQueryCodec.encodeGovActionState(
            new StakingQueryCodec.GovActionStateView(
                liveId,
                new java.util.LinkedHashMap<>(),
                new java.util.LinkedHashMap<>(),
                new java.util.LinkedHashMap<>(),
                procedure,
                300,
                330));
    assertArrayEquals(
        StakingQueryCodec.encodeProposals(List.of(expectedGas)),
        cbor,
        "only the post-snapshot proposal, byte-exact");
  }

  // ---- helpers ------------------------------------------------------------------------------

  /**
   * An InfoAction proposal procedure in the stock form (WS80): deposit, account, action, anchor.
   */
  private static byte[] stockProcedure(long deposit) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeUInt(deposit)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.enterprise(0))
        .writeArrayHeader(1)
        .writeUInt(6) // InfoAction
        .writeArrayHeader(2)
        .writeText("https://")
        .writeBytes(new byte[32]) // anchor
        .toByteArray();
  }

  /**
   * Encode a {@code Set<poolId>} query argument (a plain definite array of 28-byte byte strings).
   */
  private static byte[] poolIdSet(byte[]... ids) {
    CborWriter w = new CborWriter().writeArrayHeader(ids.length);
    for (byte[] id : ids) {
      w.writeBytes(id);
    }
    return w.toByteArray();
  }

  private static byte[] readBytes(CborReader r) {
    return r.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
  }

  /** Encode a {@code Set<Credential>} query argument (a plain definite array of [credType,b28]). */
  private static byte[] credSet(Credential... creds) {
    CborWriter w = new CborWriter().writeArrayHeader(creds.length);
    for (Credential c : creds) {
      StakingQueryCodec.writeCredential(w, c);
    }
    return w.toByteArray();
  }

  /** Read and discard a credential {@code [0|1, b28]} key. */
  private static void readCredential(CborReader r) {
    r.readArrayHeader();
    r.readUInt();
    r.readByteString();
  }
}
