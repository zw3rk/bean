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

import com.zw3rk.bean.consensus.leios.EbCertifier;
import com.zw3rk.bean.consensus.leios.FaEbCertifier;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosRegistry;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import java.util.List;
import java.util.Optional;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Aggregates the committee votes a producer receives for one Endorser Block into a quorum {@link
 * LeiosCertificate} (CIP-0164 §5; ADR-0020, T2.5) — the producer-side counterpart of vote diffusion.
 * It is a thin orchestration over the consensus certifiers: the persistent-only {@link EbCertifier}
 * (a {@link LeiosCommittee} + indexed keys) or the mixed Fait-Accompli {@link FaEbCertifier} (a
 * {@link LeiosRegistry}, which also admits non-persistent sortition voters). On each received vote it
 * {@link #offer}s it to the certifier (which checks target, membership, signature, and de-dups
 * equivocation); once a quorum of stake has signed, {@link #certificate()} finalizes the aggregate
 * certificate the next RB embeds.
 *
 * <p><b>Mutable, confined.</b> Wraps a single mutable certifier; not thread-safe. Use one aggregator
 * per in-flight EB on a single virtual thread (e.g. the follow/forge loop).
 */
public final class LeiosCertificateAggregator {

  private final Function<LeiosVote, Boolean> offer;
  private final Supplier<Boolean> hasQuorum;
  private final Supplier<Optional<LeiosCertificate>> certificate;
  private final Supplier<Integer> collectedCount;

  private LeiosCertificateAggregator(
      Function<LeiosVote, Boolean> offer,
      Supplier<Boolean> hasQuorum,
      Supplier<Optional<LeiosCertificate>> certificate,
      Supplier<Integer> collectedCount) {
    this.offer = offer;
    this.hasQuorum = hasQuorum;
    this.certificate = certificate;
    this.collectedCount = collectedCount;
  }

  /**
   * An aggregator over a persistent-only {@link LeiosCommittee} (the simple path). Keys are indexed
   * by {@code persistent_voter_id}; only persistent votes are admitted.
   */
  public static LeiosCertificateAggregator forCommittee(
      LeiosCommittee committee,
      List<byte[]> committeePublicKeys,
      byte[] electionId,
      byte[] ebHash,
      long tauNum,
      long tauDen) {
    EbCertifier certifier =
        new EbCertifier(committee, committeePublicKeys, electionId, ebHash, tauNum, tauDen);
    return new LeiosCertificateAggregator(
        certifier::addVote,
        certifier::hasQuorum,
        certifier::certificate,
        certifier::collectedCount);
  }

  /**
   * An aggregator over a mixed Fait-Accompli {@link LeiosRegistry} (the full CIP-0164 §5 path) —
   * admits both persistent and non-persistent (sortition) voters.
   */
  public static LeiosCertificateAggregator forRegistry(
      LeiosRegistry registry, byte[] electionId, byte[] ebHash, long tauNum, long tauDen) {
    FaEbCertifier certifier = new FaEbCertifier(registry, electionId, ebHash, tauNum, tauDen);
    return new LeiosCertificateAggregator(
        certifier::addVote,
        certifier::hasQuorum,
        certifier::certificate,
        certifier::collectedCount);
  }

  /**
   * Offer a received vote. Returns {@code true} if it was accepted (right target, a committee member,
   * valid signature(s), first from that voter), {@code false} otherwise.
   */
  public boolean offer(LeiosVote vote) {
    return offer.apply(vote);
  }

  /** Whether the accepted votes' cumulative stake meets the quorum threshold. */
  public boolean hasQuorum() {
    return hasQuorum.get();
  }

  /** Number of accepted votes collected so far. */
  public int collectedCount() {
    return collectedCount.get();
  }

  /** The quorum certificate, present once enough stake has signed; empty otherwise. */
  public Optional<LeiosCertificate> certificate() {
    return certificate.get();
  }
}
