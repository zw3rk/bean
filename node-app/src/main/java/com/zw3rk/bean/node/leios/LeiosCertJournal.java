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

import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.node.EbFoldingBlockSink.CertVerdict;
import java.io.IOException;
import java.io.Writer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.HexFormat;
import java.util.List;

/**
 * Diagnostic journal of Leios certificate verification (WS72, L-VOTEID / L-CERT-C4). Default OFF.
 *
 * <p>With {@code -Dcardano.bean.leios.cert.journal=<file>}, {@link LeiosLedgerCertVerifier} appends
 * one JSON line per committee it builds (every seat: pool id, stake, vote key) and one per
 * certificate it checks (epoch, parent, verdict, signer seats, signed stake, the certificate
 * bytes). The aggregate counters on the status line cannot be split per epoch, and a failure cannot
 * be diagnosed without the committee it was checked against; this record can do both offline.
 *
 * <p>Observation only: it never changes a verdict, and a write failure is logged once and then
 * ignored, so the journal can never cost a block. Public chain values only — no keys of this node.
 */
public final class LeiosCertJournal {

  /** The system property naming the journal file. Unset or blank: no journal. */
  public static final String PROPERTY = "cardano.bean.leios.cert.journal";

  private static final System.Logger LOG = System.getLogger(LeiosCertJournal.class.getName());
  private static final HexFormat HEX = HexFormat.of();

  private final Path file;
  private Writer out;
  private boolean failed;

  public LeiosCertJournal(Path file) {
    this.file = file;
  }

  private static final java.util.concurrent.ConcurrentHashMap<Path, LeiosCertJournal> SHARED =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** The journal named by {@link #PROPERTY}, or {@code null} when it is off. */
  public static LeiosCertJournal fromProperty() {
    String value = System.getProperty(PROPERTY);
    return value == null || value.isBlank() ? null : forPath(Path.of(value.trim()));
  }

  /** The one journal writing {@code file}, so components never interleave inside a line. */
  public static LeiosCertJournal forPath(Path file) {
    return SHARED.computeIfAbsent(file.toAbsolutePath().normalize(), LeiosCertJournal::new);
  }

  /** A pool as the candidate record lists it: id, stake, and its honoured vote key if any. */
  public record Candidate(byte[] poolId, long stake, byte[] key) {}

  /**
   * The pools the committee for {@code epoch} was NOT built from: {@code unseated} are registered
   * in the snapshot's frozen pool set but absent from the stake distribution (no delegated stake);
   * {@code unregisteredWithStake} have delegated stake but are not in the frozen pool set. {@code
   * frozenPoolSet} is the size of that set, or -1 when the snapshot carries none.
   */
  public void candidates(
      long epoch,
      int frozenPoolSet,
      int distributionPools,
      List<Candidate> unseated,
      List<Candidate> unregisteredWithStake) {
    StringBuilder b = new StringBuilder(256 + unseated.size() * 300);
    b.append("{\"kind\":\"candidates\",\"epoch\":").append(epoch);
    b.append(",\"frozenPoolSet\":").append(frozenPoolSet);
    b.append(",\"distributionPools\":").append(distributionPools);
    b.append(",\"unseated\":");
    appendCandidates(b, unseated);
    b.append(",\"unregisteredWithStake\":");
    appendCandidates(b, unregisteredWithStake);
    b.append('}');
    write(b);
  }

  private static void appendCandidates(StringBuilder b, List<Candidate> cs) {
    b.append('[');
    for (int i = 0; i < cs.size(); i++) {
      Candidate c = cs.get(i);
      b.append(i == 0 ? "" : ",");
      b.append("{\"pool\":\"").append(HEX.formatHex(c.poolId())).append('"');
      b.append(",\"stake\":").append(c.stake());
      b.append(",\"key\":").append(c.key() == null ? "null" : '"' + HEX.formatHex(c.key()) + '"');
      b.append('}');
    }
    b.append(']');
  }

  /** A block whose header certifies: written just before its certificate's check. */
  public void certBlock(byte[] blockHash, long slot, byte[] parentHash) {
    write(
        "{\"kind\":\"certrb\",\"block\":\""
            + HEX.formatHex(blockHash)
            + "\",\"slot\":"
            + slot
            + ",\"parent\":\""
            + (parentHash == null ? "" : HEX.formatHex(parentHash))
            + "\"}");
  }

  /** A block whose header and body disagree about Leios (observed, never acted on by default). */
  public void malformed(byte[] blockHash, long slot, String what) {
    write(
        "{\"kind\":\"malformed\",\"block\":\""
            + HEX.formatHex(blockHash)
            + "\",\"slot\":"
            + slot
            + ",\"what\":\""
            + what.replace("\\", "\\\\").replace("\"", "\\\"")
            + "\"}");
  }

  /** One committee as {@link LeiosLedgerCertVerifier} built it for {@code epoch}. */
  public void committee(long epoch, LeiosLedgerCertVerifier.EpochCommittee c) {
    StringBuilder b = new StringBuilder(256 + c.committee().size() * 300);
    b.append("{\"kind\":\"committee\",\"epoch\":").append(epoch);
    b.append(",\"tauNum\":").append(c.tauNum()).append(",\"tauDen\":").append(c.tauDen());
    b.append(",\"totalActiveStake\":").append(c.committee().totalActiveStake());
    b.append(",\"committeeStake\":").append(c.committee().committeeStake());
    b.append(",\"seats\":[");
    List<LeiosCommittee.Member> members = c.committee().members();
    for (int i = 0; i < members.size(); i++) {
      LeiosCommittee.Member m = members.get(i);
      byte[] key = m.voterId() < c.keys().size() ? c.keys().get(m.voterId()) : null;
      b.append(i == 0 ? "" : ",");
      b.append("{\"seat\":").append(m.voterId());
      b.append(",\"pool\":\"").append(HEX.formatHex(m.poolId())).append('"');
      b.append(",\"stake\":").append(m.stake());
      b.append(",\"key\":").append(key == null ? "null" : '"' + HEX.formatHex(key) + '"');
      b.append('}');
    }
    b.append("]}");
    write(b);
  }

  /**
   * One certificate check. {@code committee} is {@code null} when none could be built (the verdict
   * is then UNVERIFIABLE). For the respin certificate shape the signer seats and their stake are
   * decoded here only to describe the verdict; the verdict itself is the verifier's.
   */
  public void certificate(
      long epoch,
      long parentSlot,
      byte[] parentHash,
      byte[] certBytes,
      LeiosLedgerCertVerifier.EpochCommittee committee,
      CertVerdict verdict) {
    StringBuilder b = new StringBuilder(512);
    b.append("{\"kind\":\"cert\",\"epoch\":").append(epoch);
    b.append(",\"parentSlot\":").append(parentSlot);
    b.append(",\"parent\":\"").append(parentHash == null ? "" : HEX.formatHex(parentHash));
    b.append("\",\"verdict\":\"").append(verdict).append('"');
    if (committee != null) {
      int size = committee.committee().size();
      b.append(",\"committeeSize\":").append(size);
      try {
        LeiosCert cert = LeiosCert.decode(certBytes);
        boolean sized = cert.bitfieldSizedFor(size);
        b.append(",\"bitfieldSized\":").append(sized);
        if (sized) {
          List<Integer> signers = cert.voterIds(size);
          b.append(",\"signers\":").append(signers.toString().replace(" ", ""));
          if (committee.committee().allMembers(signers)) {
            b.append(",\"signedStake\":").append(committee.committee().signedStake(signers));
          }
        }
      } catch (RuntimeException notRespinShape) {
        b.append(",\"decode\":\"").append(notRespinShape.getClass().getSimpleName()).append('"');
      }
    }
    b.append(",\"cert\":\"").append(certBytes == null ? "" : HEX.formatHex(certBytes));
    b.append("\"}");
    write(b);
  }

  private synchronized void write(CharSequence line) {
    if (failed) {
      return;
    }
    try {
      if (out == null) {
        out =
            Files.newBufferedWriter(
                file,
                StandardCharsets.UTF_8,
                StandardOpenOption.CREATE,
                StandardOpenOption.APPEND,
                StandardOpenOption.WRITE);
      }
      out.append(line).append('\n');
      out.flush();
    } catch (IOException e) {
      failed = true;
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 Leios cert journal " + file + " failed; journal off from here: " + e);
    }
  }
}
