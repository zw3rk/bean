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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.BlsVote;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.OptionalInt;
import org.junit.jupiter.api.Test;

/**
 * Tests for {@link LeiosSeatCommittee} — the {@code prototype-2026w32} committee.
 *
 * <p>Every assertion below is a port of a specific upstream rule, cited on the test. Sources:
 * {@code ouroboros-consensus@6dc84b8fe} ({@code LeiosDemoTypes.hs:680-692}, {@code
 * Shelley/Ledger/Ledger.hs:1010-1035}) and {@code
 * cardano-base@9c6078d9c39c542abcb5912d0d7c222b7ba8a03d} ({@code
 * cardano-crypto-leios/src/Cardano/Crypto/Leios.hs}).
 */
final class LeiosSeatCommitteeTest {

  /** A 4-byte big-endian pool id, so {@code compareUnsigned} ordering is well-defined. */
  private static byte[] pid(int n) {
    return new byte[] {(byte) (n >>> 24), (byte) (n >>> 16), (byte) (n >>> 8), (byte) n};
  }

  private static BigInteger sk(int seed) {
    byte[] ikm = new byte[32];
    ikm[31] = (byte) seed;
    ikm[0] = (byte) (seed * 31 + 5);
    return BlsVote.secretKeyFromIetfKeygen(ikm);
  }

  /** A pool with a correctly registered, verifying {@code leios_key}. */
  private static LeiosBlsStake keyed(int id, long sigmaNum, long sigmaDen) {
    BigInteger secret = sk(id);
    byte[] vkey = BlsVote.publicKey(secret);
    return new LeiosBlsStake(pid(id), sigmaNum, sigmaDen, vkey, BlsVote.possessionProof(secret));
  }

  /** A pool that registered a key but with a proof of possession belonging to a different key. */
  private static LeiosBlsStake badProof(int id, long sigmaNum, long sigmaDen) {
    return new LeiosBlsStake(
        pid(id),
        sigmaNum,
        sigmaDen,
        BlsVote.publicKey(sk(id)),
        BlsVote.possessionProof(sk(id + 1000)));
  }

  private static LeiosBlsStake keyless(int id, long sigmaNum, long sigmaDen) {
    return LeiosBlsStake.keyless(pid(id), sigmaNum, sigmaDen);
  }

  private static List<Integer> seatedPoolIds(LeiosSeatCommittee committee) {
    List<Integer> ids = new ArrayList<>();
    for (LeiosSeatCommittee.Seat s : committee.seats()) {
      byte[] p = s.poolId();
      ids.add(((p[0] & 0xFF) << 24) | ((p[1] & 0xFF) << 16) | ((p[2] & 0xFF) << 8) | (p[3] & 0xFF));
    }
    return ids;
  }

  // ---- ordering ---------------------------------------------------------------------------------

  /**
   * (+) {@code sortOn (Down . snd)}: seats run in <b>descending</b> σ. Seat 0 is the largest pool.
   */
  @Test
  void seatsRunDescendingByStake() {
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.select(
            List.of(keyless(2, 20, 100), keyless(1, 50, 100), keyless(3, 30, 100)), 1, 1);
    assertEquals(List.of(1, 3, 2), seatedPoolIds(committee), "σ 0.5, 0.3, 0.2");
  }

  /**
   * (-) The w32 order is NOT the pre-w32 order. {@link LeiosCommittee}'s compiled default is {@code
   * sortOn voterWeight} — ascending — so the same distribution must come out reversed there. If
   * this ever stops being a real difference, the whole w32 gate is pointless and the two paths have
   * silently converged.
   */
  @Test
  void theW32OrderIsTheReverseOfThePreW32Order() {
    List<LeiosBlsStake> distribution =
        List.of(keyless(2, 20, 100), keyless(1, 50, 100), keyless(3, 30, 100));
    List<Integer> w32 = seatedPoolIds(LeiosSeatCommittee.select(distribution, 1, 1));

    List<PoolStake> legacy =
        List.of(
            new PoolStake(pid(2), 20, 20, 100),
            new PoolStake(pid(1), 50, 50, 100),
            new PoolStake(pid(3), 30, 30, 100));
    List<Integer> ascending = new ArrayList<>();
    for (LeiosCommittee.Member m :
        LeiosCommittee.select(legacy, 1, 1, LeiosCommittee.SeatOrder.ASCENDING).members()) {
      byte[] p = m.poolId();
      ascending.add(
          ((p[0] & 0xFF) << 24) | ((p[1] & 0xFF) << 16) | ((p[2] & 0xFF) << 8) | (p[3] & 0xFF));
    }
    assertNotEquals(ascending, w32, "the seat orders must differ");
    List<Integer> reversed = new ArrayList<>(ascending);
    Collections.reverse(reversed);
    assertEquals(reversed, w32, "and differ by exactly the direction flip");
  }

  /**
   * (+) Ties keep <b>ascending pool-id</b> order. Upstream's {@code sortOn} is stable over {@code
   * Map.elems}, i.e. pool-key-hash ascending, so equal-σ pools stay in key order.
   */
  @Test
  void equalStakeTiesRunInAscendingPoolIdOrder() {
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.select(
            List.of(keyless(9, 10, 100), keyless(4, 10, 100), keyless(7, 10, 100)), 1, 1);
    assertEquals(List.of(4, 7, 9), seatedPoolIds(committee));
  }

  /**
   * (-) The result must not depend on the caller's iteration order. Upstream reads a {@code Map};
   * bean reads a list, so an input-order-sensitive sort would produce a seat table that differs per
   * node while every node's own committee looked internally consistent.
   */
  @Test
  void inputOrderDoesNotAffectSeats() {
    List<LeiosBlsStake> forward =
        List.of(keyless(1, 10, 100), keyless(2, 10, 100), keyless(3, 40, 100));
    List<LeiosBlsStake> shuffled = new ArrayList<>(forward);
    Collections.reverse(shuffled);
    assertEquals(
        seatedPoolIds(LeiosSeatCommittee.select(forward, 1, 1)),
        seatedPoolIds(LeiosSeatCommittee.select(shuffled, 1, 1)));
  }

  // ---- truncation -------------------------------------------------------------------------------

  /**
   * (+) The coverage prefix <b>overshoots</b> the target: the guard {@code acc >= target} is tested
   * on the stake of the PRECEDING seats, so the entry that crosses the line is still taken.
   *
   * <p>σ = 0.4, 0.3, 0.3 at σ_c = 1/2: acc 0 &lt; 1/2 take 0.4; acc 0.4 &lt; 1/2 take 0.3; acc 0.7
   * ≥ 1/2 stop.
   */
  @Test
  void coveragePrefixOvershootsTheTarget() {
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.select(
            List.of(keyless(1, 40, 100), keyless(2, 30, 100), keyless(3, 30, 100)), 1, 2);
    assertEquals(List.of(1, 2), seatedPoolIds(committee), "the crossing entry is included");
    assertEquals(2, committee.size());
  }

  /**
   * (+) When the whole distribution sums to less than the target, <b>every</b> entry is seated —
   * including σ = 0 entries, which contribute no coverage but are still reached while {@code acc <
   * target}. At the pinned σ_c = 99/100 this is the normal case for a distribution that does not
   * quite total 1.
   *
   * <p>This is the rule most easily got wrong, and getting it wrong is unrecoverable: dropping a
   * zero-stake pool shifts every seat index above it, so no vote verifies in either direction.
   */
  @Test
  void zeroStakePoolsAreSeatedWhenCoverageIsNeverReached() {
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.select(
            List.of(keyless(1, 50, 100), keyless(2, 0, 100), keyless(3, 0, 100)));
    assertEquals(3, committee.size(), "σ_c = 99/100 is never reached, so nothing is truncated");
    assertEquals(List.of(1, 2, 3), seatedPoolIds(committee), "zero-stake pools sort last, by id");
  }

  /**
   * (-) A zero-stake pool must NOT be dropped, and must NOT shift the seats above it. Contrast with
   * the pre-w32 {@link LeiosCommittee}, whose truncation branch deliberately breaks out at the
   * first zero-stake pool — correct for its own rule, wrong for this one.
   */
  @Test
  void aLeadingZeroStakePoolDoesNotShiftOtherSeats() {
    LeiosSeatCommittee withZero =
        LeiosSeatCommittee.select(
            List.of(keyless(1, 60, 100), keyless(2, 30, 100), keyless(5, 0, 100)));
    assertEquals(List.of(1, 2, 5), seatedPoolIds(withZero));
    assertEquals(60L, withZero.resolveSeat(0).orElseThrow().weightNumerator(), "σ 0.6 leads");
    // The zero-stake pool occupies the LAST seat, not none at all.
    assertEquals(3, withZero.size());
    assertEquals(0L, withZero.resolveSeat(2).orElseThrow().weightNumerator());
  }

  /**
   * (-) A zero-stake pool is NOT seated once coverage has already been reached. σ 0.6 + 0.4 hits
   * σ_c = 1/1 exactly, so the guard {@code acc >= target} fires before the zero-stake entry is
   * reached and truncates it away.
   *
   * <p>Together with {@link #zeroStakePoolsAreSeatedWhenCoverageIsNeverReached} this pins the rule
   * that actually decides a zero-stake pool's fate: not "is σ zero" but "had the target already
   * been met when we got to it". Deciding it on σ = 0 — the intuitive reading, and what the pre-w32
   * {@link LeiosCommittee} does — gives the right answer in one of these two cases and the wrong
   * one in the other.
   */
  @Test
  void zeroStakePoolsAreTruncatedOnceCoverageIsReached() {
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.select(
            List.of(keyless(1, 60, 100), keyless(2, 40, 100), keyless(3, 0, 100)), 1, 1);
    assertEquals(2, committee.size(), "acc = 1 ≥ σ_c before the zero-stake entry is taken");
    assertEquals(List.of(1, 2), seatedPoolIds(committee));
  }

  /** (-) A coverage target outside {@code (0,1]} is rejected. */
  @Test
  void rejectsAnOutOfRangeCoverageTarget() {
    List<LeiosBlsStake> d = List.of(keyless(1, 1, 1));
    assertThrows(IllegalArgumentException.class, () -> LeiosSeatCommittee.select(d, 0, 1));
    assertThrows(IllegalArgumentException.class, () -> LeiosSeatCommittee.select(d, 2, 1));
    assertThrows(IllegalArgumentException.class, () -> LeiosSeatCommittee.select(d, 1, 0));
    assertThrows(IllegalArgumentException.class, () -> LeiosSeatCommittee.select(d, -1, 2));
  }

  /** (+) The pinned coverage constant is {@code committeeStakeCoverage = 99 % 100}. */
  @Test
  void pinnedCoverageIsNinetyNineHundredths() {
    assertEquals(99, LeiosSeatCommittee.COVERAGE_NUMERATOR);
    assertEquals(100, LeiosSeatCommittee.COVERAGE_DENOMINATOR);
  }

  // ---- keying (mkLeiosCommittee) ----------------------------------------------------------------

  /** (+) A pool whose registered proof of possession verifies gets a KEYED seat. */
  @Test
  void aValidProofOfPossessionKeysTheSeat() {
    LeiosSeatCommittee committee = LeiosSeatCommittee.select(List.of(keyed(1, 50, 100)), 1, 1);
    LeiosSeatCommittee.Seat seat = committee.resolveSeat(0).orElseThrow();
    assertTrue(seat.keyed());
    assertArrayEquals(BlsVote.publicKey(sk(1)), seat.verificationKey());
    assertEquals(OptionalInt.of(0), committee.seatIdFor(BlsVote.publicKey(sk(1))));
  }

  /**
   * (-) A pool whose proof of possession does NOT verify is admitted <b>keyless</b>, not rejected —
   * "so one bad proof can't take down the committee" ({@code mkLeiosCommittee}). Critically the
   * seat still exists and still occupies its index, so seats above it do not shift.
   */
  @Test
  void anInvalidProofOfPossessionYieldsAKeylessSeatWithoutShifting() {
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.select(
            List.of(keyed(1, 50, 100), badProof(2, 30, 100), keyed(3, 20, 100)), 1, 1);
    assertEquals(3, committee.size(), "the bad registration is seated, not dropped");
    assertEquals(List.of(1, 2, 3), seatedPoolIds(committee));
    assertTrue(committee.resolveSeat(0).orElseThrow().keyed());
    assertFalse(committee.resolveSeat(1).orElseThrow().keyed(), "bad PoP ⇒ keyless");
    assertTrue(committee.resolveSeat(2).orElseThrow().keyed(), "seat 2 did not shift down");
    // Its key is present on-chain but must not resolve: a keyless seat can never vote.
    assertEquals(OptionalInt.empty(), committee.seatIdFor(BlsVote.publicKey(sk(2))));
    assertEquals(OptionalInt.of(2), committee.seatIdFor(BlsVote.publicKey(sk(3))));
  }

  /** (-) A pool that registered no {@code leios_key} at all is likewise seated but keyless. */
  @Test
  void anUnregisteredPoolIsSeatedButKeyless() {
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.select(List.of(keyed(1, 60, 100), keyless(2, 40, 100)), 1, 1);
    assertEquals(2, committee.size());
    assertTrue(committee.resolveSeat(0).orElseThrow().keyed());
    assertFalse(committee.resolveSeat(1).orElseThrow().keyed());
    assertEquals(OptionalInt.empty(), committee.keyedSeatIdForPool(pid(2)));
  }

  /**
   * (-) {@code leios_key} is a 2-field group: half a registration is a malformed input, not a
   * keyless pool, and must be rejected at construction rather than silently downgraded.
   */
  @Test
  void rejectsAHalfRegisteredLeiosKey() {
    byte[] vkey = BlsVote.publicKey(sk(1));
    byte[] pop = BlsVote.possessionProof(sk(1));
    assertThrows(IllegalArgumentException.class, () -> new LeiosBlsStake(pid(1), 1, 2, vkey, null));
    assertThrows(IllegalArgumentException.class, () -> new LeiosBlsStake(pid(1), 1, 2, null, pop));
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosBlsStake(pid(1), 1, 2, new byte[95], pop),
        "leios_pubkey must be 96 bytes");
    assertThrows(
        IllegalArgumentException.class,
        () -> new LeiosBlsStake(pid(1), 1, 2, vkey, new byte[47]),
        "leios_possessionproof must be 48 bytes");
  }

  // ---- seat resolution --------------------------------------------------------------------------

  /** (+) {@code resolveLeiosSeat} returns the seat at an in-range index. */
  @Test
  void resolvesAnInRangeSeat() {
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.select(List.of(keyed(1, 60, 100), keyed(2, 40, 100)), 1, 1);
    assertTrue(committee.resolveSeat(0).isPresent());
    assertTrue(committee.resolveSeat(1).isPresent());
  }

  /**
   * (-) An out-of-range index resolves to nothing — upstream's {@code V.!?} miss, which becomes
   * {@code SignerNotInCommittee}. A vote naming a seat past the bound must be rejected, never
   * wrapped or clamped onto a real seat.
   */
  @Test
  void refusesAnOutOfRangeSeatIndex() {
    LeiosSeatCommittee committee = LeiosSeatCommittee.select(List.of(keyed(1, 1, 1)), 1, 1);
    assertTrue(committee.resolveSeat(1).isEmpty(), "one past the end");
    assertTrue(committee.resolveSeat(-1).isEmpty(), "negative");
    assertTrue(committee.resolveSeat(0xFFFF).isEmpty(), "max word16");
    assertTrue(committee.resolveSeat(Integer.MAX_VALUE).isEmpty());
  }

  /** (-) An unknown verification key has no seat. */
  @Test
  void anUnknownKeyHasNoSeat() {
    LeiosSeatCommittee committee = LeiosSeatCommittee.select(List.of(keyed(1, 1, 1)), 1, 1);
    assertEquals(OptionalInt.empty(), committee.seatIdFor(BlsVote.publicKey(sk(99))));
    assertEquals(OptionalInt.empty(), committee.seatIdFor(null));
    assertEquals(OptionalInt.empty(), committee.seatIdFor(new byte[96]));
  }

  /**
   * (+) {@code getLeiosSeatId} returns the SMALLEST matching index when a key is seated twice
   * (upstream's {@code V.findIndex}). Distinct pools sharing one BLS key is a legal on-chain state
   * — nothing stops two registrations naming the same {@code leios_pubkey}.
   */
  @Test
  void aDuplicateKeyResolvesToItsLowestSeat() {
    BigInteger shared = sk(42);
    byte[] vkey = BlsVote.publicKey(shared);
    byte[] pop = BlsVote.possessionProof(shared);
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.select(
            List.of(
                new LeiosBlsStake(pid(1), 60, 100, vkey, pop),
                new LeiosBlsStake(pid(2), 40, 100, vkey, pop)),
            1,
            1);
    assertEquals(2, committee.size(), "both pools keep their own seat");
    assertEquals(OptionalInt.of(0), committee.seatIdFor(vkey));
  }

  /** (-) A duplicate POOL id is impossible upstream ({@code Map.elems}) and is rejected here. */
  @Test
  void rejectsADuplicatePoolId() {
    List<LeiosBlsStake> d = List.of(keyless(1, 30, 100), keyless(1, 40, 100));
    assertThrows(IllegalArgumentException.class, () -> LeiosSeatCommittee.select(d, 1, 1));
  }

  /** (+) An empty distribution yields an empty committee rather than throwing. */
  @Test
  void anEmptyDistributionYieldsAnEmptyCommittee() {
    LeiosSeatCommittee committee = LeiosSeatCommittee.select(List.of());
    assertEquals(0, committee.size());
    assertTrue(committee.resolveSeat(0).isEmpty());
  }

  // ---- exactness --------------------------------------------------------------------------------

  /**
   * (+) σ is compared exactly. These two weights differ in the 18th significant digit and are equal
   * as {@code double}s; upstream compares Haskell {@code Rational}s, so bean must order them by the
   * true value or truncate the committee at a different pool than the network.
   */
  @Test
  void stakeIsComparedExactlyNotInDouble() {
    long den = 1_000_000_000_000_000_000L;
    LeiosBlsStake bigger = keyless(1, den - 1, den);
    LeiosBlsStake smaller = keyless(2, den - 2, den);
    assertEquals(
        (double) (den - 1) / den,
        (double) (den - 2) / den,
        0.0,
        "precondition: these collapse in double");
    assertEquals(
        List.of(1, 2), seatedPoolIds(LeiosSeatCommittee.select(List.of(smaller, bigger), 1, 1)));
  }

  /**
   * (+) Weights with different denominators accumulate exactly against the coverage target. 1/3 +
   * 1/3 + 1/3 = 1 must reach σ_c = 99/100 only after the third entry has been taken, i.e. all three
   * are seated (the guard sees 2/3 before the last take).
   */
  @Test
  void mixedDenominatorsAccumulateExactly() {
    LeiosSeatCommittee committee =
        LeiosSeatCommittee.select(List.of(keyless(1, 1, 3), keyless(2, 1, 3), keyless(3, 1, 3)));
    assertEquals(3, committee.size());
  }

  // ---- the on-chain leios_key bridge ------------------------------------------------------------

  /** The verbatim {@code leios_key} slot CBOR bean captures at registration: {@code [b96, b48]}. */
  private static byte[] rawLeiosKey(byte[] pubKey, byte[] proof) {
    byte[] out = new byte[1 + 2 + pubKey.length + 2 + proof.length];
    int i = 0;
    out[i++] = (byte) 0x82; // array(2)
    out[i++] = 0x58;
    out[i++] = (byte) pubKey.length;
    System.arraycopy(pubKey, 0, out, i, pubKey.length);
    i += pubKey.length;
    out[i++] = 0x58;
    out[i++] = (byte) proof.length;
    System.arraycopy(proof, 0, out, i, proof.length);
    return out;
  }

  /**
   * (+) A registered {@code leios_key} decodes into a keyed seat end to end: the on-chain bytes
   * bean already captures become a committee seat whose key resolves.
   */
  @Test
  void aRegisteredLeiosKeyBecomesAKeyedSeat() {
    BigInteger secret = sk(11);
    byte[] vkey = BlsVote.publicKey(secret);
    byte[] pop = BlsVote.possessionProof(secret);
    LeiosBlsStake entry =
        LeiosBlsStake.fromRegistration(
            pid(11), 1, 2, java.util.Optional.of(rawLeiosKey(vkey, pop)));
    assertTrue(entry.hasRegisteredKey());
    assertArrayEquals(vkey, entry.blsPublicKey());
    assertArrayEquals(pop, entry.blsPossessionProof());
    LeiosSeatCommittee committee = LeiosSeatCommittee.select(List.of(entry), 1, 1);
    assertEquals(OptionalInt.of(0), committee.seatIdFor(vkey));
  }

  /**
   * (+) A-LOW (2026-08-17 review) — the INDEFINITE-length {@code leios_key} array is accepted, and
   * yields the same key as the definite form.
   *
   * <p>This is a deliberate pin, not an oversight. cardano-ledger's encoder emits a definite
   * 2-element array, but its decoder ({@code decodeRecordNamed} → {@code decodeListLenOrIndef})
   * accepts the indefinite encoding, and so does bean's own registration decoder ({@code
   * PoolParameters.requireWellFormedLeiosKey}) — which is what captured the verbatim bytes this
   * bridge reads. Tightening only this side would accept the registration into the ledger and then
   * throw while building the committee. The two decoders must move together; this test fails loudly if
   * one of them is tightened alone.
   */
  @Test
  void anIndefiniteLengthLeiosKeyIsAcceptedLikeTheDefiniteForm() {
    BigInteger secret = sk(21);
    byte[] vkey = BlsVote.publicKey(secret);
    byte[] pop = BlsVote.possessionProof(secret);
    byte[] definite = rawLeiosKey(vkey, pop);
    byte[] indefinite = new byte[definite.length + 1];
    indefinite[0] = (byte) 0x9F; // array(*)
    System.arraycopy(definite, 1, indefinite, 1, definite.length - 1);
    indefinite[indefinite.length - 1] = (byte) 0xFF; // break

    LeiosBlsStake entry =
        LeiosBlsStake.fromRegistration(pid(21), 1, 2, java.util.Optional.of(indefinite));
    assertTrue(entry.hasRegisteredKey());
    assertArrayEquals(vkey, entry.blsPublicKey(), "same key as the definite encoding");
    assertArrayEquals(pop, entry.blsPossessionProof());
  }

  /** (+) An absent slot is upstream's {@code SNothing} — a keyless pool, not an error. */
  @Test
  void anAbsentLeiosKeySlotIsAKeylessPool() {
    LeiosBlsStake entry = LeiosBlsStake.fromRegistration(pid(12), 1, 2, java.util.Optional.empty());
    assertFalse(entry.hasRegisteredKey());
    assertFalse(
        LeiosSeatCommittee.select(List.of(entry), 1, 1).resolveSeat(0).orElseThrow().keyed());
  }

  /**
   * (-) A malformed slot is rejected rather than silently treated as "no key". The distinction
   * matters: a keyless pool still holds its seat, so quietly downgrading a corrupt registration
   * would keep the seat count right while giving bean a key table the network does not share.
   */
  @Test
  void rejectsAMalformedLeiosKeySlot() {
    byte[] vkey = BlsVote.publicKey(sk(13));
    byte[] pop = BlsVote.possessionProof(sk(13));
    byte[] threeItems = rawLeiosKey(vkey, pop);
    threeItems[0] = (byte) 0x83; // array(3)
    assertThrows(
        RuntimeException.class,
        () -> LeiosBlsStake.fromRegistration(pid(13), 1, 2, java.util.Optional.of(threeItems)),
        "arity must be exactly 2");
    byte[] shortKey = rawLeiosKey(new byte[95], pop);
    assertThrows(
        IllegalArgumentException.class,
        () -> LeiosBlsStake.fromRegistration(pid(13), 1, 2, java.util.Optional.of(shortKey)),
        "leios_pubkey must be 96 bytes");
    byte[] shortProof = rawLeiosKey(vkey, new byte[47]);
    assertThrows(
        IllegalArgumentException.class,
        () -> LeiosBlsStake.fromRegistration(pid(13), 1, 2, java.util.Optional.of(shortProof)),
        "leios_possessionproof must be 48 bytes");
  }

  // ---- the gate ---------------------------------------------------------------------------------

  /**
   * (+/-) The w32 gate is default-OFF. Nothing in this file needs the gate — the committee type is
   * inert until something reads it — but the gate's default is what keeps w32 semantics off a live
   * node, so it is pinned here rather than left implicit.
   */
  @Test
  void theW32GateIsDefaultOff() {
    assertEquals("cardano.bean.leios.w32.enforce", LeiosW32.ENFORCE_PROPERTY);
    assertNull(System.getProperty(LeiosW32.ENFORCE_PROPERTY), "no build sets this");
    assertFalse(LeiosW32.enforcementConfigured(), "absent ⇒ off");
  }
}
