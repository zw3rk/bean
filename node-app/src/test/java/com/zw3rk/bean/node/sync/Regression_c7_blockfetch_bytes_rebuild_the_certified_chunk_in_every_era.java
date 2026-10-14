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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetch;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchMessage;
import com.zw3rk.bean.node.mithril.ImmutableBlock;
import com.zw3rk.bean.node.mithril.ImmutableChunkInfo;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import com.zw3rk.bean.node.mithril.MithrilImmutableDigester;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * C7, option 1B, the one link the import residue design could not establish (its §5): the bytes a
 * peer serves over BlockFetch, as the peer tool stores them, rebuild the certified chunk files, in
 * every era of mainnet.
 *
 * <p>What a cardano-node serves: {@code blockFetchServer} streams {@code
 * getSerialisedBlockWithPoint} (ouroboros-consensus {@code 0ce94ef21}, {@code
 * MiniProtocol/BlockFetch/Server.hs:84-85}), {@code Serialised <$> GetRawBlock} ({@code
 * Storage/ChainDB/API.hs:665-667}): the block's byte range of the chunk file, located by its {@code
 * .secondary} entry ({@code Storage/ImmutableDB/Impl/Iterator.hs:638}), sent as {@code
 * Serialise.encode} of that {@code Serialised}, which is CBOR tag 24 over the bytes ({@code
 * HardFork/Combinator/Serialisation/SerialiseNodeToNode.hs:136-140}). The test cuts each real chunk
 * at its {@code .secondary} offsets exactly so, sends each piece through bean's own BlockFetch
 * message codec and {@link FromGenesisSync#unwrap}, the path the tool stores, and rebuilds the trio
 * with {@link CertifiedChunkStore#immutableBlock} and {@link MithrilImmutableDigester}. All three
 * files must equal the real ones and the certified digests.
 *
 * <p>Ledger rule the certified chunk stands for: the Byron body proof ({@code
 * eras/byron/ledger/impl/src/Cardano/Chain/Block/Validation.hs:307-336}, {@code :375}, identical at
 * the pin {@code a8202cd7f3} and the relays' cardano-ledger-conway-1.22.1.0) and the BBODY body
 * hash ({@code eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Bbody.hs:288} pin, {@code
 * :227-240} relays) bind every body byte to its header; the certified chunk binds every byte of the
 * chain.
 *
 * <p><b>Local only, real data, never committed.</b> Opt-in like the other real-data gates: {@code
 * -Dcardano.bean.mithril.realdata.dir=<dir>} with {@code b162-real-chunks/} holding mainnet chunks
 * {@code 00000}, {@code 00001} (Byron, with EBBs), {@code 00209} (Shelley), {@code 00800}
 * (Allegra), {@code 01100} (Mary), {@code 02026} (Alonzo), {@code 03618} (Babbage), {@code 09220}
 * (Conway), each as {@code .chunk}/{@code .primary}/{@code .secondary} from the public Mithril CDN,
 * and the aggregator's digest list as {@code digests.json}. Skipped when absent.
 */
final class Regression_c7_blockfetch_bytes_rebuild_the_certified_chunk_in_every_era {

  static final String PROPERTY = "cardano.bean.mithril.realdata.dir";
  static final String DIR = System.getProperty(PROPERTY);
  static final Path DATA =
      DIR == null || DIR.isBlank() ? null : Path.of(DIR).resolve("b162-real-chunks");
  static final ImmutableChunkInfo MAINNET = ImmutableChunkInfo.forNetwork("mainnet");

  @ParameterizedTest(name = "chunk {0} ({1})")
  @CsvSource({
    "0, Byron, 0 1",
    "1, Byron, 0 1",
    "209, Shelley, 2",
    "800, Allegra, 3",
    "1100, Mary, 4",
    "2026, Alonzo, 5",
    "3618, Babbage, 6",
    "9220, Conway, 7"
  })
  void servedBytesRebuildTheCertifiedChunk(long chunkNo, String era, String arms)
      throws IOException {
    assumeTrue(DATA != null, "opt-in: set -D" + PROPERTY + "=<dir> (see the class doc)");
    Path chunkFile = DATA.resolve(MithrilImmutableDigester.fileName(chunkNo, "chunk"));
    assumeTrue(Files.exists(chunkFile), "real chunk " + chunkNo + " not present under " + DATA);
    byte[] chunk = Files.readAllBytes(chunkFile);
    byte[] primary =
        Files.readAllBytes(DATA.resolve(MithrilImmutableDigester.fileName(chunkNo, "primary")));
    byte[] secondary =
        Files.readAllBytes(DATA.resolve(MithrilImmutableDigester.fileName(chunkNo, "secondary")));

    List<byte[]> stored = new ArrayList<>();
    Set<Integer> seen = new TreeSet<>();
    for (byte[] piece : servedPieces(chunk, secondary)) {
      byte[] bare = asStored(piece);
      assertArrayEquals(piece, bare, "the stored bytes are the chunk item");
      stored.add(bare);
      seen.add(arm(bare));
    }
    Set<Integer> expected = new TreeSet<>();
    for (String a : arms.split(" ")) {
      expected.add(Integer.parseInt(a));
    }
    assertEquals(expected, seen, era + ": the chunk holds the era's blocks");

    List<ImmutableBlock> blocks = new ArrayList<>();
    for (byte[] b : stored) {
      blocks.add(CertifiedChunkStore.immutableBlock(b, MAINNET));
    }
    ImmutableFileReconstructor.Trio trio =
        new MithrilImmutableDigester(MAINNET).reconstructChunk(chunkNo, blocks, true);
    assertArrayEquals(chunk, trio.chunk(), era + " .chunk");
    assertArrayEquals(primary, trio.primary(), era + " .primary");
    assertArrayEquals(secondary, trio.secondary(), era + " .secondary");
    digests().requireTrio(chunkNo, trio);
  }

  static CertifiedChunkDigests digests() throws IOException {
    // The list as the aggregator served it (2026-10-04); its certification is CertifiedRoots' part.
    return CertifiedChunkDigests.certify(
        Files.readAllBytes(DATA.resolve("digests.json")), json -> {});
  }

  /**
   * The chunk cut as a cardano-node's BlockFetch server reads it: each block is the byte range from
   * its {@code .secondary} {@code blockOffset} to the next one's (the last to the end of the file).
   */
  static List<byte[]> servedPieces(byte[] chunk, byte[] secondary) {
    int entries = secondary.length / ImmutableFileReconstructor.SECONDARY_ENTRY_SIZE;
    ByteBuffer idx = ByteBuffer.wrap(secondary);
    List<byte[]> out = new ArrayList<>(entries);
    ByteArrayOutputStream all = new ByteArrayOutputStream(chunk.length);
    for (int i = 0; i < entries; i++) {
      long from = idx.getLong(i * ImmutableFileReconstructor.SECONDARY_ENTRY_SIZE);
      long to =
          i + 1 < entries
              ? idx.getLong((i + 1) * ImmutableFileReconstructor.SECONDARY_ENTRY_SIZE)
              : chunk.length;
      byte[] piece = Arrays.copyOfRange(chunk, (int) from, (int) to);
      out.add(piece);
      all.writeBytes(piece);
    }
    assertArrayEquals(chunk, all.toByteArray(), "the pieces are the whole chunk");
    return out;
  }

  /** {@code piece} sent as a BlockFetch MsgBlock and received the way the peer tool stores it. */
  static byte[] asStored(byte[] piece) {
    byte[] wire = BlockFetch.block(piece);
    BlockFetchMessage m = BlockFetch.decode(new CborReader(MemorySegment.ofArray(wire)));
    return FromGenesisSync.unwrap(((BlockFetchMessage.Block) m).raw());
  }

  static int arm(byte[] eraTaggedBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(eraTaggedBlock));
    r.readArrayHeader();
    return (int) r.readUInt();
  }
}
