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
package com.zw3rk.bean.diagnostics.internal;

import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.Point;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Shared composition of a verified ledger snapshot's state, chain point, and UTxO-HD tables.
 *
 * <p>The caller owns the trust policy and supplies the verifier because Mithril signer/observer
 * wiring remains an application concern. Verification always runs before any snapshot bytes are
 * loaded.
 */
public final class SnapshotBundleLoader {

  private SnapshotBundleLoader() {}

  /** The four values a snapshot-backed node needs at bootstrap. */
  public record Bundle(byte[] stateBytes, Point point, Path tablesFile, LedgerPoint basePoint) {}

  /** A caller-supplied trust-policy check that runs before the snapshot is opened. */
  @FunctionalInterface
  public interface Verifier {
    void verify(Path snapshotState) throws Exception;
  }

  /**
   * Verify and load a snapshot directory or state file.
   *
   * <p>A null path represents a snapshot-less boot and returns an all-null bundle.
   */
  public static Bundle load(Path snapshotState, Verifier verifier) throws Exception {
    return load(snapshotState, verifier, Integer.MAX_VALUE - 1L);
  }

  /**
   * Verify and load a snapshot directory or state file under an explicit in-memory byte ceiling.
   */
  public static Bundle load(Path snapshotState, Verifier verifier, long maxStateBytes)
      throws Exception {
    byte[] snapshotStateBytes = null;
    Point snapshotPoint = null;
    Path tablesFile = null;
    LedgerPoint basePoint = null;
    if (snapshotState != null) {
      verifier.verify(snapshotState);
      boolean dir = Files.isDirectory(snapshotState, java.nio.file.LinkOption.NOFOLLOW_LINKS);
      Path stateFile = dir ? snapshotState.resolve("state") : snapshotState;
      snapshotStateBytes = BoundedFileReader.read(stateFile, maxStateBytes, "snapshot state");
      Path siblingTables =
          (dir ? snapshotState : snapshotState.getParent()) == null
              ? null
              : (dir ? snapshotState : snapshotState.getParent()).resolve("tables");
      if (siblingTables != null
          && (Files.isRegularFile(siblingTables, java.nio.file.LinkOption.NOFOLLOW_LINKS)
              || Files.isDirectory(siblingTables, java.nio.file.LinkOption.NOFOLLOW_LINKS))) {
        tablesFile = siblingTables;
      }
      basePoint = SnapshotLoader.loadChainPoint(snapshotStateBytes);
      if (basePoint != null) {
        snapshotPoint = Point.at(basePoint.slot(), basePoint.hash());
      }
    }
    return new Bundle(snapshotStateBytes, snapshotPoint, tablesFile, basePoint);
  }
}
