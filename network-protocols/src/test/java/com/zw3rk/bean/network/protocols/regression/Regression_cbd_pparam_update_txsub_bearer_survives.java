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
package com.zw3rk.bean.network.protocols.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.relay.LoopbackBind;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxConsumer;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2;
import com.zw3rk.bean.network.protocols.txsubmission2.TxSubmission2Message;
import java.io.ByteArrayOutputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.net.Socket;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A transaction whose parameter-change proposal holds a {@code protocol_param_update} the Haskell
 * decoder refuses ({@code DecCBOR (PParamsUpdate era)}, {@code Core/PParams.hs:262-298} at {@code
 * a8202cd7f3}) is refused by the TxSubmission2 responder's envelope read, which now types the
 * update. Nothing reaches the consumer, and the refusal is a protocol violation that closes the
 * connection, as upstream (OWNER 2026-12-18); the well-formed offer keeps it. The well-formed twin, advertised the same way,
 * is pulled. Hand-built; mirrors {@code
 * conway:protocol_param_update/invalid-zap-2/00079-3451817f7fff6d82} (a word past {@code Word16}).
 */
final class Regression_cbd_pparam_update_txsub_bearer_survives {

  private static final long MAGIC = 42L;

  private static byte[] hex(String s) {
    return HexFormat.of().parseHex(s.replace(" ", ""));
  }

  private static byte[] cat(byte[]... parts) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (byte[] p : parts) {
      out.write(p, 0, p.length);
    }
    return out.toByteArray();
  }

  /** A Conway transaction proposing a parameter change with {@code update}. */
  private static byte[] tx(byte[] update) {
    byte[] body =
        cat(
            hex("a1 14 81 84 01 581d e0"),
            new byte[28],
            hex("8400f6"),
            update,
            hex("f6 82 60 5820"),
            new byte[32]);
    return cat(hex("84"), body, hex("a0 f5 f6"));
  }

  private static byte[] bodyHash(byte[] tx) {
    CborReader r = new CborReader(MemorySegment.ofArray(tx));
    r.readArrayHeader();
    return Blake2b.hash256(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
  }

  private enum EmptyReader implements ChainReader {
    INSTANCE;

    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return Optional.empty();
    }

    @Override
    public Optional<ChainReader.ServedHeader> nextHeader(Point cursor) {
      return Optional.empty();
    }

    @Override
    public Optional<byte[]> block(Point point) {
      return Optional.empty();
    }
  }

  /** Offer {@code tx} to a relay, honestly advertised; true when the consumer received it. */
  private static boolean offer(byte[] tx, int keepAliveCookie) throws Exception {
    List<byte[]> received = new CopyOnWriteArrayList<>();
    CountDownLatch pulled = new CountDownLatch(1);
    TxConsumer consumer =
        new TxConsumer() {
          @Override
          public boolean hasTx(byte[] txId) {
            return false;
          }

          @Override
          public void receive(byte[] t) {
            received.add(t);
            pulled.countDown();
          }
        };
    try (RelayServer relay = LoopbackBind.relay(MAGIC, EmptyReader.INSTANCE, consumer)) {
      relay.start();
      try (Socket socket = new Socket()) {
        socket.connect(LoopbackBind.address(relay.port()), 5000);
        Mux mux = new Mux(new StreamBearer(socket.getInputStream(), socket.getOutputStream()));
        mux.start();
        assertInstanceOf(
            HandshakeResult.Accepted.class,
            HandshakeClient.negotiate(mux.channel(MiniProtocolId.HANDSHAKE), MAGIC));
        MuxChannel prov = mux.channel(MiniProtocolId.TX_SUBMISSION2);
        prov.send(TxSubmission2.encode(new TxSubmission2Message.Init()));
        assertInstanceOf(
            TxSubmission2Message.RequestTxIds.class, prov.receive(TxSubmission2::decode));
        prov.send(
            TxSubmission2.encode(
                new TxSubmission2Message.ReplyTxIds(
                    List.of(
                        new TxSubmission2Message.TxIdAndSize(
                            bodyHash(tx), TxSubmission2.txWireSize(tx.length))))));
        assertInstanceOf(
            TxSubmission2Message.RequestTxs.class, prov.receive(TxSubmission2::decode));
        prov.send(TxSubmission2.encode(new TxSubmission2Message.ReplyTxs(List.of(tx))));
        boolean got = pulled.await(3, TimeUnit.SECONDS);
        if (got) {
          assertArrayEquals(tx, received.get(0));
        }
        if (got) {
          // A pulled tx keeps the connection that carries block diffusion.
          assertEquals(
              keepAliveCookie,
              new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE)).probe(keepAliveCookie));
        } else {
          // A refused body is a violation: the connection closes.
          long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
          while (!mux.isClosed() && System.nanoTime() < deadline) {
            Thread.sleep(20);
          }
          assertTrue(mux.isClosed(), "the violation closes the connection");
          assertThrows(
              RuntimeException.class,
              () ->
                  new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE))
                      .probe(keepAliveCookie));
        }
        return got;
      }
    }
  }

  @Test
  @Timeout(30)
  void aWellFormedUpdateIsPulled() throws Exception {
    assertTrue(offer(tx(hex("a1 02 1a00016000")), 0x11), "the well-formed twin is pulled");
  }

  @Test
  @Timeout(30)
  void aMalformedUpdateIsRefusedAndClosesTheConnection() throws Exception {
    assertTrue(!offer(tx(hex("a1 04 1a00010000")), 0x22), "a word past Word16 never reaches us");
    assertTrue(!offer(tx(hex("a1 09 820102")), 0x23), "a ratio without tag 30 never reaches us");
  }
}
