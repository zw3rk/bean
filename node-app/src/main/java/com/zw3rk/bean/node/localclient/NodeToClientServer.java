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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayApplyTxErr;
import com.zw3rk.bean.ledger.conway.HardForkApplyTxErrCodec;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.NodeFatal;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.localchainsync.CertRbInline;
import com.zw3rk.bean.network.protocols.localchainsync.LocalChainSyncServer;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryServer;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorServer;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionServer;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmitHandler;
import java.io.IOException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.channels.SocketChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.attribute.BasicFileAttributes;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.HexFormat;
import java.util.List;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicLong;

/**
 * The Node-to-Client server: a local node socket (a Unix domain socket) that a local client such as
 * {@code cardano-cli} connects to. Per accepted connection it muxes the socket, runs the N2C
 * handshake responder, and — once a version is agreed — serves the N2C mini-protocols concurrently
 * (each on its own virtual thread): LocalTxSubmission (admit a submitted GenTx to the shared {@link
 * Mempool}), LocalStateQuery (era/tip/UTxO/pparams), LocalTxMonitor (inspect the mempool), and —
 * when a {@link ChainReader} is supplied (a chain-following node) — LocalChainSync (stream blocks).
 *
 * <p>N2C numbers its mini-protocols independently of N2N: Handshake = 0, LocalChainSync = 5,
 * LocalTxSubmission = 6, LocalStateQuery = 7, LocalTxMonitor = 9.
 */
public final class NodeToClientServer implements AutoCloseable {

  private static final System.Logger LOG = System.getLogger(NodeToClientServer.class.getName());

  /** N2C mini-protocol ids. */
  private static final int HANDSHAKE = 0;

  private static final int LOCAL_TX_SUBMISSION = 6;

  private static final int LOCAL_STATE_QUERY = 7;

  private static final int LOCAL_TX_MONITOR = 9;

  private static final int LOCAL_CHAIN_SYNC = 5;

  /**
   * Maximum concurrent N2C connections (STOR-5). The socket is local and trusted, but a buggy or
   * malicious local process can still open connections without limit, each pinning an ingress
   * thread and reassembly buffers; bound it.
   */
  private static final int MAX_CONNECTIONS = 64;

  /**
   * Handshake read timeout (ms) for an N2C client (HS-1): a client that connects but is slow/silent
   * to complete the version handshake is dropped, rather than pinning one of the {@link
   * #MAX_CONNECTIONS} slots (slow-loris). Matches the N2N relay's handshake timeout. {@code
   * SocketChannel}-derived streams don't honour {@code setSoTimeout}, so a watchdog enforces it.
   */
  private volatile int handshakeTimeoutMillis = 10_000;

  /**
   * Steady-state idle timeout (ms) with no traffic in either direction (NET-6): a local client that
   * goes silent after the handshake is evicted instead of holding one of the {@link
   * #MAX_CONNECTIONS} slots forever. Unix-socket streams ignore socket timeouts, so the mux
   * enforces it. 300 s matches the N2N relay's steady-state read timeout; activity in either
   * direction (a query or its reply) resets it, so only fully-silent holders are evicted.
   */
  private volatile long idleTimeoutMillis = 300_000;

  /** Free connection slots — package-private, for tests. */
  int freeConnectionSlots() {
    return connectionSlots.availablePermits();
  }

  /** Shorten the steady-state idle timeout (ms) — package-private, for tests. */
  void idleTimeoutMillis(long ms) {
    this.idleTimeoutMillis = ms;
  }

  /** Monotonic per-connection ordinal — the identity in a unix socket's mux peer label. */
  private final AtomicLong sessions = new AtomicLong();

  /** Shorten the handshake timeout (ms) — package-private, for tests. */
  void handshakeTimeoutMillis(int ms) {
    this.handshakeTimeoutMillis = ms;
  }

  private final ServerSocketChannel serverChannel;
  private final Path socketPath;
  private final long networkMagic;
  private final Mempool mempool;
  private final LocalStateQueryHandler queryHandler;
  private final ChainReader chainReader; // null => LocalChainSync (id 5) is not offered
  private final CertRbInline.ClosureSource certRbClosures; // a CertRB's certified EB txs
  private final CertRbInline.ServeObserver certRbObserver; // CertRB serve accounting
  private final Semaphore connectionSlots = new Semaphore(MAX_CONNECTIONS);
  private volatile boolean running = true;

  /** Serve submission only; LocalStateQuery rejects every query (for a submit-only node). */
  public NodeToClientServer(Path socketPath, long networkMagic, Mempool mempool)
      throws IOException {
    this(
        socketPath,
        networkMagic,
        mempool,
        q -> {
          throw new IllegalStateException("no LocalStateQuery handler configured");
        });
  }

  public NodeToClientServer(
      Path socketPath, long networkMagic, Mempool mempool, LocalStateQueryHandler queryHandler)
      throws IOException {
    this(socketPath, networkMagic, mempool, queryHandler, null);
  }

  /**
   * With a {@code chainReader}, also serves LocalChainSync (id 5) — for a chain-following node. It
   * knows no certified EB, so a CertRB ends the client's connection; a Leios node passes its EB
   * source to the constructor below.
   */
  public NodeToClientServer(
      Path socketPath,
      long networkMagic,
      Mempool mempool,
      LocalStateQueryHandler queryHandler,
      ChainReader chainReader)
      throws IOException {
    this(
        socketPath,
        networkMagic,
        mempool,
        queryHandler,
        chainReader,
        CertRbInline.ClosureSource.NONE);
  }

  /**
   * As above; LocalChainSync sends each CertRB with the transactions of the EB it certifies, from
   * {@code certRbClosures} (rc-2026w44, see {@link LocalChainSyncServer}).
   */
  public NodeToClientServer(
      Path socketPath,
      long networkMagic,
      Mempool mempool,
      LocalStateQueryHandler queryHandler,
      ChainReader chainReader,
      CertRbInline.ClosureSource certRbClosures)
      throws IOException {
    this(
        socketPath,
        networkMagic,
        mempool,
        queryHandler,
        chainReader,
        certRbClosures,
        CertRbInline.ServeObserver.NONE);
  }

  /**
   * As above, reporting each CertRB served or refused to {@code certRbObserver}. A CertRB that
   * cannot go out with its EB's transactions ends the client's whole connection (every
   * mini-protocol), reported there and nowhere else.
   */
  public NodeToClientServer(
      Path socketPath,
      long networkMagic,
      Mempool mempool,
      LocalStateQueryHandler queryHandler,
      ChainReader chainReader,
      CertRbInline.ClosureSource certRbClosures,
      CertRbInline.ServeObserver certRbObserver)
      throws IOException {
    this.socketPath = socketPath;
    this.networkMagic = networkMagic;
    this.mempool = mempool;
    this.queryHandler = queryHandler;
    this.chainReader = chainReader;
    this.certRbClosures = java.util.Objects.requireNonNull(certRbClosures, "certRbClosures");
    this.certRbObserver = java.util.Objects.requireNonNull(certRbObserver, "certRbObserver");
    removeStaleSocket(socketPath); // a stale socket from a previous run would block the bind
    this.serverChannel = ServerSocketChannel.open(StandardProtocolFamily.UNIX);
    serverChannel.bind(UnixDomainSocketAddress.of(socketPath));
    restrictSocketPermissions(socketPath);
  }

  /**
   * Unlink a stale socket left by a previous run — and ONLY a socket. The old code ran an
   * unconditional delete-if-exists, so a regular file (or symlink) an operator placed at the socket
   * path was silently unlinked; fail closed instead so a misconfiguration or a planted path
   * surfaces loudly rather than deleting user data.
   */
  private static void removeStaleSocket(Path socketPath) throws IOException {
    if (!Files.exists(socketPath, LinkOption.NOFOLLOW_LINKS)) {
      return; // nothing there — the bind below creates the socket
    }
    BasicFileAttributes attrs =
        Files.readAttributes(socketPath, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
    // A Unix socket reports isOther(); anything else (regular file, directory, symlink, ...)
    // is not ours to remove.
    if (!attrs.isOther()) {
      throw new IOException(
          "n2c: refusing to unlink non-socket file at "
              + socketPath
              + " (stale socket cleanup only removes Unix sockets)");
    }
    Files.delete(socketPath);
  }

  /**
   * Restrict the socket to its owner (0600) so that, on a multi-user host, another local user
   * cannot connect to submit transactions or run state queries (N2C is unauthenticated —
   * STOR-5/MUX-8). Best-effort: a no-op on filesystems without POSIX permissions.
   */
  private static void restrictSocketPermissions(Path socketPath) throws IOException {
    try {
      Files.setPosixFilePermissions(socketPath, PosixFilePermissions.fromString("rw-------"));
    } catch (UnsupportedOperationException noPosix) {
      // A filesystem without POSIX permissions (e.g. Windows): there is no owner-only bit to set,
      // and this is not the Unix multi-user exposure the 0600 guards against. Log and continue.
      LOG.log(
          System.Logger.Level.WARNING,
          "n2c: filesystem has no POSIX permissions on " + socketPath + " — 0600 not applied");
    } catch (IOException e) {
      // AR4-12: FAIL CLOSED. N2C is unauthenticated (STOR-5/MUX-8); a POSIX filesystem that
      // refused the owner-only restriction would otherwise leave tx-submission + state-query
      // world-accessible on a multi-user host. Remove the just-bound socket and refuse to serve,
      // rather than logging and continuing (mirrors MithrilSignerKeyStore's create-at-0600).
      try {
        Files.deleteIfExists(socketPath);
      } catch (IOException cleanup) {
        e.addSuppressed(cleanup);
      }
      throw new IOException(
          "n2c: could not restrict the N2C socket to 0600 on "
              + socketPath
              + " — refusing to"
              + " serve an unauthenticated socket world-accessible",
          e);
    }
  }

  /** The Unix socket path clients (and {@code cardano-cli --socket-path}) connect to. */
  public Path socketPath() {
    return socketPath;
  }

  /** Begin accepting local-client connections on a virtual thread. */
  public void start() {
    // WS78: node-wide. The loop keeps listening through an IOException; anything else halts the
    // node (NodeFatal), as a dead accept loop would silently refuse every local client.
    Thread.ofVirtual()
        .name("n2c-accept")
        .uncaughtExceptionHandler(NodeFatal.HANDLER)
        .start(this::acceptLoop);
  }

  /**
   * NET-15: sleep between re-accepts after an accept failure. Package-private for tests: a
   * persistent failure must cost ~100 ms per cycle, not a hot spin.
   */
  static void backoffOnAcceptFailure() throws InterruptedException {
    Thread.sleep(100);
  }

  private void acceptLoop() {
    while (running) {
      SocketChannel channel;
      try {
        channel = serverChannel.accept();
      } catch (IOException e) {
        if (!running || !serverChannel.isOpen()) {
          return; // intentional shutdown
        }
        LOG.log(System.Logger.Level.WARNING, "n2c: accept failed, backing off: " + e);
        // NET-15: back off before re-accepting. A persistent failure (EMFILE/ENFILE
        // descriptor exhaustion) otherwise spins this virtual thread at full tilt in
        // a tight accept/throw loop. Mirrors the relay accept path's 100 ms backoff.
        try {
          backoffOnAcceptFailure();
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          return; // interrupted while backing off — treat as shutdown
        }
        continue;
      }
      // STOR-5: bound concurrent connections; refuse (close) beyond the cap.
      if (!connectionSlots.tryAcquire()) {
        LOG.log(
            System.Logger.Level.WARNING,
            "n2c: at connection cap (" + MAX_CONNECTIONS + "), refusing client");
        try {
          channel.close();
        } catch (IOException ignored) {
          // best-effort
        }
        continue;
      }
      // WS78: per-connection. serve() drops this client on a RuntimeException; an Error is counted
      // and logged, and the connection is closed.
      Thread.ofVirtual()
          .uncaughtExceptionHandler(
              PeerThreadFailures.endsConnection("n2c-connection", "n2c:" + socketPath, channel))
          .start(() -> serve(channel));
    }
  }

  private void serve(SocketChannel channel) {
    Mux mux = null;
    try {
      // MUX-A2: an N2C client may only address N2C mini-protocols — an SDU for an N2N protocol (or
      // any other id) is rejected at the framing layer rather than buffered into a 16 MiB channel.
      mux =
          new Mux(
              new StreamBearer(Channels.newInputStream(channel), Channels.newOutputStream(channel)),
              Mux.DEFAULT_WRITE_TIMEOUT_MILLIS,
              Mux.N2C_PROTOCOLS);
      // Every other Mux names its peer (the dialer "out host:port", RelayServer "in <remote>");
      // this one did not, so an N2C connection logged as the anonymous "mux[?]" and could not be
      // attributed to a client at all. A unix socket has no useful remote address, so the ordinal
      // IS the identity: it correlates the accept, the session, and the termination line.
      mux.peerLabel("n2c#" + sessions.incrementAndGet()).localClient();
      // Stage 3 (PQ prototype): raise the chain-sync ingress cap for PQ headers only while the
      // genesis pqCrypto gate is enabled (a no-op on classical networks).
      com.zw3rk.bean.node.pq.PqNodeGate.applyTo(mux);
      // NET-6: this side runs responders only — an inbound SDU with M=1 would land in an
      // initiator-direction channel nobody here reads (a pure sink up to the per-bearer cap),
      // so refuse it at the framing layer like the N2N relay does. Plus the steady-state
      // idle eviction above: Unix sockets ignore read timeouts.
      mux.servedRole(Mux.ServedRole.RESPONDER).idleTimeoutMillis(idleTimeoutMillis);
      mux.start();
      // HS-1: bound the handshake — a watchdog closes the channel if the client does not complete
      // it
      // within HANDSHAKE_TIMEOUT_MILLIS (SocketChannel streams ignore setSoTimeout), cancelled the
      // instant the handshake settles; the AtomicBoolean makes the cancel race-free.
      final SocketChannel armed = channel;
      HandshakeTimeoutArbiter settled = new HandshakeTimeoutArbiter(); // AD52
      Thread handshakeWatchdog =
          Thread.ofVirtual()
              .uncaughtExceptionHandler(
                  PeerThreadFailures.endsConnection(
                      "n2c-handshake-watchdog", "n2c:" + socketPath, channel))
              .start(
                  () -> {
                    try {
                      Thread.sleep(handshakeTimeoutMillis);
                    } catch (InterruptedException woken) {
                      return; // handshake settled in time
                    }
                    if (settled.timeoutMayClose()) {
                      try {
                        armed.close(); // drops the connection → the handshake read throws
                      } catch (IOException ignored) {
                        // best-effort
                      }
                    }
                  });
      NodeToClientHandshake.Result handshake;
      try {
        handshake = NodeToClientHandshake.respond(mux.responderChannel(HANDSHAKE), networkMagic);
        settled.handshakeReturned();
      } finally {
        if (settled.settleFromHandshake()) {
          handshakeWatchdog.interrupt(); // handshake settled first — cancel the watchdog
        }
      }
      if (handshake.accepted()) {
        // A client uses LocalTxSubmission (submit) or LocalStateQuery (query) — usually one per
        // connection; serve both on virtual threads and wait. Each returns when the peer
        // disconnects (the mux closes every channel), mirroring the N2N RelayServer.
        Mux ready = mux;
        Thread submission =
            Thread.ofVirtual()
                .uncaughtExceptionHandler(
                    PeerThreadFailures.endsConnection("local-txsubmission-server", ready))
                .start(
                    new LocalTxSubmissionServer(
                            ready.responderChannel(LOCAL_TX_SUBMISSION), this::admit)
                        ::run);
        Thread stateQuery =
            Thread.ofVirtual()
                .uncaughtExceptionHandler(
                    PeerThreadFailures.endsConnection("local-statequery-server", ready))
                .start(
                    new LocalStateQueryServer(
                            ready.responderChannel(LOCAL_STATE_QUERY),
                            // HC22: answers are encoded for the negotiated version.
                            queryHandler.forNodeToClientVersion(handshake.version()))
                        ::run);
        Thread txMonitor =
            Thread.ofVirtual()
                .uncaughtExceptionHandler(
                    PeerThreadFailures.endsConnection("local-txmonitor-server", ready))
                .start(
                    new LocalTxMonitorServer(
                            ready.responderChannel(LOCAL_TX_MONITOR), new MempoolTxMonitor(mempool))
                        ::run);
        // LocalChainSync (id 5) only when this node follows a chain (a ChainReader is available).
        Thread chainSync =
            chainReader == null
                ? null
                : Thread.ofVirtual()
                    .uncaughtExceptionHandler(
                        PeerThreadFailures.endsConnection("local-chainsync-server", ready))
                    .start(
                        new LocalChainSyncServer(
                                ready.responderChannel(LOCAL_CHAIN_SYNC),
                                chainReader,
                                certRbClosures,
                                certRbObserver,
                                // A CertRB without its EB's txs ends the whole connection, as
                                // upstream's exception does; the observer has reported it.
                                ready::close)
                            ::run);
        submission.join();
        stateQuery.join();
        txMonitor.join();
        if (chainSync != null) {
          chainSync.join();
        }
      }
    } catch (RuntimeException dropped) {
      // A client error / disconnect: drop just this connection (the finally cleans up). One line,
      // no
      // stack trace — a client repeatedly connecting and sending garbage must not flood the log
      // (STOR-13/MUX-9).
      LOG.log(
          System.Logger.Level.WARNING,
          "n2c: client connection dropped: "
              + (dropped.getMessage() != null ? dropped.getMessage() : dropped));
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt(); // shutdown signal: preserve the interrupt status
    } finally {
      if (mux != null) {
        mux.close();
      }
      try {
        channel.close();
      } catch (IOException ignored) {
        // already closing
      }
      connectionSlots.release(); // free the connection slot (STOR-5)
    }
  }

  /**
   * Unwrap a submitted GenTx and admit it to the mempool, mapping the outcome to the protocol. A
   * malformed GenTx envelope is rejected with {@code MsgRejectTx} (STOR-12) rather than throwing
   * out of the protocol thread and dropping the connection.
   *
   * <p>issue#1: a GenTx of any era is decoded ({@link GenTx#decodeSubmitted}) and its arm goes to
   * admission, which matches a historical-era tx to the tip era ({@code Mempool.admitFromEra},
   * upstream's {@code matchTx}). One that does not match is answered with upstream's {@code
   * HardForkApplyTxErrWrongEra} reject, {@code [[txEra, name], [tipEra, name]]}; one that matches
   * is judged by the tip-era rules like any submission.
   *
   * <p><b>Deliberate bean policy (Q2, owner 2026-11-18).</b> A malformed envelope, an unknown era
   * index, or a payload that is not a transaction of its era gets a text {@code MsgRejectTx} and
   * the connection stays up; upstream's codec failure tears the connection down.
   */
  private LocalTxSubmitHandler.Verdict admit(byte[] genTx) {
    byte[] standaloneTx;
    int sourceArm;
    try {
      com.zw3rk.bean.network.protocols.era.GenTxWire.SourceTx submitted =
          GenTx.decodeSubmitted(genTx);
      standaloneTx = submitted.payload();
      sourceArm = submitted.arm();
    } catch (RuntimeException malformed) {
      LOG.log(
          System.Logger.Level.WARNING,
          "📥 [n2c-submit] REJECTED (malformed GenTx): " + malformed.getMessage());
      return LocalTxSubmitHandler.Verdict.reject(
          new CborWriter().writeText("malformed GenTx: " + malformed.getMessage()).toByteArray());
    }
    // LF-7 (#186): mark this as a LOCAL-origin submission (the operator's own cardano-cli) so it
    // diffuses over N2N even while the mempool is relaxed (witness-only) — the from-genesis leios
    // producer's steady state. Relayed (N2N-pulled) txs still require full validation to
    // re-diffuse.
    // WS81 item 4: an Error inside the admission is node-wide (MempoolTxConsumer.admitNodeWide).
    Mempool.Result result =
        com.zw3rk.bean.node.relay.MempoolTxConsumer.admitNodeWide(
            mempool, sourceArm, standaloneTx, true);
    if (result instanceof Mempool.Accepted accepted) {
      // LF-7 (#186): log the mempool size AFTER admit + the GenTx era + the standalone arity, so a
      // single run shows the tx was actually inserted (size>0), what era arm the client sent, and
      // whether the Conway→Dijkstra re-wrap fired — pinning "never inserted" vs a later drop/wipe.
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "📥 [n2c-submit] ACCEPTED txid %s era=%s inWireArity=%d mempoolSize=%d",
              HexFormat.of().formatHex(accepted.txId()),
              GenTx.eraName(genTx),
              GenTx.standaloneArity(standaloneTx),
              mempool.size()));
      return LocalTxSubmitHandler.Verdict.accept();
    }
    Mempool.Rejected rejected =
        result instanceof Mempool.Rejected r ? r : new Mempool.Rejected("rejected");
    // Log the verdict — until this was added, a client-submitted tx that bean rejected left NO
    // trace
    // in the node log, so an operator could not see why `cardano-cli transaction submit` failed.
    LOG.log(System.Logger.Level.WARNING, "📥 [n2c-submit] REJECTED: " + rejected.reason());
    // #42(B): the reject reason is the era's ApplyTxErr, which cardano-cli decodes as a
    // HardForkApplyTxErr. When the mempool surfaced a structured Conway error (e.g. BadInputsUTxO),
    // emit the real wire form so the client can decode it; otherwise fall back to the legacy text
    // string for the not-yet-modelled long tail (those still break the client — a known gap, not a
    // regression). The accept path — a valid tx — is unaffected either way.
    if (rejected.wrongEra().isPresent()) {
      // issue#1: upstream's HardForkApplyTxErrWrongEra, encodeEitherMismatch's Left.
      return LocalTxSubmitHandler.Verdict.reject(rejected.wrongEra().get().encode());
    }
    // CN99/CN105: the reference ApplyTxError is the whole list of predicate failures in the order
    // the rules raise them, so every collected structured failure goes on the wire, not the first.
    return LocalTxSubmitHandler.Verdict.reject(rejectReasonBytes(mempool, rejected));
  }

  /** The MsgRejectTx payload for {@code rejected}: the full failure list, or the legacy text. */
  static byte[] rejectReasonBytes(Mempool mempool, Mempool.Rejected rejected) {
    List<ConwayApplyTxErr> failures = rejected.allStructuredErrors();
    if (failures.isEmpty()) {
      return new CborWriter().writeText(rejected.reason()).toByteArray();
    }
    return mempool.protocolMajor() >= 12
        ? HardForkApplyTxErrCodec.encode(
            failures, mempool.admissionGeneration().orElse(LeiosPrototype.NONE))
        : HardForkApplyTxErrCodec.encode(failures);
  }

  @Override
  public void close() {
    running = false;
    try {
      serverChannel.close();
    } catch (IOException ignored) {
      // already closed
    }
    try {
      Files.deleteIfExists(socketPath);
    } catch (IOException ignored) {
      // best-effort cleanup
    }
  }
}
