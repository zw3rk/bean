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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@code --enforce-from-genesis}: the from-genesis (snapshot-less) phase-1 block validator arms
 * MONITOR by default and ENFORCE under the flag. An operator testing an invalid block (here a fee
 * far below a raised {@code minFeeA}) gets an immediate rejection — with the rejection cause the
 * follow records into {@code bean_block_rejections_total} — instead of a logged divergence.
 */
final class Regression_enforce_from_genesis {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A raised {@code minFeeA}: every fee-44 tx is suddenly fee-short, like a modified genesis. */
  private static ProtocolParams raisedMinFeeA() {
    return new ProtocolParams(1_000_000, 0);
  }

  /** A conserving transfer paying fee 100 (enough at minFeeA 44, fee-short at 1M/byte). */
  private static ConwayBlockBody feeShortBlock(Map<Transaction.Input, UtxoEntry> live) {
    Transaction.Input spent = new Transaction.Input(filled(32, 0x05), 0);
    live.put(spent, UtxoEntry.ofCoin(1_000_000));
    Transaction tx =
        new Transaction(
            Blake2b.hash256(new byte[] {9}),
            List.of(spent),
            List.of(
                new Transaction.Output(
                    com.zw3rk.bean.testkit.TestAddresses.enterprise(0x10),
                    Transaction.Value.ada(999_900))),
            100);
    return new ConwayBlockBody(
        List.of(
            new ConwayBlockBody.BlockTransaction(
                tx, filled(10, 0), new WitnessSet(List.of()), filled(10, 0), null, true)));
  }

  @Test
  void flagDefaultsOffAndParses() {
    assertFalse(
        NodeConfig.parse(new String[] {}).enforceFromGenesis(),
        "MONITOR stays the from-genesis default");
    assertTrue(
        NodeConfig.parse(new String[] {"--enforce-from-genesis"}).enforceFromGenesis(),
        "--enforce-from-genesis opts in");
  }

  @Test
  void defaultFromGenesisBootStaysMonitorOnly() throws Exception {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    ConwayBlockBody body = feeShortBlock(live);
    // Both default overloads (5-arg and 6-arg) arm MONITOR phase-1, whatever the posture.
    for (BlockValidator bv :
        List.of(
            SnapshotBoot.buildFromGenesisValidator(
                live, null, raisedMinFeeA(), 0, B4Rig.shelley()),
            SnapshotBoot.buildFromGenesisValidator(
                live, null, raisedMinFeeA(), 0, B4Rig.shelley(), true))) {
      assertFalse(bv.enforcing(), "default from-genesis phase-1 is MONITOR only");
      List<String> divergences = bv.divergences(10, body);
      assertFalse(divergences.isEmpty(), "the fee-short block must diverge");
      assertTrue(
          divergences.toString().toLowerCase().contains("fee"),
          "the divergence names the fee: " + divergences);
      assertFalse(bv.check(10, body), "MONITOR logs the divergence and adopts");
    }
  }

  @Test
  void enforceFromGenesisRejectsTheFeeShortBlock() throws Exception {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    ConwayBlockBody body = feeShortBlock(live);
    BlockValidator bv =
        SnapshotBoot.buildFromGenesisValidator(
            live, null, raisedMinFeeA(), 0, B4Rig.shelley(), true, true);
    assertTrue(bv.enforcing(), "--enforce-from-genesis arms ENFORCE phase-1");
    assertThrows(
        ValidationException.class, () -> bv.check(10, body), "ENFORCE rejects the fee-short block");
    assertTrue(
        bv.lastRejectionCause().isPresent(),
        "the rejection cause is recorded — the follow records it into"
            + " bean_block_rejections_total");
  }

  @Test
  void bannerReportsTheWiredFromGenesisMode() {
    String monitor =
        EnforcementPosture.banner(
            true, false, 0, true, false, true,
            MultiPeerBranchLedgerGate.Mode.parse(null), null, false, false);
    assertTrue(
        monitor.contains("phase-1  : follow monitor"),
        "wired MONITOR reads as monitor:\n" + monitor);
    String enforced =
        EnforcementPosture.banner(
            true, false, 0, true, false, true,
            MultiPeerBranchLedgerGate.Mode.parse(null), null, false, true);
    assertTrue(
        enforced.contains("phase-1  : follow enforce (halts)"),
        "wired ENFORCE reads as enforce (halts):\n" + enforced);
    assertTrue(
        monitor.contains("phase-2 enforce is DEFAULT-ON"),
        "phase-2 still enforces on the from-genesis default:\n" + monitor);
  }
}
