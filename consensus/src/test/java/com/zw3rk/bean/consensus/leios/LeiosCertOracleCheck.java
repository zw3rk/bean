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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Offline oracle check, NOT part of the normal suite: skipped unless {@code LEIOS_ORACLE_DIR} (or
 * the system property {@code leios.oracle.dir}) names a directory. It verifies the certificates in
 * bean's {@code cert-shadow-leios.csv} against a committee that did NOT come from bean's ledger
 * fold: the Haskell reference node's {@code GetLeiosCommittee} answer.
 *
 * <p>Directory layout (made by {@code tools/leios-oracle/oracle_extract.py}, see its docstring):
 * {@code cert-shadow-leios.csv}, {@code seats-<epoch>.tsv} with lines {@code seat TAB num TAB den
 * TAB keyHex} (one file per CSV epoch). Weights are rationals; they are scaled to integer stakes
 * over the largest denominator, which every other denominator must divide. τ is 3/4 on stake, as
 * in {@link LeiosVoteTally#verify}. For each row it also runs a negative control: the same
 * certificate against the committee with one signer's key swapped for another seat's key must fail.
 *
 * <p>Run: {@code LEIOS_ORACLE_DIR=/path gradle :consensus:test --tests '*LeiosCertOracleCheck'
 * -i}. The report is printed to stdout.
 */
final class LeiosCertOracleCheck {

  private static final HexFormat HEX = HexFormat.of();

  private record Committee(LeiosCommittee committee, List<byte[]> keys) {}

  @Test
  void certificatesVerifyAgainstTheIndependentCommittee() throws IOException {
    String dir = System.getenv("LEIOS_ORACLE_DIR");
    if (dir == null) {
      dir = System.getProperty("leios.oracle.dir");
    }
    assumeTrue(dir != null, "LEIOS_ORACLE_DIR not set: offline oracle check skipped");
    Path root = Path.of(dir);
    Map<Long, Committee> byEpoch = new HashMap<>();
    int rows = 0;
    int verified = 0;
    int controlsRejected = 0;
    int controls = 0;
    List<String> lines = Files.readAllLines(root.resolve("cert-shadow-leios.csv"));
    for (String line : lines.subList(1, lines.size())) {
      String[] c = line.split(",", -1);
      if (c.length < 8 || c[7].isEmpty()) {
        System.out.println("ORACLE skip (no cert): " + c[0] + " result=" + c[4]);
        continue;
      }
      long epoch = Long.parseLong(c[3]);
      Committee com = byEpoch.get(epoch);
      if (com == null && !byEpoch.containsKey(epoch)) {
        Path f = root.resolve("seats-" + epoch + ".tsv");
        com = Files.exists(f) ? load(f) : null;
        byEpoch.put(epoch, com);
      }
      if (com == null) {
        System.out.println("ORACLE skip (no committee file for epoch " + epoch + "): " + c[0]);
        continue;
      }
      rows++;
      byte[] rbHash = HEX.parseHex(c[2]);
      byte[] cert = HEX.parseHex(c[7]);
      boolean ok = LeiosCertVerifier.verify(cert, rbHash, com.committee, com.keys, 3, 4);
      List<Integer> signers = LeiosCert.decode(cert).voterIds(com.committee.size());
      String csvSigners = c[5].trim();
      boolean sameSigners = csvSigners.equals(join(signers));
      long signed = com.committee.signedStake(signers);
      // Negative control: swap the first signer's key for a non-signer's key.
      List<byte[]> bad = new ArrayList<>(com.keys);
      int victim = signers.get(0);
      int other = (victim + 1) % bad.size();
      for (int tries = 0;
          signers.contains(other) || java.util.Arrays.equals(bad.get(other), bad.get(victim));
          tries++) {
        assertTrue(tries < bad.size(), "no non-signer seat with a distinct key for the control");
        other = (other + 1) % bad.size();
      }
      bad.set(victim, bad.get(other));
      boolean control = LeiosCertVerifier.verify(cert, rbHash, com.committee, bad, 3, 4);
      controls++;
      if (!control) {
        controlsRejected++;
      }
      if (ok) {
        verified++;
      }
      List<Integer> locals = new ArrayList<>();
      for (String s : c[6].trim().split(" ")) {
        if (!s.isEmpty()) {
          locals.add(Integer.parseInt(s));
        }
      }
      System.out.printf(
          "ORACLE %s epoch=%d slot=%s csv=%s oracle-verify=%s signers=%d signedStake/total=%.4f"
              + " csvSignersEqualCertBits=%s localSeatsAllSigners=%s negControlRejected=%s%n",
          c[0],
          epoch,
          c[1],
          c[4],
          ok,
          signers.size(),
          (double) signed / com.committee.totalActiveStake(),
          sameSigners,
          signers.containsAll(locals),
          !control);
    }
    System.out.printf(
        "ORACLE SUMMARY rows=%d verified=%d negControls=%d/%d rejected%n",
        rows, verified, controlsRejected, controls);
    assertEquals(rows, verified, "every shadow certificate verifies against the Haskell committee");
    assertEquals(controls, controlsRejected, "every negative control is rejected");
  }

  private static String join(List<Integer> ids) {
    StringBuilder sb = new StringBuilder();
    for (int id : ids) {
      sb.append(sb.length() == 0 ? "" : " ").append(id);
    }
    return sb.toString();
  }

  /** Load {@code seat num den key} lines; stakes are scaled to the largest denominator. */
  private static Committee load(Path f) throws IOException {
    List<String[]> rows = new ArrayList<>();
    long scale = 1;
    for (String l : Files.readAllLines(f)) {
      if (l.isBlank()) {
        continue;
      }
      String[] p = l.split("\t");
      rows.add(p);
      scale = Math.max(scale, Long.parseLong(p[2]));
    }
    List<LeiosCommittee.Member> members = new ArrayList<>();
    List<byte[]> keys = new ArrayList<>();
    long total = 0;
    for (int i = 0; i < rows.size(); i++) {
      String[] p = rows.get(i);
      if (Integer.parseInt(p[0]) != i || "-".equals(p[3])) {
        throw new IllegalStateException("seat file " + f + " row " + i + " out of order or keyless");
      }
      long den = Long.parseLong(p[2]);
      if (scale % den != 0) {
        throw new IllegalStateException("denominator " + den + " does not divide " + scale);
      }
      long stake = Math.multiplyExact(Long.parseLong(p[1]), scale / den);
      total = Math.addExact(total, stake);
      byte[] key = HEX.parseHex(p[3]);
      keys.add(key);
      // Pool ids are not on the Haskell wire; the seat index stands in (the tally never reads them).
      byte[] pid = new byte[28];
      pid[0] = (byte) (i >>> 8);
      pid[1] = (byte) i;
      members.add(new LeiosCommittee.Member(pid, stake, i));
    }
    // The quorum denominator is the whole distribution; the Haskell weights sum to 1 over it.
    return new Committee(LeiosCommittee.ofSeats(members, total, total), keys);
  }
}
