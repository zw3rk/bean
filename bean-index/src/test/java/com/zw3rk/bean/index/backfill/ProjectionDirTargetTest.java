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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@link ProjectionDirTarget}: build a projection into a fresh shadow generation dir, then flip a
 * {@code current} pointer atomically so the new generation becomes live. Readers resolve the live
 * dir through {@link ProjectionDirTarget#activeDir()} and never see a half-built generation.
 */
final class ProjectionDirTargetTest {

  @TempDir Path root;

  private static void write(Path dir, String name, String body) throws IOException {
    Files.writeString(dir.resolve(name), body, StandardCharsets.UTF_8);
  }

  @Test
  void beginShadowGivesAFreshDirDistinctFromLive() throws IOException {
    // Seed an existing live generation.
    try (ProjectionDirTarget t = new ProjectionDirTarget(root)) {
      t.beginShadow();
      write(t.shadowDir(), "data", "v1");
      t.commit();
    }
    Path live = new ProjectionDirTarget(root).activeDir().orElseThrow();

    try (ProjectionDirTarget t = new ProjectionDirTarget(root)) {
      t.beginShadow();
      assertFalse(t.shadowDir().equals(live), "the shadow is a distinct generation dir");
      assertTrue(Files.isDirectory(t.shadowDir()));
    }
  }

  @Test
  void liveIsUnchangedUntilCommit() throws IOException {
    try (ProjectionDirTarget seed = new ProjectionDirTarget(root)) {
      seed.beginShadow();
      write(seed.shadowDir(), "data", "old");
      seed.commit();
    }

    try (ProjectionDirTarget t = new ProjectionDirTarget(root)) {
      t.beginShadow();
      write(t.shadowDir(), "data", "new");
      // No commit yet — a fresh reader still sees the old generation.
      Optional<Path> active = new ProjectionDirTarget(root).activeDir();
      assertEquals(
          "old",
          Files.readString(active.orElseThrow().resolve("data")),
          "live stays on the old generation until the pointer flips");
    }
  }

  @Test
  void commitFlipsThePointerAtomicallyToTheNewGeneration() throws IOException {
    try (ProjectionDirTarget t = new ProjectionDirTarget(root)) {
      t.beginShadow();
      write(t.shadowDir(), "data", "fresh");
      t.commit();
    }
    Path active = new ProjectionDirTarget(root).activeDir().orElseThrow();
    assertEquals("fresh", Files.readString(active.resolve("data")));
  }

  @Test
  void abortRemovesShadowAndKeepsLive() throws IOException {
    try (ProjectionDirTarget seed = new ProjectionDirTarget(root)) {
      seed.beginShadow();
      write(seed.shadowDir(), "data", "keep");
      seed.commit();
    }

    Path shadow;
    try (ProjectionDirTarget t = new ProjectionDirTarget(root)) {
      t.beginShadow();
      shadow = t.shadowDir();
      write(shadow, "data", "discard");
      t.abort();
    }
    assertFalse(Files.exists(shadow), "abort deletes the shadow generation");
    Path active = new ProjectionDirTarget(root).activeDir().orElseThrow();
    assertEquals("keep", Files.readString(active.resolve("data")), "live is untouched by abort");
  }

  @Test
  void commitIsIdempotent() throws IOException {
    try (ProjectionDirTarget t = new ProjectionDirTarget(root)) {
      t.beginShadow();
      write(t.shadowDir(), "data", "v");
      t.commit();
      t.commit(); // second commit is a no-op, not a re-flip
      Path active = new ProjectionDirTarget(root).activeDir().orElseThrow();
      assertEquals("v", Files.readString(active.resolve("data")));
    }
  }

  @Test
  void noActiveDirBeforeAnyCommit() {
    assertTrue(new ProjectionDirTarget(root).activeDir().isEmpty(), "nothing live before a commit");
  }

  @Test
  void commitAfterAbortIsRejected() {
    try (ProjectionDirTarget t = new ProjectionDirTarget(root)) {
      t.beginShadow();
      t.abort();
      assertThrows(IllegalStateException.class, t::commit, "an aborted shadow cannot be committed");
    }
  }
}
