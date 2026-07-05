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
package com.zw3rk.bean.index.backfill;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Comparator;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * A {@link BackfillTarget} for on-disk projection state that swaps via a <b>generation directory +
 * pointer flip</b>.
 *
 * <p>Why a pointer, not a directory rename: {@code Files.move(shadow, live, ATOMIC_MOVE)} onto a
 * <em>non-empty</em> directory is not atomic (nor allowed) on POSIX, and Java exposes no {@code
 * renameat2(RENAME_EXCHANGE)}. So the live projection is addressed indirectly:
 *
 * <pre>
 *   &lt;root&gt;/current              → a one-line pointer file naming the active generation dir
 *   &lt;root&gt;/gen-&lt;uuid&gt;/          → the projection bundle for one generation
 * </pre>
 *
 * <p>{@link #beginShadow()} makes a fresh {@code gen-*} dir (the fold serialises the bundle into
 * {@link #shadowDir()}); {@link #commit()} rewrites {@code current} to name it — atomically, via
 * temp-file + fsync + {@link StandardCopyOption#ATOMIC_MOVE} (the same primitive {@code
 * ProjectionBundleStore}/{@code AccountingCheckpointStore} use for their manifests). A reader
 * always resolves the live bundle through {@link #activeDir()}, so it observes only whole
 * generations, never a half-built one. {@link #abort()} deletes the shadow generation and leaves
 * {@code current} pointing where it was.
 */
public final class ProjectionDirTarget implements BackfillTarget {

  private static final String POINTER = "current";
  private static final String GEN_PREFIX = "gen-";

  private enum State {
    NEW,
    SHADOW,
    COMMITTED,
    ABORTED
  }

  private final Path root;
  private Path shadowDir;
  private State state = State.NEW;

  public ProjectionDirTarget(Path root) {
    this.root = Objects.requireNonNull(root, "root");
    try {
      Files.createDirectories(root);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot create projection-target root " + root, e);
    }
  }

  /** The currently-live generation dir (resolved through the {@code current} pointer), if any. */
  public Optional<Path> activeDir() {
    Path pointer = root.resolve(POINTER);
    if (!Files.isRegularFile(pointer)) {
      return Optional.empty();
    }
    try {
      String gen = Files.readString(pointer, StandardCharsets.UTF_8).strip();
      if (gen.isEmpty()) {
        return Optional.empty();
      }
      Path dir = root.resolve(gen);
      return Files.isDirectory(dir) ? Optional.of(dir) : Optional.empty();
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read projection pointer " + pointer, e);
    }
  }

  @Override
  public void beginShadow() {
    Optional<Path> active = activeDir();
    gcGenerationsExcept(active.orElse(null)); // drop leftovers from earlier aborted runs
    Path dir = root.resolve(GEN_PREFIX + UUID.randomUUID());
    try {
      Files.createDirectories(dir);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot create shadow generation " + dir, e);
    }
    this.shadowDir = dir;
    this.state = State.SHADOW;
  }

  /** The fresh generation dir the fold serialises into (valid after {@link #beginShadow()}). */
  public Path shadowDir() {
    if (state != State.SHADOW || shadowDir == null) {
      throw new IllegalStateException(
          "no open shadow; call beginShadow() first (state=" + state + ")");
    }
    return shadowDir;
  }

  @Override
  public void commit() {
    if (state == State.COMMITTED) {
      return; // idempotent
    }
    if (state != State.SHADOW) {
      throw new IllegalStateException("commit requires an open shadow; state=" + state);
    }
    writePointerAtomically(shadowDir.getFileName().toString());
    state = State.COMMITTED;
  }

  @Override
  public void abort() {
    if (state == State.COMMITTED) {
      return; // nothing to undo after a successful commit; live is the new generation
    }
    if (state == State.ABORTED) {
      return; // idempotent
    }
    if (shadowDir != null) {
      deleteRecursively(shadowDir);
    }
    state = State.ABORTED;
  }

  /**
   * Atomically point {@code current} at {@code gen}: temp file → fsync → {@code ATOMIC_MOVE} →
   * fsync dir.
   */
  private void writePointerAtomically(String gen) {
    Path pointer = root.resolve(POINTER);
    Path tmp = root.resolve("." + POINTER + "." + UUID.randomUUID() + ".tmp");
    try {
      byte[] bytes = (gen + "\n").getBytes(StandardCharsets.UTF_8);
      try (FileChannel ch =
          FileChannel.open(
              tmp,
              StandardOpenOption.CREATE,
              StandardOpenOption.TRUNCATE_EXISTING,
              StandardOpenOption.WRITE)) {
        ch.write(java.nio.ByteBuffer.wrap(bytes));
        ch.force(true);
      }
      Files.move(tmp, pointer, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      forceDirectory(root);
    } catch (IOException e) {
      try {
        Files.deleteIfExists(tmp);
      } catch (IOException ignored) {
        // best-effort cleanup
      }
      throw new UncheckedIOException("cannot flip projection pointer to " + gen, e);
    }
  }

  private static void forceDirectory(Path dir) {
    try (FileChannel ch = FileChannel.open(dir, StandardOpenOption.READ)) {
      ch.force(true);
    } catch (IOException e) {
      // Directory fsync is not supported on every platform (e.g. Windows); ignore there.
      if (!System.getProperty("os.name", "").toLowerCase().contains("win")) {
        throw new UncheckedIOException("cannot fsync directory " + dir, e);
      }
    }
  }

  /** Delete every {@code gen-*} dir except {@code keep} (bounds the target to ~2 generations). */
  private void gcGenerationsExcept(Path keep) {
    try (Stream<Path> entries = Files.list(root)) {
      entries
          .filter(Files::isDirectory)
          .filter(p -> p.getFileName().toString().startsWith(GEN_PREFIX))
          .filter(p -> keep == null || !p.equals(keep))
          .forEach(ProjectionDirTarget::deleteRecursively);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot list generations under " + root, e);
    }
  }

  private static void deleteRecursively(Path dir) {
    if (!Files.exists(dir)) {
      return;
    }
    try (Stream<Path> walk = Files.walk(dir)) {
      walk.sorted(Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (IOException e) {
                  throw new UncheckedIOException("cannot delete " + p, e);
                }
              });
    } catch (IOException e) {
      throw new UncheckedIOException("cannot delete generation " + dir, e);
    }
  }
}
