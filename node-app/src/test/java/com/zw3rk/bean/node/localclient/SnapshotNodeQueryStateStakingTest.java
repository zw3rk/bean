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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Credential;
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
    assertEquals(KEY_DEPOSIT, r.readUInt(), "deposit is the keyDeposit pparam");
  }

  @Test
  void depositsOmitsUnregisteredCred() {
    byte[] cbor =
        queryState(populatedLedger())
            .stakeDelegDepositsCbor(credSet(Credential.keyHash(h28(0xbb))));
    assertArrayEquals(new CborWriter().writeMapHeader(0).toByteArray(), cbor);
  }

  @Test
  void depositsEmptyForEmptyCredSet() {
    assertTrue(
        queryState(populatedLedger()).stakeDelegDepositsCbor(credSet()).length == 1,
        "empty cred set → empty map (single 0xa0 byte)");
  }

  // ---- helpers ------------------------------------------------------------------------------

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
