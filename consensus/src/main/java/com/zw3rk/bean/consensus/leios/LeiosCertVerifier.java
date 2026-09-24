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
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Objects;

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

  public static boolean verify(
      byte[] certBytes,
      byte[] parentAnnounceHash,
      LeiosCommittee committee,
      List<byte[]> committeeKeys,
      long tauNum,
      long tauDen) {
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
      if (arity == 2) {
        LeiosCert cert = LeiosCert.decode(certBytes);
        return LeiosVoteTally.verify(
            committee, committeeKeys, parentAnnounceHash, cert, tauNum, tauDen);
      } else if (arity == 5) {
        LeiosCertificate cert = LeiosCertificate.decode(certBytes);
        return EbCertVerifier.verify(
                committee,
                committeeKeys,
                cert,
                parentAnnounceHash,
                cert.electionId(),
                tauNum,
                tauDen)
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
        return EbCertVerifier.verifyFa(
                registry, cert, parentAnnounceHash, cert.electionId(), tauNum, tauDen)
            .valid();
      }
      return false;
    } catch (RuntimeException malformed) {
      return false;
    }
  }
}
