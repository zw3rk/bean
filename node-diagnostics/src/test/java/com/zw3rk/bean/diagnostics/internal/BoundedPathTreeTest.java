/*
 * Copyright 2026 zw3rk pte. ltd.
 * Copyright 2026 Moritz Angermann <moritz@zw3rk.com>
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */
package com.zw3rk.bean.diagnostics.internal;

import static org.junit.jupiter.api.Assertions.assertThrows;

import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class BoundedPathTreeTest {

  @Test
  void zeroByteFileForestCannotEvadeTheEntryCeiling(@TempDir Path dir) throws Exception {
    Files.createFile(dir.resolve("a"));
    Files.createFile(dir.resolve("b"));

    assertThrows(
        IllegalArgumentException.class,
        () -> BoundedPathTree.require(dir, 1024, 1, "immutable-db"));
  }

  @Test
  void rejectsASymbolicLinkInsideTheInputTree(@TempDir Path dir) throws Exception {
    Path target = Files.createFile(dir.resolve("target"));
    Files.createSymbolicLink(dir.resolve("alias"), target);

    assertThrows(
        IllegalArgumentException.class,
        () -> BoundedPathTree.require(dir, 1024, 10, "immutable-db"));
  }
}
