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

import static com.zw3rk.bean.node.sync.Regression_c7_blockfetch_bytes_rebuild_the_certified_chunk_in_every_era.DATA;
import static com.zw3rk.bean.node.sync.Regression_c7_blockfetch_bytes_rebuild_the_certified_chunk_in_every_era.MAINNET;
import static com.zw3rk.bean.node.sync.Regression_c7_blockfetch_bytes_rebuild_the_certified_chunk_in_every_era.PROPERTY;
import static com.zw3rk.bean.node.sync.Regression_c7_blockfetch_bytes_rebuild_the_certified_chunk_in_every_era.arm;
import static com.zw3rk.bean.node.sync.Regression_c7_blockfetch_bytes_rebuild_the_certified_chunk_in_every_era.asStored;
import static com.zw3rk.bean.node.sync.Regression_c7_blockfetch_bytes_rebuild_the_certified_chunk_in_every_era.digests;
import static com.zw3rk.bean.node.sync.Regression_c7_blockfetch_bytes_rebuild_the_certified_chunk_in_every_era.servedPieces;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.node.mithril.ImmutableBlock;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import com.zw3rk.bean.node.mithril.MithrilImmutableDigester;
import com.zw3rk.bean.node.mithril.history.GenesisAnchors;
import com.zw3rk.bean.node.replay.GenesisFoldSeed;
import com.zw3rk.bean.node.replay.MultiEraReplay;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * X30: on the peer tool, a Byron block's body is bound to its header by the certified chunk. A
 * Byron body swapped under its genuine header keeps the header hash, so the chain link holds, and
 * the store checks Byron's body proof nowhere (its body-hash check covers the Shelley-family arms
 * only); the fold then judged the swapped body. The swapped body changes the chunk file, so the
 * chunk is refused before it is stored. No separate body-proof check is added: the chunk digest
 * covers every byte of every Byron block, EBBs included.
 *
 * <p>The Haskell rule the certified chunk stands for: {@code validateHeaderMatchesBody} / {@code
 * validateBlockProofs}, run by {@code updateBody} ({@code
 * eras/byron/ledger/impl/src/Cardano/Chain/Block/Validation.hs:307-336}, {@code :375-376}, {@code
 * ChainValidationProofValidationError}) at the pin cardano-ledger {@code a8202cd7f3}; the file is
 * identical at the relays' cardano-ledger-conway-1.22.1.0.
 */
final class Regression_x30_peer_tool_refuses_a_byron_body_swapped_under_its_header {

  private static final byte[] GENESIS = SyntheticConwayChain.filled(32, 0x5F);

  /**
   * As {@link SyntheticByronChain#main}, with another body: the same header (so the same hash and
   * chain link) over the update-payload slot set to {@code 1}.
   */
  static byte[] mainWithAnotherBody(long epoch, long slotInEpoch, byte[] prevHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(1)
        .writeArrayHeader(3)
        .writeArrayHeader(5) // header, as SyntheticByronChain.main writes it
        .writeUInt(SyntheticByronChain.MAGIC)
        .writeBytes(prevHash)
        .writeEncoded(SyntheticByronChain.mainBodyProof(0)) // the genuine block's proof
        .writeArrayHeader(4)
        .writeArrayHeader(2)
        .writeUInt(epoch)
        .writeUInt(slotInEpoch)
        .writeBytes(SyntheticConwayChain.filled(64, 0x0C))
        .writeArrayHeader(1)
        .writeUInt(1)
        .writeBytes(SyntheticConwayChain.filled(64, 0x0D))
        .writeEncoded(SyntheticByronChain.mainExtraData())
        .writeArrayHeader(4) // the body, swapped
        .writeArrayHeader(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(0)
        .toByteArray();
  }

  @Test
  void aByronBodySwappedUnderItsHeaderIsRefusedBeforeItIsStored(@TempDir Path dir)
      throws IOException {
    List<byte[]> c0 =
        Regression_c7_peer_tool_stores_only_certified_chunks.byronChunk(0, 2, GENESIS);
    List<byte[]> c1 =
        Regression_c7_peer_tool_stores_only_certified_chunks.byronChunk(
            1, 1, Regression_c7_peer_tool_stores_only_certified_chunks.hashOfLast(c0));
    byte[] swapped = mainWithAnotherBody(0, 2, ChainStore.headerHashOf(c0.get(1)));
    assertArrayEquals(
        ChainStore.headerHashOf(c0.get(2)),
        ChainStore.headerHashOf(swapped),
        "the header, its hash and the chain link are those of the genuine block");
    assertTrue(!Arrays.equals(c0.get(2), swapped), "only the body differs");

    List<byte[]> served = new ArrayList<>(List.of(c0.get(0), c0.get(1), swapped));
    served.addAll(c1);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      CertifiedChunkStore store =
          Regression_c7_peer_tool_stores_only_certified_chunks.store(
              db,
              Regression_c7_peer_tool_stores_only_certified_chunks.list(
                  Regression_c7_peer_tool_stores_only_certified_chunks.chunks(0, c0, 1, c1)));
      CertifiedChunkDigests.NotCertified refused =
          assertThrows(CertifiedChunkDigests.NotCertified.class, () -> store.applyAndStore(served));
      assertEquals(0, refused.chunkNo());
      assertTrue(refused.getMessage().contains("00000.chunk"), refused.getMessage());
      assertEquals(0, db.size(), "the swapped body never reaches the store");
    }
  }

  @Test
  void theGenuineByronChunkIsStored(@TempDir Path dir) throws IOException {
    List<byte[]> c0 =
        Regression_c7_peer_tool_stores_only_certified_chunks.byronChunk(0, 2, GENESIS);
    List<byte[]> c1 =
        Regression_c7_peer_tool_stores_only_certified_chunks.byronChunk(
            1, 1, Regression_c7_peer_tool_stores_only_certified_chunks.hashOfLast(c0));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      CertifiedChunkStore store =
          new CertifiedChunkStore(
              new ChainStore(new MultiEraReplay(2_000_000L), db),
              db,
              CertifiedChunkDigests.certify(
                  Regression_c7_peer_tool_stores_only_certified_chunks.list(
                      Regression_c7_peer_tool_stores_only_certified_chunks.chunks(0, c0, 1, c1)),
                  json -> {}),
              Regression_c7_peer_tool_stores_only_certified_chunks.MAINNET);
      store.applyAndStore(Regression_c7_peer_tool_stores_only_certified_chunks.concat(c0, c1));
      assertEquals(3, db.size(), "chunk 0 is stored; chunk 1 is held until it is complete");
    }
  }

  /**
   * The same on real mainnet Byron chunks (local only, opt-in as {@link
   * Regression_c7_blockfetch_bytes_rebuild_the_certified_chunk_in_every_era}): a main block keeps
   * its header and extra data and carries another main block's body.
   */
  @ParameterizedTest(name = "real chunk {0}")
  @CsvSource({"0", "1"})
  void onRealMainnetChunksASwappedByronBodyDoesNotRebuildTheCertifiedChunk(long chunkNo)
      throws IOException {
    assumeTrue(DATA != null, "opt-in: set -D" + PROPERTY + "=<dir> (see the class doc)");
    Path chunkFile = DATA.resolve(MithrilImmutableDigester.fileName(chunkNo, "chunk"));
    assumeTrue(Files.exists(chunkFile), "real chunk " + chunkNo + " not present under " + DATA);
    byte[] chunk = Files.readAllBytes(chunkFile);
    byte[] secondary =
        Files.readAllBytes(DATA.resolve(MithrilImmutableDigester.fileName(chunkNo, "secondary")));
    List<byte[]> served = servedPieces(chunk, secondary);
    // Two main blocks: the second keeps its header and extra data, and carries the first's body.
    int a = -1;
    int b = -1;
    for (int i = 0; i < served.size() && b < 0; i++) {
      if (arm(served.get(i)) == 1) {
        if (a < 0) {
          a = i;
        } else if (!Arrays.equals(bodyOf(served.get(a)), bodyOf(served.get(i)))) {
          b = i;
        }
      }
    }
    List<ImmutableBlock> blocks = new ArrayList<>();
    for (int i = 0; i < served.size(); i++) {
      byte[] bytes = i == b ? withBody(served.get(b), bodyOf(served.get(a))) : served.get(i);
      blocks.add(CertifiedChunkStore.immutableBlock(asStored(bytes), MAINNET));
    }
    assertArrayEquals(
        CertifiedChunkStore.immutableBlock(served.get(b), MAINNET).headerHash(),
        blocks.get(b).headerHash(),
        "the header, and so the chain link, is unchanged");
    ImmutableFileReconstructor.Trio trio =
        new MithrilImmutableDigester(MAINNET).reconstructChunk(chunkNo, blocks, true);
    CertifiedChunkDigests.NotCertified refused =
        assertThrows(
            CertifiedChunkDigests.NotCertified.class, () -> digests().requireTrio(chunkNo, trio));
    assertInstanceOf(IllegalStateException.class, refused);
    assertEquals(chunkNo, refused.chunkNo());
  }

  /**
   * End to end on real mainnet chunk 0 (local only, as above): through the peer tool's store, with
   * the mainnet genesis and the fold, a swapped Byron body is refused and nothing is stored, while
   * the genuine chunk 0 is stored once chunk 1 begins.
   */
  @Test
  void onRealMainnetChunkZeroTheStoreRefusesASwappedByronBody(@TempDir Path dir)
      throws IOException {
    assumeTrue(DATA != null, "opt-in: set -D" + PROPERTY + "=<dir> (see the class doc)");
    assumeTrue(
        Files.exists(DATA.resolve("00000.chunk"))
            && Files.exists(DATA.resolve("00001.chunk"))
            && Files.exists(DATA.resolve("mainnet-byron-genesis.json")),
        "real chunks 0-1 and the mainnet genesis not present under " + DATA);
    List<byte[]> c0 = served(0);
    byte[] next = served(1).get(0);
    int a = -1;
    int b = -1;
    for (int i = 0; i < c0.size() && b < 0; i++) {
      if (arm(c0.get(i)) == 1 && bodyOf(c0.get(i)).length > 0) {
        if (a < 0) {
          a = i;
        } else if (!Arrays.equals(bodyOf(c0.get(a)), bodyOf(c0.get(i)))) {
          b = i;
        }
      }
    }
    List<byte[]> swapped = new ArrayList<>(c0);
    swapped.set(b, asStored(withBody(c0.get(b), bodyOf(c0.get(a)))));
    swapped.add(next);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("swapped.db"))) {
      CertifiedChunkDigests.NotCertified refused =
          assertThrows(
              CertifiedChunkDigests.NotCertified.class, () -> realStore(db).applyAndStore(swapped));
      assertEquals(0, refused.chunkNo());
      assertEquals(0, db.size(), "the swapped body never reaches the store");
    }
    List<byte[]> genuine = new ArrayList<>(c0);
    genuine.add(next);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("genuine.db"))) {
      CertifiedChunkStore store = realStore(db);
      store.applyAndStore(genuine);
      assertEquals(c0.size(), db.size(), "the genuine chunk 0 is stored");
      assertEquals(1, store.heldBlocks(), "chunk 1's first block is held");
    }
  }

  /** Real chunk {@code chunkNo}'s blocks, as the peer tool stores them. */
  private static List<byte[]> served(long chunkNo) throws IOException {
    List<byte[]> out = new ArrayList<>();
    for (byte[] piece :
        servedPieces(
            Files.readAllBytes(DATA.resolve(MithrilImmutableDigester.fileName(chunkNo, "chunk"))),
            Files.readAllBytes(
                DATA.resolve(MithrilImmutableDigester.fileName(chunkNo, "secondary"))))) {
      out.add(asStored(piece));
    }
    return out;
  }

  /** The peer tool's store on mainnet: the genesis, the fold, the certified list. */
  private static CertifiedChunkStore realStore(ImmutableDb db) throws IOException {
    GenesisFoldSeed seed =
        GenesisFoldSeed.read(
            DATA.resolve("mainnet-byron-genesis.json"),
            Files.exists(DATA.resolve("mainnet-shelley-genesis.json"))
                ? DATA.resolve("mainnet-shelley-genesis.json")
                : null);
    return new CertifiedChunkStore(
        new ChainStore(
            seed.newFold(1 << 20),
            db,
            ChainStore.MAINNET_BYRON_SLOTS_PER_EPOCH,
            HexFormat.of().parseHex(GenesisAnchors.MAINNET_HEX),
            seed,
            null),
        db,
        digests(),
        MAINNET);
  }

  /** The body item of a Byron block {@code [tag, [header, body, extra]]}. */
  static byte[] bodyOf(byte[] byronBlock) {
    return parts(byronBlock)[1];
  }

  /** {@code byronBlock} with its body replaced, its tag, header and extra data kept. */
  static byte[] withBody(byte[] byronBlock, byte[] body) {
    byte[][] p = parts(byronBlock);
    ByteArrayOutputStream o = new ByteArrayOutputStream();
    o.write(0x82); // [tag, block]
    o.write(arm(byronBlock));
    o.write(0x83); // [header, body, extra]
    o.writeBytes(p[0]);
    o.writeBytes(body);
    o.writeBytes(p[2]);
    return o.toByteArray();
  }

  private static byte[][] parts(byte[] byronBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(byronBlock));
    r.readArrayHeader();
    r.readUInt();
    r.readArrayHeader();
    byte[][] out = new byte[3][];
    for (int i = 0; i < 3; i++) {
      out[i] = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    }
    return out;
  }
}
