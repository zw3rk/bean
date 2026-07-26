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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class BoundedFileReaderTest {

  @Test
  void readsThroughOneBoundedStreamAndRejectsTheMaxPlusOneByte(@TempDir Path dir) throws Exception {
    Path exact = Files.write(dir.resolve("exact"), new byte[] {1, 2, 3, 4});
    Path oversized = Files.write(dir.resolve("oversized"), new byte[] {1, 2, 3, 4, 5});

    assertArrayEquals(new byte[] {1, 2, 3, 4}, BoundedFileReader.read(exact, 4, "test input"));
    assertThrows(
        IllegalArgumentException.class, () -> BoundedFileReader.read(oversized, 4, "test input"));
  }

  @Test
  void rejectsAFileThatGrowsAfterTheBoundedStreamIsOpened(@TempDir Path dir) throws Exception {
    Path growing = Files.write(dir.resolve("growing"), new byte[] {1, 2, 3, 4});

    assertThrows(
        IllegalArgumentException.class,
        () ->
            BoundedFileReader.read(
                growing,
                4,
                "growing input",
                () -> {
                  try {
                    Files.write(growing, new byte[] {5}, StandardOpenOption.APPEND);
                  } catch (java.io.IOException failure) {
                    throw new UncheckedIOException(failure);
                  }
                }));
  }

  @Test
  void rejectsSymbolicLinks(@TempDir Path dir) throws Exception {
    Path target = Files.write(dir.resolve("target"), new byte[] {1});
    Path alias = Files.createSymbolicLink(dir.resolve("alias"), target);

    assertThrows(
        IllegalArgumentException.class, () -> BoundedFileReader.read(alias, 10, "test input"));
  }
}
