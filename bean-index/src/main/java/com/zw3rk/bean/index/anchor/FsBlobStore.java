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
package com.zw3rk.bean.index.anchor;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Objects;

/**
 * A content-addressed {@link BlobStore} backed by the local filesystem: each verified anchor blob
 * is written to {@code <root>/<key>} (the key is {@code raw/<network>/meta/<hash>}). Idempotent —
 * the key is the content hash, so an already-present blob is a no-op — and crash-safe (atomic
 * temp-file move). The production R2 store swaps in behind the same interface for the cross-box
 * deploy.
 */
public final class FsBlobStore implements BlobStore {

  private final Path root;

  public FsBlobStore(Path root) {
    this.root = Objects.requireNonNull(root, "root");
  }

  @Override
  public void put(String key, byte[] content) {
    Path target = root.resolve(key);
    try {
      if (Files.exists(target)) {
        return; // content-addressed: the same key means the same bytes
      }
      Files.createDirectories(target.getParent());
      Path tmp = Files.createTempFile(target.getParent(), ".meta", ".tmp");
      Files.write(tmp, content);
      Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      throw new UncheckedIOException("storing anchor blob " + key, e);
    }
  }
}
