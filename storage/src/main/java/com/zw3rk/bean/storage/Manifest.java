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
package com.zw3rk.bean.storage;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.List;

/**
 * The durable list of live {@link UtxoRun}s for a {@link LsmUtxoStore} — its single source of
 * truth. It records, newest-first, each run's name, level and slot range, plus the next run
 * sequence and the highest flushed slot. It is rewritten atomically (temp file + {@code
 * ATOMIC_MOVE}) on every flush and compaction, so it is always consistent: a crash leaves either
 * the old or the new manifest, and on open any run file <i>not</i> named by the manifest is a
 * half-written orphan to be discarded (ADR-0022 Stage 3). This makes the rename the commit point
 * for both flush and compaction.
 */
record Manifest(long nextRunSeq, long highestFlushedSlot, List<Entry> runs) {

  static final String FILE = "MANIFEST";

  private static final int MAGIC = 0x424D414E; // "BMAN"
  private static final int VERSION = 1;

  /** A run's persisted metadata (the open handle is held separately at runtime). */
  record Entry(String name, int level, long minSlot, long maxSlot, long entryCount) {}

  /** Write the manifest to {@code dir/MANIFEST} atomically (temp + fsync + atomic rename). */
  void write(Path dir) throws IOException {
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    try (DataOutputStream out = new DataOutputStream(bos)) {
      out.writeInt(MAGIC);
      out.writeInt(VERSION);
      out.writeLong(nextRunSeq);
      out.writeLong(highestFlushedSlot);
      out.writeInt(runs.size());
      for (Entry e : runs) {
        out.writeInt(e.level());
        out.writeLong(e.minSlot());
        out.writeLong(e.maxSlot());
        out.writeLong(e.entryCount());
        byte[] name = e.name().getBytes(StandardCharsets.UTF_8);
        out.writeShort(name.length);
        out.write(name);
      }
    }
    Path tmp = dir.resolve(FILE + ".tmp");
    try (FileChannel ch =
        FileChannel.open(
            tmp,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING)) {
      ch.write(java.nio.ByteBuffer.wrap(bos.toByteArray()));
      ch.force(true);
    }
    Files.move(
        tmp,
        dir.resolve(FILE),
        StandardCopyOption.ATOMIC_MOVE,
        StandardCopyOption.REPLACE_EXISTING);
  }

  /** Read {@code dir/MANIFEST}, or empty if it does not exist (a fresh store). */
  static Manifest read(Path dir) throws IOException {
    Path file = dir.resolve(FILE);
    if (!Files.isRegularFile(file)) {
      return new Manifest(0, -1, List.of());
    }
    try (DataInputStream in = new DataInputStream(Files.newInputStream(file))) {
      int magic = in.readInt();
      int version = in.readInt();
      if (magic != MAGIC || version != VERSION) {
        throw new StorageException("manifest " + file + " bad header: " + magic + "/" + version);
      }
      long nextRunSeq = in.readLong();
      long highestFlushedSlot = in.readLong();
      int count = in.readInt();
      List<Entry> runs = new ArrayList<>(count);
      for (int i = 0; i < count; i++) {
        int level = in.readInt();
        long minSlot = in.readLong();
        long maxSlot = in.readLong();
        long entryCount = in.readLong();
        int nameLen = in.readUnsignedShort();
        byte[] name = new byte[nameLen];
        in.readFully(name);
        runs.add(
            new Entry(
                new String(name, StandardCharsets.UTF_8), level, minSlot, maxSlot, entryCount));
      }
      return new Manifest(nextRunSeq, highestFlushedSlot, runs);
    }
  }
}
