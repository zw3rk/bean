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
package com.zw3rk.bean.index.cnt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.Optional;

/**
 * The <b>recommended</b> {@link Cip26TokenRegistrySource.Backend}: reads {@code
 * <mirror>/mappings/<subject>.json} from a locally-synced clone of {@code
 * cardano-foundation/cardano-token-registry}. Filesystem only — <b>no per-request egress</b>, so it
 * safely serves the query path at scale.
 *
 * <p>Keeping the mirror current (a periodic {@code git pull} / rsync on the host) is an out-of-band
 * <b>ops step</b>, not this code's responsibility — the backend just reads whatever the directory
 * holds. A missing file is a definitive "no registry entry" ({@link Optional#empty()}); the {@code
 * subject} is used verbatim as the file name (it is a validated base16 string derived from the
 * on-chain asset, never attacker-chosen free text), and a resolved path escaping the {@code
 * mappings} directory is refused defensively.
 */
public final class Cip26MirrorDirBackend implements Cip26TokenRegistrySource.Backend {

  private final Path mappingsDir;

  public Cip26MirrorDirBackend(Path mirrorRoot) {
    this.mappingsDir =
        Objects.requireNonNull(mirrorRoot, "mirrorRoot").resolve("mappings").normalize();
  }

  @Override
  public Optional<String> fetchMapping(String subject) throws IOException {
    Objects.requireNonNull(subject, "subject");
    Path file = mappingsDir.resolve(subject + ".json").normalize();
    if (!file.startsWith(mappingsDir)) {
      return Optional.empty(); // path-traversal guard (subject is base16, but be defensive)
    }
    if (!Files.isRegularFile(file)) {
      return Optional.empty(); // no mapping for this subject
    }
    return Optional.of(Files.readString(file, StandardCharsets.UTF_8));
  }
}
