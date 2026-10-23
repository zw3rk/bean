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
package com.zw3rk.bean.network.protocols.localstatequery;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.lang.foreign.MemorySegment;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Regression (NET3-2, security audit Round 3) — <b>no acquired ledger snapshot is retained across
 * queries</b>.
 *
 * <p>Upstream pins a point-pinned view on {@code MsgAcquire}/{@code MsgReAcquire} and answers every
 * {@code MsgQuery} of the session from it. Bean answered each query from the live tip, so a client
 * acquiring one point and issuing several queries saw different ledger states when a block was
 * adopted or rolled back mid-session. Now the server binds {@link
 * LocalStateQueryHandler#snapshotForSession()} on (Re)Acquire, answers queries from it, refreshes
 * it on {@code ReAcquire}, and drops it on {@code Release}/{@code Done}.
 *
 * <p>The stub handler serves a mutable version number and freezes it per session: acquire, read
 * {@code 0}, advance the live state to {@code 1}, and the next query of the same session must still
 * read {@code 0} (pre-fix it reads {@code 1}).
 */
final class Regression_net3_2_acquired_session_pinned {

  private static final int LOCAL_STATE_QUERY = 7; // N2C mini-protocol id

  /** Serves the live version, freezing it per acquired session. */
  private static final class VersionedHandler implements LocalStateQueryHandler {
    volatile int liveVersion;

    @Override
    public byte[] answer(byte[] queryCbor) {
      return new CborWriter().writeUInt(liveVersion).toByteArray();
    }

    @Override
    public LocalStateQueryHandler snapshotForSession() {
      int frozen = liveVersion;
      return queryCbor -> new CborWriter().writeUInt(frozen).toByteArray();
    }
  }

  private Mux clientMux;
  private Mux serverMux;
  private Thread server;

  @AfterEach
  void tearDown() {
    if (server != null) {
      server.interrupt();
    }
    if (clientMux != null) {
      clientMux.close();
    }
    if (serverMux != null) {
      serverMux.close();
    }
  }

  private static long readVersion(byte[] resultCbor) {
    return new CborReader(MemorySegment.ofArray(resultCbor)).readUInt();
  }

  private long query(MuxChannel channel, byte[] queryCbor) {
    channel.send(LocalStateQuery.query(queryCbor));
    LocalStateQueryMessage reply = channel.receive(LocalStateQuery::decode);
    return readVersion(assertInstanceOf(LocalStateQueryMessage.Result.class, reply).resultCbor());
  }

  private static void acquire(MuxChannel channel) {
    channel.send(LocalStateQuery.acquireVolatileTip());
    assertInstanceOf(
        LocalStateQueryMessage.Acquired.class, channel.receive(LocalStateQuery::decode));
  }

  @Test
  @Timeout(60)
  void queriesSeeThePinnedSessionViewUntilReAcquire() throws IOException {
    PipedInputStream clientIn = new PipedInputStream(1 << 16);
    PipedInputStream serverIn = new PipedInputStream(1 << 16);
    clientMux = new Mux(new StreamBearer(clientIn, new PipedOutputStream(serverIn)));
    serverMux = new Mux(new StreamBearer(serverIn, new PipedOutputStream(clientIn)));
    clientMux.start();
    serverMux.start();

    VersionedHandler handler = new VersionedHandler();
    server =
        Thread.ofVirtual()
            .start(
                new LocalStateQueryServer(serverMux.responderChannel(LOCAL_STATE_QUERY), handler)
                    ::run);
    MuxChannel channel = clientMux.channel(LOCAL_STATE_QUERY);
    byte[] probe = new CborWriter().writeText("version-probe").toByteArray();

    // Positive control: queries are answered in the acquired session.
    acquire(channel);
    assertEquals(0, query(channel, probe), "first query of the session must see version 0");

    // The adversarial case: the node advances mid-session; the session view must not follow.
    handler.liveVersion = 1;
    assertEquals(
        0,
        query(channel, probe),
        "a second query in the same Acquired session must still see the pinned version 0");

    // Positive control: ReAcquire refreshes the snapshot to the new live state.
    channel.send(LocalStateQuery.reAcquireVolatileTip());
    assertInstanceOf(
        LocalStateQueryMessage.Acquired.class, channel.receive(LocalStateQuery::decode));
    assertEquals(1, query(channel, probe), "after ReAcquire the session must see version 1");

    // Release drops the snapshot: a fresh Acquire binds the current live state ...
    channel.send(LocalStateQuery.release());
    acquire(channel);
    handler.liveVersion = 2;
    assertEquals(
        1,
        query(channel, probe),
        "after Release + Acquire the session must be pinned at version 1");

    // ... and a Query with no acquisition is still a protocol violation that ends the
    // connection (the pre-existing fail-fast, unchanged by the snapshot).
    channel.send(LocalStateQuery.release());
    channel.send(LocalStateQuery.query(probe));
    assertThrows(
        MuxException.class,
        () -> channel.receive(LocalStateQuery::decode),
        "Query after Release must fail: the session (and its snapshot) is gone");
  }
}
