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
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.LongFunction;
import java.util.function.LongSupplier;
import java.util.function.LongUnaryOperator;

/**
 * Leios certificate verification against a committee built from this node's own ledger state, the
 * one path every node uses — producer and follower (L-CERTFOLLOW, C1).
 *
 * <h2>Which committee (upstream)</h2>
 *
 * At the w38 pin (ouroboros-leios {@code prototype-2026w38a} → cardano-node {@code 8c44d145} →
 * ouroboros-consensus {@code 27fa649f}, cardano-ledger {@code d93c6546}), {@code
 * LedgerDB.Forker.applyBlock} checks a CertRB against {@code getLeiosCommittee} of the <b>parent's
 * pre-tick</b> ledger state — {@code esSnapshots.ssStakeSet.ssLeiosCommittee} — with {@code
 * ppLeiosQuorumStakeThreshold} of that state. So the committee is a function of the epoch of the
 * parent (the announcing RB), not of the certifying block: {@link #verify(byte[], byte[], long)}
 * takes the parent's slot.
 *
 * <p>{@code ssLeiosCommittee} is seated by {@code mkSetSnapShot} when the mark taken at the
 * boundary into {@code E-1} rotates into the set at the boundary into {@code E}:
 *
 * <ul>
 *   <li><b>Stake and pool set</b>: that snapshot — bean's {@code set} while the ledger is in {@code
 *       E} ({@code leiosCommitteeDistributionForEpoch(E)}: every registered pool, zero stake
 *       included, unlike {@code poolDistributionForEpoch}/{@code nesPd} — L-CERT-SEATS).
 *   <li><b>Keys (C2)</b>: the {@code leios_key} in the pool state frozen into that snapshot, not
 *       the live registration — {@link #frozenKeyLookup}. A key is honoured while {@code E <
 *       bksRegisteredIn + maxKeyAge}; {@code bksRegisteredIn} is the epoch the registration took
 *       effect ({@link LedgerState#leiosKeyStampFor}).
 *   <li><b>Committee size (C3)</b>: {@code msLeiosCommitteeSize}, captured when that mark was
 *       taken. Dijkstra's EPOCH runs SNAP after the parameter enactment, so it is the size in force
 *       in {@code E-1}.
 *   <li><b>Threshold</b>: {@code getCurrentThreshold} of the parent's state, i.e. {@code E}'s.
 * </ul>
 *
 * <p>The committee is built from the producer's own seating code ({@link
 * LeiosProducerService#buildCommitteeState}) with no local pools, only while the ledger is in that
 * epoch (the {@code set}, never the reorg-exposed {@code mark}), and cached per epoch. A node that
 * booted mid-epoch has no committee for the epoch before: UNVERIFIABLE.
 *
 * <h2>Verdicts are acted on</h2>
 *
 * This class returns VALID / INVALID / UNVERIFIABLE honestly. The sink records them and, by default
 * (F5), refuses a freshly applied CertRB whose verdict is not VALID; {@code
 * -Dcardano.bean.leios.cert.enforce=false} folds the certified closure regardless. See {@link
 * LeiosCertObservation}.
 */
public final class LeiosLedgerCertVerifier implements EbFoldingBlockSink.CertVerifier {

  private static final System.Logger LOG =
      System.getLogger(LeiosLedgerCertVerifier.class.getName());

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
  /**
   * The Leios parameters in force in an epoch, or {@code null} when the caller has none: the W49
   * {@code LeiosCertTooEarly} gate reads the certifying epoch's {@code minCertificationGap} from
   * it and is skipped while it is {@code null}.
   */
  private final LongFunction<com.zw3rk.bean.consensus.leios.LeiosParams> paramsForEpoch;
  private final Map<Long, EpochCommittee> cache = new LinkedHashMap<>();

  /** Guarded by this monitor; invalidates builds running outside it. */
  private long rollbackGeneration;

  /** Guarded by this monitor; overlapping rollback scopes keep the fence closed. */
  private int activeRollbacks;

  /** WS93: the network evidence VALID certificates are recorded into, or {@code null}. */
  private volatile LeiosSeatEvidenceBook seatEvidence;

  /** WS72 diagnostic, default off: see {@link LeiosCertJournal}. */
  private volatile LeiosCertJournal journal = LeiosCertJournal.fromProperty();

  /**
   * @param slotToEpoch the follow path's slot→epoch schedule
   * @param committeeForEpoch builds one epoch's committee, or empty when it cannot be built now
   */
  public LeiosLedgerCertVerifier(
      LongUnaryOperator slotToEpoch, LongFunction<Optional<EpochCommittee>> committeeForEpoch) {
    this(slotToEpoch, committeeForEpoch, null);
  }

  /**
   * @param slotToEpoch the follow path's slot→epoch schedule
   * @param committeeForEpoch builds one epoch's committee, or empty when it cannot be built now
   * @param paramsForEpoch the Leios parameters in force in an epoch, or {@code null}: the W49
   *     {@code LeiosCertTooEarly} gate needs the certifying epoch's {@code minCertificationGap}
   */
  public LeiosLedgerCertVerifier(
      LongUnaryOperator slotToEpoch,
      LongFunction<Optional<EpochCommittee>> committeeForEpoch,
      LongFunction<com.zw3rk.bean.consensus.leios.LeiosParams> paramsForEpoch) {
    this.slotToEpoch = Objects.requireNonNull(slotToEpoch, "slotToEpoch");
    this.committeeForEpoch = Objects.requireNonNull(committeeForEpoch, "committeeForEpoch");
    this.paramsForEpoch = paramsForEpoch;
  }

  /** Without the parent's slot the committee's epoch is unknown: UNVERIFIABLE. */
  @Override
  public EbFoldingBlockSink.CertVerdict verify(byte[] certBytes, byte[] parentAnnounceHash) {
    return EbFoldingBlockSink.CertVerdict.UNVERIFIABLE;
  }

  @Override
  public EbFoldingBlockSink.CertVerdict verify(
      byte[] certBytes, byte[] parentAnnounceHash, long parentSlot) {
    return verify(certBytes, parentAnnounceHash, parentSlot, -1);
  }

  /**
   * As {@link #verify(byte[], byte[], long)}; a VALID certificate is also recorded as network
   * evidence about the committee (WS93, {@link #setSeatEvidenceBook}) when the certifying block's
   * slot is known.
   */
  @Override
  public EbFoldingBlockSink.CertVerdict verify(
      byte[] certBytes, byte[] parentAnnounceHash, long parentSlot, long certifyingSlot) {
    return check(certBytes, parentAnnounceHash, parentSlot, certifyingSlot, null, true, false);
  }

  /** As above, naming the certifying block, so a {@link CertifiedListener} can match by hash. */
  @Override
  public EbFoldingBlockSink.CertVerdict verify(
      byte[] certBytes,
      byte[] parentAnnounceHash,
      long parentSlot,
      long certifyingSlot,
      byte[] certifyingHash) {
    return check(
        certBytes, parentAnnounceHash, parentSlot, certifyingSlot, certifyingHash, true, false);
  }

  /**
   * SHADOW: judge a certificate this node WOULD embed, exactly as {@link #verify} judges a network
   * one, but as a non-event: it reaches neither the WS72 journal, the seat-evidence book nor the
   * network-certificate comparison.
   */
  public EbFoldingBlockSink.CertVerdict verifyShadow(
      byte[] certBytes, byte[] parentAnnounceHash, long parentSlot) {
    return check(certBytes, parentAnnounceHash, parentSlot, -1, null, false, false);
  }

  /**
   * F5 (review R2-1): {@link #verifyShadow}, but only against a committee already in the cache.
   * Empty when the committee of the parent's epoch has not been built yet: building it takes the
   * {@code LedgerStateTracker} monitor, which the forge must not wait on inside its embed budget.
   * The caller warms the cache off its own thread ({@link #warmForParentSlot}).
   */
  public Optional<EbFoldingBlockSink.CertVerdict> verifyShadowIfWarm(
      byte[] certBytes, byte[] parentAnnounceHash, long parentSlot) {
    return Optional.ofNullable(
        check(certBytes, parentAnnounceHash, parentSlot, -1, null, false, true));
  }

  /**
   * The W49 certificate timing judgement (upstream {@code Rules/LeiosCert.hs:108-123}): {@code
   * null} when the certificate's slots pass, else the {@code INVALID} verdict. Both slots are
   * known here (the caller holds {@code parentSlot >= 0} and {@code certifyingSlot >= 0}).
   *
   * <ul>
   *   <li>announced-in-previous-epoch: the announcing and certifying slots must lie in the same
   *       epoch ({@code LeiosCertAnnouncedInPreviousEpoch}).
   *   <li>too-early: the certifying slot must reach the announcement plus the certifying epoch's
   *       {@code minCertificationGap} ({@code LeiosCertTooEarly}). Skipped while {@link
   *       #paramsForEpoch} is {@code null}.
   * </ul>
   */
  private EbFoldingBlockSink.CertVerdict checkW49Timing(long parentSlot, long certifyingSlot) {
    if (slotToEpoch.applyAsLong(parentSlot) != slotToEpoch.applyAsLong(certifyingSlot)) {
      return EbFoldingBlockSink.CertVerdict.INVALID;
    }
    if (paramsForEpoch != null) {
      LeiosParams params = paramsForEpoch.apply(slotToEpoch.applyAsLong(certifyingSlot));
      // A missing schedule entry judges nothing: fail-open, as when the schedule itself is null.
      if (params != null
          && certifyingSlot < parentSlot + params.minCertificationGap()) {
        return EbFoldingBlockSink.CertVerdict.INVALID;
      }
    }
    return null;
  }

  /** Build and cache the committee {@code parentSlot}'s CertRB is judged against (may block). */
  public void warmForParentSlot(long parentSlot) {
    if (parentSlot >= 0) {
      warm(slotToEpoch.applyAsLong(parentSlot));
    }
  }

  /**
   * @param warmOnly judge only against a cached committee: {@code null} (not a verdict) when the
   *     committee of the parent's epoch is not cached
   */
  private EbFoldingBlockSink.CertVerdict check(
      byte[] certBytes,
      byte[] parentAnnounceHash,
      long parentSlot,
      long certifyingSlot,
      byte[] certifyingHash,
      boolean network,
      boolean warmOnly) {
    if (parentSlot < 0) {
      return EbFoldingBlockSink.CertVerdict.UNVERIFIABLE;
    }
    // The leios-main certificate timing rules (ouroboros-consensus b7e5a9447,
    // Rules/LeiosCert.hs:108-123): a certificate announced in one epoch and carried in another is
    // invalid, and a certificate carried before the vote could have closed is invalid. Gated on
    // W49; the pre-freeze wire keeps the previous behaviour. A -1 parent stays UNVERIFIABLE above
    // (the sink conflates a genesis parent with a not-yet-observed one; both refuse by default),
    // and a -1 certifying slot (the shadow paths) skips the timing judgement.
    if (com.zw3rk.bean.ledger.conway.LeiosPrototype.active()
            .atLeast(com.zw3rk.bean.ledger.conway.LeiosPrototype.W49)
        && certBytes != null
        && certifyingSlot >= 0) {
      EbFoldingBlockSink.CertVerdict timing = checkW49Timing(parentSlot, certifyingSlot);
      if (timing != null) {
        return timing;
      }
    }
    long epoch = slotToEpoch.applyAsLong(parentSlot);
    Optional<EpochCommittee> committee;
    if (warmOnly) {
      synchronized (this) {
        committee = activeRollbacks == 0 ? Optional.ofNullable(cache.get(epoch)) : Optional.empty();
      }
      if (committee.isEmpty()) {
        return null;
      }
    } else {
      committee = committeeFor(epoch);
    }
    if (committee.isEmpty()) {
      return network
          ? journaled(
              epoch,
              parentSlot,
              parentAnnounceHash,
              certBytes,
              null,
              EbFoldingBlockSink.CertVerdict.UNVERIFIABLE)
          : EbFoldingBlockSink.CertVerdict.UNVERIFIABLE;
    }
    EpochCommittee c = committee.get();
    LeiosSeatEvidenceBook book = network ? seatEvidence : null;
    // A 0x82-leading cert is the arity-2 LeiosCert shape the evidence book records: decode it
    // once, expand the voter bitfield once, verify off the expansion, and hand the same expansion
    // to the book — no second decode, no second expansion. Anything else (arity-5 certificates,
    // empty or malformed input, or no book to record into) verifies through the dispatching
    // verifier exactly as before.
    com.zw3rk.bean.network.protocols.leios.LeiosCert preDecoded = null;
    List<Integer> signerIds = null;
    if (book != null
        && certifyingSlot >= 0
        && certBytes != null
        && certBytes.length > 0
        && (certBytes[0] & 0xFF) == 0x82) {
      try {
        preDecoded = com.zw3rk.bean.network.protocols.leios.LeiosCert.decode(certBytes);
        signerIds = preDecoded.voterIds(c.committee().size());
      } catch (RuntimeException malformed) {
        preDecoded = null;
        signerIds = null;
      }
    }
    boolean valid =
        preDecoded != null
            ? LeiosVoteTally.verify(
                c.committee(),
                c.keys(),
                parentAnnounceHash,
                preDecoded,
                signerIds,
                c.tauNum(),
                c.tauDen())
            : LeiosCertVerifier.verify(
                certBytes, parentAnnounceHash, c.committee(), c.keys(), c.tauNum(), c.tauDen());
    if (valid && book != null && certifyingSlot >= 0) {
      try {
        List<Integer> ids =
            signerIds != null ? signerIds : signerIdsOf(certBytes, c.committee().size());
        book.record(
            epoch,
            com.zw3rk.bean.consensus.leios.LeiosSeatEvidence.fingerprint(c.keys()),
            certifyingSlot,
            parentAnnounceHash,
            ids);
      } catch (RuntimeException e) {
        // A VALID certificate decodes; a failure here only costs one piece of evidence.
        LOG.log(System.Logger.Level.WARNING, "🌿 Leios seat evidence not recorded: " + e);
      }
    }
    EbFoldingBlockSink.CertVerdict verdict =
        valid ? EbFoldingBlockSink.CertVerdict.VALID : EbFoldingBlockSink.CertVerdict.INVALID;
    LeiosCertShadow shadow = certShadow;
    if (shadow != null && network && valid && certifyingSlot >= 0) {
      try { // SHADOW oracle: a VERIFIED network certificate; never alters the verdict
        shadow.onNetworkCert(
            parentAnnounceHash,
            signerIds != null ? signerIds : signerIdsOf(certBytes, c.committee().size()),
            certifyingSlot);
      } catch (RuntimeException ignored) {
        // undecodable: nothing to compare
      }
    }
    CertifiedListener certified = certifiedListener;
    if (certified != null && network && valid && certifyingSlot >= 0 && certifyingHash != null) {
      try { // E35: the network's verdict on the announcing RB; never alters the verdict
        certified.certified(parentAnnounceHash, certifyingSlot, certifyingHash);
      } catch (RuntimeException ignored) {
        // observation only
      }
    }
    SignersListener signers = signersListener;
    if (signers != null && network && valid && certifyingSlot >= 0) {
      try { // w44 adaptive endorsements: who signed, as votes bean may not have heard itself
        List<Integer> ids =
            signerIds != null ? signerIds : signerIdsOf(certBytes, c.committee().size());
        signers.signers(parentAnnounceHash, signerWeights(c.committee(), ids));
      } catch (RuntimeException ignored) {
        // observation only
      }
    }
    return network
        ? journaled(epoch, parentSlot, parentAnnounceHash, certBytes, c, verdict)
        : verdict;
  }

  /**
   * T156 — the signer seats of a certificate of either on-chain arity, for the seat-evidence book.
   * Arity 2 is the testnet-respin {@link com.zw3rk.bean.network.protocols.leios.LeiosCert}
   * bitfield; arity 5 is the CIP-0164 {@link
   * com.zw3rk.bean.network.protocols.leios.LeiosCertificate}, whose persistent voters name
   * committee seats exactly as the bitfield does (non-persistent signers are pool ids, not seats,
   * and carry no seat evidence). The old fallback unconditionally ran the arity-2-only {@code
   * LeiosCert.decode} here, so every valid arity-5 certificate threw {@code CborException} and
   * logged a spurious warning on every block. Anything else throws, and the caller records nothing.
   */
  private static List<Integer> signerIdsOf(byte[] certBytes, int committeeSize) {
    com.zw3rk.bean.cbor.CborReader r =
        new com.zw3rk.bean.cbor.CborReader(MemorySegment.ofArray(certBytes));
    long arity = r.readArrayHeader();
    if (arity == 2 || arity == -1) {
      return com.zw3rk.bean.network.protocols.leios.LeiosCert.decode(certBytes)
          .voterIds(committeeSize);
    }
    if (arity == 5) {
      List<Integer> persistent =
          com.zw3rk.bean.network.protocols.leios.LeiosCertificate.decode(certBytes)
              .persistentVoters();
      List<Integer> seats = new ArrayList<>(persistent.size());
      for (int id : persistent) {
        if (id >= 0 && id < committeeSize) {
          seats.add(id);
        }
      }
      return seats;
    }
    throw new com.zw3rk.bean.cbor.CborException(
        "unsupported leios certificate arity " + arity);
  }

  /** The signers' pool ids (hex) to their weight, a share of total active stake. */
  static java.util.Map<String, Double> signerWeights(
      com.zw3rk.bean.consensus.leios.LeiosCommittee committee, List<Integer> ids) {
    java.util.Map<String, Double> out = new java.util.HashMap<>();
    long total = committee.totalActiveStake();
    if (total <= 0) {
      return out;
    }
    for (int id : ids) {
      committee
          .member(id)
          .ifPresent(
              m ->
                  out.putIfAbsent(
                      java.util.HexFormat.of().formatHex(m.poolId()),
                      (double) m.stake() / (double) total));
    }
    return out;
  }

  /** w44 adaptive endorsements: told of the signers of every VALID network certificate. */
  private volatile SignersListener signersListener;

  /** Told of a VALID network certificate's signers: pool id hex to weight. */
  @FunctionalInterface
  public interface SignersListener {
    void signers(byte[] announcerHash, java.util.Map<String, Double> weights);
  }

  /** Attach the listener ({@code null} turns it off). Observation only. */
  public void setSignersListener(SignersListener listener) {
    this.signersListener = listener;
  }

  /** Forget orphaned evidence and committees, including the rollback epoch's parameters. */
  @Override
  public void rollbackTo(long slot) {
    synchronized (this) {
      invalidateCommittees(slot);
    }
    LeiosSeatEvidenceBook book = seatEvidence;
    if (book != null) {
      book.rollbackTo(slot);
    }
  }

  /**
   * Keep the warmer and validators from reading or publishing committees from a ledger that is
   * being rewound. Never hold this monitor while rolling back the ledger: its tracker also calls
   * the warmer while holding its own monitor.
   */
  @Override
  public void withRollbackFence(long slot, Runnable rollback) {
    synchronized (this) {
      invalidateCommittees(slot);
      activeRollbacks++;
    }
    try {
      rollback.run();
    } finally {
      synchronized (this) {
        // Also discard a build that started before the fence and finishes after it opens.
        rollbackGeneration++;
        activeRollbacks--;
      }
    }
  }

  /** Called with this monitor held. Evidence is independent and survives re-derive rollbacks. */
  private void invalidateCommittees(long slot) {
    rollbackGeneration++;
    if (slot < 0) {
      cache.clear();
    } else {
      long epoch = slotToEpoch.applyAsLong(slot);
      cache.keySet().removeIf(cachedEpoch -> cachedEpoch >= epoch);
    }
  }

  /**
   * WS93: record every VALID certificate (with its certifying slot) into {@code book}, the network
   * evidence a producer certifies against ({@code null} turns it off).
   */
  public void setSeatEvidenceBook(LeiosSeatEvidenceBook book) {
    this.seatEvidence = book;
  }

  /** SHADOW: network certificates are compared with the ones the producer would embed. */
  private volatile LeiosCertShadow certShadow;

  /** E35: told of every VALID network certificate (announcing RB hash, certifying slot). */
  private volatile CertifiedListener certifiedListener;

  /** Told of a VALID network certificate: the announcing RB and the block that carried it. */
  @FunctionalInterface
  public interface CertifiedListener {
    void certified(byte[] announcerHash, long certifyingSlot, byte[] certifyingHash);
  }

  /** Attach the listener ({@code null} turns it off). Observation only. */
  public void setCertifiedListener(CertifiedListener listener) {
    this.certifiedListener = listener;
  }

  /** Attach the cert shadow ({@code null} turns it off). Observation only. */
  public void setCertShadow(LeiosCertShadow shadow) {
    this.certShadow = shadow;
  }

  /** Attach a journal ({@code null} turns it off). Observation only: verdicts do not change. */
  public void setJournal(LeiosCertJournal journal) {
    this.journal = journal;
  }

  private EbFoldingBlockSink.CertVerdict journaled(
      long epoch,
      long parentSlot,
      byte[] parentHash,
      byte[] certBytes,
      EpochCommittee committee,
      EbFoldingBlockSink.CertVerdict verdict) {
    LeiosCertJournal j = journal;
    if (j != null) {
      j.certificate(epoch, parentSlot, parentHash, certBytes, committee, verdict);
    }
    return verdict;
  }

  /**
   * Build and cache the committee of {@code epoch} if it can be built now. Called on every check,
   * and by the node's periodic status loop so the committee of an epoch is in the cache before the
   * boundary, when a CertRB certifying an announcement from its last slots arrives.
   */
  public void warm(long epoch) {
    committeeFor(epoch);
  }

  /**
   * Build and cache the committee of {@code epoch} if it can be built now.
   *
   * <p>CON4-3: the cache read and the cache store run under this monitor, but the {@code
   * committeeForEpoch} provider runs OUTSIDE it. The provider locks {@code LedgerStateTracker} (see
   * {@code LeiosBootWiring}), while the tracker's epoch-boundary observer calls back into {@link
   * #warm} holding that same tracker monitor — invoking the provider under this monitor would
   * establish the {@code verifier → tracker} edge of an AB/BA deadlock. Breaking that edge here
   * leaves only {@code tracker → verifier}, which cannot cycle.
   */
  private Optional<EpochCommittee> committeeFor(long epoch) {
    final long generation;
    synchronized (this) {
      if (activeRollbacks != 0) {
        return Optional.empty();
      }
      EpochCommittee cached = cache.get(epoch);
      if (cached != null) {
        return Optional.of(cached);
      }
      generation = rollbackGeneration;
    }
    Optional<EpochCommittee> built = committeeForEpoch.apply(epoch);
    if (built.isEmpty()) {
      return built;
    }
    synchronized (this) {
      // Never publish or use a committee built across a rollback. A later call can retry.
      if (activeRollbacks != 0 || generation != rollbackGeneration) {
        return Optional.empty();
      }
      EpochCommittee raced = cache.get(epoch);
      if (raced != null) {
        return Optional.of(raced);
      }
      EpochCommittee c = built.get();
      cache.put(epoch, c);
      LeiosCertJournal j = journal;
      if (j != null) {
        j.committee(epoch, c);
      }
      while (cache.size() > CACHE_EPOCHS) {
        cache.remove(cache.keySet().iterator().next());
      }
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🌿 Leios cert: committee for epoch %d built from the ledger — %d seat(s),"
                  + " τ=%d/%d",
              epoch, c.committee().size(), c.tauNum(), c.tauDen()));
    }
    return built;
  }

  /**
   * The ledger-backed committee builder for {@code epoch}: only while the ledger is in that epoch,
   * seated under the parameters of {@code epoch - 1} (C3: the committee size captured with the
   * mark), with τ from {@code epoch}'s parameters.
   *
   * @param currentEpoch the ledger's current epoch
   * @param distributionFor the {@code leios_key}-joined distribution for an epoch, or empty
   * @param paramsFor the Leios parameters in force in an epoch
   * @param prototype the wire generation, which picks the seating rule
   */
  public static LongFunction<Optional<EpochCommittee>> fromLedger(
      LongSupplier currentEpoch,
      LongFunction<Optional<LeiosBlsStakeDistribution>> distributionFor,
      LongFunction<LeiosParams> paramsFor,
      LeiosPrototype prototype) {
    return epoch -> {
      if (currentEpoch.getAsLong() != epoch) {
        return Optional.empty();
      }
      Optional<LeiosBlsStakeDistribution> dist = distributionFor.apply(epoch);
      if (dist.isEmpty()) {
        return Optional.empty();
      }
      // Same split as the vote committee (C3). Size from the mark, τ from this epoch.
      LeiosParams seating = LeiosProducerService.seatingParamsFor(paramsFor, epoch);
      LeiosParams threshold = paramsFor.apply(epoch);
      return LeiosProducerService.buildCommitteeState(
              epoch, dist.get(), Map.of(), List.of(), seating, prototype)
          .map(
              s ->
                  new EpochCommittee(
                      s.committee(), s.committeeKeys(), threshold.tauNum(), threshold.tauDen()));
    };
  }

  /**
   * C2: the pool-parameter lookup a committee for {@code committeeEpoch} joins against, while the
   * ledger is in that epoch. Parameters come from the {@code set} snapshot, frozen with the stake,
   * so a key registered or rotated after the freeze is not seen early; a key whose registration
   * stamp is {@code maxKeyAgeEpochs} or more behind is dropped (the seat stays, keyless). A
   * snapshot without frozen parameters (older than L-PPFREEZE) falls back to the live registration;
   * an unknown stamp (no registration folded since boot) counts as not expired.
   */
  public static Function<String, Optional<PoolParameters>> frozenKeyLookup(
      LedgerState ledger, long committeeEpoch, long maxKeyAgeEpochs) {
    return poolIdHex -> {
      LedgerState.FrozenPoolParams frozen = ledger.setSnapshotPoolParametersOf(poolIdHex);
      Optional<PoolParameters> params =
          frozen.frozen() ? frozen.params() : ledger.currentPoolParametersOf(poolIdHex);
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
}
