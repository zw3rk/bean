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
package com.zw3rk.bean.sentry.ingest;

import com.zw3rk.bean.sentry.event.RawObject;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/**
 * The MVP {@link RawObjectStore}: writes content-addressed CBOR under {@code <root>/<kind>/<sha>.cbor}
 * (e.g. {@code tx/ab….cbor}), exactly the layout an R2/S3 bucket would use (design §13) — so a
 * cut-over to object storage is a sink swap, not a re-key. Writes are atomic (temp file + atomic
 * move) so a crash never leaves a partial object. Thread-safe.
 */
public final class LocalFsObjectStore implements RawObjectStore {

  private final Path root;

  public LocalFsObjectStore(Path root) {
    try {
      Files.createDirectories(root);
      this.root = root;
    } catch (IOException e) {
      throw new UncheckedIOException("creating object store at " + root, e);
    }
  }

  @Override
  public boolean put(RawObject object) {
    Path out = root.resolve(object.key());
    if (Files.exists(out)) {
      return false; // content-addressed: already stored
    }
    try {
      Files.createDirectories(out.getParent());
      Path tmp = out.resolveSibling(out.getFileName() + ".tmp-" + UUID.randomUUID());
      Files.write(tmp, object.bytes());
      Files.move(tmp, out, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
      return true;
    } catch (IOException e) {
      throw new UncheckedIOException("storing raw object " + object.key(), e);
    }
  }
}
