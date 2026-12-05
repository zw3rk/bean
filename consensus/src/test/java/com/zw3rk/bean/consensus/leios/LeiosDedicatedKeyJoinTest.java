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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Where the committee gets its key from once cardano-ledger#6048 moves the Leios voting key out of
 * {@code pool_params} and into its own certificate.
 *
 * <p>Two sources coexist for the whole transition: the <b>dedicated</b> tag-19 registration, and
 * the legacy {@code pool_params.leios_key} slot bean reads today. The dedicated one wins when it is
 * active; the legacy one is the fallback, so bean keeps keying seats correctly on the chain it is
 * following right now, where the certificate does not exist yet.
 *
 * <p>The seat invariant is unchanged and non-negotiable: every distribution pool produces exactly
 * one seat. A key that has not activated yet makes the seat <em>keyless</em>, never absent — a
 * dropped pool shifts every seat index above it, and a seat index is what a vote carries.
 *
 * <p><b>Red observable:</b> making the loader read the legacy slot unconditionally makes {@link
 * #theDedicatedRegistrationWinsOverTheLegacySlot} seat the stale key; dropping the epoch filter
 * makes {@link #anUnactivatedDedicatedKeyDoesNotSeatEarly} key a seat two epochs before the network
 * does.
 */
final class LeiosDedicatedKeyJoinTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] poolId(int n) {
    byte[] id = new byte[28];
    id[26] = (byte) (n >>> 8);
    id[27] = (byte) n;
    return id;
  }

  private static BigInteger sk(int seed) {
    byte[] ikm = new byte[32];
    ikm[31] = (byte) seed;
    ikm[0] = (byte) (seed * 7 + 1);
    return BlsVote.secretKeyFromIetfKeygen(ikm);
  }

  private static PoolDistribution.PoolStake stake(int n, long num, long den) {
    return new PoolDistribution.PoolStake(poolId(n), new byte[32], num, den, num);
  }

  /** No legacy {@code pool_params.leios_key} for anyone — the post-#6048 world. */
  private static java.util.function.Function<String, Optional<PoolParameters>> noLegacyKeys() {
    return hex -> Optional.empty();
  }

  private static LeiosVotingKeys dedicated(int pool, BigInteger secret, long registeredEpoch) {
    return new LeiosVotingKeys(
        Map.of(
            HEX.formatHex(poolId(pool)),
            new LedgerState.LeiosKeyState(
                BlsVote.publicKey(secret), BlsVote.possessionProof(secret, BlsVote.PopDst.SIGNING_SUITE), registeredEpoch)),
        374);
  }

  /** (+) An activated tag-19 registration keys the seat with exactly the registered key. */
  @Test
  void anActivatedDedicatedRegistrationKeysTheSeat() {
    BigInteger secret = sk(1);
    PoolDistribution pd = new PoolDistribution(List.of(stake(1, 50, 100)), 50);
    LeiosBlsStakeDistribution joined =
        LeiosBlsStakeLoader.join(pd, noLegacyKeys(), dedicated(1, secret, 10), 12);
    LeiosSeatCommittee committee = LeiosSeatCommittee.select(joined.entries(), 99, 100);

    assertEquals(1, committee.size());
    LeiosSeatCommittee.Seat seat = committee.resolveSeat(0).orElseThrow();
    assertTrue(seat.keyed(), "a valid tag-19 registration must key the seat");
    assertArrayEquals(BlsVote.publicKey(secret), seat.verificationKey());
  }

  /**
   * (-) The same registration, one epoch too early. The seat exists and is <b>keyless</b>: upstream
   * keys the committee from the snapshotted distribution, so bean must wait the same two boundaries
   * or it disagrees with the network about which certificates are valid.
   */
  @Test
  void anUnactivatedDedicatedKeyDoesNotSeatEarly() {
    PoolDistribution pd = new PoolDistribution(List.of(stake(1, 50, 100)), 50);
    LeiosBlsStakeDistribution joined =
        LeiosBlsStakeLoader.join(pd, noLegacyKeys(), dedicated(1, sk(1), 10), 11);
    LeiosSeatCommittee committee = LeiosSeatCommittee.select(joined.entries(), 99, 100);

    assertEquals(
        1, committee.size(), "the pool keeps its seat — a dropped seat shifts every index");
    assertFalse(committee.resolveSeat(0).orElseThrow().keyed(), "but it is not keyed yet");
  }

  /** (-) An expired key is keyless too, judged against the distribution's epoch. */
  @Test
  void anExpiredDedicatedKeyIsKeyless() {
    PoolDistribution pd = new PoolDistribution(List.of(stake(1, 50, 100)), 50);
    LeiosBlsStakeDistribution joined =
        LeiosBlsStakeLoader.join(pd, noLegacyKeys(), dedicated(1, sk(1), 10), 10 + 374);
    assertFalse(joined.entries().get(0).hasRegisteredKey());
  }

  /**
   * (+) The dedicated registration takes precedence over a legacy {@code pool_params} slot for the
   * same pool. During the transition a pool may still carry a stale w30 key; the certificate is the
   * newer, epoch-stamped statement and must win.
   */
  @Test
  void theDedicatedRegistrationWinsOverTheLegacySlot() {
    BigInteger legacySecret = sk(2);
    BigInteger dedicatedSecret = sk(3);
    PoolParameters legacy =
        new PoolParameters(
                1_000_000L,
                340L,
                com.zw3rk.bean.ledger.conway.Ratio.of(1, 50),
                com.zw3rk.bean.ledger.conway.Credential.keyHash(new byte[28]),
                List.of())
            .withLeiosKey(
                Optional.of(
                    PoolParameters.encodeLeiosKey(
                        BlsVote.publicKey(legacySecret), BlsVote.possessionProof(legacySecret, BlsVote.PopDst.SIGNING_SUITE))));

    PoolDistribution pd = new PoolDistribution(List.of(stake(1, 50, 100)), 50);
    LeiosBlsStakeDistribution joined =
        LeiosBlsStakeLoader.join(
            pd, hex -> Optional.of(legacy), dedicated(1, dedicatedSecret, 10), 12);

    assertArrayEquals(
        BlsVote.publicKey(dedicatedSecret),
        joined.entries().get(0).blsPublicKey(),
        "the tag-19 certificate is the newer statement and must win");
  }

  /**
   * (+) …but only while the dedicated key is active. Before activation the legacy slot is still the
   * pool's current on-chain key and is used, which is what keeps today's chain working.
   */
  @Test
  void theLegacySlotIsStillTheFallbackBeforeActivation() {
    BigInteger legacySecret = sk(4);
    PoolParameters legacy =
        new PoolParameters(
                1_000_000L,
                340L,
                com.zw3rk.bean.ledger.conway.Ratio.of(1, 50),
                com.zw3rk.bean.ledger.conway.Credential.keyHash(new byte[28]),
                List.of())
            .withLeiosKey(
                Optional.of(
                    PoolParameters.encodeLeiosKey(
                        BlsVote.publicKey(legacySecret), BlsVote.possessionProof(legacySecret, BlsVote.PopDst.SIGNING_SUITE))));

    PoolDistribution pd = new PoolDistribution(List.of(stake(1, 50, 100)), 50);
    LeiosBlsStakeDistribution joined =
        LeiosBlsStakeLoader.join(pd, hex -> Optional.of(legacy), dedicated(1, sk(5), 10), 11);

    assertArrayEquals(
        BlsVote.publicKey(legacySecret),
        joined.entries().get(0).blsPublicKey(),
        "before the tag-19 key activates the legacy slot is the pool's current key");
  }

  /**
   * (+) The two-argument overload is exactly the pre-#6048 behaviour — no dedicated keys, no epoch,
   * legacy slot only. Every existing call site keeps its meaning.
   */
  @Test
  void theLegacyOverloadIsUnchanged() {
    PoolDistribution pd = new PoolDistribution(List.of(stake(1, 50, 100)), 50);
    LeiosBlsStakeDistribution viaLegacyOverload = LeiosBlsStakeLoader.join(pd, noLegacyKeys());
    LeiosBlsStakeDistribution explicitlyNone =
        LeiosBlsStakeLoader.join(pd, noLegacyKeys(), LeiosVotingKeys.NONE, -1);
    assertFalse(viaLegacyOverload.entries().get(0).hasRegisteredKey());
    assertEquals(
        explicitlyNone.entries().size(),
        viaLegacyOverload.entries().size(),
        "the overload must not change the seat count");
  }

  /**
   * (-) An unknown distribution epoch ({@code -1}) disables the dedicated source rather than
   * guessing. Seating a key the network has not activated is worse than not seating one at all.
   */
  @Test
  void anUnknownEpochDisablesTheDedicatedSource() {
    PoolDistribution pd = new PoolDistribution(List.of(stake(1, 50, 100)), 50);
    LeiosBlsStakeDistribution joined =
        LeiosBlsStakeLoader.join(pd, noLegacyKeys(), dedicated(1, sk(1), 10), -1);
    assertFalse(joined.entries().get(0).hasRegisteredKey());
  }
}
