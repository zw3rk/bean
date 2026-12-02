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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.StakeDelegationCerts;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link LeiosBlsStakeLoader} — the join that gives {@code
 * LeiosBlsStake.fromRegistration} its call site.
 *
 * <h2>Real shapes, not fixtures</h2>
 *
 * The {@code leios_key} side of every test here is produced by driving a real {@code
 * pool_registration} certificate through bean's <b>production</b> decoder ({@link
 * StakeDelegationCerts#decodeCertificates}) — the same code on the live fold path — and the keys in
 * those certificates are real BLS12-381 keys with real proofs of possession, not filler bytes. So a
 * passing test means: chain CBOR → production ledger decode → join → committee seat carrying that
 * exact key. The σ side uses the real {@link PoolDistribution} record the ledger serves.
 */
final class LeiosBlsStakeLoaderTest {

  private static final HexFormat HEX = HexFormat.of();

  private static byte[] poolId(int n) {
    byte[] id = new byte[28];
    id[26] = (byte) (n >>> 8);
    id[27] = (byte) n;
    return id;
  }

  private static byte[] vrf(int n) {
    byte[] v = new byte[32];
    Arrays.fill(v, (byte) n);
    return v;
  }

  private static BigInteger sk(int seed) {
    byte[] ikm = new byte[32];
    ikm[31] = (byte) seed;
    ikm[0] = (byte) (seed * 17 + 3);
    return BlsVote.secretKeyFromIetfKeygen(ikm);
  }

  private static byte[] rewardAccount() {
    byte[] a = new byte[29];
    a[0] = (byte) 0xE1;
    Arrays.fill(a, 1, 29, (byte) 0x44);
    return a;
  }

  /**
   * A real {@code pool_registration} certificate for {@code poolId}, optionally carrying a real
   * {@code leios_key}. Field layout is upstream's flattened {@code pool_params} with the optional
   * slot at position 3 (see {@code Regression_w30_pool_params_leios_key}).
   */
  private static byte[] registrationCert(byte[] poolId, byte[] vrfHash, byte[] encodedLeiosKey) {
    int fields = encodedLeiosKey == null ? 10 : 11;
    CborWriter w = new CborWriter().writeArrayHeader(1);
    w.writeArrayHeader(fields).writeUInt(3);
    w.writeBytes(poolId).writeBytes(vrfHash);
    if (encodedLeiosKey != null) {
      w.writeEncoded(encodedLeiosKey);
    }
    w.writeUInt(1_000_000L).writeUInt(340L);
    w.writeTag(30).writeArrayHeader(2).writeUInt(1).writeUInt(50);
    w.writeBytes(rewardAccount());
    w.writeArrayHeader(1).writeBytes(poolId);
    w.writeArrayHeader(0);
    w.writeNull();
    return w.toByteArray();
  }

  private static byte[] encodedLeiosKey(byte[] pubKey, byte[] proof) {
    return new CborWriter().writeArrayHeader(2).writeBytes(pubKey).writeBytes(proof).toByteArray();
  }

  /** Decode a registration through the PRODUCTION decoder and return its parameters. */
  private static PoolParameters decodeParams(byte[] certificatesArray) {
    return StakeDelegationCerts.decodeCertificates(
            new CborReader(MemorySegment.ofArray(certificatesArray)))
        .poolRegistrations()
        .get(0)
        .params();
  }

  /** Parameters for a pool that registered a real, self-consistent Leios key. */
  private static PoolParameters registeredWithKey(int n, BigInteger secret) {
    return decodeParams(
        registrationCert(
            poolId(n),
            vrf(n),
            encodedLeiosKey(BlsVote.publicKey(secret), BlsVote.possessionProof(secret, BlsVote.PopDst.SIGNING_SUITE))));
  }

  /** Parameters for a pool that registered no Leios key (the pre-w30 10-element form). */
  private static PoolParameters registeredWithoutKey(int n) {
    return decodeParams(registrationCert(poolId(n), vrf(n), null));
  }

  private static PoolDistribution.PoolStake stake(int n, long num, long den) {
    return new PoolDistribution.PoolStake(poolId(n), vrf(n), num, den, num);
  }

  /** The lookup a real call site passes: {@code ledgerState::currentPoolParametersOf}. */
  private static java.util.function.Function<String, Optional<PoolParameters>> lookup(
      Map<Integer, PoolParameters> byPool) {
    Map<String, PoolParameters> byHex = new HashMap<>();
    byPool.forEach((n, p) -> byHex.put(HEX.formatHex(poolId(n)), p));
    return hex -> Optional.ofNullable(byHex.get(hex));
  }

  private static List<Integer> seatedPools(LeiosSeatCommittee committee) {
    List<Integer> ids = new ArrayList<>();
    for (LeiosSeatCommittee.Seat s : committee.seats()) {
      byte[] p = s.poolId();
      ids.add(((p[26] & 0xFF) << 8) | (p[27] & 0xFF));
    }
    return ids;
  }

  /**
   * (+) THE property. A pool that registered a {@code leios_key} on-chain gets a seat carrying that
   * exact key — end to end from real certificate CBOR through the production decoder.
   */
  @Test
  void aRegisteredPoolGetsASeatCarryingItsExactOnChainKey() {
    BigInteger secret = sk(1);
    PoolDistribution pd = new PoolDistribution(List.of(stake(1, 50, 100)), 50);
    LeiosSeatCommittee committee =
        LeiosBlsStakeLoader.committeeFor(pd, lookup(Map.of(1, registeredWithKey(1, secret))));

    assertEquals(1, committee.size());
    LeiosSeatCommittee.Seat seat = committee.resolveSeat(0).orElseThrow();
    assertTrue(seat.keyed(), "a valid on-chain registration must key the seat");
    assertArrayEquals(
        BlsVote.publicKey(secret),
        seat.verificationKey(),
        "the seat must carry the EXACT registered leios_pubkey");
    assertEquals(OptionalInt.of(0), committee.seatIdFor(BlsVote.publicKey(secret)));
  }

  /**
   * (+/-) THE other half. A pool that registered no key is seated KEYLESS — not dropped — and does
   * not shift the seat index of any other pool. Asserted by building the same distribution twice,
   * once where the middle pool registered a key and once where it did not: the seat ORDER must be
   * identical and only the keyed-ness must differ.
   */
  @Test
  void anUnregisteredPoolIsSeatedKeylessAndShiftsNoOtherSeat() {
    PoolDistribution pd =
        new PoolDistribution(List.of(stake(1, 50, 100), stake(2, 30, 100), stake(3, 20, 100)), 100);

    Map<Integer, PoolParameters> allRegistered = new HashMap<>();
    allRegistered.put(1, registeredWithKey(1, sk(1)));
    allRegistered.put(2, registeredWithKey(2, sk(2)));
    allRegistered.put(3, registeredWithKey(3, sk(3)));

    Map<Integer, PoolParameters> middleMissing = new HashMap<>(allRegistered);
    middleMissing.put(2, registeredWithoutKey(2));

    LeiosSeatCommittee full = LeiosBlsStakeLoader.committeeFor(pd, lookup(allRegistered));
    LeiosSeatCommittee gap = LeiosBlsStakeLoader.committeeFor(pd, lookup(middleMissing));

    assertEquals(3, gap.size(), "the unregistered pool keeps its seat");
    assertEquals(seatedPools(full), seatedPools(gap), "seat ORDER is identical");
    assertEquals(List.of(1, 2, 3), seatedPools(gap), "descending σ");

    assertTrue(gap.resolveSeat(0).orElseThrow().keyed());
    assertFalse(gap.resolveSeat(1).orElseThrow().keyed(), "no registration ⇒ keyless");
    assertTrue(gap.resolveSeat(2).orElseThrow().keyed());

    // The decisive check: pool 3's seat index is UNCHANGED by pool 2 having no key.
    assertEquals(OptionalInt.of(2), full.seatIdFor(BlsVote.publicKey(sk(3))));
    assertEquals(OptionalInt.of(2), gap.seatIdFor(BlsVote.publicKey(sk(3))));
  }

  /**
   * (-) A pool the parameters lookup does not know at all — absent from the map, not merely absent
   * a key — is likewise seated keyless rather than dropped. This is the reachable case: the
   * distribution is filtered by {@code registeredPools} while the parameters map is populated
   * separately, so the two can disagree.
   */
  @Test
  void aPoolMissingFromTheParametersMapIsStillSeated() {
    PoolDistribution pd = new PoolDistribution(List.of(stake(1, 60, 100), stake(2, 40, 100)), 100);
    LeiosSeatCommittee committee =
        LeiosBlsStakeLoader.committeeFor(pd, lookup(Map.of(1, registeredWithKey(1, sk(1)))));
    assertEquals(2, committee.size(), "the unknown pool must NOT be dropped");
    assertEquals(List.of(1, 2), seatedPools(committee));
    assertTrue(committee.resolveSeat(0).orElseThrow().keyed());
    assertFalse(committee.resolveSeat(1).orElseThrow().keyed());
  }

  /**
   * (+) Every pool in the distribution produces exactly one entry, in one-to-one correspondence.
   * Stated directly on {@link LeiosBlsStakeLoader#join} because it is the invariant the whole seat
   * numbering rests on.
   */
  @Test
  void joinIsOneEntryPerDistributionPool() {
    PoolDistribution pd =
        new PoolDistribution(
            List.of(stake(1, 40, 100), stake(2, 0, 100), stake(3, 30, 100), stake(4, 30, 100)),
            100);
    List<LeiosBlsStake> joined =
        LeiosBlsStakeLoader.join(pd, lookup(Map.of(1, registeredWithKey(1, sk(1))))).entries();
    assertEquals(4, joined.size());
    List<String> got = new ArrayList<>();
    for (LeiosBlsStake e : joined) {
      got.add(HEX.formatHex(e.poolId()));
    }
    assertEquals(
        List.of(
            HEX.formatHex(poolId(1)),
            HEX.formatHex(poolId(2)),
            HEX.formatHex(poolId(3)),
            HEX.formatHex(poolId(4))),
        got,
        "one entry per pool, distribution order preserved");
    assertTrue(joined.get(0).hasRegisteredKey());
    assertFalse(joined.get(1).hasRegisteredKey());
  }

  /** (+) σ travels exactly: the joined entry's rational is the distribution's, unreduced. */
  @Test
  void sigmaTravelsExactly() {
    PoolDistribution pd =
        new PoolDistribution(List.of(stake(1, 123_456_789L, 1_000_000_007L)), 123_456_789L);
    LeiosBlsStake e = LeiosBlsStakeLoader.join(pd, lookup(Map.of())).entries().get(0);
    assertEquals(123_456_789L, e.sigmaNumerator());
    assertEquals(1_000_000_007L, e.sigmaDenominator());
  }

  /**
   * (-) A malformed captured {@code leios_key} propagates as a failure rather than being silently
   * downgraded to keyless. A keyless seat is a legitimate ledger state; corrupt bytes are not, and
   * conflating them would leave bean with the right seat count and the wrong key table.
   *
   * <p>The malformed value is injected via {@code PoolParameters.withLeiosKey} because bean's
   * registration decoder correctly refuses to produce one — which is itself the point: the only way
   * to reach this branch is state corruption, and it must be loud.
   */
  @Test
  void aMalformedCapturedKeyIsNotSilentlyDowngraded() {
    PoolParameters corrupt =
        registeredWithoutKey(1)
            .withLeiosKey(Optional.of(new CborWriter().writeArrayHeader(0).toByteArray()));
    PoolDistribution pd = new PoolDistribution(List.of(stake(1, 50, 100)), 50);
    assertThrows(
        RuntimeException.class,
        () -> LeiosBlsStakeLoader.join(pd, lookup(Map.of(1, corrupt))),
        "a corrupt leios_key must not be read as 'no key'");
  }

  /** (-) A degenerate zero denominator becomes a zero-weight seat, never a dropped pool. */
  @Test
  void aDegenerateDenominatorStillKeepsTheSeat() {
    PoolDistribution pd =
        new PoolDistribution(
            List.of(stake(1, 60, 100), new PoolDistribution.PoolStake(poolId(2), vrf(2), 5, 0, 5)),
            // 60 + 5: the fixture's total must at least cover the stake it lists, or the two halves
            // describe different ledger states and the join rejects them. (It said 60, which
            // predates the total being carried at all.)
            65);
    LeiosSeatCommittee committee =
        LeiosBlsStakeLoader.committeeFor(pd, lookup(Map.of(1, registeredWithKey(1, sk(1)))));
    assertEquals(2, committee.size());
    assertEquals(List.of(1, 2), seatedPools(committee), "σ=0 sorts last, seat retained");
  }

  /** (-) An empty distribution yields an empty committee, not an exception. */
  @Test
  void anEmptyDistributionYieldsAnEmptyCommittee() {
    LeiosSeatCommittee committee =
        LeiosBlsStakeLoader.committeeFor(new PoolDistribution(List.of(), 0), lookup(Map.of()));
    assertEquals(0, committee.size());
  }

  /**
   * (-) A lookup that returns {@code null} is a caller bug and is rejected, not treated as empty.
   */
  @Test
  void rejectsANullReturningLookup() {
    PoolDistribution pd = new PoolDistribution(List.of(stake(1, 50, 100)), 50);
    assertThrows(NullPointerException.class, () -> LeiosBlsStakeLoader.join(pd, hex -> null));
  }

  /**
   * (+/-) The quorum weight is the ledger's ABSOLUTE stake — {@code
   * PoolDistribution.PoolStake.totalStake} — and NOT σ's numerator.
   *
   * <p>This pins the equivalence the w32-only committee rests on. The retired legacy path built its
   * weights via {@code FullNodeMain.toPoolStakes}, which read {@code p.totalStake()}; this loader
   * now carries that same value so {@code LeiosCommittee.Member.stake}, {@code totalActiveStake}
   * and the τ quorum denominator are unchanged. Every other fixture here happens to set {@code
   * totalStake == stakeNumerator}, so swapping the two would go unnoticed — on a real chain σ's
   * numerator is a reduced rational, not lovelace, and that swap would silently corrupt quorum on
   * the live producer. This is the one fixture where the two differ.
   */
  @Test
  void theQuorumWeightIsAbsoluteStakeNotTheSigmaNumerator() {
    PoolDistribution pd =
        new PoolDistribution(
            List.of(new PoolDistribution.PoolStake(poolId(1), vrf(1), 1, 4, 250_000_000L)),
            1_000_000_000L);
    List<LeiosBlsStake> joined = LeiosBlsStakeLoader.join(pd, lookup(Map.of())).entries();
    assertEquals(1, joined.size());
    LeiosBlsStake entry = joined.get(0);
    assertEquals(
        250_000_000L, entry.stake(), "the quorum weight must be totalStake, not σ's numerator (1)");
    assertEquals(1, entry.sigmaNumerator(), "σ is carried exactly, unnormalised");
    assertEquals(4, entry.sigmaDenominator());
  }

  /**
   * (+/-) The ledger's {@code totalActiveStake} travels with the entries, unchanged — the quorum
   * denominator, which is NOT recomputable from what the join emits.
   *
   * <p>{@code StakeSnapshots.distributionOf} sums the total over EVERY pool ({@code
   * StakeSnapshots.java:135}) and only then drops the pools with no VRF key at the freeze ({@code
   * :141}), so Σ(listed stake) is strictly smaller here: 250 + 300 = 550 out of a published
   * 1_000_000_000. Summing the join's own output instead would hand the tally a denominator ~1.8
   * million times too small and certify anything.
   *
   * <p>σ is no escape hatch either: it arrives GCD-reduced from {@code
   * StakingQueryCodec.encodePoolDistr}, and the reduced 1/4 below carries no trace of the total.
   */
  @Test
  void theLedgerTotalActiveStakeTravelsWithTheEntries() {
    PoolDistribution pd =
        new PoolDistribution(
            List.of(
                new PoolDistribution.PoolStake(poolId(1), vrf(1), 1, 4, 250L),
                new PoolDistribution.PoolStake(poolId(2), vrf(2), 3, 10, 300L)),
            1_000_000_000L);
    LeiosBlsStakeDistribution joined = LeiosBlsStakeLoader.join(pd, lookup(Map.of()));
    assertEquals(
        1_000_000_000L,
        joined.totalActiveStake(),
        "the quorum denominator is the ledger's published total, never Σ over the listed pools");
    assertEquals(550L, joined.entries().stream().mapToLong(LeiosBlsStake::stake).sum());
  }

  /**
   * (-) Entries that outweigh their own total are a malformed distribution — the two halves came
   * from different ledger states — and are rejected at the join rather than carried into the tally,
   * where a denominator below its own numerators would certify every quorum.
   */
  @Test
  void rejectsListedStakeExceedingTheDistributionTotal() {
    PoolDistribution pd = new PoolDistribution(List.of(stake(1, 60, 100)), 59L);
    assertThrows(
        IllegalArgumentException.class,
        () -> LeiosBlsStakeLoader.join(pd, lookup(Map.of())),
        "Σ(listed) > total cannot be a real ledger state");
  }
}
