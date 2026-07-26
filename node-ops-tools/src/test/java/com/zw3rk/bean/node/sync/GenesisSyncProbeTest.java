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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.VersionData;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;

final class GenesisSyncProbeTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] REAL_BYRON_EBB =
      HEX.parseHex(
          "82008385015820d4b8de7a11d929a323373cbab6c1a9bdc931beffff11db111cf9d57356ee"
              + "19375820afc0da64183bf2664f3d4eec7238d524ba607faeeab24fc100eb861dba69971b"
              + "8200810081a09fff81a0");
  private static final byte[] REAL_BYRON_EBB_HASH =
      HEX.parseHex("9ad7ff320c9cf74e0f5ee78d22a85ce42bb0a487d0506bf60cfb5a91ea4497d2");
  private static final Tip ORIGIN_TIP = new Tip(Point.ORIGIN, 0);

  @Test
  void verifiesFetchedByronHashAndPreservesExplicitCliArguments() throws Exception {
    FakeTransport transport =
        FakeTransport.accepting(
            new ChainSyncMessage.RollForward(byronNs8Header(REAL_BYRON_EBB), ORIGIN_TIP),
            wrapped(REAL_BYRON_EBB));
    AtomicReference<String> host = new AtomicReference<>();
    AtomicInteger port = new AtomicInteger();
    AtomicInteger timeout = new AtomicInteger();
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();

    GenesisSyncProbe.run(
        new String[] {"peer.example", "42", "7", "1"},
        (requestedHost, requestedPort, requestedTimeout) -> {
          host.set(requestedHost);
          port.set(requestedPort);
          timeout.set(requestedTimeout);
          return transport;
        },
        new PrintStream(bytes, true, StandardCharsets.UTF_8));

    assertEquals("peer.example", host.get());
    assertEquals(42, port.get());
    assertEquals(15_000, timeout.get());
    assertEquals(7, transport.magic);
    assertEquals(List.of(Point.at(0, REAL_BYRON_EBB_HASH)), transport.fetchedPoints);
    assertTrue(transport.closed);
    String output = bytes.toString(StandardCharsets.UTF_8);
    assertTrue(output.contains("intersect@origin: IntersectFound"), output);
    assertTrue(
        output.contains(
            "[0] era=0 blockNo=0 slot=0 hash="
                + HEX.formatHex(REAL_BYRON_EBB_HASH)
                + " fetched=true("),
        output);
    assertTrue(output.contains("linked=true byronFullHash=MATCH"), output);
    assertTrue(output.contains("verified 1/1 points (fetched + chain-linked)"), output);
  }

  @Test
  void reportsAByronFullBlockHashMismatchWithoutChangingLegacyVerifiedCount() throws Exception {
    byte[] differentHeaderBlock = REAL_BYRON_EBB.clone();
    differentHeaderBlock[7] ^= 0x01;
    FakeTransport transport =
        FakeTransport.accepting(
            new ChainSyncMessage.RollForward(byronNs8Header(REAL_BYRON_EBB), ORIGIN_TIP),
            wrapped(differentHeaderBlock));
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();

    GenesisSyncProbe.run(
        new String[] {"peer.example", "42", "7", "1"},
        (host, port, timeout) -> transport,
        new PrintStream(bytes, true, StandardCharsets.UTF_8));

    String output = bytes.toString(StandardCharsets.UTF_8);
    assertTrue(output.contains("byronFullHash=MISMATCH"), output);
    assertTrue(output.contains("verified 1/1 points (fetched + chain-linked)"), output);
  }

  @Test
  void preservesLegacyDefaultsAndHandshakeRefusalOutput() throws Exception {
    FakeTransport transport =
        new FakeTransport(new HandshakeResult.Refused("maintenance"), List.of(), List.of());
    AtomicReference<String> host = new AtomicReference<>();
    AtomicInteger port = new AtomicInteger();
    AtomicInteger timeout = new AtomicInteger();
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();

    GenesisSyncProbe.run(
        new String[0],
        (requestedHost, requestedPort, requestedTimeout) -> {
          host.set(requestedHost);
          port.set(requestedPort);
          timeout.set(requestedTimeout);
          return transport;
        },
        new PrintStream(bytes, true, StandardCharsets.UTF_8));

    assertEquals("backbone.cardano.iog.io", host.get());
    assertEquals(3001, port.get());
    assertEquals(15_000, timeout.get());
    assertEquals(764824073L, transport.magic);
    assertEquals(
        "handshake refused: Refused[reason=maintenance]\n", bytes.toString(StandardCharsets.UTF_8));
    assertTrue(transport.closed);
  }

  @Test
  void requestsSixUpdatesByDefault() throws Exception {
    ChainSyncMessage done = new ChainSyncMessage.Done();
    FakeTransport transport =
        new FakeTransport(
            new HandshakeResult.Accepted(13, VersionData.client(764824073L)),
            List.of(done, done, done, done, done, done),
            List.of());
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();

    GenesisSyncProbe.run(
        new String[0],
        (host, port, timeout) -> transport,
        new PrintStream(bytes, true, StandardCharsets.UTF_8));

    String output = bytes.toString(StandardCharsets.UTF_8);
    assertTrue(output.contains("update[5]: Done[]"), output);
    assertTrue(output.contains("verified 0/6 points (fetched + chain-linked)"), output);
    assertTrue(transport.closed);
  }

  private static byte[] byronNs8Header(byte[] bareBlock) {
    CborReader outer = new CborReader(MemorySegment.ofArray(bareBlock));
    outer.readArrayHeader();
    long tag = outer.readUInt();
    CborReader block = new CborReader(outer.readRawItem());
    block.readArrayHeader();
    byte[] header = block.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeArrayHeader(2)
        .writeUInt(tag)
        .writeUInt(0)
        .writeCborInCbor(header)
        .toByteArray();
  }

  private static byte[] wrapped(byte[] bareBlock) {
    return new CborWriter().writeCborInCbor(bareBlock).toByteArray();
  }

  private static final class FakeTransport implements GenesisSyncProbe.ProbeTransport {
    private final HandshakeResult handshake;
    private final List<ChainSyncMessage> updates;
    private final List<List<byte[]>> fetchedBlocks;
    private final List<Point> fetchedPoints = new ArrayList<>();
    private int nextUpdate;
    private int nextFetch;
    private long magic;
    private boolean closed;

    private FakeTransport(
        HandshakeResult handshake,
        List<ChainSyncMessage> updates,
        List<List<byte[]>> fetchedBlocks) {
      this.handshake = handshake;
      this.updates = updates;
      this.fetchedBlocks = fetchedBlocks;
    }

    private static FakeTransport accepting(ChainSyncMessage update, byte[] fetchedBlock) {
      return new FakeTransport(
          new HandshakeResult.Accepted(13, VersionData.client(7)),
          List.of(update),
          List.of(List.of(fetchedBlock)));
    }

    @Override
    public HandshakeResult negotiate(long requestedMagic) {
      magic = requestedMagic;
      return handshake;
    }

    @Override
    public ChainSyncMessage findOrigin() {
      return new ChainSyncMessage.IntersectFound(Point.ORIGIN, ORIGIN_TIP);
    }

    @Override
    public ChainSyncMessage requestNext() {
      return updates.get(nextUpdate++);
    }

    @Override
    public List<byte[]> fetch(Point point) {
      fetchedPoints.add(point);
      return fetchedBlocks.get(nextFetch++);
    }

    @Override
    public void close() {
      closed = true;
    }
  }
}
