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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.utxo.SnapshotUtxoView;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * R6/F7: the streamed tag-8 UTxO scan spools under {@code -Dcardano.bean.tag8.spoolDir} when set —
 * the spool holds the whole packed UTxO (GB-scale on mainnet), so it must not silently land in a
 * small or memory-backed JVM tmp. Unset/blank keeps the old default; an unwritable directory
 * refuses instead of spooling somewhere surprising.
 */
final class Tag8SpoolDirTest {

  private String previous;

  private void setSpoolDir(String dir) {
    if (previous == null) {
      previous = System.getProperty(DebugEpochStateSplice.SPOOL_DIR_PROPERTY);
    }
    if (dir == null) {
      System.clearProperty(DebugEpochStateSplice.SPOOL_DIR_PROPERTY);
    } else {
      System.setProperty(DebugEpochStateSplice.SPOOL_DIR_PROPERTY, dir);
    }
  }

  @AfterEach
  void restoreSpoolDir() {
    if (previous != null) {
      System.setProperty(DebugEpochStateSplice.SPOOL_DIR_PROPERTY, previous);
    } else {
      System.clearProperty(DebugEpochStateSplice.SPOOL_DIR_PROPERTY);
    }
    previous = null;
  }

  private static SnapshotUtxoView emptyUtxo() {
    return new SnapshotUtxoView() {
      @Override
      public byte[] byTxIn(byte[] txInSetCbor) {
        throw new UnsupportedOperationException();
      }

      @Override
      public byte[] byAddress(byte[] addressSetCbor) {
        throw new UnsupportedOperationException();
      }

      @Override
      public void scanLiveEntries(LiveEntryVisitor visitor) {
        // no entries
      }
    };
  }

  @Test
  void unsetSpoolDirKeepsTheJvmTmpDefault() {
    setSpoolDir(null);
    assertEquals(
        Path.of(System.getProperty("java.io.tmpdir")),
        DebugEpochStateSplice.tag8SpoolDir(),
        "unset keeps spooling in the JVM temp dir");
  }

  @Test
  void blankSpoolDirKeepsTheJvmTmpDefault() {
    setSpoolDir("   ");
    assertEquals(
        Path.of(System.getProperty("java.io.tmpdir")),
        DebugEpochStateSplice.tag8SpoolDir(),
        "blank keeps spooling in the JVM temp dir");
  }

  @Test
  void configuredSpoolDirIsHonoured(@TempDir Path dir) throws Exception {
    setSpoolDir(dir.toString());
    assertEquals(dir, DebugEpochStateSplice.tag8SpoolDir(), "the configured dir is honoured");

    DebugEpochStateSplice.Spool spool = null;
    try {
      spool =
          DebugEpochStateSplice.spoolUtxoEntries(emptyUtxo(), 0, Long.MAX_VALUE, () -> true);
      assertEquals(dir, spool.file().getParent(), "the spool file lands in the configured dir");
      assertTrue(Files.exists(spool.file()), "the spool file exists");
    } finally {
      if (spool != null) {
        Files.deleteIfExists(spool.file());
      }
    }
  }

  @Test
  void unwritableSpoolDirRefuses() {
    setSpoolDir("/nonexistent-bean-tag8-spool-dir-xyz");
    DebugEpochStateSplice.Unservable refused =
        assertThrows(
            DebugEpochStateSplice.Unservable.class,
            () -> DebugEpochStateSplice.spoolUtxoEntries(emptyUtxo(), 0, Long.MAX_VALUE, () -> true),
            "an unwritable spool dir refuses instead of spooling elsewhere");
    assertTrue(
        refused.getMessage().contains("spool failed"),
        "the refusal names the spool: " + refused.getMessage());
  }
}
