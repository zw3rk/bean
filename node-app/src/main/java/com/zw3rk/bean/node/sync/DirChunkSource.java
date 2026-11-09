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
package com.zw3rk.bean.node.sync;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

/**
 * A {@link ChunkSource} backed by a local directory of cardano-node ImmutableDB {@code *.chunk}
 * files (the {@code immutable/} directory). The turbo bulk sync over a local mirror — and the
 * clean, network-free way to benchmark the validate pipeline (chunk → sharded validate → store)
 * without the ChainSync header protocol in the way. Chunks are ordered by their numeric file name.
 */
public final class DirChunkSource implements ChunkSource {

  private final List<Path> chunks;

  public DirChunkSource(Path immutableDir) {
    try (var s = Files.list(immutableDir)) {
      this.chunks =
          s.filter(p -> isChunkFileName(p.getFileName().toString()))
              .sorted(java.util.Comparator.comparingLong(DirChunkSource::chunkNo))
              .toList();
    } catch (IOException e) {
      throw new UncheckedIOException("listing chunk dir " + immutableDir, e);
    }
  }

  /**
   * ZD212: a chunk file is {@code <digits>.chunk}. Any other {@code *.chunk} name (a stray editor
   * copy, a partial download) is not a chunk and is ignored rather than crashing the constructor.
   */
  static boolean isChunkFileName(String name) {
    return name.matches("[0-9]{1,18}\\.chunk");
  }

  private static long chunkNo(Path p) {
    String name = p.getFileName().toString();
    return Long.parseLong(name.substring(0, name.length() - ".chunk".length()));
  }

  @Override
  public long chunkCount() {
    return chunks.size();
  }

  @Override
  public byte[] fetchChunk(long index) {
    // A chunk is served under its own file number, never its list position: a directory without
    // chunk 0 (or with a gap) must not pass a later file off as an earlier chunk.
    if (index < 0 || index >= chunks.size() || chunkNo(chunks.get((int) index)) != index) {
      throw new IllegalStateException(
          "chunk " + index + " is not in the directory (missing or numbering gap)");
    }
    Path file = chunks.get((int) index);
    try {
      return Files.readAllBytes(file);
    } catch (IOException e) {
      throw new UncheckedIOException("reading chunk " + file, e);
    }
  }
}
