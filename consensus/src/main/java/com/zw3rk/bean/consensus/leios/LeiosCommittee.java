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

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Optional;
import java.util.OptionalInt;

/**
 * The Leios voting committee for an epoch. Selection covers the coverage target {@code σ_c} by
 * cumulative stake (the Fait-Accompli truncation — with {@code σ_c = 1/1}, the live testnet respin
 * setting, <b>every</b> {@code nesPd} entry is on the committee, zero-stake entries included: the
 * upstream "everyone votes" scheme, {@code mkCommitteeEveryoneVotes} over {@code nesPd}, applies no
 * truncation and {@code calculatePoolDistr'} seats any snapshot pool with {@code spssNumDelegators
 * > 0} even at stake 0 — WP12). There is <b>no per-EB lottery</b> — selection is deterministic from
 * the epoch-boundary stake distribution.
 *
 * <p><b>voter_id order (testnet respin, prototype-2026w27).</b> A member's {@code voter_id} is its
 * index in the committee sorted <b>ASCENDING by the RELATIVE stake σ</b> — the ledger's {@code
 * individualPoolStake} out of {@code nesPd}, NOT the absolute lovelace total, which is a different
 * quantity that ranks pools differently — ties in ascending unsigned pool-id byte order: the
 * upstream {@code sortOn voterWeight} over the {@code Map.toList} (pool-id-ascending) input, a
 * stable sort ({@code LeiosDemoTypes.hs mkCommitteeEveryoneVotes}). Duplicate entries (which would
 * derive duplicate voting vkeys — the vote key is a pure function of the pool id) are <b>dropped
 * keeping the first occurrence</b> ({@code nubBy}, first wins), never rejected. This index is the
 * seat the wire {@code voter_id} names and the certificate bitfield bit each voter occupies.
 *
 * <p>The committee is the basis for verifying a Leios certificate: each signer index must be a
 * member (bounds), and the signers' cumulative stake must meet the quorum threshold {@code τ} of
 * the <em>total active</em> stake — see {@link #reachesQuorum} (τ = 3/4 on the respin net).
 *
 * <p>Pure and freeze-independent: this is an algorithm over a stake map, not a wire format. See
 * {@code lode/research/leios/respin-wire-2026-07.md} §"Committee + quorum" and {@code
 * lode/decisions/0020-leios-architecture.md}.
 */
public final class LeiosCommittee {

  /** One committee member: its pool identity, its active stake, and its {@code voter_id}. */
  public record Member(byte[] poolId, long stake, int voterId) {
    public Member {
      poolId = poolId.clone();
    }

    /** WARNING: returns the internal array by reference; do not mutate. */
    @Override
    public byte[] poolId() {
      return poolId;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Member m
          && m.stake == stake
          && m.voterId == voterId
          && Arrays.equals(m.poolId, poolId);
    }

    @Override
    public int hashCode() {
      return 31 * (31 * Long.hashCode(stake) + voterId) + Arrays.hashCode(poolId);
    }
  }

  private final List<Member> members;
  private final long totalActiveStake;
  private final long committeeStake;

  /**
   * PERF-DS-4-4: pool id → voter_id, pre-indexed in member order (first occurrence wins) as a
   * linear-probed open-addressed table — no key object per probe, no map node per member.
   */
  private final byte[][] poolIdTable;

  private final int[] voterIdTable;
  private final int tableMask;

  /** A binary pool-id key (equality identical to comparing the raw id bytes). */
  private record PoolKey(byte[] bytes, int hash) {
    static PoolKey of(byte[] poolId) {
      byte[] copy = poolId.clone();
      return new PoolKey(copy, Arrays.hashCode(copy));
    }

    /**
     * A lookup-only key over {@code poolId} without cloning it. The caller must not mutate {@code
     * poolId} while the key is in use; mutation paths keep using {@link #of}.
     */
    static PoolKey wrap(byte[] poolId) {
      return new PoolKey(poolId, Arrays.hashCode(poolId));
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof PoolKey k && Arrays.equals(bytes, k.bytes);
    }

    @Override
    public int hashCode() {
      return hash;
    }
  }

  private LeiosCommittee(List<Member> members, long totalActiveStake, long committeeStake) {
    this.members = members;
    this.totalActiveStake = totalActiveStake;
    this.committeeStake = committeeStake;
    int cap = 16;
    while (cap < members.size() * 2) {
      cap <<= 1;
    }
    this.poolIdTable = new byte[cap][];
    this.voterIdTable = new int[cap];
    this.tableMask = cap - 1;
    for (Member m : members) {
      insertPoolId(m.poolId(), m.voterId());
    }
  }

  /** Insert one pool id, keeping the first occurrence on collision (member order wins). */
  private void insertPoolId(byte[] poolId, int voterId) {
    int idx = mix(Arrays.hashCode(poolId)) & tableMask;
    while (poolIdTable[idx] != null) {
      if (Arrays.equals(poolIdTable[idx], poolId)) {
        return; // first occurrence wins
      }
      idx = (idx + 1) & tableMask;
    }
    poolIdTable[idx] = poolId;
    voterIdTable[idx] = voterId;
  }

  /** Spread a pool-id hash over the table (power-of-two mask reads the low bits). */
  private static int mix(int h) {
    h *= 0x9E3779B9;
    h ^= h >>> 16;
    return h;
  }

  /**
   * Select the committee covering at least the fraction {@code sigmaNum/sigmaDen} of total active
   * stake. With {@code σ_c = 1/1} (the live respin setting) <b>every distribution entry is
   * seated</b> — the upstream "everyone votes" scheme applies NO truncation over {@code nesPd}
   * ({@code mkCommitteeEveryoneVotes}), and {@code nesPd} DOES carry zero-stake entries: {@code
   * calculatePoolDistr'} seats every snapshot pool with {@code spssNumDelegators > 0} even at stake
   * 0 (WP12 — the live testnet committee's seat 0 is a pool with {@code active_stake = 0}; dropping
   * it shifted every positional {@code voter_id} above it and no vote verified in either
   * direction). {@code distribution} need not be sorted; duplicate pool ids (⇒ duplicate derived
   * voting vkeys) are dropped keeping the <b>first occurrence</b> (upstream {@code nubBy}, first
   * wins). The coverage fraction must lie in {@code (0, 1]}.
   *
   * <p>With {@code σ_c < 1} (a Fait-Accompli truncation — no upstream counterpart yet, the upstream
   * stake-based scheme is TODO) coverage selects the <em>largest</em>-stake pools first; zero-stake
   * pools contribute no coverage and are not seated there. Either way the selected members' {@code
   * voter_id}s are assigned in the respin order: stake <b>ascending</b>, ties in ascending unsigned
   * pool-id byte order (see the class doc).
   */
  public static LeiosCommittee select(
      Collection<PoolStake> distribution, long sigmaNum, long sigmaDen) {
    return select(distribution, sigmaNum, sigmaDen, SEAT_ORDER);
  }

  /**
   * Which direction {@code voter_id}s run in — the seat order the whole network must agree on.
   *
   * <ul>
   *   <li><b>ASCENDING</b> — relative stake ascending, ties by ascending unsigned pool id. The
   *       pre-#1010 rule, mirroring upstream's {@code sortOn voterWeight} over a pool-id-ordered
   *       map. <b>This is what the live testnet runs today</b> and is the compiled default.
   *   <li><b>DESCENDING</b> — relative stake descending, same tie-break. ouroboros-leios#1010
   *       replaces {@code mkCommitteeEveryoneVotes} with {@code selectCommitteeByStake}, which is
   *       {@code sortOn (Down . snd)} and takes the shortest prefix reaching σ_c; the resulting
   *       list order <em>is</em> the seat order. Ties keep pool-id-ascending because upstream's
   *       {@code sortOn} is stable over {@code Map.elems} (key order).
   * </ul>
   *
   * <p><b>Why this is a flag and not a straight swap.</b> Seat order is consensus-shared: bean's
   * {@code voter_id} names a pool positionally, so if bean and its peers disagree on the direction,
   * every vote resolves to the wrong key and <em>nothing verifies in either direction</em> — the
   * failure bean already hit once (see the class doc's zero-stake-pool incident). #1010's four PRs
   * are OPEN and unmerged as of 2026-08-08, so flipping unconditionally would break voting against
   * the network as it runs today. Flip this only in lockstep with the testnet's rollout.
   *
   * <p>Selected by {@code -Dcardano.bean.leios.seat.order=ascending|descending}; unset / blank /
   * unrecognised ⇒ {@link #ASCENDING}.
   */
  public enum SeatOrder {
    ASCENDING,
    DESCENDING;

    /** Parse the system property; anything unrecognised is the safe, current-network default. */
    public static SeatOrder parse(String raw) {
      if (raw == null || raw.isBlank()) {
        return ASCENDING;
      }
      return switch (raw.trim().toLowerCase(java.util.Locale.ROOT)) {
        case "descending", "desc", "1010" -> DESCENDING;
        default -> ASCENDING;
      };
    }
  }

  /** The process-wide {@link SeatOrder}, resolved once at class load. */
  private static final SeatOrder SEAT_ORDER =
      SeatOrder.parse(System.getProperty("cardano.bean.leios.seat.order"));

  /** The {@link SeatOrder} this process will use — for start-up logging and diagnostics. */
  public static SeatOrder configuredSeatOrder() {
    return SEAT_ORDER;
  }

  /** As {@link #select(Collection, long, long)} with an explicit seat order (the test seam). */
  public static LeiosCommittee select(
      Collection<PoolStake> distribution, long sigmaNum, long sigmaDen, SeatOrder seatOrder) {
    if (sigmaDen <= 0 || sigmaNum <= 0 || sigmaNum > sigmaDen) {
      throw new IllegalArgumentException(
          "committee coverage σ_c must be in (0,1], got " + sigmaNum + "/" + sigmaDen);
    }
    // Duplicate pool ids would derive duplicate voting vkeys (the demo vote key is a pure function
    // of the pool id): drop them keeping the FIRST occurrence in input order — the upstream
    // mkCommitteeEveryoneVotes `nubBy ((==) `on` fst)` over its input list. (Upstream inputs come
    // from a Map, so a real duplicate is impossible; bean mirrors the rule rather than rejecting.)
    List<PoolStake> deduped = dropDuplicatesKeepingFirst(distribution);

    long total = 0;
    for (PoolStake p : deduped) {
      total = Math.addExact(total, p.stake());
    }

    List<PoolStake> selected;
    long cumulative;
    if (sigmaNum == sigmaDen) {
      // σ_c = 1/1 — everyone votes: EVERY nesPd entry is a seat, zero-stake entries included
      // (upstream mkCommitteeEveryoneVotes has no truncation; see the method doc / WP12).
      selected = new ArrayList<>(deduped);
      cumulative = total;
    } else {
      // Coverage: take the LARGEST pools until cumulative stake first reaches σ_c·total.
      // Deterministic: stake descending, pool id ascending.
      List<PoolStake> byStakeDescending = new ArrayList<>(deduped);
      byStakeDescending.sort(
          Comparator.comparingLong(PoolStake::stake)
              .reversed()
              .thenComparing(PoolStake::poolId, Arrays::compareUnsigned));
      selected = new ArrayList<>();
      cumulative = 0;
      if (total > 0) {
        for (PoolStake p : byStakeDescending) {
          if (p.stake() == 0) {
            break; // sorted descending: nothing past here contributes coverage
          }
          selected.add(p);
          cumulative += p.stake();
          if (atLeastRatio(cumulative, total, sigmaNum, sigmaDen)) {
            break;
          }
        }
      }
    }

    // voter_id order (respin): RELATIVE stake σ ASCENDING, ties ascending pool id — the upstream
    // stable `sortOn voterWeight` over the pool-id-ascending Map.toList, where voterWeight is
    // `toRational (individualPoolStake ips) / totalWeight` (LeiosDemoTypes.hs:680,
    // Ledger.hs:1009). The common denominator drops out, so ordering on σ alone is exact.
    //
    // NOT the absolute lovelace total: σ and the total rank pools differently wherever σ carries a
    // per-pool denominator, so sorting on the total can seat pools in an order the network does not
    // share. This pins the RULE to upstream's; it is not by itself a fix for any observed
    // divergence.
    // #1010: DESCENDING reverses only the stake key — the pool-id tie-break stays ASCENDING,
    // because
    // upstream's sort is stable over Map.elems (pool-id key order), so equal-stake pools keep that
    // order in both directions.
    Comparator<PoolStake> byRelativeStake =
        Comparator.comparing((PoolStake p) -> p, PoolStake::compareRelativeStake);
    selected.sort(
        (seatOrder == SeatOrder.DESCENDING ? byRelativeStake.reversed() : byRelativeStake)
            .thenComparing(PoolStake::poolId, Arrays::compareUnsigned));
    List<Member> committee = new ArrayList<>(selected.size());
    for (PoolStake p : selected) {
      committee.add(new Member(p.poolId(), p.stake(), committee.size()));
    }
    return new LeiosCommittee(List.copyOf(committee), total, cumulative);
  }

  /**
   * Wrap an <b>already-ordered</b> seat list as a {@link LeiosCommittee}, without re-selecting or
   * re-sorting anything.
   *
   * <p>The {@code prototype-2026w32} path ({@link LeiosSeatCommittee}) computes its own selection
   * and seat order — descending σ, truncated at σ_c, keyless seats retained. This factory carries
   * that result into the shape the rest of bean's Leios stack already consumes ({@link
   * LeiosVoteTally}, the certifier, the bitfield), so w32 changes <em>which pools sit where and
   * which key each seat holds</em> and changes nothing about tallying, quorum arithmetic, or
   * certificate assembly.
   *
   * <p>{@code seats} is taken verbatim: element {@code i} becomes {@code voter_id} {@code i}. Each
   * member's {@code voterId} must already equal its index — a mismatch means the caller re-ordered
   * a list whose ids were assigned elsewhere, which is precisely the seat-shift bug this whole
   * layer exists to prevent, so it is rejected rather than repaired.
   *
   * @param seats the seat order, index = {@code voter_id}
   * @param totalActiveStake the quorum denominator — the WHOLE distribution's stake, not just the
   *     seated pools' (τ is a fraction of total active stake, as in the pre-w32 path)
   * @param committeeStake the seated pools' cumulative stake
   */
  public static LeiosCommittee ofSeats(
      List<Member> seats, long totalActiveStake, long committeeStake) {
    for (int i = 0; i < seats.size(); i++) {
      if (seats.get(i).voterId() != i) {
        throw new IllegalArgumentException(
            "seat "
                + i
                + " carries voter_id "
                + seats.get(i).voterId()
                + "; seat order must be"
                + " the voter_id order");
      }
    }
    return new LeiosCommittee(List.copyOf(seats), totalActiveStake, committeeStake);
  }

  /** The committee members, in {@code voter_id} (configured seat) order. */
  public List<Member> members() {
    return members;
  }

  /** Committee size — the {@code N} the certificate bitfield is sized for. */
  public int size() {
    return members.size();
  }

  /** Total active stake of the whole distribution (the quorum denominator). */
  public long totalActiveStake() {
    return totalActiveStake;
  }

  /** Cumulative stake covered by the committee (≥ σ_c · total when any stake exists). */
  public long committeeStake() {
    return committeeStake;
  }

  /**
   * The member's active stake at a {@code voter_id} the caller already proved in range (see {@link
   * EbCertVerifier}): a single indexed read, no map probe.
   */
  long memberStake(int voterId) {
    return members.get(voterId).stake();
  }

  /**
   * The {@code voter_id} of a pool, or {@code -1} when absent (a {@code null} id is absent too) — a
   * linear probe over the open-addressed table, no key object allocated.
   */
  public int voterIdOrMinusOne(byte[] poolId) {
    if (poolId == null) {
      return -1;
    }
    int idx = mix(Arrays.hashCode(poolId)) & tableMask;
    byte[] slot;
    while ((slot = poolIdTable[idx]) != null) {
      if (Arrays.equals(slot, poolId)) {
        return voterIdTable[idx];
      }
      idx = (idx + 1) & tableMask;
    }
    return -1;
  }

  /** The {@code voter_id} of a pool, if it is on the committee. */
  public OptionalInt voterId(byte[] poolId) {
    int id = voterIdOrMinusOne(poolId);
    return id < 0 ? OptionalInt.empty() : OptionalInt.of(id);
  }

  /** The member at a given {@code voter_id}, if in range. */
  public Optional<Member> member(int voterId) {
    return (voterId >= 0 && voterId < members.size())
        ? Optional.of(members.get(voterId))
        : Optional.empty();
  }

  /** Whether every given index is a committee member. */
  public boolean allMembers(Collection<Integer> voterIds) {
    for (int id : voterIds) {
      if (id < 0 || id >= members.size()) {
        return false;
      }
    }
    return true;
  }

  /**
   * The cumulative stake of the given signer ids. Every id must be a committee member; call {@link
   * #allMembers} first when verifying an untrusted certificate.
   */
  public long signedStake(Collection<Integer> voterIds) {
    long sum = 0;
    for (int id : voterIds) {
      if (id < 0 || id >= members.size()) {
        throw new IllegalArgumentException("voter id " + id + " is not a committee member");
      }
      sum += members.get(id).stake;
    }
    return sum;
  }

  /**
   * Whether the given signers meet the quorum threshold {@code tauNum/tauDen} of total active
   * stake: {@code Σ stake(signers) ≥ τ · totalActiveStake}. All ids must be members.
   */
  public boolean reachesQuorum(Collection<Integer> signerVoterIds, long tauNum, long tauDen) {
    if (tauDen <= 0 || tauNum < 0) {
      throw new IllegalArgumentException("invalid quorum threshold " + tauNum + "/" + tauDen);
    }
    return atLeastRatio(signedStake(signerVoterIds), totalActiveStake, tauNum, tauDen);
  }

  // ---- internals ------------------------------------------------------------

  /**
   * {@code value/total ≥ num/den}, computed exactly. The primitive products answer it directly when
   * neither overflows; only the overflowing (absurd-stake) case falls back to BigInteger — same
   * comparison, no allocation on the quorum path.
   */
  static boolean atLeastRatio(long value, long total, long num, long den) {
    try {
      return Math.multiplyExact(value, den) >= Math.multiplyExact(total, num);
    } catch (ArithmeticException overflow) {
      return BigInteger.valueOf(value)
              .multiply(BigInteger.valueOf(den))
              .compareTo(BigInteger.valueOf(total).multiply(BigInteger.valueOf(num)))
          >= 0;
    }
  }

  /**
   * Drop duplicate pool ids keeping the <b>first occurrence</b> in input iteration order — the
   * upstream {@code nubBy} rule ("duplicate vkeys dropped, first wins"). Comparison is by the full
   * pool-id bytes (a duplicate id derives a duplicate voting vkey).
   */
  private static List<PoolStake> dropDuplicatesKeepingFirst(Collection<PoolStake> distribution) {
    List<PoolStake> out = new ArrayList<>(distribution.size());
    java.util.Set<PoolKey> seen = HashSet.newHashSet(distribution.size());
    for (PoolStake p : distribution) {
      if (seen.add(PoolKey.wrap(p.poolId()))) {
        out.add(p);
      }
    }
    return out;
  }
}
