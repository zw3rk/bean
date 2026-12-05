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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.lang.reflect.Field;
import java.nio.ByteBuffer;
import java.nio.MappedByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.ReadableByteChannel;
import java.nio.channels.WritableByteChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class ImmutableDbPruneCloseFailureTest {
  @Test
  void closeFailureCommitsAccountingAndRetainsOldestUnlinkFence(@TempDir Path dir)
      throws Exception {
    SealPolicy policy = new SealPolicy(40, 0, 0);
    try (ImmutableDb db = new ImmutableDb(dir, policy)) {
      for (int i = 0; i < 4; i++) {
        db.append(i, i, hash(i), new byte[] {1}, new byte[] {2});
      }
      Segment oldest = db.segmentForTest(0);
      // Install a channel whose close-time metadata force throws a non-interrupt IOException (E43
      // intentionally treats a closed channel as an interrupted reader rather than a force error).
      Field channelField = Segment.class.getDeclaredField("channel");
      channelField.setAccessible(true);
      FileChannel previous = (FileChannel) channelField.get(oldest);
      if (previous != null) {
        previous.close();
      }
      channelField.set(oldest, failingForceChannel(segmentFile(dir, 0)));

      assertThrows(StorageException.class, () -> db.pruneBelow(3));
      assertEquals(3, db.size(), "the removed segment is counted even when close throws");
      assertTrue(db.get(hash(0)).isEmpty());
      assertEquals(1, db.next(null).orElseThrow().blockNo());
      assertEquals(3, db.tip().orElseThrow().blockNo());
      assertTrue(Files.exists(segmentFile(dir, 0)));
      try (AutoCloseable hook =
          RollbackUtxoStoreSupport.runAtForTest(
              RollbackUtxoStoreSupport.FaultPoint.IMMUTABLE_SEGMENT_UNLINK,
              () -> {
                throw new StorageException("unlink still unavailable");
              })) {
        assertThrows(StorageException.class, () -> db.pruneBelow(3));
      }
      assertEquals(3, db.size(), "retry must not remove younger segments before the oldest unlink");
      assertTrue(db.get(hash(1)).isPresent());
      assertTrue(Files.exists(segmentFile(dir, 1)));
      assertEquals(2, db.pruneBelow(3));
      assertEquals(1, db.size());
      for (int i = 0; i < 3; i++) {
        assertFalse(Files.exists(segmentFile(dir, i)));
      }
    }
    try (ImmutableDb reopened = new ImmutableDb(dir, policy)) {
      assertEquals(1, reopened.size());
      assertEquals(3, reopened.tip().orElseThrow().blockNo());
      assertTrue(reopened.get(hash(3)).isPresent());
    }
  }

  private static byte[] hash(int n) {
    byte[] hash = new byte[32];
    hash[31] = (byte) n;
    return hash;
  }

  private static Path segmentFile(Path dir, int id) {
    return dir.resolve(String.format(Locale.ROOT, "seg-%08d.dat", id));
  }

  private static FileChannel failingForceChannel(Path path) throws IOException {
    FileChannel delegate = FileChannel.open(path);
    return new FileChannel() {
      @Override
      public void force(boolean metaData) throws IOException {
        throw new IOException("injected close force failure");
      }

      @Override
      protected void implCloseChannel() throws IOException {
        delegate.close();
      }

      @Override
      public int read(ByteBuffer dst) throws IOException {
        return delegate.read(dst);
      }

      @Override
      public long read(ByteBuffer[] dsts, int offset, int length) throws IOException {
        return delegate.read(dsts, offset, length);
      }

      @Override
      public int read(ByteBuffer dst, long position) throws IOException {
        return delegate.read(dst, position);
      }

      @Override
      public int write(ByteBuffer src) throws IOException {
        return delegate.write(src);
      }

      @Override
      public long write(ByteBuffer[] srcs, int offset, int length) throws IOException {
        return delegate.write(srcs, offset, length);
      }

      @Override
      public int write(ByteBuffer src, long position) throws IOException {
        return delegate.write(src, position);
      }

      @Override
      public long position() throws IOException {
        return delegate.position();
      }

      @Override
      public FileChannel position(long newPosition) throws IOException {
        delegate.position(newPosition);
        return this;
      }

      @Override
      public long size() throws IOException {
        return delegate.size();
      }

      @Override
      public FileChannel truncate(long size) throws IOException {
        delegate.truncate(size);
        return this;
      }

      @Override
      public long transferTo(long position, long count, WritableByteChannel target)
          throws IOException {
        return delegate.transferTo(position, count, target);
      }

      @Override
      public long transferFrom(ReadableByteChannel src, long position, long count)
          throws IOException {
        return delegate.transferFrom(src, position, count);
      }

      @Override
      public MappedByteBuffer map(MapMode mode, long position, long size) throws IOException {
        return delegate.map(mode, position, size);
      }

      @Override
      public FileLock lock(long position, long size, boolean shared) throws IOException {
        return delegate.lock(position, size, shared);
      }

      @Override
      public FileLock tryLock(long position, long size, boolean shared) throws IOException {
        return delegate.tryLock(position, size, shared);
      }
    };
  }
}
