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
package com.zw3rk.bean.fuzzer;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionClient;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionMessage;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * Blasts a running cardano-bean node's N2C {@code LocalTxSubmission} (mux protocol 6) with
 * adversarial transactions over the real Unix-socket + mux + handshake + GenTx-unwrap path — the
 * over-the-wire complement to the in-process {@link MempoolOracleTest}. The connection mirrors the
 * wallet's {@code BeanConnection}.
 *
 * <p>Each submission is bounded by a timeout so a node that <em>hangs</em> on a hostile input is
 * detected (not merely a clean reject). The caller classifies the {@link BlastResult}s; the
 * state-independent invariants a blaster enforces against any node are: never {@link Verdict#HANG},
 * never {@link Verdict#DROPPED} (a single bad tx must not kill the connection), and never accept a
 * fundamentally-invalid transaction.
 */
public final class N2cBlaster implements AutoCloseable {

  /** N2C mux protocol ids. */
  private static final int PROTOCOL_HANDSHAKE = 0;

  private static final int PROTOCOL_LOCAL_TX_SUBMISSION = 6;
  private static final int SUN_PATH_MAX =
      104; // sockaddr_un.sun_path ceiling (macOS 104 / Linux 108)

  /** The mempool's verdict on one submission. */
  public enum Verdict {
    ACCEPTED,
    REJECTED,
    /** No reply within the timeout — the node hung (a DoS) or wedged its mempool. */
    HANG,
    /** The submission errored / the connection was lost — a bad tx must not kill the connection. */
    DROPPED
  }

  /** The outcome of one submission. */
  public record BlastResult(Verdict verdict, String detail) {}

  private final Mux mux;
  private final MuxChannel submitChannel;
  private final ExecutorService submitter =
      Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());

  private N2cBlaster(Mux mux, MuxChannel submitChannel) {
    this.mux = mux;
    this.submitChannel = submitChannel;
  }

  /**
   * Wrap arbitrary (possibly malformed) bytes as the wire-faithful N2C GenTx envelope {@code
   * [eraIndex, #6.24(bstr)]} — the CBOR-in-CBOR form cardano-cli sends (GenTx.wrapConwayInCbor).
   * The tag-24 byte-string keeps the GenTx a <em>well-formed</em> CBOR item whatever its payload,
   * so the adversarial-ness reaches the mempool's tx decoder (where we want it) rather than
   * corrupting the LocalTxSubmission message frame (which would just get the connection closed — a
   * different, mux- level concern).
   */
  public static byte[] wrapGenTx(byte[] standaloneTx) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(Era.CONWAY.telescopeIndex())
        .writeCborInCbor(standaloneTx)
        .toByteArray();
  }

  /**
   * Connect to a node at {@code socket}, perform the N2C handshake, and open the submit channel.
   */
  public static N2cBlaster connect(Path socket, long networkMagic) throws IOException {
    UnixDomainSocketAddress address =
        UnixDomainSocketAddress.of(shortestSocketPath(socket).toString());
    SocketChannel ch = SocketChannel.open(StandardProtocolFamily.UNIX);
    ch.connect(address);
    StreamBearer bearer =
        new StreamBearer(Channels.newInputStream(ch), Channels.newOutputStream(ch));
    Mux mux = new Mux(bearer);
    mux.start();
    NodeToClientHandshake.Result hs =
        NodeToClientHandshake.negotiate(mux.channel(PROTOCOL_HANDSHAKE), networkMagic);
    if (!hs.accepted()) {
      mux.close();
      throw new IOException("N2C handshake refused: " + hs.refuseReason());
    }
    return new N2cBlaster(mux, mux.channel(PROTOCOL_LOCAL_TX_SUBMISSION));
  }

  /** Submit one already-wrapped GenTx and classify the reply, bounded by {@code timeout}. */
  public BlastResult submit(byte[] genTx, Duration timeout) {
    Future<LocalTxSubmissionMessage> reply =
        submitter.submit(() -> LocalTxSubmissionClient.submit(submitChannel, genTx));
    try {
      LocalTxSubmissionMessage msg = reply.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
      return switch (msg) {
        case LocalTxSubmissionMessage.AcceptTx a -> new BlastResult(Verdict.ACCEPTED, "");
        case LocalTxSubmissionMessage.RejectTx r ->
            new BlastResult(Verdict.REJECTED, r.reason() == null ? "" : (r.reason().length + "B"));
        default ->
            new BlastResult(Verdict.DROPPED, "unexpected reply " + msg.getClass().getSimpleName());
      };
    } catch (TimeoutException e) {
      reply.cancel(true);
      return new BlastResult(Verdict.HANG, "no reply in " + timeout.toMillis() + "ms");
    } catch (ExecutionException e) {
      return new BlastResult(Verdict.DROPPED, String.valueOf(e.getCause()));
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return new BlastResult(Verdict.DROPPED, "interrupted");
    }
  }

  @Override
  public void close() {
    submitter.shutdownNow();
    mux.close();
  }

  /**
   * The shortest representation of {@code socketPath} addressing the same socket — a deeply-nested
   * path (e.g. a git worktree) can overflow {@code sun_path}; the kernel resolves a relative path
   * against the CWD, reaching the same inode with a shorter address (mirrors BeanConnection).
   */
  static Path shortestSocketPath(Path socketPath) {
    Path best = socketPath;
    int bestLen = bytes(socketPath);
    try {
      Path relative =
          Path.of("").toAbsolutePath().relativize(socketPath.toAbsolutePath().normalize());
      if (bytes(relative) < bestLen) {
        best = relative;
      }
    } catch (IllegalArgumentException differentRoots) {
      // keep the path as given
    }
    if (bytes(best) >= SUN_PATH_MAX) {
      System.err.printf(
          "⚠️  socket path is %d bytes, at/over the ~%d-byte OS limit; run from a shorter dir%n",
          bytes(best), SUN_PATH_MAX);
    }
    return best;
  }

  private static int bytes(Path p) {
    return p.toString().getBytes(StandardCharsets.UTF_8).length;
  }
}
