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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.consensus.leios.LeiosBlsStake;
import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosSeatCommittee;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.BlsVote;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongUnaryOperator;

/**
 * Test fixtures for the w32 committee: turn a plain {@link PoolStake} distribution into one whose
 * pools carry a registered, PoP-verifying {@code leios_key}, plus the matching operator secrets.
 *
 * <p>Under w32 a seat is only votable when the pool's key is <em>on chain</em>, so a fixture built
 * from bare {@code PoolStake} yields an unkeyed seat, {@code build} correctly declines, and the
 * test's {@code orElseThrow} throws {@code NoSuchElementException}. That is the committee doing its
 * job — the fixtures simply predate it. These helpers supply the missing registration.
 *
 * <p>The secret is derived deterministically from the pool id purely so a test can hold both sides
 * of the same key without threading a keypair through every harness. That is a <b>test</b>
 * convenience and deliberately <em>not</em> the retired pre-w32 rule that derived a pool's voting
 * key from its id: here the key still has to be registered in the distribution to be usable, which
 * is exactly the property under test. Nothing outside test sources may derive a key this way.
 */
public final class LeiosTestStake {

  private LeiosTestStake() {}

  private static final HexFormat HEX = HexFormat.of();

  /**
   * The slot→epoch mapping these fixtures run under: 86 400-slot epochs from genesis — the magic-164
   * devnet shape, and the REAL production mapping ({@link EpochSchedule#fromGenesis}), not a
   * hand-rolled division.
   *
   * <p>A committee is only valid for the epoch its distribution was read for ({@code
   * LeiosProducerService.CommitteeState.sourceEpoch}), so every producer a test builds needs a
   * mapping and an epoch. Fixture slots are small, so a fixture built for epoch 0 satisfies the
   * invariant at every slot it exercises and each test keeps proving the property it was written
   * for. A test whose subject IS the epoch binding supplies its own epochs.
   */
  public static final LongUnaryOperator DEVNET_EPOCHS = EpochSchedule.fromGenesis(86_400)::epochOf;

  /**
   * A deterministic BLS scalar for a pool id. IETF KeyGen already hashes and reduces its IKM, so
   * copying the 28-byte pool id into a 32-byte buffer is a sufficient (and stable) seed.
   */
  public static BigInteger secretFor(byte[] poolId) {
    byte[] ikm = new byte[32];
    System.arraycopy(poolId, 0, ikm, 0, Math.min(poolId.length, ikm.length));
    return BlsVote.secretKeyFromIetfKeygen(ikm);
  }

  /**
   * The w32 distribution for a set of (pool, stake) pairs: every pool keyed, σ = stake/Σstake, and
   * the quorum denominator taken as Σstake too — the fixture shape with <b>nothing filtered out</b>.
   *
   * <p>Taking σ against the distribution total is the ledger's own definition, and it is what keeps
   * a fixture's committee the shape it was written for: {@link LeiosSeatCommittee#select} truncates
   * at σ_c = 99/100, so a σ that is not a fraction of the total (say the {@code stake/1} that the
   * two-argument {@link PoolStake#PoolStake(byte[], long)} used, when it only needed to <em>order</em>
   * pools) would let the first pool alone fill the committee — collapsing the fixture to one seat
   * while it still passed.
   *
   * <p>A test that turns on the <em>denominator</em> must use {@link #keyed(List, long)} instead: a
   * fixture whose listed stakes sum to its total cannot tell the ledger's published denominator
   * apart from a fabricated one.
   */
  public static LeiosBlsStakeDistribution keyed(List<PoolStake> dist) {
    return LeiosBlsStakeDistribution.withSummedTotalForTesting(entries(dist, totalStake(dist)));
  }

  /**
   * As {@link #keyed(List)} but with the ledger's total active stake supplied explicitly — it is
   * both the σ denominator and the quorum denominator. Use this whenever a test depends on
   * <em>which pools get seated</em>, or on the quorum arithmetic.
   *
   * <p>Σ(listed stake) is only an approximation of the ledger's denominator. {@code
   * StakeSnapshots.distributionOf} computes {@code totalActiveStake} BEFORE dropping pools that are
   * absent from the frozen pool set, so the real denominator can exceed the sum of the pools that
   * survive into the distribution — stake delegated outside the represented set still counts.
   *
   * <p>That gap changes seating, not just arithmetic. With A=980 and B=0 out of a real total of
   * 1000, σ_A = 0.98 stays under σ_c = 99/100 and B keeps a (zero-weight, possibly keyless) seat.
   * Renormalising to 980 makes σ_A = 1/1, coverage is reached immediately, and B vanishes — so a
   * fixture can silently lose exactly the keyless / zero-stake seat whose index the test was
   * written to pin.
   */
  public static LeiosBlsStakeDistribution keyed(List<PoolStake> dist, long totalActiveStake) {
    return new LeiosBlsStakeDistribution(entries(dist, totalActiveStake), totalActiveStake);
  }

  /** One keyed entry per pool, all sharing the σ denominator {@code totalActiveStake}. */
  private static List<LeiosBlsStake> entries(List<PoolStake> dist, long totalActiveStake) {
    return dist.stream().map(p -> keyed(p.poolId(), p.stake(), totalActiveStake)).toList();
  }

  /**
   * Wrap hand-built entries as a distribution whose total is Σ over them — for fixtures that
   * construct their own {@link LeiosBlsStake} list and do not turn on the denominator.
   */
  public static LeiosBlsStakeDistribution distribution(List<LeiosBlsStake> entries) {
    return LeiosBlsStakeDistribution.withSummedTotalForTesting(entries);
  }

  /** Hand-built entries against an explicit ledger total (which may exceed Σ their stake). */
  public static LeiosBlsStakeDistribution distribution(
      List<LeiosBlsStake> entries, long totalActiveStake) {
    return new LeiosBlsStakeDistribution(entries, totalActiveStake);
  }

  /** One pool's w32 entry, carrying the public key and possession proof for {@link #secretFor}. */
  public static LeiosBlsStake keyed(byte[] poolId, long stake, long totalStake) {
    BigInteger s = secretFor(poolId);
    return new LeiosBlsStake(
        poolId, stake, stake, totalStake, BlsVote.publicKey(s), BlsVote.possessionProof(s, BlsVote.PopDst.SIGNING_SUITE));
  }

  /** A pool that registered no {@code leios_key} — present in the distribution, but unvotable. */
  public static LeiosBlsStake keyless(byte[] poolId, long stake, long totalStake) {
    return LeiosBlsStake.keyless(poolId, stake, stake, totalStake);
  }

  /** Σstake over the distribution — the σ denominator. Never zero, so σ stays well-formed. */
  public static long totalStake(List<PoolStake> dist) {
    long total = 0;
    for (PoolStake p : dist) {
      total = Math.addExact(total, p.stake());
    }
    return total == 0 ? 1L : total;
  }

  /**
   * The operator secrets for the pools this bean runs, keyed by pool-id hex as {@code build} wants.
   *
   * <p>Each pool maps to a LIST since {@code prototype-2026w38} (a producer may hold a rotation
   * pair); these fixtures hold the single key {@link #secretFor} derives.
   */
  public static Map<String, List<BigInteger>> operators(List<byte[]> localPoolIds) {
    Map<String, List<BigInteger>> out = new LinkedHashMap<>();
    for (byte[] id : localPoolIds) {
      out.put(HEX.formatHex(id), List.of(secretFor(id)));
    }
    return Map.copyOf(out);
  }
}
