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
package com.zw3rk.bean.diagnostics.snapshot;

import com.zw3rk.bean.diagnostics.internal.BoundedFileReader;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.Point;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;

/**
 * Shared composition of a verified ledger snapshot's state, chain point, and UTxO-HD tables.
 *
 * <p>The caller owns the trust policy and supplies the verifier because Mithril signer/observer
 * wiring remains an application concern. Verification always runs before any snapshot bytes are
 * loaded.
 */
public final class SnapshotBundleLoader {

  private SnapshotBundleLoader() {}

  /**
   * The immutable result of resolving a caller-selected snapshot through its trust policy.
   * Authenticated selections carry the exact signed identities of both files. The loader consumes
   * these paths, never the caller's path a second time.
   */
  public record VerifiedBundle(
      Path baseDirectory,
      Path stateFile,
      Path tablesFile,
      String stateSha256,
      String tablesSha256,
      String manifestIdentity,
      boolean authenticated) {
    public VerifiedBundle {
      if (stateFile == null) {
        throw new IllegalArgumentException("verified snapshot state path is required");
      }
      baseDirectory = baseDirectory == null ? null : baseDirectory.toAbsolutePath().normalize();
      stateFile = stateFile.toAbsolutePath().normalize();
      tablesFile = tablesFile == null ? null : tablesFile.toAbsolutePath().normalize();
      if (authenticated
          && (baseDirectory == null
              || tablesFile == null
              || stateSha256 == null
              || tablesSha256 == null
              || manifestIdentity == null)) {
        throw new IllegalArgumentException(
            "authenticated snapshot selection requires base, state/tables hashes, and manifest"
                + " identity");
      }
    }
  }

  /** The loaded values plus the one verified path-and-identity object they came from. */
  public record Bundle(
      byte[] stateBytes,
      Point point,
      Path tablesFile,
      LedgerPoint basePoint,
      VerifiedBundle verifiedBundle) {}

  /** A caller-supplied trust-policy check that runs before the snapshot is opened. */
  @FunctionalInterface
  public interface Verifier {
    VerifiedBundle verify(Path snapshotState) throws Exception;
  }

  /** Resolve a legacy/dev selection without claiming cryptographic authentication. */
  public static VerifiedBundle unverifiedSelection(Path snapshotState) {
    Path selected = snapshotState.toAbsolutePath().normalize();
    boolean directory = Files.isDirectory(selected, LinkOption.NOFOLLOW_LINKS);
    Path state = directory ? selected.resolve("state") : selected;
    Path parent = directory ? selected : selected.getParent();
    Path tables = parent == null ? null : parent.resolve("tables");
    if (tables != null
        && !Files.isRegularFile(tables, LinkOption.NOFOLLOW_LINKS)
        && !Files.isDirectory(tables, LinkOption.NOFOLLOW_LINKS)) {
      tables = null;
    }
    return new VerifiedBundle(parent, state, tables, null, null, null, false);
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
    VerifiedBundle verifiedBundle = null;
    if (snapshotState != null) {
      verifiedBundle = verifier.verify(snapshotState);
      if (verifiedBundle == null) {
        throw new IllegalStateException("snapshot verifier returned no resolved bundle");
      }
      Path stateFile = verifiedBundle.stateFile();
      snapshotStateBytes = BoundedFileReader.read(stateFile, maxStateBytes, "snapshot state");
      tablesFile = verifiedBundle.tablesFile();
      if (verifiedBundle.authenticated()) {
        requireDigest(snapshotStateBytes, verifiedBundle.stateSha256(), "snapshot state");
        requireFileDigest(tablesFile, verifiedBundle.tablesSha256(), "snapshot tables");
      }
      basePoint = SnapshotLoader.loadChainPoint(snapshotStateBytes);
      if (basePoint != null) {
        snapshotPoint = Point.at(basePoint.slot(), basePoint.hash());
      }
    }
    return new Bundle(snapshotStateBytes, snapshotPoint, tablesFile, basePoint, verifiedBundle);
  }

  private static void requireDigest(byte[] bytes, String expected, String description) {
    String actual = HexFormat.of().formatHex(sha256().digest(bytes));
    if (!actual.equalsIgnoreCase(expected)) {
      throw new IllegalStateException(
          description
              + " changed after verification: expected "
              + expected
              + " but read "
              + actual);
    }
  }

  private static void requireFileDigest(Path file, String expected, String description)
      throws IOException {
    if (file == null || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalStateException(description + " is not the verified regular file: " + file);
    }
    MessageDigest digest = sha256();
    byte[] buffer = new byte[64 * 1024];
    try (InputStream input = Files.newInputStream(file, LinkOption.NOFOLLOW_LINKS)) {
      int read;
      while ((read = input.read(buffer)) >= 0) {
        digest.update(buffer, 0, read);
      }
    }
    String actual = HexFormat.of().formatHex(digest.digest());
    if (!actual.equalsIgnoreCase(expected)) {
      throw new IllegalStateException(
          description
              + " changed after verification: expected "
              + expected
              + " but read "
              + actual);
    }
  }

  private static MessageDigest sha256() {
    try {
      return MessageDigest.getInstance("SHA-256");
    } catch (NoSuchAlgorithmException impossible) {
      throw new IllegalStateException("SHA-256 unavailable", impossible);
    }
  }
}
