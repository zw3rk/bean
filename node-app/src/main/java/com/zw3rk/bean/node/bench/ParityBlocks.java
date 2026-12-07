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
package com.zw3rk.bean.node.bench;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.EraHeaderPoint;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

/**
 * The block side of the parity harness: the blocks a run feeds to both drivers, the way they are
 * identified, and the two tampering helpers of the fault variants.
 */
public final class ParityBlocks {

  private ParityBlocks() {}

  /** One era-tagged block and the chain identity read from its header. */
  public record Meta(long blockNo, long slot, byte[] hash, byte[] prevHash, byte[] raw) {}

  public static Meta meta(byte[] raw) {
    BlockView view = BlockView.decode(raw);
    return new Meta(
        view.header().blockNo(),
        view.header().slot(),
        view.headerHash(),
        view.header().prevHash(),
        raw);
  }

  /** The record the {@link ChainDb} stores for a block: ns8 header, bare block bytes. */
  public static ChainDb.Block chainBlock(byte[] eraTaggedBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader();
    int arm = (int) r.readUInt();
    r.readArrayHeader();
    byte[] bareHeader = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    EraHeaderPoint p = EraHeaderPoint.fromSegwitHeader(arm, bareHeader);
    int telescopeIndex = Era.forBlockArm(arm).map(Era::telescopeIndex).orElse(arm);
    byte[] ns8 =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(telescopeIndex)
            .writeCborInCbor(bareHeader)
            .toByteArray();
    return new ChainDb.Block(
        p.blockNo(), p.slot(), p.headerHash(), p.prevHash(), ns8, eraTaggedBlock);
  }

  /**
   * The Conway blocks after the snapshot point, in chain order, read from the {@code NNNNN.chunk}
   * files of {@code dir} (the file number orders them). A block is taken once one links onto {@code
   * snapshotHash}; non-Conway blocks before that are skipped. {@code limit} 0 means all. Throws
   * {@link IllegalStateException} when no block links onto the snapshot.
   */
  public static List<byte[]> fromChunks(Path dir, byte[] snapshotHash, int limit)
      throws IOException {
    if (limit < 0) {
      // AD36: a negative limit used to mean "all blocks"; only 0 does.
      throw new IllegalArgumentException("limit must be non-negative: " + limit);
    }
    List<Path> files;
    try (var stream = Files.list(dir)) {
      files =
          stream
              .filter(p -> isChunkName(p.getFileName().toString()))
              .sorted(Comparator.comparingInt(ParityBlocks::chunkNumber))
              .toList();
    }
    if (files.isEmpty()) {
      throw new IllegalArgumentException("no .chunk files in " + dir);
    }
    List<byte[]> out = new ArrayList<>();
    boolean started = false;
    byte[] previous = snapshotHash;
    for (Path chunk : files) {
      for (ImmutableChunk.Block block : ImmutableChunk.blocks(Files.readAllBytes(chunk))) {
        BlockView view = BlockView.decode(block.raw());
        if (!view.isConway()) {
          if (started) {
            throw new IllegalStateException("non-Conway block after the snapshot in " + chunk);
          }
          continue;
        }
        if (!started) {
          if (Arrays.equals(view.header().prevHash(), snapshotHash)) {
            started = true;
          } else {
            continue;
          }
        } else if (!Arrays.equals(view.header().prevHash(), previous)) {
          // AD123: every block links onto its predecessor; a fork-mixed or gapped directory is
          // refused here, not late by the driver.
          throw new IllegalStateException(
              "block does not link onto its predecessor (gapped or forked chunk directory) in "
                  + chunk);
        }
        previous = view.headerHash();
        out.add(block.raw());
        if (limit > 0 && out.size() >= limit) {
          return out;
        }
      }
    }
    if (!started) {
      // An empty list would let the parity gate pass vacuously with zero blocks replayed (ZD67).
      throw new IllegalStateException(
          "no Conway block in " + dir + " links onto the snapshot point; wrong chunk directory?");
    }
    return out;
  }

  /**
   * True for {@code NNNNN.chunk}: a stray non-numeric {@code .chunk} name is skipped instead of
   * crashing the sort (AD37).
   */
  static boolean isChunkName(String name) {
    if (!name.endsWith(".chunk")) {
      return false;
    }
    String stem = name.substring(0, name.length() - ".chunk".length());
    return !stem.isEmpty() && stem.length() <= 9 && stem.chars().allMatch(c -> c >= '0' && c <= '9');
  }

  private static int chunkNumber(Path path) {
    String name = path.getFileName().toString();
    return Integer.parseInt(name.substring(0, name.length() - ".chunk".length()));
  }

  /**
   * A copy of {@code raw} with one byte of the transaction body area changed, so the body no longer
   * matches the {@code block_body_hash} the header commits to and the CBOR stays well formed (a
   * byte inside the first 32-byte string after the header). Null when the block has no such string
   * (an empty block).
   */
  public static byte[] tamperBody(byte[] raw) {
    byte[] header = BlockView.decode(raw).headerCbor();
    int headerAt = indexOf(raw, header, 0);
    if (headerAt < 0) {
      return null;
    }
    int from = headerAt + header.length;
    for (int i = from; i + 34 < raw.length; i++) {
      if (raw[i] == 0x58 && raw[i + 1] == 0x20) {
        byte[] copy = raw.clone();
        copy[i + 2 + 5] ^= 0x01;
        return copy;
      }
    }
    return null;
  }

  /**
   * A copy of {@code raw} with the last byte of the header changed. In a Conway header that byte is
   * the last byte of the KES signature, so the CBOR stays well formed and the header no longer
   * verifies; the header hash changes with it.
   */
  public static byte[] tamperKesSignature(byte[] raw) {
    byte[] header = BlockView.decode(raw).headerCbor();
    int headerAt = indexOf(raw, header, 0);
    if (headerAt < 0) {
      return null;
    }
    byte[] copy = raw.clone();
    copy[headerAt + header.length - 1] ^= 0x01;
    return copy;
  }

  private static int indexOf(byte[] haystack, byte[] needle, int from) {
    outer:
    for (int i = from; i + needle.length <= haystack.length; i++) {
      for (int j = 0; j < needle.length; j++) {
        if (haystack[i + j] != needle[j]) {
          continue outer;
        }
      }
      return i;
    }
    return -1;
  }
}
