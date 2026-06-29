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
package com.zw3rk.bean.sentry.coordinator;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Optional;
import java.util.stream.Stream;

/**
 * A {@link BodyStore} on the local filesystem: the key {@code raw/<network>/<kind>/<idhex>} maps to
 * the path {@code <root>/raw/<network>/<kind>/<idhex>}. Writes are atomic (temp + rename), so a
 * concurrent double-PUT is safe. For the intelligence-box deployment; an R2-backed store is the
 * drop-in alternative.
 */
public final class LocalFsBodyStore implements BodyStore {

  private final Path root;

  public LocalFsBodyStore(Path root) {
    this.root = root;
    try {
      Files.createDirectories(root);
    } catch (IOException e) {
      throw new UncheckedIOException("creating body store " + root, e);
    }
  }

  private Path path(String key) {
    Path p = root.resolve(key).normalize();
    if (!p.startsWith(root)) {
      throw new IllegalArgumentException("key escapes the store root: " + key);
    }
    return p;
  }

  @Override
  public boolean has(String key) {
    return Files.exists(path(key));
  }

  @Override
  public Optional<byte[]> get(String key) {
    Path source = path(key);
    if (!Files.isRegularFile(source)) {
      return Optional.empty();
    }
    try {
      return Optional.of(Files.readAllBytes(source));
    } catch (IOException e) {
      throw new UncheckedIOException("reading body " + key, e);
    }
  }

  @Override
  public void put(String key, byte[] body) {
    Path target = path(key);
    try {
      Files.createDirectories(target.getParent());
      Path tmp = Files.createTempFile(target.getParent(), ".put", ".tmp");
      Files.write(tmp, body);
      Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
    } catch (IOException e) {
      throw new UncheckedIOException("storing body " + key, e);
    }
  }

  @Override
  public Stream<String> keys() {
    Path raw = root.resolve("raw");
    if (!Files.isDirectory(raw)) {
      return Stream.empty();
    }
    try {
      return Files.walk(raw)
          .filter(Files::isRegularFile)
          .map(p -> root.relativize(p).toString().replace('\\', '/'));
    } catch (IOException e) {
      throw new UncheckedIOException("listing body store", e);
    }
  }
}
