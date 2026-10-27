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

import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosSeatEvidence;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * T156 — a VALID arity-5 (CIP-0164) certificate records seat evidence without a spurious warning.
 * The old record fallback ran the arity-2-only {@code LeiosCert.decode} over every 5-element
 * certificate, throwing {@code CborException} and logging {@code "🌿 Leios seat evidence not
 * recorded"} on every block.
 */
final class Regression_t156_arity5_seat_evidence {

  private static byte[] pid(int n) {
    byte[] b = new byte[28];
    b[0] = (byte) 0xE0;
    b[27] = (byte) n;
    return b;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static final List<PoolStake> POOLS =
      List.of(new PoolStake(pid(1), 100), new PoolStake(pid(2), 200), new PoolStake(pid(3), 300));

  private static final LeiosParams PARAMS =
      new LeiosParams(
          1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4, 0, LeiosParams.MIN_CERTIFICATION_GAP);

  private static LeiosLedgerCertVerifier.EpochCommittee committee() {
    return LeiosLedgerCertVerifier.fromLedger(
            () -> 0,
            e -> Optional.of(LeiosTestStake.keyed(POOLS)),
            e -> PARAMS,
            LeiosPrototype.NONE)
        .apply(0)
        .orElseThrow();
  }

  /** An arity-5 certificate over {@code parent}, signed by every committee seat (full quorum). */
  private static byte[] cert5By(LeiosLedgerCertVerifier.EpochCommittee c, byte[] parent) {
    byte[] eid = new byte[] {0, 0, 0, 0, 0, 0, 0, 42};
    List<Integer> seats = new ArrayList<>();
    List<byte[]> sigmaMs = new ArrayList<>();
    for (int seat = 0; seat < c.committee().size(); seat++) {
      seats.add(seat);
      byte[] poolId = c.committee().member(seat).orElseThrow().poolId();
      BigInteger sk = LeiosTestStake.secretFor(poolId);
      sigmaMs.add(BlsVote.signVoteMessage(sk, eid, parent));
    }
    return new LeiosCertificate(eid, parent, seats, List.of(), BlsVote.aggregateSignatures(sigmaMs))
        .encode();
  }

  @Test
  void aValidArity5CertificateRecordsEvidence() {
    LeiosSeatEvidenceBook book = new LeiosSeatEvidenceBook();
    LeiosLedgerCertVerifier.EpochCommittee c = committee();
    LeiosLedgerCertVerifier v =
        new LeiosLedgerCertVerifier(
            slot -> slot / 1000, e -> e == 1 ? Optional.of(c) : Optional.empty());
    v.setSeatEvidenceBook(book);

    byte[] parent = filled(32, 0x41);
    assertEquals(
        EbFoldingBlockSink.CertVerdict.VALID,
        v.verify(cert5By(c, parent), parent, 1010, 1024),
        "the arity-5 certificate verifies");
    assertEquals(1, book.size(), "its seats are recorded — no CborException swallowed the record");
    LeiosSeatEvidence e = book.evidenceFor(1, c.keys(), 1024);
    assertEquals(1, e.certificateCount());
    assertEquals(Set.of(0, 1, 2), e.provable(Set.of(0, 1, 2)), "every signing seat is provable");
  }
}
