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
package com.zw3rk.bean.network.protocols.txsubmission2;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.Quarantine;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ProtocolViolation;
import com.zw3rk.bean.network.protocols.ProtocolViolationLog;
import java.io.IOException;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * OWNER 2026-12-18: (A) the bytes of a tx-submission2 violation are quarantined and the violation
 * line names the file; a message the decoder refuses is captured at the channel; a store that
 * cannot write never breaks the protocol path. (B) a txid whose body broke a session is poison: a
 * later session that is offered it again never asks for its body, so a re-offering relay cannot
 * cycle the link.
 */
final class Regression_quarantine_and_poison_txsub2 {

  @TempDir Path tmp;

  private final List<Mux> muxes = new CopyOnWriteArrayList<>();

  @BeforeEach
  void installPoison() {
    PoisonTxIds.install(new PoisonTxIds(4096, 60_000_000_000L));
  }

  @AfterEach
  void tearDown() {
    muxes.forEach(Mux::close);
    Quarantine.install(null);
    PoisonTxIds.install(null);
  }

  /** A loopback TCP pair: [client, server]. */
  private Mux[] connect() throws IOException {
    try (ServerSocket listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
      Socket client = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
      Socket server = listener.accept();
      Mux c = new Mux(new StreamBearer(client.getInputStream(), client.getOutputStream()));
      Mux s = new Mux(new StreamBearer(server.getInputStream(), server.getOutputStream()));
      s.peerLabel("in test-relay");
      muxes.add(c);
      muxes.add(s);
      c.start();
      s.start();
      return new Mux[] {c, s};
    }
  }

  private static Thread serve(Mux server, List<ProtocolViolation> violations) {
    TxSubmission2Server responder =
        new TxSubmission2Server(
            server.responderChannel(MiniProtocolId.TX_SUBMISSION2),
            new TxConsumer() {
              @Override
              public boolean hasTx(byte[] txId) {
                return false;
              }

              @Override
              public void receive(byte[] tx) {}
            },
            "in test-relay",
            ProtocolViolationLog.counting(violations::add));
    return Thread.ofVirtual().start(responder::run);
  }

  private static byte[] id(int b) {
    byte[] id = new byte[32];
    Arrays.fill(id, (byte) b);
    return id;
  }

  private static void offerIds(MuxChannel prov, byte[] id, int size) {
    prov.send(
        TxSubmission2.encode(
            new TxSubmission2Message.ReplyTxIds(
                List.of(new TxSubmission2Message.TxIdAndSize(id, size)))));
  }

  private static void awaitClosed(Mux mux) throws InterruptedException {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (!mux.isClosed() && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
  }

  private static Path awaitFile(Path p) throws InterruptedException {
    long deadline = System.nanoTime() + 10_000_000_000L;
    while (!Files.exists(p) && System.nanoTime() < deadline) {
      Thread.sleep(20);
    }
    assertTrue(Files.exists(p), "quarantine file " + p);
    return p;
  }

  private static String quarantinePath(String detail) {
    Matcher m = Pattern.compile("quarantine=(\\S+)").matcher(detail);
    assertTrue(m.find(), "the violation names the quarantine file: " + detail);
    return m.group(1);
  }

  /** (A+) The undecodable tx is quarantined (the tx alone, noted) and the line names the file. */
  @Test
  @Timeout(30)
  void anUndecodableTxIsQuarantinedAndNamed() throws Exception {
    Path dir = tmp.resolve("quarantine");
    Quarantine.install(Quarantine.onDisk(dir, Quarantine.Config.DEFAULTS, "test"));
    Mux[] pair = connect();
    List<ProtocolViolation> violations = new CopyOnWriteArrayList<>();
    Thread serving = serve(pair[1], violations);

    MuxChannel prov = pair[0].channel(MiniProtocolId.TX_SUBMISSION2);
    prov.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(TxSubmission2Message.RequestTxIds.class, prov.receive(TxSubmission2::decode));
    byte[] poison = {(byte) 0x84, (byte) 0xa1, 0x00};
    offerIds(prov, id(0x5a), 3);
    assertInstanceOf(TxSubmission2Message.RequestTxs.class, prov.receive(TxSubmission2::decode));
    prov.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(poison))));
    serving.join(10_000);
    awaitClosed(pair[1]);

    assertTrue(pair[1].isClosed(), "the violation closes the connection");
    assertTrue(pair[1].closedOnViolation(), "and says so, for the dialler's backoff");
    assertEquals(1, violations.size());
    Path file = awaitFile(Path.of(quarantinePath(violations.getFirst().detail())));
    assertArrayEquals(poison, Files.readAllBytes(file));
    Path sidecar = file.resolveSibling(file.getFileName().toString().replace(".cbor", ".json"));
    String json = Files.readString(awaitFile(sidecar));
    assertTrue(json.contains("\"protocol\":\"tx-submission2\""), json);
    assertTrue(json.contains("\"peer\":\"in test-relay\""), json);
    assertTrue(json.contains("the bytes are the tx alone"), json);
    assertTrue(PoisonTxIds.contains(id(0x5a)), "the id whose body broke the session is poison");
  }

  /** (A+) A message the decoder refuses is captured whole, at the channel, as received. */
  @Test
  @Timeout(30)
  void aMessageTheDecoderRefusesIsCapturedWhole() throws Exception {
    Path dir = tmp.resolve("quarantine");
    Quarantine.install(Quarantine.onDisk(dir, Quarantine.Config.DEFAULTS, "test"));
    Mux[] pair = connect();
    List<ProtocolViolation> violations = new CopyOnWriteArrayList<>();
    Thread serving = serve(pair[1], violations);

    // [99, 1]: no tx-submission2 message has tag 99.
    byte[] garbage = new CborWriter().writeArrayHeader(2).writeUInt(99).writeUInt(1).toByteArray();
    pair[0].channel(MiniProtocolId.TX_SUBMISSION2).send(garbage);
    serving.join(10_000);

    assertEquals(1, violations.size());
    Path file = awaitFile(Path.of(quarantinePath(violations.getFirst().detail())));
    assertArrayEquals(garbage, Files.readAllBytes(file));
    String json =
        Files.readString(
            awaitFile(
                file.resolveSibling(file.getFileName().toString().replace(".cbor", ".json"))));
    assertTrue(json.contains("\"direction\":\"responder\""), json);
    assertTrue(json.contains("\"messageTag\":null") || json.contains("\"messageTag\":\""), json);
  }

  /** (A−) A quarantine that cannot write changes nothing on the protocol path. */
  @Test
  @Timeout(30)
  void aBrokenQuarantineDoesNotBreakTheProtocolPath() throws Exception {
    Path occupied = Files.writeString(tmp.resolve("occupied"), "not a directory");
    Quarantine.install(Quarantine.onDisk(occupied, Quarantine.Config.DEFAULTS, "test"));
    Mux[] pair = connect();
    List<ProtocolViolation> violations = new CopyOnWriteArrayList<>();
    Thread serving = serve(pair[1], violations);

    MuxChannel prov = pair[0].channel(MiniProtocolId.TX_SUBMISSION2);
    prov.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(TxSubmission2Message.RequestTxIds.class, prov.receive(TxSubmission2::decode));
    offerIds(prov, id(0x6b), 3);
    assertInstanceOf(TxSubmission2Message.RequestTxs.class, prov.receive(TxSubmission2::decode));
    byte[] poison = {(byte) 0x84, (byte) 0xa1, 0x00};
    prov.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(poison))));
    serving.join(10_000);
    awaitClosed(pair[1]);

    assertFalse(serving.isAlive(), "the responder ends normally");
    assertEquals(1, violations.size(), "the violation is still recorded");
    assertTrue(pair[1].isClosed(), "and still closes the connection");
    try (Stream<Path> s = Files.list(tmp)) {
      assertEquals(1, s.count(), "nothing written beside the blocked path");
    }
  }

  /** (B+) A later session offered the poison id again never asks for its body. */
  @Test
  @Timeout(30)
  void aPoisonIdIsNeverRequestedAgain() throws Exception {
    PoisonTxIds.installed().add(id(0x7c));
    Mux[] pair = connect();
    List<ProtocolViolation> violations = new CopyOnWriteArrayList<>();
    serve(pair[1], violations);

    MuxChannel prov = pair[0].channel(MiniProtocolId.TX_SUBMISSION2);
    prov.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
    assertInstanceOf(TxSubmission2Message.RequestTxIds.class, prov.receive(TxSubmission2::decode));
    offerIds(prov, id(0x7c), 3);
    // Not MsgRequestTxs: the id is acknowledged as known, and the next ids are asked for.
    TxSubmission2Message next = prov.receive(TxSubmission2::decode);
    TxSubmission2Message.RequestTxIds again =
        assertInstanceOf(TxSubmission2Message.RequestTxIds.class, next);
    assertEquals(1, again.ackNo(), "the poison id is acknowledged");
    assertTrue(violations.isEmpty());
    assertFalse(pair[1].isClosed());
  }
}
