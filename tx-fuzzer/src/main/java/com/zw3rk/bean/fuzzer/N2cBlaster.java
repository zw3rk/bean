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
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.n2c.NodeToClientSession;
import java.io.IOException;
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
 * over-the-wire complement to the in-process {@link MempoolOracleTest}. The supported {@link
 * NodeToClientSession} owns the Unix socket, mux, handshake, and raw submission protocol.
 *
 * <p>Each submission is bounded by a timeout so a node that <em>hangs</em> on a hostile input is
 * detected (not merely a clean reject). The caller classifies the {@link BlastResult}s; the
 * state-independent invariants a blaster enforces against any node are: never {@link Verdict#HANG},
 * never {@link Verdict#DROPPED} (a single bad tx must not kill the connection), and never accept a
 * fundamentally-invalid transaction.
 */
public final class N2cBlaster implements AutoCloseable {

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

  private final NodeToClientSession session;
  private final ExecutorService submitter =
      Executors.newSingleThreadExecutor(Thread.ofVirtual().factory());

  private N2cBlaster(NodeToClientSession session) {
    this.session = session;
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
    return new N2cBlaster(NodeToClientSession.connect(socket, networkMagic));
  }

  /** Submit one already-wrapped GenTx and classify the reply, bounded by {@code timeout}. */
  public BlastResult submit(byte[] genTx, Duration timeout) {
    Future<NodeToClientSession.SubmissionResult> reply =
        submitter.submit(() -> session.submit(genTx));
    try {
      NodeToClientSession.SubmissionResult result =
          reply.get(timeout.toMillis(), TimeUnit.MILLISECONDS);
      return switch (result) {
        case NodeToClientSession.SubmissionResult.Accepted ignored ->
            new BlastResult(Verdict.ACCEPTED, "");
        case NodeToClientSession.SubmissionResult.Rejected rejected ->
            new BlastResult(Verdict.REJECTED, rejected.reasonCbor().length + "B");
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
    session.close();
  }
}
