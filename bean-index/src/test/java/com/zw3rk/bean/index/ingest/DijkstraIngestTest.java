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
package com.zw3rk.bean.index.ingest;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IngestBlock;
import com.zw3rk.bean.index.leios.InMemoryLeiosIndex;
import com.zw3rk.bean.index.leios.LeiosChainProjector;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.api.SettledBlockReader;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

final class DijkstraIngestTest {

  @Test
  void decodesSyntheticDijkstraRankingBlockAndCarriesOpaqueCerts() {
    byte[] leiosCert = new CborWriter().writeMapHeader(1).writeUInt(1).writeUInt(2).toByteArray();
    byte[] perasCert = new CborWriter().writeNull().toByteArray();
    byte[] block = dijkstraBlock(canonicalSegments(leiosCert, perasCert), Optional.empty());
    BlockView view = BlockView.decode(block);
    IndexPoint point = new IndexPoint(view.header().slot(), view.headerHash());

    IngestBlock decoded = CardanoBlockDecode.decode(block, point, 77).orElseThrow();

    assertEquals(point, decoded.point());
    assertEquals(77, decoded.blockNo());
    assertEquals(12, decoded.protoMajor());
    assertTrue(decoded.transactions().isEmpty());
    assertTrue(decoded.rbLeios().isPresent());
    assertArrayEquals(leiosCert, decoded.rbLeios().orElseThrow().leiosCertRaw().orElseThrow());
    assertTrue(decoded.rbLeios().orElseThrow().perasCertRaw().isEmpty());
  }

  @Test
  void dijkstraBodyHashMismatchIsSkipped() {
    byte[] block =
        dijkstraBlock(canonicalSegments(cborUInt(1), cborUInt(2)), Optional.of(filled(32, 0x7f)));
    BlockView view = BlockView.decode(block);
    IndexPoint point = new IndexPoint(view.header().slot(), view.headerHash());

    assertTrue(CardanoBlockDecode.decode(block, point, 1).isEmpty());
  }

  @Test
  void dijkstraWrongSegmentCountIsSkipped() {
    List<byte[]> fiveSegments =
        List.of(
            new CborWriter().writeArrayHeader(0).toByteArray(),
            new CborWriter().writeArrayHeader(0).toByteArray(),
            new CborWriter().writeMapHeader(0).toByteArray(),
            new CborWriter().writeArrayHeader(0).toByteArray(),
            cborUInt(1));
    byte[] block = dijkstraBlock(fiveSegments, Optional.empty());
    BlockView view = BlockView.decode(block);
    IndexPoint point = new IndexPoint(view.header().slot(), view.headerHash());

    assertTrue(CardanoBlockDecode.decode(block, point, 1).isEmpty());
  }

  @Test
  void n2nBlockSourceAcceptsOnlyBlockFetchBytesBoundToTheRollForwardHeader() {
    byte[] block = dijkstraBlock(canonicalSegments(cborUInt(1), cborUInt(2)), Optional.empty());
    BlockView view = BlockView.decode(block);
    byte[] fetched = new CborWriter().writeCborInCbor(block).toByteArray();

    N2nBlockSource.VerifiedRollForward verified =
        N2nBlockSource.verifyFetchedRollForward(rollForwardFor(view), fetched).orElseThrow();

    assertEquals(new IndexPoint(view.header().slot(), view.headerHash()), verified.block().point());
    assertArrayEquals(block, verified.bareBlock(), "BlockFetch tag-24 wrapper is stripped");
  }

  @Test
  void n2nBlockSourceRejectsFetchedBodyNotBoundToTheRollForwardHeader() {
    byte[] announced = dijkstraBlock(canonicalSegments(cborUInt(1), cborUInt(2)), Optional.empty());
    byte[] substituted =
        dijkstraBlock(canonicalSegments(cborUInt(3), cborUInt(4)), Optional.empty());
    BlockView announcedView = BlockView.decode(announced);

    assertThrows(
        ProtocolException.class,
        () -> N2nBlockSource.verifyFetchedRollForward(rollForwardFor(announcedView), substituted));
  }

  @Test
  void strictMaybeMapsNullAndEmptyArrayToAbsent() {
    assertTrue(
        CardanoBlockDecode.strictMaybe(new CborWriter().writeNull().toByteArray()).isEmpty());
    assertTrue(
        CardanoBlockDecode.strictMaybe(new CborWriter().writeArrayHeader(0).toByteArray())
            .isEmpty());

    byte[] cert = cborUInt(9);
    assertArrayEquals(cert, CardanoBlockDecode.strictMaybe(cert).orElseThrow());
  }

  @Test
  void immutableDbCardanoDecoderAcceptsDijkstraRankingBlock() {
    byte[] leiosCert = cborUInt(4);
    byte[] block =
        dijkstraBlock(
            canonicalSegments(leiosCert, new CborWriter().writeNull().toByteArray()),
            Optional.empty());
    BlockView view = BlockView.decode(block);
    SettledBlockReader.Block stored =
        new SettledBlockReader.Block(
            99,
            new SettledBlockReader.Point(view.header().slot(), view.headerHash()),
            view.header().rawHeader(),
            block);

    IngestBlock decoded = ImmutableDbBackfill.cardano().decode(stored).orElseThrow();

    assertArrayEquals(leiosCert, decoded.rbLeios().orElseThrow().leiosCertRaw().orElseThrow());
  }

  @Test
  void ingestorRollsBackDijkstraRbCertProjectionToConwayPoint() throws Exception {
    IndexPoint conwayPoint = new IndexPoint(100, filled(32, 0x01));
    byte[] leiosCert = cborUInt(6);
    byte[] block =
        dijkstraBlock(
            canonicalSegments(leiosCert, new CborWriter().writeNull().toByteArray()),
            Optional.empty());
    BlockView view = BlockView.decode(block);
    IngestBlock dijkstra =
        MultiEraBlockDecoder.allEras()
            .decode(
                new SettledBlockReader.Block(
                    2,
                    new SettledBlockReader.Point(view.header().slot(), view.headerHash()),
                    view.header().rawHeader(),
                    block))
            .orElseThrow();
    InMemoryIndex index = new InMemoryIndex();
    ChainEventBus bus = new ChainEventBus();
    InMemoryLeiosIndex leios = new InMemoryLeiosIndex();

    try (AutoCloseable ignored = LeiosChainProjector.subscribe(bus, leios)) {
      IndexIngestor ingestor = new IndexIngestor(index, bus);
      ingestor.ingest(new ChainEvent.RollForward(new IngestBlock(conwayPoint, 1, List.of())));
      ingestor.ingest(new ChainEvent.RollForward(dijkstra));

      assertTrue(leios.rbCertByBlockHash(dijkstra.point().hash()).isPresent());

      ingestor.ingest(new ChainEvent.RollBackward(conwayPoint));

      assertEquals(conwayPoint, index.tip().orElseThrow());
      assertTrue(leios.rbCertByBlockHash(dijkstra.point().hash()).isEmpty());
    }
  }

  static List<byte[]> canonicalSegments(byte[] leiosCert, byte[] perasCert) {
    return List.of(
        new CborWriter().writeArrayHeader(0).toByteArray(),
        new CborWriter().writeArrayHeader(0).toByteArray(),
        new CborWriter().writeMapHeader(0).toByteArray(),
        new CborWriter().writeArrayHeader(0).toByteArray(),
        leiosCert,
        perasCert);
  }

  static byte[] dijkstraBlock(List<byte[]> segments, Optional<byte[]> bodyHashOverride) {
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(77)
            .writeUInt(1234)
            .writeNull()
            .writeBytes(filled(32, 0x11))
            .writeBytes(filled(32, 0x22))
            .writeArrayHeader(2)
            .writeBytes(filled(32, 0x33))
            .writeBytes(filled(80, 0x44))
            .writeUInt(segments.stream().mapToInt(s -> s.length).sum())
            .writeBytes(bodyHashOverride.orElseGet(() -> bodyHash(segments)))
            .writeArrayHeader(4)
            .writeBytes(filled(32, 0x66))
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(filled(64, 0x77))
            .writeArrayHeader(2)
            .writeUInt(12)
            .writeUInt(0)
            .writeBytes(filled(448, 0x88))
            .toByteArray();
    CborWriter out =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(Era.DIJKSTRA.blockArm())
            .writeArrayHeader(1 + segments.size())
            .writeEncoded(header);
    for (byte[] segment : segments) {
      out.writeEncoded(segment);
    }
    return out.toByteArray();
  }

  private static byte[] bodyHash(List<byte[]> segments) {
    byte[] concat = new byte[segments.size() * 32];
    int offset = 0;
    for (byte[] segment : segments) {
      byte[] hash = Blake2b.hash256(segment);
      System.arraycopy(hash, 0, concat, offset, 32);
      offset += 32;
    }
    return Blake2b.hash256(concat);
  }

  static byte[] cborUInt(int value) {
    return new CborWriter().writeUInt(value).toByteArray();
  }

  private static ChainSyncMessage.RollForward rollForwardFor(BlockView view) {
    Point point = Point.at(view.header().slot(), view.headerHash());
    return new ChainSyncMessage.RollForward(
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(Era.DIJKSTRA.telescopeIndex())
            .writeEncoded(view.header().rawHeader())
            .toByteArray(),
        new Tip(point, view.header().blockNo()));
  }

  private static byte[] filled(int len, int value) {
    byte[] out = new byte[len];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
