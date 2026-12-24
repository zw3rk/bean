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

import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.crypto.BytesKey;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
import java.util.Set;

/**
 * The {@code prototype-2026w32} Leios voting committee: an ordered vector of {@link Seat}s, each a
 * weight plus an <b>optional</b> BLS verification key, selected from the stake distribution by
 * cumulative-stake coverage.
 *
 * <p>This is the sole source of Leios seats. It replaced a pre-respin committee that ordered seats
 * by ascending weight and re-derived each key from the pool id; that rule is deleted, so there is
 * no longer a gate or a fallback. It is a faithful port of two upstream functions, cited inline:
 *
 * <ul>
 *   <li>{@code selectCommitteeByStake} — {@code ouroboros-consensus@6dc84b8fe}, {@code
 *       ouroboros-consensus/src/ouroboros-consensus/LeiosDemoTypes.hs:680-692}
 *   <li>{@code mkLeiosCommittee} / {@code resolveLeiosSeat} / {@code getLeiosSeatId} — {@code
 *       cardano-base@9c6078d9c39c542abcb5912d0d7c222b7ba8a03d}, {@code
 *       cardano-crypto-leios/src/Cardano/Crypto/Leios.hs}
 * </ul>
 *
 * <p>Call-site composition is {@code Shelley/Ledger/Ledger.hs:1020-1035}:
 *
 * <pre>{@code
 * mkLeiosCommittee . V.fromList $
 *   selectCommitteeByStake committeeStakeCoverage
 *     [ (seatKey ips, ips.individualPoolStake) | ips <- Map.elems stakeDistribution ]
 * }</pre>
 *
 * <p><b>Seat order is the whole protocol.</b> A vote carries only a {@code word16} seat index, so
 * the index must resolve to the same key on every node. Three rules produce it and all three are
 * load-bearing:
 *
 * <ol>
 *   <li><b>Descending by σ.</b> {@code sortOn (Down . snd)} — the reverse of the pre-w32 {@code
 *       sortOn voterWeight}.
 *   <li><b>Ties in ascending pool-id order.</b> Haskell's {@code sortOn} is stable and its input is
 *       {@code Map.elems}, i.e. pool-key-hash ascending. Java's {@code List.sort} is stable too, so
 *       pre-sorting by pool id and then stably sorting on σ alone reproduces it exactly.
 *   <li><b>Truncation is a prefix, tested <em>before</em> each take.</b> See {@link #select}.
 * </ol>
 */
public final class LeiosSeatCommittee {

  /**
   * {@code committeeStakeCoverage} — the stake to be covered when selecting the committee, {@code
   * 99 % 100} ({@code LeiosDemoTypes.hs:1161-1163}). Upstream marks the call site {@code TODO: take
   * from pparams}, so this is a compiled constant on both sides today.
   */
  public static final long COVERAGE_NUMERATOR = 99;

  /** Denominator of {@link #COVERAGE_NUMERATOR}. */
  public static final long COVERAGE_DENOMINATOR = 100;

  /** A vote's seat index is a CBOR {@code word16}; a larger committee cannot be addressed. */
  public static final int MAX_SEATS = 0x1_0000;

  /**
   * One committee seat: a weight and an optional verification key — cardano-base's {@code LeiosSeat
   * {seatWeight :: !Weight, seatVKey :: !(StrictMaybe LeiosVerificationKey)}}.
   *
   * <p>A {@code null} {@code verificationKey} is upstream's {@code SNothing}: the seat exists and
   * still occupies its index (so it shifts nothing), but no vote can ever resolve to it — upstream
   * returns {@code SignerHasNoKey}. {@code poolId} is bean-side provenance for logging and for
   * "which of my pools is seated"; it is not part of upstream's seat and never affects resolution.
   */
  public record Seat(
      long weightNumerator, long weightDenominator, byte[] verificationKey, byte[] poolId) {

    public Seat {
      Objects.requireNonNull(poolId, "poolId");
      if (weightDenominator <= 0) {
        throw new IllegalArgumentException("seat weight denominator must be positive");
      }
      verificationKey = verificationKey == null ? null : verificationKey.clone();
      poolId = poolId.clone();
    }

    /** Whether this seat carries a usable key — upstream's {@code SJust} vs {@code SNothing}. */
    public boolean keyed() {
      return verificationKey != null;
    }

    /** WARNING: returns the internal array by reference (or {@code null}); do not mutate. */
    @Override
    public byte[] verificationKey() {
      return verificationKey;
    }

    /** WARNING: returns the internal array by reference; do not mutate. */
    @Override
    public byte[] poolId() {
      return poolId;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Seat s
          && s.weightNumerator == weightNumerator
          && s.weightDenominator == weightDenominator
          && Arrays.equals(s.verificationKey, verificationKey)
          && Arrays.equals(s.poolId, poolId);
    }

    @Override
    public int hashCode() {
      int h = Long.hashCode(weightNumerator);
      h = 31 * h + Long.hashCode(weightDenominator);
      h = 31 * h + Arrays.hashCode(verificationKey);
      return 31 * h + Arrays.hashCode(poolId);
    }
  }

  private final List<Seat> seats;

  private LeiosSeatCommittee(List<Seat> seats) {
    this.seats = seats;
  }

  /**
   * Select the committee at the pinned {@code committeeStakeCoverage} of {@code 99/100}.
   *
   * @see #select(List, long, long)
   */
  public static LeiosSeatCommittee select(List<LeiosBlsStake> distribution) {
    return select(distribution, COVERAGE_NUMERATOR, COVERAGE_DENOMINATOR);
  }

  /**
   * {@code mkLeiosCommittee . V.fromList . selectCommitteeByStake target}.
   *
   * <p><b>The truncation rule, exactly.</b> Upstream is
   *
   * <pre>{@code
   * selectCommitteeByStake target = go 0 . sortOn (Down . snd)
   *  where
   *   go _ [] = []
   *   go acc (p : ps)
   *     | acc >= target = []
   *     | otherwise     = p : go (acc + snd p) ps
   * }</pre>
   *
   * The guard tests the stake accumulated by the <em>preceding</em> seats, so entry {@code k} is
   * taken iff {@code σ_0 + … + σ_{k-1} < target}. Two consequences that a "take until cumulative ≥
   * target" reading gets wrong, and which this method reproduces:
   *
   * <ul>
   *   <li>The selected prefix's cumulative stake <b>overshoots</b> the target — the entry that
   *       crosses it is included, because the guard had not yet seen its weight.
   *   <li>If the whole distribution sums to less than {@code target}, <b>every</b> entry is seated
   *       — including entries with σ = 0, which contribute no coverage but are still reached while
   *       {@code acc < target}. Zero-stake pools are therefore <em>not</em> filtered out; they are
   *       simply sorted last. (The pre-w32 {@link LeiosCommittee} breaks out on the first
   *       zero-stake pool, which is correct for its own rule and wrong for this one.)
   * </ul>
   *
   * <p>Then {@code mkLeiosCommittee} turns the selected list into seats <em>in that order</em>,
   * keying each seat only if its registered proof of possession verifies:
   *
   * <pre>{@code
   * seatVKey = do
   *   (vk, pop) <- mKeyPoP
   *   case verifyPossessionProofDSIGN leiosSignContext vk pop of
   *     Left _err -> SNothing
   *     Right ()  -> SJust vk
   * }</pre>
   *
   * A bad proof is dropped to keyless rather than rejected, "so one bad proof can't take down the
   * committee" — and, just as importantly, so a bad registration does not shift every seat above
   * it.
   *
   * @param distribution the {@code PoolDistr} entries; order is irrelevant (this method imposes the
   *     pool-id-ascending tie order upstream inherits from {@code Map.elems})
   * @param targetNumerator coverage target numerator (σ_c), in {@code (0, 1]}
   * @param targetDenominator coverage target denominator
   * @throws IllegalArgumentException if the target is outside {@code (0,1]}, if a pool id repeats,
   *     or if the selected committee would exceed the {@code word16} seat space
   */
  public static LeiosSeatCommittee select(
      List<LeiosBlsStake> distribution, long targetNumerator, long targetDenominator) {
    Objects.requireNonNull(distribution, "distribution");
    if (targetDenominator <= 0 || targetNumerator <= 0 || targetNumerator > targetDenominator) {
      throw new IllegalArgumentException(
          "committee coverage σ_c must be in (0,1], got "
              + targetNumerator
              + "/"
              + targetDenominator);
    }

    // Upstream's input is `Map.elems stakeDistribution`, so it is pool-id ascending AND has no
    // duplicate ids by construction. Reject a duplicate rather than invent a dedup rule upstream
    // does not have: with a Map there is no "first wins", so any answer bean picked would be a
    // guess about a state the network cannot be in.
    List<LeiosBlsStake> ordered = orderedByStake(distribution);

    // go 0: take while the stake accumulated by the PRECEDING entries is below the target.
    BigInteger accNum = BigInteger.ZERO;
    BigInteger accDen = BigInteger.ONE;
    BigInteger targetNum = BigInteger.valueOf(targetNumerator);
    BigInteger targetDen = BigInteger.valueOf(targetDenominator);
    // The PoP tag travels with the selection rule: this coverage cutoff IS the w35 rule, and a w35
    // network's registrations are w35 proofs. Resolved once, not per seat.
    BlsVote.PopDst popDst = LeiosPopDst.forPrototype(LeiosPrototype.NONE);
    List<Seat> selected = new ArrayList<>();
    for (LeiosBlsStake entry : ordered) {
      if (compareFractions(accNum, accDen, targetNum, targetDen) >= 0) {
        break; // acc >= target
      }
      selected.add(seatFor(entry, popDst));
      BigInteger[] sigma = entry.sigma();
      BigInteger[] sum = addFractions(accNum, accDen, sigma[0], sigma[1]);
      accNum = sum[0];
      accDen = sum[1];
    }

    if (selected.size() > MAX_SEATS) {
      // getLeiosSeatId errors on this; a committee this large is already malformed for the word16
      // bitfield, so fail at construction rather than mint unaddressable seats.
      throw new IllegalArgumentException(
          "Leios committee of " + selected.size() + " seats exceeds the word16 seat space");
    }
    return new LeiosSeatCommittee(List.copyOf(selected));
  }

  /**
   * The seat ORDER both generations share: descending σ, equal σ broken by ascending pool id. Only
   * the cutoff differs between them.
   *
   * <p>Under w35 this is upstream's {@code sortOn (Down . snd)} over {@code Map.elems}: compare on
   * σ ALONE, descending, and let Java's stable sort preserve the pool-id-ascending pre-sort as the
   * tie order — upstream's stability over an already-key-ordered map. Under w36 upstream states the
   * same order explicitly, {@code compare (Down (lcStake a), lcPoolId a) (Down (lcStake b),
   * lcPoolId b)} ({@code seatedLeiosCandidates}), which is the same total order: σ is
   * stake/totalStake over one common total, so ordering by σ and by absolute stake agree.
   *
   * <p>Rejects a duplicate pool id rather than inventing a dedup rule upstream does not have:
   * upstream's input is a {@code Map}, so there is no "first wins" and any answer bean picked would
   * be a guess about a state the network cannot be in.
   */
  private static List<LeiosBlsStake> orderedByStake(List<LeiosBlsStake> distribution) {
    List<LeiosBlsStake> ordered = new ArrayList<>(distribution);
    Set<BytesKey> seen = HashSet.newHashSet(ordered.size());
    for (LeiosBlsStake p : ordered) {
      if (!seen.add(BytesKey.of(p.poolId()))) {
        throw new IllegalArgumentException(
            "duplicate poolId in stake distribution: " + HexFormat.of().formatHex(p.poolId()));
      }
    }
    ordered.sort(
        (a, b) -> {
          int byStake = sigmaKey(b).compareTo(sigmaKey(a));
          return byStake != 0 ? byStake : Arrays.compareUnsigned(a.poolId(), b.poolId());
        });
    return ordered;
  }

  /**
   * The committee the network's generation says to build. No wire signal distinguishes the two
   * cutoff rules, and picking the wrong one shifts every seat INDEX — a vote carries only a {@code
   * word16} index, so bean would resolve incoming votes to the wrong keys and neither verify nor
   * contribute to a certificate.
   */
  public static LeiosSeatCommittee select(
      List<LeiosBlsStake> distribution, LeiosParams params, LeiosPrototype prototype) {
    Objects.requireNonNull(params, "params");
    Objects.requireNonNull(prototype, "prototype");
    return switch (prototype) {
      // NONE is the unarmed fallback. A booted process never reaches it: boot arms the
      // generation (the prototype lines under --leios, V12_0 flaglessly on a released 12.0.0
      // network) before any committee is seated, and the query paths remap NONE to W42
      // seating. What remains is a tool or test that never boots, for which NONE keeps the
      // w35 99/100 coverage cutoff it always had — the committeeSize==0 W35-shaped params
      // and the 96-byte PoP-keyed fixtures are written against exactly that rule, and the
      // W49 keying under V12_0 would seat their keys keyless.
      case NONE -> select(distribution, COVERAGE_NUMERATOR, COVERAGE_DENOMINATOR);
      // W42 keeps the w36 cutoff: seatedLeiosCandidates is unchanged from the live line.
      case W42 -> selectTopByCount(distribution, params.committeeSize(), LeiosPrototype.W42);
      // W49 keeps the same cutoff (seatedLeiosCandidates is unchanged by #6290/#6226/#6263):
      // the wire moves encodings, not the selection rule. Only the seat KEYING changes (no PoP
      // at seating; the registered 192-byte key is compressed to the 96-byte vote form).
      case W49, W51, W51A, V12_0 ->
          selectTopByCount(distribution, params.committeeSize(), prototype);
    };
  }

  /**
   * {@code prototype-2026w36}'s cutoff: seat the {@code min(committeeSize, n)} highest-stake pools,
   * largest first, ties by ascending pool id — cardano-ledger {@code
   * 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
   * libs/cardano-ledger-core/src/Cardano/Ledger/State/LeiosCommittee.hs}:
   *
   * <pre>{@code
   * seatedLeiosCandidates committeeSize candidates =
   *   candidates & sortByStake & V.take size
   *  where
   *   sortByStake = V.modify (\mv -> Intro.partialSortBy higherStake mv size)
   *   size        = min (fromIntegral committeeSize) (V.length candidates)
   *   higherStake a b = compare (Down (lcStake a), lcPoolId a) (Down (lcStake b), lcPoolId b)
   * }</pre>
   *
   * <p>Two differences from the w35 coverage rule matter. It is a COUNT, so a distribution's total
   * stake is irrelevant and a long tail of small pools is simply not seated. And {@code
   * committeeSize == 0} yields the EMPTY committee ({@code selectLeiosCommittee _ _ 0 _ =
   * emptyLeiosCommittee}) — not an unbounded one.
   *
   * <p>Each seat is keyed W42-style: {@code mkLeiosCommittee} keys it only if its registered proof
   * of possession verifies, and a bad proof drops the seat to keyless rather than removing it, so
   * one bad registration cannot shift every seat above it. For the W49 keying (compress, no PoP at
   * seating) see {@link #selectTopByCount(List, long, LeiosPrototype)}.
   *
   * @throws IllegalArgumentException if {@code committeeSize} is negative, if a pool id repeats, or
   *     if the selected committee would exceed the {@code word16} seat space
   */
  public static LeiosSeatCommittee selectTopByCount(
      List<LeiosBlsStake> distribution, long committeeSize) {
    return selectTopByCount(distribution, committeeSize, LeiosPrototype.W42);
  }

  /**
   * {@code selectTopByCount} under an explicit generation. The cutoff is generation-independent
   * (W42 and W49 share {@code seatedLeiosCandidates}); the generation chooses the seat KEYING: W42
   * keys a seat iff its registered proof of possession verifies, W49 keys it with the compressed
   * form of the registered 192-byte key — the proof was already checked at registration ({@code
   * Rules/Pool.hs:checkBlsKeyPoP}) and the state keeps none ({@code
   * State/StakePool.hs:BlsKeyState}). Any other generation keys W42-style.
   *
   * @throws IllegalArgumentException if {@code committeeSize} is negative, if a pool id repeats, or
   *     if the selected committee would exceed the {@code word16} seat space
   */
  public static LeiosSeatCommittee selectTopByCount(
      List<LeiosBlsStake> distribution, long committeeSize, LeiosPrototype prototype) {
    Objects.requireNonNull(distribution, "distribution");
    Objects.requireNonNull(prototype, "prototype");
    if (committeeSize < 0) {
      throw new IllegalArgumentException(
          "leiosCommitteeSize must not be negative, got " + committeeSize);
    }
    List<LeiosBlsStake> ordered = orderedByStake(distribution);
    int size = (int) Math.min(committeeSize, ordered.size());
    if (size > MAX_SEATS) {
      throw new IllegalArgumentException(
          "Leios committee of " + size + " seats exceeds the word16 seat space");
    }
    boolean w49 = prototype.atLeast(LeiosPrototype.W49);
    // As in the w35 rule, the PoP tag travels with the selection rule (see LeiosPopDst) — but
    // only below W49, which verifies no proof at seating.
    BlsVote.PopDst popDst = w49 ? null : LeiosPopDst.forPrototype(LeiosPrototype.W42);
    List<Seat> selected = new ArrayList<>(size);
    for (int i = 0; i < size; i++) {
      selected.add(w49 ? seatForW49(ordered.get(i)) : seatFor(ordered.get(i), popDst));
    }
    return new LeiosSeatCommittee(List.copyOf(selected));
  }

  /**
   * {@code mkLeiosCommittee}'s per-seat rule: key the seat iff its PoP verifies — under {@code
   * popDst}, the domain-separation tag the network's generation uses. A proof made under the other
   * generation's tag never verifies (see {@link LeiosPopDst}), so a tag mismatch does not throw: it
   * quietly leaves every seat keyless, which is why the tag travels with the selection rule rather
   * than being read from a global.
   */
  private static Seat seatFor(LeiosBlsStake entry, BlsVote.PopDst popDst) {
    byte[] key = entry.blsPublicKey();
    boolean keyed =
        key != null && BlsVote.verifyPossessionProof(key, entry.blsPossessionProof(), popDst);
    return new Seat(
        entry.sigmaNumerator(), entry.sigmaDenominator(), keyed ? key : null, entry.poolId());
  }

  /**
   * {@code mkLeiosCommittee}'s per-seat rule under W49 (cardano-ledger {@code
   * State/Leios.hs:honouredKey}): the seat carries the registered key, period — no proof is
   * verified here because the registration rule already rejected bad proofs and the state keeps
   * none. Age-honouring is enforced one layer up, at the key lookup ({@code
   * LeiosLedgerCertVerifier#frozenKeyLookup} and the N2C mark lookup drop expired keys before the
   * join), so an entry that reaches this method is honoured by construction.
   *
   * <p>The seat carries the 96-byte COMPRESSED form of the registered 192-byte key — the form the
   * vote path verifies ({@code LeiosVoteTally} takes 96-byte committee keys). Anything unusable
   * (absent, wrong size, undecodable, non-subgroup, no backend arm) seats keyless rather than
   * shifting every seat above it, the same no-shift discipline as a bad PoP below W49.
   */
  private static Seat seatForW49(LeiosBlsStake entry) {
    byte[] key = entry.blsPublicKey();
    byte[] compressed = null;
    if (key != null) {
      try {
        compressed = BlsVote.compressedPublicKeyW49(key);
      } catch (RuntimeException unusable) {
        compressed = null;
      }
    }
    return new Seat(entry.sigmaNumerator(), entry.sigmaDenominator(), compressed, entry.poolId());
  }

  /** The seats in index order — index {@code i} is the {@code word16} a vote carries. */
  public List<Seat> seats() {
    return seats;
  }

  /** {@code leiosCommitteeSize} — the {@code N} the certificate bitfield is sized for. */
  public int size() {
    return seats.size();
  }

  /**
   * {@code resolveLeiosSeat} — the seat a vote's index names, or empty if the index is past the
   * committee bound (upstream's {@code V.!?}, which yields {@code SignerNotInCommittee}).
   *
   * <p>A resolved seat may still be keyless; that is a distinct rejection ({@code SignerHasNoKey}),
   * so callers must check {@link Seat#keyed()} rather than treat this {@code Optional} as "the vote
   * is verifiable".
   */
  public Optional<Seat> resolveSeat(int seatIndex) {
    return (seatIndex >= 0 && seatIndex < seats.size())
        ? Optional.of(seats.get(seatIndex))
        : Optional.empty();
  }

  /**
   * {@code getLeiosSeatId} — the seat index for a verification key, or empty if absent. Matches
   * only <b>keyed</b> seats and returns the <b>smallest</b> matching index, upstream's {@code
   * V.findIndex ((== SJust vk) . seatVKey)}.
   */
  public OptionalInt seatIdFor(byte[] verificationKey) {
    if (verificationKey == null) {
      return OptionalInt.empty();
    }
    for (int i = 0; i < seats.size(); i++) {
      if (Arrays.equals(seats.get(i).verificationKey(), verificationKey)) {
        return OptionalInt.of(i);
      }
    }
    return OptionalInt.empty();
  }

  /**
   * The seat index a pool occupies, if it is seated <b>and</b> its seat is keyed. Convenience for
   * "can this local pool vote"; unlike {@link #seatIdFor} it does not need the key in hand, but it
   * deliberately still refuses a keyless seat, because voting from one is impossible.
   */
  public OptionalInt keyedSeatIdForPool(byte[] poolId) {
    for (int i = 0; i < seats.size(); i++) {
      Seat s = seats.get(i);
      if (s.keyed() && Arrays.equals(s.poolId(), poolId)) {
        return OptionalInt.of(i);
      }
    }
    return OptionalInt.empty();
  }

  // ---- exact rational helpers ------------------------------------------------------------------
  //
  // Upstream's Weight is Haskell's Rational, so the coverage comparison is exact. Doing it in
  // double would collapse distinct σ at mainnet magnitudes and truncate the committee at a
  // different pool than the rest of the network.

  /** Sort key: σ as a comparable exact fraction. */
  private static SigmaKey sigmaKey(LeiosBlsStake entry) {
    return new SigmaKey(entry.sigmaNumerator(), entry.sigmaDenominator());
  }

  /** σ compared by cross-multiplication in {@link BigInteger} — never in {@code double}. */
  private record SigmaKey(long numerator, long denominator) implements Comparable<SigmaKey> {
    @Override
    public int compareTo(SigmaKey other) {
      return BigInteger.valueOf(numerator)
          .multiply(BigInteger.valueOf(other.denominator))
          .compareTo(BigInteger.valueOf(other.numerator).multiply(BigInteger.valueOf(denominator)));
    }
  }

  /** {@code a/b + c/d}, reduced by gcd so repeated addition cannot blow the denominator up. */
  private static BigInteger[] addFractions(BigInteger a, BigInteger b, BigInteger c, BigInteger d) {
    BigInteger num = a.multiply(d).add(c.multiply(b));
    BigInteger den = b.multiply(d);
    BigInteger g = num.gcd(den);
    return g.signum() == 0
        ? new BigInteger[] {BigInteger.ZERO, BigInteger.ONE}
        : new BigInteger[] {num.divide(g), den.divide(g)};
  }

  /** {@code sign(a/b - c/d)} for positive denominators. */
  private static int compareFractions(BigInteger a, BigInteger b, BigInteger c, BigInteger d) {
    return a.multiply(d).compareTo(c.multiply(b));
  }
}
