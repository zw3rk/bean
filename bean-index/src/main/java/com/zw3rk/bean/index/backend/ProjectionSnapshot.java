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
package com.zw3rk.bean.index.backend;

import com.zw3rk.bean.index.IndexPoint;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Objects;

/** Manifest metadata for one persisted projection snapshot file. */
public record ProjectionSnapshot(
    String name, int version, IndexPoint tip, String contentHash, String path) {

  private static final HexFormat HEX = HexFormat.of();

  public ProjectionSnapshot {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(tip, "tip");
    Objects.requireNonNull(contentHash, "contentHash");
    Objects.requireNonNull(path, "path");
    if (name.isBlank()) {
      throw new IllegalArgumentException("projection snapshot name must not be blank");
    }
    if (version < 1) {
      throw new IllegalArgumentException("projection snapshot version must be >= 1");
    }
    if (contentHash.length() != 64) {
      throw new IllegalArgumentException("projection snapshot SHA-256 must be 64 hex chars");
    }
    HEX.parseHex(contentHash);
    if (Path.of(path).isAbsolute() || path.contains("..")) {
      throw new IllegalArgumentException("projection snapshot path must be relative: " + path);
    }
  }

  public static ProjectionSnapshot forFile(String name, int version, IndexPoint tip, Path file)
      throws IOException {
    return new ProjectionSnapshot(
        name, version, tip, sha256(file), file.getFileName().toString());
  }

  public Path resolveUnder(Path projectionsDir) {
    return projectionsDir.resolve(path).normalize();
  }

  public void validateFile(Path projectionsDir) throws IOException {
    Path file = resolveUnder(projectionsDir);
    if (!file.startsWith(projectionsDir.normalize())) {
      throw new IllegalStateException("projection snapshot path escapes projections dir: " + path);
    }
    if (!Files.isRegularFile(file)) {
      throw new IllegalStateException("missing projection snapshot " + name + " at " + file);
    }
    String actual = sha256(file);
    if (!contentHash.equals(actual)) {
      throw new IllegalStateException(
          "projection snapshot "
              + name
              + " hash mismatch: manifest="
              + contentHash
              + " actual="
              + actual);
    }
  }

  private static String sha256(Path file) throws IOException {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      return HEX.formatHex(digest.digest(Files.readAllBytes(file)));
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }
}
