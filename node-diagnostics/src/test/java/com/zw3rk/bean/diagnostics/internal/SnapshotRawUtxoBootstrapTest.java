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

final class SnapshotRawUtxoBootstrapTest {

  @Test
  void rejectsOversizedTablesUsingTheOpenedChannelSize(@TempDir Path dir) throws Exception {
    Path tables = Files.write(dir.resolve("tables"), new byte[5]);

    assertThrows(
        IllegalArgumentException.class,
        () -> SnapshotRawUtxoBootstrap.fromTables(tables, 0, dir.resolve("raw"), 4));
  }

  @Test
  void rejectsSymbolicLinkTablesAtOpen(@TempDir Path dir) throws Exception {
    Path target = Files.write(dir.resolve("real-tables"), new byte[] {(byte) 0x81, (byte) 0xa0});
    Path alias = Files.createSymbolicLink(dir.resolve("tables"), target);

    assertThrows(
        java.io.IOException.class,
        () -> SnapshotRawUtxoBootstrap.fromTables(alias, 0, dir.resolve("raw"), 1024));
  }
}
