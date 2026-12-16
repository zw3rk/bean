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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.RateLimitedLog;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Composite verifier for on-chain Leios certificates carried by Dijkstra Ranking Blocks.
 *
 * <p>Dispatches based on the certificate CBOR array arity:
 *
 * <ul>
 *   <li><b>Arity 2</b>: The testnet-respin (prototype-2026w27) {@link LeiosCert} {@code [signers,
 *       aggregated_signature]}, verified via {@link LeiosVoteTally#verify}.
 *   <li><b>Arity 5</b>: The CIP-0164 §5 {@link LeiosCertificate} {@code [election_id, eb_hash,
 *       persistent_voters, nonpersistent_voters, aggregated_vote_sig]}, verified via {@link
 *       EbCertVerifier#verify} (or {@link EbCertVerifier#verifyFa}).
 * </ul>
 *
 * <p>Both forms verify signatures over the announcing parent RB hash and verify that cumulative
 * signer stake reaches the threshold {@code τ = tauNum / tauDen}.
 */
public final class LeiosCertVerifier {

  private static final System.Logger LOG = System.getLogger(LeiosCertVerifier.class.getName());

  /** System property: accept an indefinite-framed 2-element certificate (ZD116; default off). */
  public static final String ACCEPT_INDEFINITE_PROPERTY = "cardano.bean.leios.cert.indefinite";

  private static final RateLimitedLog INDEFINITE_LOG = new RateLimitedLog(10_000_000_000L);

  private static final AtomicLong INDEFINITE_REFUSED = new AtomicLong();

  /**
   * Count-first gate (ZD116): how many indefinite-framed certificates were refused because {@link
   * #ACCEPT_INDEFINITE_PROPERTY} is off. {@link LeiosCert#decode} accepts that framing, so a
   * non-zero count on real data is the evidence for flipping the switch.
   */
  public static long indefiniteRefusedCount() {
    return INDEFINITE_REFUSED.get();
  }

  private final LeiosCommittee committee;
  private final List<byte[]> committeeKeys;
  private final long tauNum;
  private final long tauDen;

  public LeiosCertVerifier(
      LeiosCommittee committee, List<byte[]> committeeKeys, long tauNum, long tauDen) {
    this.committee = Objects.requireNonNull(committee, "committee");
    this.committeeKeys = Objects.requireNonNull(committeeKeys, "committeeKeys");
    this.tauNum = tauNum;
    this.tauDen = tauDen;
  }

  public boolean verify(byte[] certBytes, byte[] parentAnnounceHash) {
    return verify(certBytes, parentAnnounceHash, committee, committeeKeys, tauNum, tauDen);
  }

  /**
   * CON-18: verify with a caller-supplied expected election id. The arity-5 certificate binds its
   * own {@code election_id} into the aggregate BLS signature, but that self-statement cannot prove
   * which election the network is running — so the composite verifier must NOT substitute the
   * certificate's own id as the expectation (that made {@code EbCertVerifier}'s check 1 a
   * tautology). A caller that independently knows the election (the producer side, which chose it)
   * passes it here; a caller that does not (the follow path, which observes votes but keeps no
   * election schedule) passes {@code null} and gets internal-consistency mode, where the
   * independently-checked {@code parentAnnounceHash} binding and the quorum aggregate carry the
   * authentication. The distinction is explicit at the call site instead of hidden inside this
   * method.
   */
  public boolean verify(byte[] certBytes, byte[] parentAnnounceHash, byte[] expectedElectionId) {
    return verify(
        certBytes,
        parentAnnounceHash,
        committee,
        committeeKeys,
        tauNum,
        tauDen,
        expectedElectionId);
  }

  public static boolean verify(
      byte[] certBytes,
      byte[] parentAnnounceHash,
      LeiosCommittee committee,
      List<byte[]> committeeKeys,
      long tauNum,
      long tauDen) {
    return verify(
        certBytes,
        parentAnnounceHash,
        committee,
        committeeKeys,
        tauNum,
        tauDen,
        /* expectedElectionId= */ null);
  }

  public static boolean verify(
      byte[] certBytes,
      byte[] parentAnnounceHash,
      LeiosCommittee committee,
      List<byte[]> committeeKeys,
      long tauNum,
      long tauDen,
      byte[] expectedElectionId) {
    if (certBytes == null
        || parentAnnounceHash == null
        || committee == null
        || committeeKeys == null) {
      return false;
    }
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(certBytes));
      if (r.peekMajorType() != 4) { // Array major type
        return false;
      }
      long arity = r.readArrayHeader();
      if (arity == -1) {
        // Indefinite-framed [signers, aggregate, break]: LeiosCert.decode accepts it, the
        // dispatcher historically did not. Count-first: refuse and count unless the switch is on.
        if (!Boolean.getBoolean(ACCEPT_INDEFINITE_PROPERTY)) {
          long n = INDEFINITE_REFUSED.incrementAndGet();
          INDEFINITE_LOG.warn(
              LOG,
              suppressed ->
                  "leios-cert: indefinite-framed certificate refused (count=" + n + ", +"
                      + suppressed + " suppressed); set -D" + ACCEPT_INDEFINITE_PROPERTY
                      + "=true to accept");
          return false;
        }
        arity = 2; // LeiosCert.decode enforces exactly two elements and the closing break
      }
      if (arity == 2) {
        LeiosCert cert = LeiosCert.decode(certBytes);
        return LeiosVoteTally.verify(
            committee, committeeKeys, parentAnnounceHash, cert, tauNum, tauDen);
      } else if (arity == 5) {
        // The 5-element CIP-0164 certificate has no leios-main encoding (upstream dijkstra.cddl
        // leios_certificate is the 2-element form only). Under W49 it is refused outright; the
        // pre-freeze wire keeps decoding it.
        if (com.zw3rk.bean.ledger.conway.LeiosPrototype.active()
            .atLeast(com.zw3rk.bean.ledger.conway.LeiosPrototype.W49)) {
          return false;
        }
        LeiosCertificate cert = LeiosCertificate.decode(certBytes);
        byte[] expected = expectedElectionId != null ? expectedElectionId : cert.electionId();
        return EbCertVerifier.verify(
                committee, committeeKeys, cert, parentAnnounceHash, expected, tauNum, tauDen)
            .valid();
      }
      return false;
    } catch (RuntimeException malformed) {
      return false;
    }
  }

  public static boolean verifyFa(
      byte[] certBytes,
      byte[] parentAnnounceHash,
      LeiosRegistry registry,
      long tauNum,
      long tauDen) {
    return verifyFa(
        certBytes, parentAnnounceHash, registry, tauNum, tauDen, /* expectedElectionId= */ null);
  }

  /**
   * As {@link #verify(byte[], byte[], byte[])} for the mixed Fait-Accompli committee: the arity-5
   * check binds against the caller-supplied expected election id, never silently against the
   * certificate's own (CON-18).
   */
  public static boolean verifyFa(
      byte[] certBytes,
      byte[] parentAnnounceHash,
      LeiosRegistry registry,
      long tauNum,
      long tauDen,
      byte[] expectedElectionId) {
    if (certBytes == null || parentAnnounceHash == null || registry == null) {
      return false;
    }
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(certBytes));
      if (r.peekMajorType() != 4) {
        return false;
      }
      long arity = r.readArrayHeader();
      if (arity == 5) {
        LeiosCertificate cert = LeiosCertificate.decode(certBytes);
        byte[] expected = expectedElectionId != null ? expectedElectionId : cert.electionId();
        return EbCertVerifier.verifyFa(registry, cert, parentAnnounceHash, expected, tauNum, tauDen)
            .valid();
      }
      return false;
    } catch (RuntimeException malformed) {
      return false;
    }
  }
}
