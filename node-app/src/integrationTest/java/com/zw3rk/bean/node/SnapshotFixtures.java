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

import java.nio.file.Path;

/**
 * Locates the optional ledger-snapshot and ImmutableDB fixtures the snapshot-backed {@code *IT}
 * suites read. None of them ship with this repository — each is a multi-megabyte-to-multi-gigabyte,
 * gitignored local artifact — so every caller pairs the resolved path with a JUnit assumption and
 * <b>skips</b> when it is absent. Nothing here reads or validates a file; it only resolves a
 * location. This mirrors {@code ledger-conway}'s resolver of the same name so both source sets share
 * one convention.
 *
 * <p>The fixture root is, in order: {@code -Dbean.snapshot.dir=DIR}, the {@code BEAN_SNAPSHOT_DIR}
 * environment variable, else {@value #DEFAULT_DIR} relative to the Gradle working directory (the
 * project's conventional, gitignored download location). Under that root a suite names either a
 * Mithril/Amaru snapshot as {@code NETWORK/SLOT.HASH/…}, a node's own on-disk ledger snapshot as
 * {@code NETWORK/ledger/SLOT/state}, or a chunk directory as {@code NETWORK/immutable}. Each suite
 * additionally accepts an absolute override for its individual fixture (for example {@code
 * -Dsigma.immutable=/path/to/db/immutable}), which is the simplest way to point at a running node's
 * own {@code db/NETWORK/db/…}.
 *
 * <p>Note that this project's Gradle test tasks do not forward {@code -D} properties into the test
 * JVM, so through Gradle the environment variable is the knob that takes effect; the properties
 * apply when a suite is run with the property set on the test JVM directly.
 */
final class SnapshotFixtures {

  /** System property naming the fixture root directory. */
  static final String DIR_PROPERTY = "bean.snapshot.dir";

  /** Environment variable naming the fixture root directory, used when the property is unset. */
  static final String DIR_ENVIRONMENT = "BEAN_SNAPSHOT_DIR";

  /** Working-directory-relative default fixture root. */
  static final String DEFAULT_DIR = "snapshots";

  private SnapshotFixtures() {}

  /** The fixture root: the system property, else the environment variable, else the default. */
  static String dir() {
    String property = System.getProperty(DIR_PROPERTY);
    if (property != null && !property.isBlank()) {
      return property;
    }
    String environment = System.getenv(DIR_ENVIRONMENT);
    if (environment != null && !environment.isBlank()) {
      return environment;
    }
    return DEFAULT_DIR;
  }

  /** Resolves one fixture path, given relative to {@link #dir()}. */
  static String path(String relative) {
    return Path.of(dir()).resolve(relative).toString();
  }
}
