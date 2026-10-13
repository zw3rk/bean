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
package com.zw3rk.bean.node.replay;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.Optional;
import java.util.zip.CRC32C;

/**
 * The UTxO of a {@link MultiEraReplay} fold on disk, so that a restarted import does not begin with
 * an empty UTxO (C7). One file: a header that names the stored block the fold stood at, the fold's
 * outputs, and a checksum.
 *
 * <pre>
 *   magic "BNFC" (4) · version (4) · tip block number (8) · tip slot (8) · tip header hash (32)
 *   · entry bytes (4) · entry count (8)
 *   · entries: tx id (32) · output index (8) · coin (8) [· payment credential (29)]
 *   · CRC-32C of everything before it (8)
 * </pre>
 *
 * <p>An entry is 48 bytes, or 77 when the fold keeps each output's payment credential (the
 * required-witness rule, {@link FoldWitnessRule}). A fold that needs the credentials does not start
 * from a checkpoint without them; a fold that does not need them reads either.
 *
 * <p>All integers are big-endian. The file is written beside its final name and moved into place
 * after it is forced to disk, so a reader sees the previous checkpoint or the new one, never a part
 * of one. A file that is short, has another magic or version, or fails its checksum is
 * <b>absent</b> for the caller ({@link #readTip} and {@link #load} return empty): the caller then
 * rebuilds the fold from the stored blocks. The checksum guards against a torn or decayed file. It
 * is not an authentication: the file is the operator's own state, like the store it sits beside.
 *
 * <p>The checkpoint says nothing about whether its tip is on the caller's chain: the caller
 * compares {@link Tip} with its store before it loads.
 */
public final class FoldCheckpoint {

  private FoldCheckpoint() {}

  private static final int MAGIC = 0x424E4643; // "BNFC"
  private static final int VERSION = 1;
  private static final int HEADER_BYTES = 4 + 4 + 8 + 8 + 32 + 4 + 8;
  private static final int COIN_ENTRY_BYTES = 32 + 8 + 8;
  private static final int CREDENTIAL_ENTRY_BYTES = COIN_ENTRY_BYTES + CoinUtxoMap.CREDENTIAL_BYTES;
  private static final int BUFFER_BYTES = 4 << 20;

  /** The stored block a checkpoint was taken at: the fold holds every block up to and with it. */
  public record Tip(long blockNo, long slot, byte[] hash) {
    public Tip {
      if (hash.length != 32) {
        throw new IllegalArgumentException("a header hash is 32 bytes, got " + hash.length);
      }
      hash = hash.clone();
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }
  }

  /**
   * Write the fold's outputs as the checkpoint at {@code tip}, replacing {@code file}.
   *
   * @throws UncheckedIOException if the file cannot be written; an older checkpoint stays in place
   */
  public static void write(Path file, Tip tip, MultiEraReplay replay) {
    Path partial = file.resolveSibling(file.getFileName() + ".partial");
    try (FileChannel out =
        FileChannel.open(
            partial,
            StandardOpenOption.CREATE,
            StandardOpenOption.WRITE,
            StandardOpenOption.TRUNCATE_EXISTING)) {
      CRC32C crc = new CRC32C();
      ByteBuffer buf = ByteBuffer.allocate(BUFFER_BYTES);
      boolean credentials = replay.requiresWitnesses();
      int entryBytes = credentials ? CREDENTIAL_ENTRY_BYTES : COIN_ENTRY_BYTES;
      buf.putInt(MAGIC).putInt(VERSION).putLong(tip.blockNo()).putLong(tip.slot());
      buf.put(tip.hash()).putInt(entryBytes).putLong(replay.utxoSize());
      long[] written = {0};
      replay.forEachUtxoWithCredential(
          (txId, index, coin, credential) -> {
            if (buf.remaining() < entryBytes) {
              drain(out, buf, crc);
            }
            buf.put(txId).putLong(index).putLong(coin);
            if (credentials) {
              buf.put(credential);
            }
            written[0]++;
          });
      if (written[0] != replay.utxoSize()) {
        throw new IllegalStateException(
            "the fold changed while its checkpoint was written: "
                + written[0]
                + " outputs visited, "
                + replay.utxoSize()
                + " held");
      }
      drain(out, buf, crc);
      buf.putLong(crc.getValue()).flip();
      while (buf.hasRemaining()) {
        out.write(buf);
      }
      out.force(true);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot write the fold checkpoint " + partial, e);
    }
    try {
      Files.move(
          partial, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      throw new UncheckedIOException("cannot move the fold checkpoint into place: " + file, e);
    }
  }

  private static void drain(FileChannel out, ByteBuffer buf, CRC32C crc) {
    buf.flip();
    crc.update(buf.duplicate());
    try {
      while (buf.hasRemaining()) {
        out.write(buf);
      }
    } catch (IOException e) {
      throw new UncheckedIOException("cannot write the fold checkpoint", e);
    }
    buf.clear();
  }

  /**
   * The block a checkpoint file stands at, or empty when there is no usable file (see the class
   * comment). Reads the whole file once to check it, and keeps none of it.
   */
  public static Optional<Tip> readTip(Path file) {
    return read(file, null, false);
  }

  /**
   * As {@link #readTip(Path)}, for {@code replay}: a checkpoint of coins only is also absent for a
   * fold that applies the required-witness rule, which needs every output's credential.
   */
  public static Optional<Tip> readTip(Path file, MultiEraReplay replay) {
    return read(file, null, replay.requiresWitnesses());
  }

  /**
   * Put the checkpoint's outputs into {@code replay} and return the block it stands at, or return
   * empty and put nothing when there is no usable file. The file is checked in full first, so a
   * damaged file never leaves a part of itself in the fold.
   */
  public static Optional<Tip> load(Path file, MultiEraReplay replay) {
    if (read(file, null, replay.requiresWitnesses()).isEmpty()) {
      return Optional.empty();
    }
    return read(file, replay, replay.requiresWitnesses());
  }

  /** One pass over the file: checks it, and with {@code into} also puts its outputs. */
  private static Optional<Tip> read(Path file, MultiEraReplay into, boolean wantCredentials) {
    if (!Files.isRegularFile(file)) {
      return Optional.empty();
    }
    try (FileChannel in = FileChannel.open(file, StandardOpenOption.READ)) {
      long size = in.size();
      if (size < HEADER_BYTES + Long.BYTES) {
        return Optional.empty();
      }
      CRC32C crc = new CRC32C();
      ByteBuffer header = ByteBuffer.allocate(HEADER_BYTES);
      if (!fill(in, header)) {
        return Optional.empty();
      }
      crc.update(header.duplicate());
      if (header.getInt() != MAGIC || header.getInt() != VERSION) {
        return Optional.empty();
      }
      long blockNo = header.getLong();
      long slot = header.getLong();
      byte[] hash = new byte[32];
      header.get(hash);
      int entryBytes = header.getInt();
      long count = header.getLong();
      if ((entryBytes != COIN_ENTRY_BYTES && entryBytes != CREDENTIAL_ENTRY_BYTES)
          || count < 0
          || count > (size - HEADER_BYTES - Long.BYTES) / entryBytes
          || size != HEADER_BYTES + count * entryBytes + Long.BYTES) {
        return Optional.empty();
      }
      boolean credentials = entryBytes == CREDENTIAL_ENTRY_BYTES;
      if (wantCredentials && !credentials) {
        return Optional.empty(); // a fold that needs each output's credential cannot start here
      }
      ByteBuffer buf = ByteBuffer.allocate(BUFFER_BYTES - BUFFER_BYTES % entryBytes);
      byte[] txId = new byte[32];
      byte[] credential = new byte[CoinUtxoMap.CREDENTIAL_BYTES];
      for (long left = count; left > 0; ) {
        buf.clear().limit((int) Math.min(buf.capacity(), left * entryBytes));
        if (!fill(in, buf)) {
          return Optional.empty();
        }
        crc.update(buf.duplicate());
        left -= buf.remaining() / entryBytes;
        while (buf.hasRemaining()) {
          buf.get(txId);
          long index = buf.getLong();
          long coin = buf.getLong();
          if (credentials) {
            buf.get(credential);
          }
          if (into != null) {
            into.seedOutputWithCredential(txId, index, coin, credentials ? credential : null);
          }
        }
      }
      ByteBuffer trailer = ByteBuffer.allocate(Long.BYTES);
      if (!fill(in, trailer) || trailer.getLong() != crc.getValue()) {
        return Optional.empty();
      }
      return Optional.of(new Tip(blockNo, slot, hash));
    } catch (IOException e) {
      throw new UncheckedIOException("cannot read the fold checkpoint " + file, e);
    }
  }

  /** Fill {@code buf} to its limit and flip it; false when the file ends first. */
  private static boolean fill(FileChannel in, ByteBuffer buf) throws IOException {
    while (buf.hasRemaining()) {
      if (in.read(buf) < 0) {
        return false;
      }
    }
    buf.flip();
    return true;
  }
}
