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
package com.zw3rk.bean.wallet.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.file.Path;
import org.junit.jupiter.api.Test;

/**
 * Regression tests for the Unix-domain socket path shortening that fixes the reported "Unix domain
 * path too long" failure: a deeply-nested worktree path is a valid file but exceeds the OS {@code
 * sun_path} limit, so we must connect via the shortest equivalent representation.
 */
final class BeanConnectionTest {

  /** An absolute path under the CWD must collapse to its (shorter) relative form. */
  @Test
  void absolutePathUnderCwdIsShortenedToRelative() {
    Path cwd = Path.of("").toAbsolutePath();
    Path relativeSocket = Path.of("node-app/db/preview/node.socket");
    Path absolute = cwd.resolve(relativeSocket);

    Path result = BeanConnection.shortestSocketPath(absolute);

    // Same socket inode...
    assertEquals(
        absolute.normalize(),
        result.toAbsolutePath().normalize(),
        "shortened path must resolve to the same socket");
    // ...via a strictly shorter address (the CWD prefix is dropped).
    assertTrue(
        result.toString().length() < absolute.toString().length(),
        "expected shorter than the absolute form, got: " + result);
    assertEquals(relativeSocket, result);
  }

  /** A path already given as relative is the shortest form — return it unchanged. */
  @Test
  void relativePathIsKept() {
    Path relative = Path.of("db/node.socket");
    Path result = BeanConnection.shortestSocketPath(relative);

    assertSame(relative, result);
    assertEquals(
        relative.toAbsolutePath().normalize(),
        result.toAbsolutePath().normalize(),
        "must still resolve to the same socket");
  }

  /**
   * A path outside the CWD subtree (where the relative form would be longer, e.g. {@code ../../})
   * must never be made longer — the negative case that keeps {@code /tmp}-style sockets working.
   */
  @Test
  void resultIsNeverLongerThanInput() {
    Path outside = Path.of("/var/folders/zz/deep/nested/elsewhere/bean-node.socket");
    Path result = BeanConnection.shortestSocketPath(outside);

    assertTrue(
        result.toString().length() <= outside.toString().length(),
        "shortening must never lengthen the address, got: " + result);
    assertEquals(
        outside.normalize(),
        result.toAbsolutePath().normalize(),
        "must still resolve to the same socket");
  }
}
