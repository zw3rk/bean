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

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;

/**
 * A durable "this ledger needs re-folding" flag under the node's {@code --db-dir}.
 *
 * <p><b>Why a file and not an in-process rebuild.</b> A body-only fold cannot be undone in place:
 * {@code SnapshotUtxoLsm.realignTo} is pointer-only, with no value-undo, so repairing a taint means
 * re-folding the chain from genesis with the closure present. The node already knows how to do
 * exactly that — {@link com.zw3rk.bean.node.GenesisOverlayResume.Action#RESET_TO_GENESIS} on
 * the boot path, over the LOCAL chain store (no network re-sync). Reusing that proven path costs
 * one restart; building a second, in-flight rebuild would mean quiescing the follow loop, the
 * mempool, LSQ serving and the forge around the most safety-critical state in the node.
 *
 * <p>The marker is what makes the restart a <em>repair</em> rather than a no-op. A plain restart
 * reloads the same tainted overlay — which is precisely why 2026-08-25 needed a human to wipe
 * {@code db/leios} by hand. A diverged overlay is indistinguishable from a healthy one by its
 * points alone, so nothing else can tell the boot to rebuild.
 *
 * <p>Every operation is contained: this is reachable from the fold path, and an I/O problem here
 * must never propagate into block application.
 */
public final class LeiosRefoldMarker {

  private static final System.Logger LOG = System.getLogger(LeiosRefoldMarker.class.getName());

  /** File name under {@code --db-dir}. */
  public static final String FILE_NAME = "REFOLD_REQUIRED";

  private LeiosRefoldMarker() {}

  /** Where the marker lives for {@code dbDir}. */
  public static Path path(Path dbDir) {
    return dbDir.resolve(FILE_NAME);
  }

  /** Record that the next boot must rebuild the ledger from genesis. Idempotent; never throws. */
  public static void request(Path dbDir, String reason) {
    if (dbDir == null) {
      return;
    }
    try {
      Files.createDirectories(dbDir);
      // The whole point of the file is the word "durable": force the content and fsync the
      // directory entry, or a host power loss in the dirty-page window silently loses the flag
      // (the ParamHistorySidecarStore idiom). A torn write is harmless — present() only tests
      // for a regular file — so only the create's durability is at stake.
      byte[] content =
          (reason == null ? "" : reason + System.lineSeparator()).getBytes(StandardCharsets.UTF_8);
      try (FileChannel ch =
          FileChannel.open(
              path(dbDir),
              StandardOpenOption.CREATE,
              StandardOpenOption.WRITE,
              StandardOpenOption.TRUNCATE_EXISTING)) {
        ByteBuffer buf = ByteBuffer.wrap(content);
        while (buf.hasRemaining()) {
          ch.write(buf);
        }
        ch.force(true);
      }
      fsyncDirectory(dbDir);
      LOG.log(
          System.Logger.Level.WARNING,
          "🌿 Leios REFOLD REQUESTED — wrote "
              + path(dbDir)
              + " ("
              + reason
              + "). The next boot rebuilds the ledger from genesis over the local chain store.");
    } catch (Exception io) {
      // Contained on purpose: the caller is on the fold path. A lost marker costs a repair, an
      // escaping exception costs the node.
      LOG.log(
          System.Logger.Level.ERROR,
          "⚠️ could not write the Leios refold marker — an operator rebuild is required: " + io);
    }
  }

  /**
   * fsync a directory entry so a newly created file in it is durable, where the filesystem allows
   * opening a directory for reading.
   */
  private static void fsyncDirectory(Path dir) throws IOException {
    final FileChannel opened;
    try {
      opened = FileChannel.open(dir, StandardOpenOption.READ);
    } catch (IOException | RuntimeException unsupported) {
      return;
    }
    try (opened) {
      opened.force(true);
    }
  }

  /** Whether the next boot must rebuild. Never throws. */
  public static boolean present(Path dbDir) {
    if (dbDir == null) {
      return false;
    }
    try {
      return Files.isRegularFile(path(dbDir));
    } catch (Exception io) {
      return false;
    }
  }

  /**
   * Clear the marker once the rebuild it asked for has been performed. Leaving it in place would
   * rebuild from genesis on every subsequent boot.
   */
  public static void clear(Path dbDir) {
    if (dbDir == null) {
      return;
    }
    try {
      Files.deleteIfExists(path(dbDir));
    } catch (Exception io) {
      LOG.log(
          System.Logger.Level.ERROR,
          "⚠️ could not clear the Leios refold marker — every boot will now rebuild: " + io);
    }
  }
}
