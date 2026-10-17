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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.node.EbFoldingBlockSink.CertVerdict;
import java.math.BigInteger;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS72: the default-off certificate journal records every committee the ledger verifier builds and
 * every certificate it checks, one JSON line each, without changing any verdict.
 */
final class LeiosCertJournalTest {

  private static byte[] pid(int n) {
    byte[] b = new byte[28];
    b[0] = (byte) 0xF0;
    b[27] = (byte) n;
    return b;
  }

  private static final List<PoolStake> POOLS =
      List.of(new PoolStake(pid(1), 100), new PoolStake(pid(2), 200), new PoolStake(pid(3), 300));

  private static final LeiosParams PARAMS =
      new LeiosParams(
          1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4, 0, LeiosParams.MIN_CERTIFICATION_GAP);

  private static LeiosLedgerCertVerifier.EpochCommittee committee() {
    return LeiosLedgerCertVerifier.fromLedger(
            () -> 0, e -> Optional.of(LeiosTestStake.keyed(POOLS)), e -> PARAMS, LeiosPrototype.NONE)
        .apply(0)
        .orElseThrow();
  }

  private static byte[] certBy(
      LeiosLedgerCertVerifier.EpochCommittee c, List<Integer> seats, byte[] parent) {
    byte[] preimage = LeiosVoteTally.preimage(parent);
    List<byte[]> sigs = new ArrayList<>();
    for (int seat : seats) {
      BigInteger sk = LeiosTestStake.secretFor(c.committee().member(seat).orElseThrow().poolId());
      sigs.add(BlsVote.signDemoVote(sk, preimage));
    }
    return new LeiosCert(
            LeiosCert.bitfield(c.committee().size(), seats), BlsVote.aggregateSignatures(sigs))
        .encode();
  }

  /** Epoch 1 has a committee; every other epoch has none. 100-slot epochs. */
  private static LeiosLedgerCertVerifier verifier() {
    LeiosLedgerCertVerifier.EpochCommittee e1 = committee();
    return new LeiosLedgerCertVerifier(
        slot -> slot / 100, epoch -> epoch == 1 ? Optional.of(e1) : Optional.empty());
  }

  /** (+) With a journal, the committee and each check are recorded, and verdicts are unchanged. */
  @Test
  void journalRecordsTheCommitteeAndEveryCheck(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("certs.jsonl");
    LeiosLedgerCertVerifier v = verifier();
    v.setJournal(new LeiosCertJournal(file));
    byte[] parent = new byte[32];
    Arrays.fill(parent, (byte) 0x42);
    byte[] good = certBy(committee(), List.of(0, 1), parent);
    byte[] bad =
        certBy(
            committee(), List.of(1, 2), parent); // 300 of 600 < 3/4 (seats run by descending stake)

    assertEquals(CertVerdict.VALID, v.verify(good, parent, 150));
    assertEquals(CertVerdict.INVALID, v.verify(bad, parent, 150));
    assertEquals(CertVerdict.UNVERIFIABLE, v.verify(good, parent, 250));

    List<String> lines = Files.readAllLines(file);
    assertEquals(4, lines.size(), String.join("\n", lines));
    assertTrue(lines.get(0).startsWith("{\"kind\":\"committee\",\"epoch\":1,"), lines.get(0));
    assertTrue(lines.get(0).contains("\"stake\":300"), lines.get(0));
    assertTrue(lines.get(1).contains("\"verdict\":\"VALID\""), lines.get(1));
    assertTrue(lines.get(1).contains("\"signers\":[0,1]"), lines.get(1));
    assertTrue(lines.get(1).contains("\"signedStake\":500"), lines.get(1));
    assertTrue(lines.get(2).contains("\"verdict\":\"INVALID\""), lines.get(2));
    assertTrue(lines.get(3).contains("\"epoch\":2,"), lines.get(3));
    assertTrue(lines.get(3).contains("\"verdict\":\"UNVERIFIABLE\""), lines.get(3));
    assertFalse(lines.get(3).contains("committeeSize"), lines.get(3));
  }

  /**
   * (+) The candidate set (pools registered at the freeze but absent from the distribution), the
   * certifying block and a malformed block are each one line, in the order written.
   */
  @Test
  void journalRecordsCandidatesCertBlocksAndMalformedBlocks(@TempDir Path dir) throws Exception {
    Path file = dir.resolve("certs.jsonl");
    LeiosCertJournal j = new LeiosCertJournal(file);
    j.candidates(
        7,
        3,
        2,
        List.of(new LeiosCertJournal.Candidate(pid(9), 0, new byte[] {1, 2})),
        List.of(new LeiosCertJournal.Candidate(pid(8), 0, null)));
    j.certBlock(new byte[] {(byte) 0xAB}, 42, new byte[] {(byte) 0xCD});
    j.malformed(new byte[] {(byte) 0xEF}, 43, "carries both");

    List<String> lines = Files.readAllLines(file);
    assertEquals(3, lines.size(), String.join("\n", lines));
    assertTrue(
        lines.get(0).startsWith("{\"kind\":\"candidates\",\"epoch\":7,\"frozenPoolSet\":3,"),
        lines.get(0));
    assertTrue(lines.get(0).contains("\"key\":\"0102\""), lines.get(0));
    assertTrue(lines.get(0).contains("\"unregisteredWithStake\":[{"), lines.get(0));
    assertTrue(lines.get(0).contains("\"key\":null"), lines.get(0));
    assertEquals(
        "{\"kind\":\"certrb\",\"block\":\"ab\",\"slot\":42,\"parent\":\"cd\"}", lines.get(1));
    assertEquals(
        "{\"kind\":\"malformed\",\"block\":\"ef\",\"slot\":43,\"what\":\"carries both\"}",
        lines.get(2));
  }

  /** (+) One journal per file: every component writes through the same instance. */
  @Test
  void theJournalOfAPathIsShared(@TempDir Path dir) {
    Path file = dir.resolve("shared.jsonl");
    assertTrue(LeiosCertJournal.forPath(file) == LeiosCertJournal.forPath(file));
  }

  /** (−) Without a journal nothing is written and the verdicts are the same. */
  @Test
  void noJournalByDefault(@TempDir Path dir) throws Exception {
    LeiosLedgerCertVerifier v = verifier();
    byte[] parent = new byte[32];
    assertEquals(
        CertVerdict.VALID, v.verify(certBy(committee(), List.of(0, 1), parent), parent, 150));
    try (var files = Files.list(dir)) {
      assertEquals(0, files.count());
    }
    assertEquals(null, LeiosCertJournal.fromProperty(), "the property is unset in tests");
  }
}
