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

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.consensus.leios.LeiosBlsStake;
import com.zw3rk.bean.consensus.leios.LeiosBlsStakeLoader;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosSeatCommittee;
import com.zw3rk.bean.consensus.leios.LeiosVotingKeys;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.FutureStakePool;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolDistribution;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.StakeSnapshot;
import com.zw3rk.bean.ledger.conway.StakeSnapshots;
import com.zw3rk.bean.node.leios.LeiosLedgerCertVerifier;
import com.zw3rk.bean.node.leios.LeiosProducerService;
import com.zw3rk.bean.node.localclient.W42StakingQueries.BlsKeyState;
import com.zw3rk.bean.node.localclient.W42StakingQueries.Committee;
import com.zw3rk.bean.node.localclient.W42StakingQueries.FuturePoolParams;
import com.zw3rk.bean.node.localclient.W42StakingQueries.PoolMetadata;
import com.zw3rk.bean.node.localclient.W42StakingQueries.Seat;
import com.zw3rk.bean.node.localclient.W42StakingQueries.StakePoolRow;
import com.zw3rk.bean.node.localclient.W42StakingQueries.StakePoolState;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import java.util.function.LongFunction;

/**
 * Tag 40 and tag 41 projections off a {@link LedgerState}. A {@code null} return means the data is
 * not on this state and the query must be refused. An empty map, or an empty committee list, is
 * returned only after the corresponding ledger read succeeded.
 *
 * <p>The committee is the one the certificate path seats: {@link LeiosSeatCommittee#select(List,
 * LeiosParams, LeiosPrototype)} under {@link LeiosPrototype#W42} over {@link
 * LedgerState#leiosCommitteeDistributionForEpoch}, joined with {@link
 * LeiosLedgerCertVerifier#frozenKeyLookup} for the current epoch and the mark snapshot's frozen
 * parameters for the next one. The size is the one captured with that committee's mark, via {@link
 * LeiosProducerService#seatingParamsFor}: epoch {@code E}'s committee uses the size in force in
 * {@code E - 1}, and the future committee uses the size in force in {@code E}. Tag 41 is served
 * only at W42, so the cutoff is the W42 count rule even when {@link LeiosPrototype#active()} is
 * still unarmed in a unit test.
 */
final class W42LedgerQueries {

  private W42LedgerQueries() {}

  /**
   * Rows for {@code GetStakePoolState}, or {@code null} when a pool that would be answered has a
   * Leios key whose registration epoch is unknown, or relays that were not captured as bytes. An
   * empty list is a successful read of no matching pools.
   */
  static List<StakePoolRow> stakePoolRows(
      LedgerState ledger, byte[] maybePoolIdSetCbor, boolean includeDelegators, int networkId) {
    return stakePoolRows(ledger, maybePoolIdSetCbor, includeDelegators, networkId, 0L);
  }

  /**
   * As above. {@code poolDepositFallback} is the current poolDeposit protocol parameter, reported
   * for a pool whose own paid deposit is not recorded (ZD190: the ledger's "unseeded" value is
   * {@code -1}, which {@link #unsigned} would turn into a 2^64-1 lovelace deposit). A negative
   * fallback counts as 0.
   */
  static List<StakePoolRow> stakePoolRows(
      LedgerState ledger,
      byte[] maybePoolIdSetCbor,
      boolean includeDelegators,
      int networkId,
      long poolDepositFallback) {
    if (ledger == null) {
      return null;
    }
    Set<String> filter = StakingQueryCodec.decodeMaybePoolIdSet(maybePoolIdSetCbor);
    Set<String> ids = filter == null ? ledger.registeredPoolIds() : filter;
    Map<String, List<Credential>> delegatorsByPool =
        includeDelegators ? ledger.stakeDelegatorsByPool(filter) : null;
    Map<String, Integer> delegatorCountsByPool =
        includeDelegators ? null : ledger.stakeDelegatorCountsByPool(filter);
    Map<String, Long> retiring = ledger.pendingRetirements();
    Map<String, FutureStakePool> future = ledger.futureStakePools();
    List<StakePoolRow> rows = new ArrayList<>();
    for (String hex : ids) {
      Optional<PoolParameters> params = ledger.currentPoolParametersOf(hex);
      Optional<byte[]> vrf = ledger.poolVrfKeyHash(hex);
      if (params.isEmpty() || vrf.isEmpty()) {
        continue;
      }
      if (vrf.get().length != 32) {
        return null;
      }
      BlsKeyState bls = blsKey(ledger, hex, params.get());
      if (bls == UNKNOWN_EPOCH) {
        return null;
      }
      List<byte[]> relays = relayItems(params.get());
      if (relays == null) {
        return null;
      }
      List<Credential> members =
          includeDelegators ? delegatorsByPool.getOrDefault(hex, List.of()) : List.of();
      int memberCount =
          includeDelegators ? members.size() : delegatorCountsByPool.getOrDefault(hex, 0);
      FuturePoolParams futureParams = futureParams(hex, future.get(hex), networkId);
      if (futureParams == UNKNOWN_FUTURE) {
        return null;
      }
      PoolParameters p = params.get();
      rows.add(
          new StakePoolRow(
              hexToBytes(hex),
              new StakePoolState(
                  vrf.get(),
                  bls,
                  unsigned(p.pledge()),
                  unsigned(p.cost()),
                  p.margin(),
                  p.rewardAccount(),
                  ownerHashes(p),
                  relays,
                  metadata(p),
                  unsigned(depositOrFallback(ledger.poolDepositOf(hex), poolDepositFallback)),
                  BigInteger.valueOf(memberCount),
                  includeDelegators ? members : null,
                  retiring.get(hex) == null ? null : unsigned(retiring.get(hex)),
                  futureParams)));
    }
    return rows;
  }

  /**
   * {@code [current, StrictMaybe future]} for {@code GetLeiosCommittee}, or {@code null} when the
   * set snapshot, the governed parameters, or the key-age bound is missing. A missing mark snapshot
   * is {@code SNothing} for the future, not an empty committee wrapped as {@code SJust}.
   *
   * <p>The seat count is {@link LeiosProducerService#seatingParamsFor}: the current committee (the
   * set) was selected when its mark was created, so it uses the size in force in {@code epoch - 1}.
   * The future committee (the mark) uses the size in force in {@code epoch}. τ and the other fields
   * stay those of the committee's own epoch. A schedule that cannot answer {@code epoch + 1}, or
   * the epoch whose size was captured, refuses the query.
   */
  static Committee committee(
      LedgerState ledger, LongFunction<LeiosParams> paramsForEpoch, long maxKeyAgeEpochs) {
    if (ledger == null || paramsForEpoch == null || maxKeyAgeEpochs <= 0) {
      return null;
    }
    Optional<StakeSnapshots> snaps = ledger.stakeSnapshots();
    if (snaps.isEmpty() || snaps.get().set() == null) {
      return null;
    }
    long epoch = snaps.get().currentEpoch();
    LeiosParams currentParams = seatingParams(paramsForEpoch, epoch);
    if (currentParams == null) {
      return null;
    }
    Optional<PoolDistribution> current = ledger.leiosCommitteeDistributionForEpoch(epoch);
    if (current.isEmpty()) {
      return null;
    }
    List<Seat> currentSeats =
        seats(
            current.get(),
            LeiosLedgerCertVerifier.frozenKeyLookup(ledger, epoch, maxKeyAgeEpochs),
            currentParams,
            ledger.leiosPrototype());
    if (currentSeats == null) {
      return null;
    }
    StakeSnapshot mark = snaps.get().mark();
    if (mark == null) {
      return new Committee(currentSeats, Optional.empty());
    }
    LeiosParams nextParams = seatingParams(paramsForEpoch, epoch + 1);
    if (nextParams == null) {
      return null;
    }
    Optional<PoolDistribution> next = ledger.leiosCommitteeDistributionForEpoch(epoch + 1);
    if (next.isEmpty()) {
      return new Committee(currentSeats, Optional.empty());
    }
    List<Seat> futureSeats =
        seats(
            next.get(),
            markKeyLookup(ledger, mark, epoch + 1, maxKeyAgeEpochs),
            nextParams,
            ledger.leiosPrototype());
    if (futureSeats == null) {
      return null;
    }
    return new Committee(currentSeats, Optional.of(futureSeats));
  }

  /**
   * {@link LeiosProducerService#seatingParamsFor} when both the in-force parameters and the
   * parameters that captured the committee size are present. Either gap is a refusal: that method
   * dereferences both, and a missing schedule must not escape this query as an exception.
   */
  private static LeiosParams seatingParams(LongFunction<LeiosParams> paramsFor, long epoch) {
    LeiosParams inForce = paramsFor.apply(epoch);
    if (inForce == null) {
      return null;
    }
    LeiosParams captured = paramsFor.apply(Math.max(0L, epoch - 1L));
    if (captured == null) {
      return null;
    }
    return LeiosProducerService.seatingParamsFor(inForce, captured);
  }

  /** Sentinel: the pool has a Leios key and no registration epoch to put on it. */
  private static final BlsKeyState UNKNOWN_EPOCH =
      new BlsKeyState(new byte[96], new byte[48], BigInteger.valueOf(-1));

  /** Sentinel: the future row exists but its relays were not captured. */
  private static final FuturePoolParams UNKNOWN_FUTURE =
      new FuturePoolParams(
          new byte[28],
          new byte[32],
          null,
          null,
          BigInteger.ZERO,
          BigInteger.ZERO,
          Ratio.of(1, 1),
          new byte[29],
          List.of(),
          List.of(),
          null);

  /**
   * The pool's live Leios key with its registration epoch (R4/C: reused by tag-8's epoch-state rows
   * so both queries resolve the same triple). Null for a keyless pool; {@link #UNKNOWN_EPOCH} when
   * the pool has a key but no retained registration epoch — the sentinel is never serialized, so
   * every caller refuses fail-closed (the pool-state query drops the row; the epoch splice throws
   * {@code Unservable}) rather than writing epoch 0, {@code SNothing}, or a negative epoch.
   */
  static BlsKeyState blsKey(LedgerState ledger, String hex, PoolParameters params) {
    // W49: no tag-19 certificate exists, so the dedicated state is always empty; the slot is the
    // pool_params bls_key [bstr192, bstr96], and the answer carries the key WITHOUT the proof
    // ([pk192, epoch]), because the ledger state keeps none (#6226).
    boolean w49 =
        ledger
            .leiosPrototype()
            .atLeast(com.zw3rk.bean.ledger.conway.LeiosPrototype.W49);
    if (!w49) {
      Optional<LedgerState.LeiosKeyState> dedicated = ledger.poolLeiosKeyOf(hex);
      if (dedicated.isPresent()) {
        long epoch = registrationEpoch(ledger, hex, dedicated.get().registeredEpoch());
        if (epoch < 0) {
          return UNKNOWN_EPOCH;
        }
        LedgerState.LeiosKeyState key = dedicated.get();
        return new BlsKeyState(key.blsPubKey(), key.blsPop(), BigInteger.valueOf(epoch));
      }
    }
    if (params.rawLeiosKey().isEmpty()) {
      return null;
    }
    Optional<PoolParameters.BlsKey> slot = params.blsKey();
    if (slot.isEmpty()) {
      return UNKNOWN_EPOCH;
    }
    long epoch = registrationEpoch(ledger, hex, -1);
    if (epoch < 0) {
      return UNKNOWN_EPOCH;
    }
    return w49
        ? new BlsKeyState(slot.get().publicKey(), null, BigInteger.valueOf(epoch))
        : new BlsKeyState(
            slot.get().publicKey(), slot.get().possessionProof(), BigInteger.valueOf(epoch));
  }

  /**
   * The epoch to put in {@code BlsKeyState}. {@code registeredEpoch >= 0} is the epoch recorded
   * with the key. Otherwise the latest {@link LedgerState#leiosKeyStampFor} at or before the
   * current epoch. {@code -1} means both are unknown: the caller refuses rather than writing epoch
   * 0 or {@code SNothing}.
   */
  private static long registrationEpoch(LedgerState ledger, String hex, long registeredEpoch) {
    if (registeredEpoch >= 0) {
      return registeredEpoch;
    }
    // W42-7: the live BlsKeyState. A same-key re-registration keeps the original epoch, which the
    // floor of the historical set also returns once that epoch is visible. Prefer the pair so a
    // v14 restore reports bksRegisteredIn even before the set is consulted.
    Optional<LedgerState.W42BlsStamp> live = ledger.w42BlsStamp(hex);
    if (live.isPresent()) {
      return live.get().registeredIn();
    }
    long current = ledger.currentEpoch();
    if (current < 0) {
      return -1;
    }
    return ledger.leiosKeyStampFor(hex, current + 1).orElse(-1L);
  }

  /**
   * The current/future committee answer's seats. Package-visible for the generation-key-form test:
   * below W49 a keyed seat carries the registered 96-byte key, from W49 the registered 192-byte key
   * (canonicalised, never the 96-byte consensus vote form).
   */
  static List<Seat> seats(
      PoolDistribution distribution,
      Function<String, Optional<PoolParameters>> lookup,
      LeiosParams params) {
    return seats(distribution, lookup, params, LeiosPrototype.active());
  }

  /**
   * As {@link #seats(PoolDistribution, Function, LeiosParams)} under an explicit generation —
   * the queried ledger's own, so a per-instance or flagless released-12.0.0 ledger seats W49-style
   * even when the process armed nothing (or armed another generation for a different fold).
   */
  static List<Seat> seats(
      PoolDistribution distribution,
      Function<String, Optional<PoolParameters>> lookup,
      LeiosParams params,
      LeiosPrototype prototype) {
    try {
      // Below W49 the query seats exactly as before (W42 keying). From W49 the entries carry
      // 192-byte keys with no usable proof, so the committee must seat W49-style (compress, no
      // PoP at seating); the cutoff is the same either way. The N2C answer, however, carries
      // the REGISTERED key: upstream's GetLeiosCommittee encodes each key with
      // rawEncodeFixedSized (192 bytes uncompressed from W49), while the 96-byte seat key is
      // the consensus-internal vote form — so keyed seats are re-expanded below.
      boolean w49 = prototype.atLeast(LeiosPrototype.W49);
      LeiosPrototype seating = w49 ? prototype : LeiosPrototype.W42;
      List<LeiosBlsStake> entries =
          LeiosBlsStakeLoader.join(distribution, lookup, LeiosVotingKeys.NONE, -1).entries();
      LeiosSeatCommittee committee = LeiosSeatCommittee.select(entries, params, seating);
      Map<String, byte[]> registered = new HashMap<>();
      if (w49) {
        for (LeiosBlsStake entry : entries) {
          if (entry.blsPublicKey() != null) {
            registered.putIfAbsent(HexFormat.of().formatHex(entry.poolId()), entry.blsPublicKey());
          }
        }
      }
      List<Seat> seats = new ArrayList<>(committee.size());
      for (LeiosSeatCommittee.Seat seat : committee.seats()) {
        byte[] verificationKey = seat.verificationKey();
        if (w49 && verificationKey != null) {
          // A keyed W49 seat compressed cleanly, so its registered key canonicalises too
          // (canonicalisation is strictly weaker than the compress step). Any failure here
          // refuses the query rather than emitting a key the network did not register.
          verificationKey =
              BlsVote.canonicalPublicKeyW49(
                  registered.get(HexFormat.of().formatHex(seat.poolId())));
        }
        seats.add(
            new Seat(
                Ratio.of(seat.weightNumerator(), seat.weightDenominator()),
                verificationKey,
                seat.poolId()));
      }
      return seats;
    } catch (IllegalArgumentException | CborException e) {
      return null;
    }
  }

  /**
   * The mark-snapshot twin of {@link LeiosLedgerCertVerifier#frozenKeyLookup}. The stamp is judged
   * against the future committee's epoch. A mark with no frozen parameter map falls back to the
   * live registration, which is the same fallback the set lookup uses for a pre-L-PPFREEZE
   * snapshot.
   */
  private static Function<String, Optional<PoolParameters>> markKeyLookup(
      LedgerState ledger, StakeSnapshot mark, long committeeEpoch, long maxKeyAgeEpochs) {
    boolean frozen = mark.poolParams() != null;
    return poolIdHex -> {
      Optional<PoolParameters> params =
          frozen
              ? Optional.ofNullable(mark.poolParams().get(poolIdHex))
              : ledger.currentPoolParametersOf(poolIdHex);
      return params.map(
          p -> {
            if (p.rawLeiosKey().isEmpty()) {
              return p;
            }
            Optional<Long> stamp = ledger.leiosKeyStampFor(poolIdHex, committeeEpoch);
            boolean honoured = stamp.isEmpty() || committeeEpoch - stamp.get() < maxKeyAgeEpochs;
            return honoured ? p : p.withLeiosKey(Optional.empty());
          });
    };
  }

  private static FuturePoolParams futureParams(String hex, FutureStakePool future, int networkId) {
    if (future == null) {
      return null;
    }
    PoolParameters params = future.params();
    if (future.vrfKeyHash() == null || future.vrfKeyHash().length != 32) {
      return UNKNOWN_FUTURE;
    }
    List<byte[]> relays = relayItems(params);
    if (relays == null) {
      return UNKNOWN_FUTURE;
    }
    PoolParameters.BlsKey leios = params.blsKey().orElse(null);
    return new FuturePoolParams(
        hexToBytes(hex),
        future.vrfKeyHash(),
        leios == null ? null : leios.publicKey(),
        leios == null ? null : leios.possessionProof(),
        unsigned(params.pledge()),
        unsigned(params.cost()),
        params.margin(),
        StakingQueryCodec.rewardAccountBytes(params.rewardAccount(), networkId),
        ownerHashes(params),
        relays,
        metadata(params));
  }

  /** The recorded deposit, else the fallback; never the ledger's negative unseeded value. */
  static long depositOrFallback(long recorded, long fallback) {
    return recorded >= 0 ? recorded : Math.max(fallback, 0L);
  }

  private static BigInteger unsigned(long v) {
    return v >= 0 ? BigInteger.valueOf(v) : BigInteger.valueOf(v & Long.MAX_VALUE).setBit(63);
  }

  private static List<byte[]> ownerHashes(PoolParameters params) {
    List<byte[]> hashes = new ArrayList<>(params.owners().size());
    for (Credential owner : params.owners()) {
      hashes.add(owner.hashReadOnly());
    }
    return hashes;
  }

  private static List<byte[]> relayItems(PoolParameters params) {
    if (params.rawRelays().isEmpty()) {
      return params.relays().isEmpty() ? List.of() : null;
    }
    try {
      CborReader reader = new CborReader(MemorySegment.ofArray(params.rawRelays().get()));
      long n = reader.readArrayHeader();
      List<byte[]> items = new ArrayList<>();
      if (n >= 0) {
        for (long i = 0; i < n; i++) {
          items.add(CborSegments.bytes(reader.readRawItem()));
        }
      } else {
        while (!reader.tryReadBreak()) {
          items.add(CborSegments.bytes(reader.readRawItem()));
        }
      }
      return items;
    } catch (RuntimeException e) {
      return null;
    }
  }

  private static PoolMetadata metadata(PoolParameters params) {
    if (params.rawMetadata().isEmpty()) {
      return null;
    }
    CborReader reader = new CborReader(MemorySegment.ofArray(params.rawMetadata().get()));
    if (reader.peekMajorType() == 7) {
      reader.readNull();
      return null;
    }
    // ZD85: the ledger admits either array spelling ([url, hash] definite or indefinite) and
    // stores the bytes verbatim, so both must read here; the reply re-encodes it definite.
    long n = reader.readArrayHeader();
    if (n >= 0 && n != 2) {
      throw new CborException("PoolMetadata is 2 fields, not " + n);
    }
    PoolMetadata metadata =
        new PoolMetadata(reader.readTextString(), CborSegments.bytes(reader.readByteString()));
    if (n < 0 && !reader.tryReadBreak()) {
      throw new CborException("PoolMetadata is 2 fields, not more");
    }
    return metadata;
  }

  private static byte[] hexToBytes(String hex) {
    return java.util.HexFormat.of().parseHex(hex);
  }
}
