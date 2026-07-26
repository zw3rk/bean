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

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;

/** NOFOLLOW byte-and-entry preflight for caller-vouched offline input trees. */
final class BoundedPathTree {

  private BoundedPathTree() {}

  static void require(Path root, long maximumBytes, long maximumEntries, String description)
      throws IOException {
    if (maximumBytes < 1 || maximumEntries < 1) {
      throw new IllegalArgumentException("tree ceilings must be positive");
    }
    if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) {
      throw new IllegalArgumentException(description + " is not a regular directory: " + root);
    }
    long bytes = 0;
    long entries = 0;
    try (var paths = Files.walk(root)) {
      var iterator = paths.iterator();
      while (iterator.hasNext()) {
        Path path = iterator.next();
        if (!path.equals(root)) {
          if (entries >= maximumEntries) {
            throw new IllegalArgumentException(
                description + " exceeds its entry ceiling of " + maximumEntries);
          }
          entries++;
        }
        BasicFileAttributes attributes =
            Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (attributes.isSymbolicLink()) {
          throw new IllegalArgumentException(
              description + " contains a symbolic link: " + root.relativize(path));
        }
        if (attributes.isRegularFile()) {
          if (attributes.size() > maximumBytes - bytes) {
            throw new IllegalArgumentException(
                description + " exceeds its byte ceiling of " + maximumBytes);
          }
          bytes += attributes.size();
        }
      }
    }
  }
}
