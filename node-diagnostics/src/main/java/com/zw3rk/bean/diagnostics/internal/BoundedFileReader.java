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

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.Objects;

/** One-descriptor, max-plus-one bounded reads for caller-controlled diagnostic inputs. */
public final class BoundedFileReader {

  private static final int BUFFER_BYTES = 64 * 1024;

  private BoundedFileReader() {}

  /**
   * Read a regular non-symbolic-link file while observing at most {@code maximum + 1} bytes.
   *
   * <p>The size decision and bytes come from the same open stream; a concurrent grow therefore
   * cannot race a separate {@code Files.size} preflight into an unbounded materialisation.
   */
  public static byte[] read(Path path, long maximum, String description) throws IOException {
    return read(path, maximum, description, () -> {});
  }

  static byte[] read(Path path, long maximum, String description, Runnable afterOpen)
      throws IOException {
    Objects.requireNonNull(path, "path");
    Objects.requireNonNull(description, "description");
    Objects.requireNonNull(afterOpen, "afterOpen");
    if (maximum < 1 || maximum >= Integer.MAX_VALUE) {
      throw new IllegalArgumentException("maximum must be in [1," + (Integer.MAX_VALUE - 1) + "]");
    }
    if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException(description + " is not a regular file: " + path);
    }

    byte[] buffer = new byte[BUFFER_BYTES];
    ByteArrayOutputStream bytes = new ByteArrayOutputStream((int) Math.min(maximum, BUFFER_BYTES));
    long observed = 0;
    try (InputStream input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
      afterOpen.run();
      while (observed <= maximum) {
        int wanted = (int) Math.min(buffer.length, maximum + 1 - observed);
        int read = input.read(buffer, 0, wanted);
        if (read < 0) {
          return bytes.toByteArray();
        }
        bytes.write(buffer, 0, read);
        observed += read;
      }
    }
    throw new IllegalArgumentException(
        description + " exceeds its byte ceiling of " + maximum + ": " + path);
  }
}
