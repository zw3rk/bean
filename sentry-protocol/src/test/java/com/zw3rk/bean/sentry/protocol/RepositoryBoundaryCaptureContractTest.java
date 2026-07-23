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
package com.zw3rk.bean.sentry.protocol;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.BooleanSupplier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Cross-repository capture contracts: Java/TypeScript body identities plus the sentry's actually
 * advertised ChainSync and empty-Leios behavior.
 */
final class RepositoryBoundaryCaptureContractTest {

  private static final String BASELINE_SHA = "dc1bfe7fce4d3b0f243eb7406f7234302fd83a2f";
  private static final String BODY_FIXTURE = "shared-body-identity-v1.properties";
  private static final HexFormat HEX = HexFormat.of();
  private static final Network LEIOS = Network.of("leios", 164);

  @Test
  void sharedBodyIdentityFixtureIsCurrentAndUsesProductionJavaCode() throws IOException {
    Path root = findRepositoryRoot();
    Path eventFixture =
        root.resolve("sentry-event/src/test/resources/contracts/repository-boundary")
            .resolve(BODY_FIXTURE);
    Path workerFixture =
        root.resolve("cloud/coordinator-cf/test/fixtures/repository-boundary")
            .resolve(BODY_FIXTURE);
    byte[] expected = propertiesBytes(bodyIdentityValues(root));

    if ("1".equals(System.getenv("REPOSITORY_BOUNDARY_REGENERATE"))) {
      Files.createDirectories(eventFixture.getParent());
      Files.createDirectories(workerFixture.getParent());
      Files.write(eventFixture, expected);
      Files.write(workerFixture, expected);
    }

    assertArrayEquals(expected, Files.readAllBytes(eventFixture), "JVM body fixture drifted");
    assertArrayEquals(expected, Files.readAllBytes(workerFixture), "Worker body fixture drifted");

    Map<String, String> fixture = parseProperties(expected);
    byte[] tx = HEX.parseHex(fixture.get("body.tx.cbor.hex"));
    assertArrayEquals(HEX.parseHex(fixture.get("body.tx.id.hex")), TxId.cardanoTxIdOrEmpty(tx));
    assertEquals(0, TxId.cardanoTxIdOrEmpty(new byte[] {0x01, 0x02}).length);

    byte[] block = HEX.parseHex(fixture.get("body.block.cbor.hex"));
    assertArrayEquals(
        HEX.parseHex(fixture.get("body.block.id.hex")), BlockView.decode(block).headerHash());
    assertThrows(RuntimeException.class, () -> BlockView.decode(new byte[] {0x01, 0x02}));
  }

  @Test
  @Timeout(30)
  void inboundAdvertisesBestSeenTipAndServesEmptyLeiosUntilCleanTeardown() throws Exception {
    CaptureState state = CaptureState.create(100, 100);
    byte[] tipHash = new byte[32];
    tipHash[31] = 0x2a;
    Tip observed = new Tip(Point.at(9_876, tipHash), 543);
    state.observeTip(observed);

    try (SentryInbound inbound =
        new SentryInbound(
            LEIOS,
            0,
            new CollectingSentryEventSink(),
            new byte[] {7},
            "boundary",
            CaptureConfig.lightBody(),
            state,
            null,
            null)) {
      assertTrue(inbound.leiosRelayConfigured());
      inbound.start();

      try (Socket socket = new Socket()) {
        socket.connect(new InetSocketAddress("localhost", inbound.port()), 5_000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        HandshakeResult handshake =
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), LEIOS.magic());
        assertInstanceOf(HandshakeResult.Accepted.class, handshake);
        await(() -> inbound.inboundPeers() == 1, 5_000);

        ChainSyncClient chainSync = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
        ChainSyncMessage.IntersectNotFound notFound =
            assertInstanceOf(
                ChainSyncMessage.IntersectNotFound.class,
                chainSync.findIntersect(java.util.List.of(Point.ORIGIN)));
        assertEquals(observed, notFound.tip(), "the wire advertises CaptureState.bestSeenTip");

        MuxChannel notify = mux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
        notify.send(new DemoLeiosNotify.RequestNext().encode());
        MuxException timeout =
            assertThrows(
                MuxException.class, () -> notify.receiveItem(Duration.ofMillis(400).toNanos()));
        assertTrue(timeout.getMessage().contains("timed out"), timeout.getMessage());

        MuxChannel fetch = mux.channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
        DemoPoint absent = new DemoPoint(4_242, tipHash);
        fetch.send(new DemoLeiosFetch.BlockRequest(absent).encode());
        fetch.send(
            new DemoLeiosFetch.BlockTxsRequest(absent, DemoLeiosFetch.selectFirst(1)).encode());
        DemoLeiosFetch.BlockTxs empty =
            assertInstanceOf(
                DemoLeiosFetch.BlockTxs.class, DemoLeiosFetch.decode(fetch.receiveItem()));
        assertTrue(empty.txs().isEmpty(), "the configured Leios store is intentionally empty");

        socket.close();
      }

      await(() -> inbound.inboundPeers() == 0, 10_000);
    }
  }

  private static Map<String, String> bodyIdentityValues(Path root) throws IOException {
    byte[] tx = {(byte) 0x84, (byte) 0xa1, 0x03, 0x18, 0x64, (byte) 0xa0, (byte) 0xf5, (byte) 0xf6};
    byte[] block =
        Files.readAllBytes(
            root.resolve("cloud/coordinator-cf/test/fixtures/preview-conway-block-txs.cbor"));
    Map<String, String> values = new LinkedHashMap<>();
    values.put("compat.baseline.sha", BASELINE_SHA);
    values.put("fixture.schema", "repository-boundary-shared-body-identity-v1");
    values.put("producer", RepositoryBoundaryCaptureContractTest.class.getName());
    values.put("source.tx", TxId.class.getName());
    values.put("source.tx.version", "cardano-blake2b256-verbatim-transaction-body");
    values.put("source.block", BlockView.class.getName());
    values.put("source.block.version", "cardano-blake2b256-verbatim-block-header");
    values.put(
        "source.block.fixture", "cloud/coordinator-cf/test/fixtures/preview-conway-block-txs.cbor");
    values.put("body.tx.cbor.hex", HEX.formatHex(tx));
    values.put("body.tx.id.hex", HEX.formatHex(TxId.cardanoTxIdOrEmpty(tx)));
    values.put("body.block.cbor.hex", HEX.formatHex(block));
    values.put("body.block.id.hex", HEX.formatHex(BlockView.decode(block).headerHash()));
    return values;
  }

  private static void await(BooleanSupplier condition, long timeoutMillis)
      throws InterruptedException {
    long deadline = System.nanoTime() + timeoutMillis * 1_000_000L;
    while (!condition.getAsBoolean()) {
      if (System.nanoTime() >= deadline) {
        throw new AssertionError("condition not met within " + timeoutMillis + " ms");
      }
      Thread.sleep(20);
    }
  }

  private static Path findRepositoryRoot() {
    Path current = Path.of(System.getProperty("user.dir")).toAbsolutePath();
    while (current != null) {
      if (Files.isRegularFile(current.resolve("settings.gradle.kts"))
          && Files.isDirectory(current.resolve("sentry-event"))
          && Files.isDirectory(current.resolve("cloud/coordinator-cf"))) {
        return current;
      }
      current = current.getParent();
    }
    throw new IllegalStateException(
        "repository root not found from " + System.getProperty("user.dir"));
  }

  private static byte[] propertiesBytes(Map<String, String> values) {
    StringBuilder text = new StringBuilder();
    new TreeMap<>(values)
        .forEach((key, value) -> text.append(key).append('=').append(value).append('\n'));
    return text.toString().getBytes(StandardCharsets.UTF_8);
  }

  private static Map<String, String> parseProperties(byte[] bytes) {
    Map<String, String> values = new LinkedHashMap<>();
    for (String line : new String(bytes, StandardCharsets.UTF_8).split("\\R")) {
      if (line.isEmpty() || line.startsWith("#")) {
        continue;
      }
      int equals = line.indexOf('=');
      if (equals < 1) {
        throw new IllegalArgumentException("bad fixture property: " + line);
      }
      values.put(line.substring(0, equals), line.substring(equals + 1));
    }
    return values;
  }
}
