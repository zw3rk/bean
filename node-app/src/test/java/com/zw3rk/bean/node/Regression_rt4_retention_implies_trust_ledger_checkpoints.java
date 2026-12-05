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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.checkpoint.LedgerCheckpointResume;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * RT4 (owner decision 2026-11-22, "--history-retention implies them"): a non-archival retention
 * window turns on TRUST ledger checkpoints, because without them a snapshot node cannot prune above
 * its snapshot (RT3); an operator's own setting wins, and an archival node is unchanged.
 */
final class Regression_rt4_retention_implies_trust_ledger_checkpoints {

  private String savedOn;
  private String savedTrust;

  @BeforeEach
  void save() {
    savedOn = System.getProperty(HistoryRetention.LEDGER_CHECKPOINT);
    savedTrust = System.getProperty(HistoryRetention.LEDGER_CHECKPOINT_TRUST);
    System.clearProperty(HistoryRetention.LEDGER_CHECKPOINT);
    System.clearProperty(HistoryRetention.LEDGER_CHECKPOINT_TRUST);
  }

  @AfterEach
  void restore() {
    restore(HistoryRetention.LEDGER_CHECKPOINT, savedOn);
    restore(HistoryRetention.LEDGER_CHECKPOINT_TRUST, savedTrust);
  }

  private static void restore(String key, String value) {
    if (value == null) {
      System.clearProperty(key);
    } else {
      System.setProperty(key, value);
    }
  }

  @Test
  void aRetentionWindowTurnsOnTrustLedgerCheckpoints() {
    assertTrue(HistoryRetention.implyLedgerCheckpoints("1h").orElseThrow().contains("turning on"));
    assertEquals(LedgerCheckpointResume.Mode.TRUST, LedgerCheckpointResume.mode());
  }

  @Test
  void archivalLeavesThemOff() {
    for (String spec : new String[] {null, "none", "OFF", " 0 "}) {
      assertTrue(HistoryRetention.implyLedgerCheckpoints(spec).isEmpty(), "spec " + spec);
    }
    assertNull(System.getProperty(HistoryRetention.LEDGER_CHECKPOINT));
    assertEquals(LedgerCheckpointResume.Mode.OFF, LedgerCheckpointResume.mode());
  }

  @Test
  void anOperatorSettingWins() {
    System.setProperty(HistoryRetention.LEDGER_CHECKPOINT, "true");
    assertTrue(HistoryRetention.implyLedgerCheckpoints("2d").orElseThrow().contains("keeping"));
    assertEquals(
        LedgerCheckpointResume.Mode.VERIFY,
        LedgerCheckpointResume.mode(),
        "trust was not set by the operator and is not added");
    System.setProperty(HistoryRetention.LEDGER_CHECKPOINT, "false");
    HistoryRetention.implyLedgerCheckpoints("2d");
    assertEquals(LedgerCheckpointResume.Mode.OFF, LedgerCheckpointResume.mode());
  }

  @Test
  void trustAloneGetsTheSwitchItNeeds() {
    System.setProperty(HistoryRetention.LEDGER_CHECKPOINT_TRUST, "true");
    assertTrue(HistoryRetention.implyLedgerCheckpoints("1h").orElseThrow().contains("needs"));
    assertEquals(LedgerCheckpointResume.Mode.TRUST, LedgerCheckpointResume.mode());
  }
}
