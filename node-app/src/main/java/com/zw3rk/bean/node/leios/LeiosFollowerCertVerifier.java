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

import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosCertVerifier;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import java.util.function.LongUnaryOperator;

/**
 * L-CERTFOLLOW: Leios certificate verification on a node that does not produce.
 *
 * <p>L-CERT verified certificates only through {@link LeiosProducerService#verifyCert}, so a pure
 * follower had no committee and every CertRB was UNVERIFIABLE: applied body-only, EB closure never
 * folded. That kept attacker-chosen transactions out, but it also left every certified EB out of
 * the follower's ledger. A follower holds the same ledger state the producer builds its committee
 * from, so it can build the same committee; this class does that.
 *
 * <h2>Which committee</h2>
 *
 * Upstream (ouroboros-consensus {@code 27fa649f}, the consensus pin of the cardano-node that
 * ouroboros-leios {@code prototype-2026w38a} ships) checks a CertRB in {@code
 * LedgerDB.Forker.applyBlock} against {@code getLeiosCommittee} of the <b>parent's, pre-tick</b>
 * ledger state: {@code nesEs.esSnapshots.ssStakeSet.ssLeiosCommittee}, with the threshold {@code
 * ppLeiosQuorumStakeThreshold} of the same state. The ledger (cardano-ledger {@code d93c6546})
 * seats that committee in {@code mkSetSnapShot} at each epoch boundary, from the rotating mark. So
 * the committee is a function of the epoch of the <em>parent</em> block, which is the announcing
 * RB. A CertRB in the first slots of an epoch whose parent is in the previous epoch is checked
 * against the previous epoch's committee. {@link #verify(byte[], byte[], long)} therefore takes the
 * parent's slot, never the certifying block's.
 *
 * <p>The committee for one epoch is built by {@link #fromLedger}, which is the producer's own
 * derivation ({@link LeiosProducerService#buildCommitteeState}) with no local pools: bean's {@code
 * set} snapshot (the stake frozen for this epoch) joined with the registered {@code leios_key}s
 * active for it. It is built only while the ledger is in that epoch, and then cached, so it is read
 * from the {@code set} snapshot and not from the reorg-exposed {@code mark}.
 *
 * <h2>Why a local failure is not a rejection</h2>
 *
 * bean's committee is not proven equal to the network's. Known residuals: per-pool σ drift in the
 * frozen snapshot (9 of 42 seats permuted on live epoch 14, see {@code
 * Regression_wp16_committee_drift_signer_recovery}); keys joined from the live registration map
 * rather than the snapshot's, which differs across a key rotation; and the committee size read from
 * the epoch's parameters rather than those in force when the mark was taken. No fixture in the
 * repository pairs a real magic-164 certificate with the ledger state that seats its committee, so
 * the derivation has not been checked end to end against the network. A certificate that fails here
 * may therefore be valid network-side, and rejecting it would wedge the follower (#156).
 *
 * <p>So the verdict is {@link EbFoldingBlockSink.CertVerdict#VALID} or {@link
 * EbFoldingBlockSink.CertVerdict#UNVERIFIABLE}, never {@code INVALID}. VALID folds the closure — a
 * certificate that verifies under registered keys holding τ of bean's stake. Everything else takes
 * the existing UNVERIFIABLE posture (body-only and counted; rejected only under the opt-in {@code
 * -Dcardano.bean.leios.cert.enforce}), with a local failure counted separately from "no committee"
 * so the drift is visible.
 */
public final class LeiosFollowerCertVerifier implements EbFoldingBlockSink.CertVerifier {

  private static final System.Logger LOG =
      System.getLogger(LeiosFollowerCertVerifier.class.getName());

  /** Epochs kept in the committee cache; one boundary needs two. */
  private static final int CACHE_EPOCHS = 4;

  /** One epoch's committee as a certificate check needs it: seats, seat keys, and τ. */
  public record EpochCommittee(
      LeiosCommittee committee, List<byte[]> keys, long tauNum, long tauDen) {
    public EpochCommittee {
      Objects.requireNonNull(committee, "committee");
      keys = List.copyOf(keys);
    }
  }

  private final LongUnaryOperator slotToEpoch;
  private final LongFunction<Optional<EpochCommittee>> committeeForEpoch;
  private final Map<Long, EpochCommittee> cache = new LinkedHashMap<>();

  private final AtomicLong verified = new AtomicLong();
  private final AtomicLong localInvalid = new AtomicLong();
  private final AtomicLong noCommittee = new AtomicLong();

  /**
   * @param slotToEpoch the follow path's slot→epoch schedule
   * @param committeeForEpoch builds one epoch's committee, or empty when it cannot be built now;
   *     called at most until it succeeds once per epoch
   */
  public LeiosFollowerCertVerifier(
      LongUnaryOperator slotToEpoch, LongFunction<Optional<EpochCommittee>> committeeForEpoch) {
    this.slotToEpoch = Objects.requireNonNull(slotToEpoch, "slotToEpoch");
    this.committeeForEpoch = Objects.requireNonNull(committeeForEpoch, "committeeForEpoch");
  }

  /** Without the parent's slot the committee's epoch is unknown: UNVERIFIABLE. */
  @Override
  public EbFoldingBlockSink.CertVerdict verify(byte[] certBytes, byte[] parentAnnounceHash) {
    noCommittee.incrementAndGet();
    return EbFoldingBlockSink.CertVerdict.UNVERIFIABLE;
  }

  @Override
  public EbFoldingBlockSink.CertVerdict verify(
      byte[] certBytes, byte[] parentAnnounceHash, long parentSlot) {
    if (parentSlot < 0) {
      return verify(certBytes, parentAnnounceHash);
    }
    long epoch = slotToEpoch.applyAsLong(parentSlot);
    Optional<EpochCommittee> committee = committeeFor(epoch);
    if (committee.isEmpty()) {
      noCommittee.incrementAndGet();
      return EbFoldingBlockSink.CertVerdict.UNVERIFIABLE;
    }
    EpochCommittee c = committee.get();
    if (LeiosCertVerifier.verify(
        certBytes, parentAnnounceHash, c.committee(), c.keys(), c.tauNum(), c.tauDen())) {
      verified.incrementAndGet();
      return EbFoldingBlockSink.CertVerdict.VALID;
    }
    long n = localInvalid.incrementAndGet();
    if (Long.bitCount(n) == 1) { // 1, 2, 4, 8, … — visible, never a flood
      LOG.log(
          System.Logger.Level.WARNING,
          String.format(
              "🌿 Leios follower: a certificate for announcing RB %s (epoch %d) does NOT verify"
                  + " against bean's own committee — treated as UNVERIFIABLE, not rejected: bean's"
                  + " committee is not proven equal to the network's. %s",
              shortHex(parentAnnounceHash), epoch, statusLine()));
    }
    return EbFoldingBlockSink.CertVerdict.UNVERIFIABLE;
  }

  private synchronized Optional<EpochCommittee> committeeFor(long epoch) {
    EpochCommittee cached = cache.get(epoch);
    if (cached != null) {
      return Optional.of(cached);
    }
    Optional<EpochCommittee> built = committeeForEpoch.apply(epoch);
    built.ifPresent(
        c -> {
          cache.put(epoch, c);
          while (cache.size() > CACHE_EPOCHS) {
            cache.remove(cache.keySet().iterator().next());
          }
          LOG.log(
              System.Logger.Level.INFO,
              String.format(
                  "🌿 Leios follower: committee for epoch %d built from the ledger — %d seat(s),"
                      + " τ=%d/%d",
                  epoch, c.committee().size(), c.tauNum(), c.tauDen()));
        });
    return built;
  }

  /** Certificates that verified against bean's committee (closure folded). */
  public long verifiedCount() {
    return verified.get();
  }

  /** Certificates that did not verify against bean's committee (treated as UNVERIFIABLE). */
  public long localInvalidCount() {
    return localInvalid.get();
  }

  /** Certificates with no committee to check against (epoch unknown or committee not built). */
  public long noCommitteeCount() {
    return noCommittee.get();
  }

  /**
   * The three counters. They count CHECKS, not blocks: on a node with a σ tracker the UTxO and the
   * σ fold sinks each check every CertRB, so one block is usually counted twice.
   */
  public String statusLine() {
    return "leios-follower-cert: verified="
        + verified.get()
        + " local-invalid="
        + localInvalid.get()
        + " no-committee="
        + noCommittee.get();
  }

  /**
   * The ledger-backed committee builder: for {@code epoch}, only while the ledger is in that epoch
   * (so the distribution is the frozen {@code set}), the producer's derivation with no local pools,
   * and τ from that epoch's parameters — upstream reads {@code ppLeiosQuorumStakeThreshold}, not a
   * constant.
   *
   * @param currentEpoch the ledger tracker's current epoch
   * @param distributionFor the {@code leios_key}-joined distribution for an epoch, or empty when
   *     the join fails or there is no stake
   * @param paramsFor the Leios parameters in force in an epoch
   */
  public static LongFunction<Optional<EpochCommittee>> fromLedger(
      LongSupplier currentEpoch,
      LongFunction<Optional<LeiosBlsStakeDistribution>> distributionFor,
      LongFunction<LeiosParams> paramsFor) {
    return epoch -> {
      if (currentEpoch.getAsLong() != epoch) {
        return Optional.empty();
      }
      Optional<LeiosBlsStakeDistribution> dist = distributionFor.apply(epoch);
      if (dist.isEmpty()) {
        return Optional.empty();
      }
      LeiosParams params = paramsFor.apply(epoch);
      return LeiosProducerService.buildCommitteeState(
              epoch, dist.get(), Map.of(), List.of(), params, LeiosPrototype.active())
          .map(
              s ->
                  new EpochCommittee(
                      s.committee(), s.committeeKeys(), params.tauNum(), params.tauDen()));
    };
  }

  private static String shortHex(byte[] b) {
    if (b == null) {
      return "?";
    }
    String h = java.util.HexFormat.of().formatHex(b);
    return h.length() > 8 ? h.substring(0, 8) : h;
  }
}
