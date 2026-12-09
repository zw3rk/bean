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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * After a halted refusal ({@link GenesisLedgerFoldMain#handleRefused} on a fail-closed provider) no
 * {@code final.ckpt} may survive: {@code --resume} reads that file, so a stale one would pass off
 * an older checkpoint as the refused tip's. The halted provider itself refuses {@code checkpointTo}
 * and {@code diagnostics} (pinned by {@code SettledFailureHaltTest} in ledger-conway); this pins
 * the fold side — the stale file is removed and nothing is written.
 */
final class GenesisLedgerFoldRefusedTest {

  @Test
  void haltedRefusalDeletesStaleFinalCheckpoint(@TempDir Path out) throws Exception {
    Path ckpt = Files.createDirectories(out.resolve("ckpt"));
    Path stale = Files.write(ckpt.resolve("final.ckpt"), new byte[] {1, 2, 3});
    Path epoch = Files.write(ckpt.resolve("e42.ckpt"), new byte[] {4, 5});

    GenesisLedgerFoldMain.deleteStaleFinalCheckpoint(out);

    assertFalse(Files.exists(stale), "a stale final.ckpt must not survive a halted refusal");
    assertTrue(Files.exists(epoch), "epoch checkpoints are kept; only final.ckpt goes");
  }

  @Test
  void haltedRefusalWithoutFinalCheckpointIsANoOp(@TempDir Path out) throws Exception {
    Files.createDirectories(out.resolve("ckpt"));

    GenesisLedgerFoldMain.deleteStaleFinalCheckpoint(out);

    assertEquals(0L, Files.list(out.resolve("ckpt")).count(), "nothing is written on refusal");
  }
}
