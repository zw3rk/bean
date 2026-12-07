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
package com.zw3rk.bean.network.protocols.n2c;

import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.StreamBearer;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.handshake.NodeToClientHandshake;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQuery;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryMessage;
import com.zw3rk.bean.network.protocols.localtxmonitor.LocalTxMonitorClient;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionClient;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionMessage;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.net.SocketTimeoutException;
import java.net.StandardProtocolFamily;
import java.net.UnixDomainSocketAddress;
import java.nio.channels.Channels;
import java.nio.channels.SocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * An owning Node-to-Client session over a node's Unix-domain socket.
 *
 * <p>The facade keeps the mux, bearer, handshake, and raw N2C protocol messages behind one stable
 * boundary. A caller gets facade-owned typed query, submission, mempool-monitor, and chain-sync
 * capabilities. Closing the session tears down every mini-protocol and the socket.
 *
 * <p>Calls on one capability are serialized. The separate N2C mini-protocols may be used
 * concurrently.
 */
public final class NodeToClientSession implements AutoCloseable {

  private static final int WRITE_TIMEOUT_MILLIS = 30_000;
  private static final Duration DEFAULT_HANDSHAKE_TIMEOUT = Duration.ofSeconds(10);
  private static final Duration HANDSHAKE_WORKER_JOIN_TIMEOUT = Duration.ofSeconds(1);
  private static final int CONSERVATIVE_SUN_PATH_BYTES = 104;
  private static final int HANDSHAKE = 0;
  private static final int LOCAL_CHAIN_SYNC = 5;
  private static final int LOCAL_TX_SUBMISSION = 6;
  private static final int LOCAL_STATE_QUERY = 7;
  private static final int LOCAL_TX_MONITOR = 9;

  private final SocketChannel socket;
  private final Mux mux;
  private final long networkMagic;
  private final int negotiatedVersion;
  private final MuxChannel queryChannel;
  private final MuxChannel submissionChannel;
  private final LocalTxMonitorClient monitorClient;
  private final ChainSyncClient rawChainSyncClient;
  private final Monitor monitor;
  private final ChainSync chainSync;
  private final Object queryLock = new Object();
  private final Object submissionLock = new Object();
  private final AtomicBoolean closed = new AtomicBoolean();

  private NodeToClientSession(
      SocketChannel socket, Mux mux, long networkMagic, int negotiatedVersion) {
    this.socket = socket;
    this.mux = mux;
    this.networkMagic = networkMagic;
    this.negotiatedVersion = negotiatedVersion;
    queryChannel = mux.channel(LOCAL_STATE_QUERY);
    submissionChannel = mux.channel(LOCAL_TX_SUBMISSION);
    monitorClient = new LocalTxMonitorClient(mux.channel(LOCAL_TX_MONITOR));
    rawChainSyncClient = new ChainSyncClient(mux.channel(LOCAL_CHAIN_SYNC));
    monitor = new Monitor();
    chainSync = new ChainSync();
  }

  /**
   * Open {@code socketPath}, start the N2C mux, and negotiate the highest supported version for
   * {@code networkMagic}.
   *
   * <p>If the caller is interrupted while the handshake is waiting for its peer, the half-open
   * session is closed, the interrupt status is restored, and an {@link InterruptedIOException} is
   * thrown.
   */
  public static NodeToClientSession connect(Path socketPath, long networkMagic) throws IOException {
    return connect(socketPath, networkMagic, DEFAULT_HANDSHAKE_TIMEOUT);
  }

  /**
   * As {@link #connect(Path, long)}, with an explicit positive deadline for the handshake.
   *
   * <p>This overload is useful to put a tighter operational bound around an untrusted or
   * potentially stale local socket.
   */
  public static NodeToClientSession connect(
      Path socketPath, long networkMagic, Duration handshakeTimeout) throws IOException {
    Objects.requireNonNull(socketPath, "socketPath");
    Objects.requireNonNull(handshakeTimeout, "handshakeTimeout");
    if (handshakeTimeout.isZero() || handshakeTimeout.isNegative()) {
      throw new IllegalArgumentException("handshakeTimeout must be positive");
    }
    SocketChannel socket = SocketChannel.open(StandardProtocolFamily.UNIX);
    Mux mux = null;
    boolean connected = false;
    try {
      Path connectPath = shortestEquivalentPath(socketPath);
      int connectPathBytes = pathBytes(connectPath);
      if (connectPathBytes >= CONSERVATIVE_SUN_PATH_BYTES) {
        throw new IOException(
            "Unix-domain socket path is "
                + connectPathBytes
                + " UTF-8 bytes; the conservative limit is "
                + (CONSERVATIVE_SUN_PATH_BYTES - 1)
                + ": "
                + connectPath);
      }
      socket.connect(UnixDomainSocketAddress.of(connectPath.toString()));
      mux =
          new Mux(
              new StreamBearer(Channels.newInputStream(socket), Channels.newOutputStream(socket)),
              WRITE_TIMEOUT_MILLIS,
              Mux.N2C_PROTOCOLS);
      mux.start();

      NodeToClientHandshake.Result handshake =
          negotiateInterruptibly(mux, networkMagic, handshakeTimeout);
      if (!handshake.accepted()) {
        throw new IOException("N2C handshake refused: " + handshake.refuseReason());
      }
      if (handshake.version() < NodeToClientHandshake.MIN_VERSION
          || handshake.version() > NodeToClientHandshake.MAX_VERSION) {
        throw new IOException("N2C handshake accepted unsupported version " + handshake.version());
      }
      if (handshake.networkMagic() != networkMagic) {
        throw new IOException(
            "N2C handshake accepted network magic "
                + handshake.networkMagic()
                + ", expected "
                + networkMagic);
      }

      connected = true;
      return new NodeToClientSession(socket, mux, networkMagic, handshake.version());
    } finally {
      if (!connected) {
        if (mux != null) {
          mux.close();
        }
        socket.close();
      }
    }
  }

  /**
   * Choose the shorter of the supplied spelling and its CWD-relative equivalent.
   *
   * <p>Unix-domain socket address limits apply to the UTF-8 bytes placed in {@code sun_path}, not
   * to the filesystem's own path limit. A deep absolute worktree path can therefore fail while its
   * relative spelling addresses the same socket and fits.
   */
  private static Path shortestEquivalentPath(Path socketPath) {
    Path shortest = socketPath;
    int shortestBytes = pathBytes(socketPath);
    try {
      Path cwd = Path.of("").toAbsolutePath();
      Path relative = cwd.relativize(socketPath.toAbsolutePath().normalize());
      if (pathBytes(relative) < shortestBytes) {
        shortest = relative;
      }
    } catch (IllegalArgumentException differentRoots) {
      // No CWD-relative spelling exists (for example, paths on different Windows drives).
    }
    return shortest;
  }

  private static int pathBytes(Path path) {
    return path.toString().getBytes(StandardCharsets.UTF_8).length;
  }

  private static NodeToClientHandshake.Result negotiateInterruptibly(
      Mux mux, long networkMagic, Duration timeout) throws IOException {
    FutureTask<NodeToClientHandshake.Result> handshake =
        new FutureTask<>(
            () -> NodeToClientHandshake.negotiate(mux.channel(HANDSHAKE), networkMagic));
    Thread worker = Thread.ofVirtual().name("n2c-handshake").start(handshake);
    try {
      NodeToClientHandshake.Result result = handshake.get(timeout.toNanos(), TimeUnit.NANOSECONDS);
      joinHandshakeWorker(worker);
      if (Thread.currentThread().isInterrupted()) {
        mux.close();
        InterruptedIOException failure =
            new InterruptedIOException("interrupted while completing N2C handshake");
        throw failure;
      }
      return result;
    } catch (InterruptedException interrupted) {
      boolean stopped = stopHandshakeWorker(mux, handshake, worker);
      Thread.currentThread().interrupt();
      InterruptedIOException failure =
          new InterruptedIOException("interrupted during N2C handshake");
      failure.initCause(interrupted);
      if (!stopped) {
        failure.addSuppressed(
            new IOException(
                "N2C handshake worker did not stop within " + HANDSHAKE_WORKER_JOIN_TIMEOUT));
      }
      throw failure;
    } catch (TimeoutException timedOut) {
      boolean stopped = stopHandshakeWorker(mux, handshake, worker);
      SocketTimeoutException failure =
          new SocketTimeoutException("N2C handshake timed out after " + timeout);
      failure.initCause(timedOut);
      if (!stopped) {
        failure.addSuppressed(
            new IOException(
                "N2C handshake worker did not stop within " + HANDSHAKE_WORKER_JOIN_TIMEOUT));
      }
      throw failure;
    } catch (ExecutionException failed) {
      joinHandshakeWorker(worker);
      Throwable cause = failed.getCause();
      if (cause instanceof Error error) {
        throw error;
      }
      throw new IOException("N2C handshake failed", cause);
    }
  }

  private static boolean stopHandshakeWorker(Mux mux, FutureTask<?> handshake, Thread worker) {
    mux.close();
    handshake.cancel(true);
    joinHandshakeWorker(worker);
    return !worker.isAlive();
  }

  /** Bounded join that never consumes the caller's interrupt status. */
  private static void joinHandshakeWorker(Thread worker) {
    long deadline = System.nanoTime() + HANDSHAKE_WORKER_JOIN_TIMEOUT.toNanos();
    boolean interrupted = Thread.interrupted();
    while (worker.isAlive()) {
      long remaining = deadline - System.nanoTime();
      if (remaining <= 0) {
        break;
      }
      try {
        TimeUnit.NANOSECONDS.timedJoin(worker, remaining);
      } catch (InterruptedException joinInterrupted) {
        interrupted = true;
      }
    }
    if (interrupted) {
      Thread.currentThread().interrupt();
    }
  }

  /** Network magic requested by this session. */
  public long networkMagic() {
    return networkMagic;
  }

  /** Negotiated Node-to-Client protocol version. */
  public int negotiatedVersion() {
    return negotiatedVersion;
  }

  /** Whether this session has been explicitly closed or its mux has terminated. */
  public boolean isClosed() {
    return closed.get() || mux.isClosed();
  }

  /**
   * A query-stage {@link QueryResult.Failure} code meaning "no {@code MsgResult} arrived — the peer
   * ended the LocalStateQuery mini-protocol instead of replying." Not a wire code: the real {@code
   * Ouroboros.Network.Protocol.LocalStateQuery} state machine has no legal {@code MsgFailure} reply
   * to {@code MsgQuery} ({@code MsgFailure} is only valid from {@code StAcquiring}), so a peer that
   * cannot serve a query has no in-band way to say so — it can only end the connection (see {@code
   * LocalStateQueryServer}). Distinct from the {@code 0}/{@code 1} acquire-failure wire codes so a
   * caller can tell "the peer answered pointTooOld/pointNotOnChain" from "the peer never answered
   * at all" apart.
   */
  public static final int QUERY_ENDED_WITHOUT_RESULT = -1;

  /**
   * Acquire the volatile tip, run one opaque ledger query, and release the acquired state.
   *
   * <p>An acquire failure is returned as a typed value, preserving the peer's numeric failure code
   * ({@code MsgFailure} is a legal reply to {@code MsgAcquire}). A query failure has no such wire
   * code to preserve: the peer can only end the LocalStateQuery mini-protocol (never answer with
   * {@code MsgFailure} — see {@link #QUERY_ENDED_WITHOUT_RESULT}), which tears down this whole
   * session (every N2C mini-protocol shares one mux), so this call also closes the session before
   * returning the typed failure — a later call fails fast via {@link #requireOpen()} instead of
   * racing the mux's own asynchronous teardown detection. Result CBOR is copied at the API
   * boundary.
   */
  public QueryResult query(byte[] queryCbor) {
    Objects.requireNonNull(queryCbor, "queryCbor");
    byte[] query = queryCbor.clone();
    synchronized (queryLock) {
      requireOpen();
      try {
        queryChannel.send(LocalStateQuery.acquireVolatileTip());
      } catch (MuxException endedBeforeAcquire) {
        // AD115: a teardown before the acquire went out is the typed ended-without-result
        // outcome, not an escaped MuxException. (A teardown while WAITING for the acquire reply
        // still surfaces raw: a caller-initiated close() unblocks that receive.)
        close();
        return new QueryResult.Failure(QueryStage.ACQUIRE, QUERY_ENDED_WITHOUT_RESULT);
      }
      LocalStateQueryMessage acquired = queryChannel.receive(LocalStateQuery::decode);
      if (acquired instanceof LocalStateQueryMessage.Failure failure) {
        return new QueryResult.Failure(QueryStage.ACQUIRE, failure.code());
      }
      if (!(acquired instanceof LocalStateQueryMessage.Acquired)) {
        throw new ProtocolException("expected LocalStateQuery Acquired, got " + acquired);
      }

      try {
        LocalStateQueryMessage reply;
        try {
          queryChannel.send(LocalStateQuery.query(query));
          reply = queryChannel.receive(LocalStateQuery::decode);
        } catch (MuxException endedWithoutResult) {
          close();
          return new QueryResult.Failure(QueryStage.QUERY, QUERY_ENDED_WITHOUT_RESULT);
        }
        return switch (reply) {
          case LocalStateQueryMessage.Result result -> new QueryResult.Success(result.resultCbor());
          default -> throw new ProtocolException("expected LocalStateQuery Result, got " + reply);
        };
      } finally {
        try {
          queryChannel.send(LocalStateQuery.release());
        } catch (MuxException alreadyEnded) {
          // The peer already ended the LocalStateQuery mini-protocol (an unserved query) — the
          // session is closed (above) and there is nothing left to release.
        }
      }
    }
  }

  /**
   * Submit one era-wrapped GenTx, preserving the submitted bytes in either result and the peer's
   * raw era-specific rejection reason when rejected.
   */
  public SubmissionResult submit(byte[] genTxCbor) {
    Objects.requireNonNull(genTxCbor, "genTxCbor");
    byte[] submitted = genTxCbor.clone();
    synchronized (submissionLock) {
      requireOpen();
      LocalTxSubmissionMessage reply = LocalTxSubmissionClient.submit(submissionChannel, submitted);
      return switch (reply) {
        case LocalTxSubmissionMessage.AcceptTx ignored -> new SubmissionResult.Accepted(submitted);
        case LocalTxSubmissionMessage.RejectTx rejected ->
            new SubmissionResult.Rejected(submitted, rejected.reason());
        default -> throw new ProtocolException("expected LocalTxSubmission verdict, got " + reply);
      };
    }
  }

  /** A typed view of the LocalTxMonitor mini-protocol. */
  public Monitor monitor() {
    requireOpen();
    return monitor;
  }

  /** Typed session-scoped access to LocalChainSync. */
  public ChainSync chainSync() {
    requireOpen();
    return chainSync;
  }

  private void requireOpen() {
    if (isClosed()) {
      throw new IllegalStateException("Node-to-Client session is closed");
    }
  }

  /** Close the mux and its Unix-domain socket. Safe to call more than once. */
  @Override
  public synchronized void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    mux.close();
    try {
      socket.close();
    } catch (IOException ignored) {
      // The mux bearer normally closes the channel first.
    }
  }

  /** The stage at which a LocalStateQuery request failed. */
  public enum QueryStage {
    ACQUIRE,
    QUERY
  }

  /** Typed outcome of one raw LocalStateQuery request. */
  public sealed interface QueryResult {

    /** A successful query, carrying the peer's opaque result CBOR. */
    record Success(byte[] resultCbor) implements QueryResult {
      public Success {
        resultCbor = Objects.requireNonNull(resultCbor, "resultCbor").clone();
      }

      @Override
      public byte[] resultCbor() {
        return resultCbor.clone();
      }
    }

    /** A failed acquire or query, carrying the peer's numeric failure code. */
    record Failure(QueryStage stage, int code) implements QueryResult {
      public Failure {
        Objects.requireNonNull(stage, "stage");
      }
    }
  }

  /** Typed outcome of one LocalTxSubmission request. */
  public sealed interface SubmissionResult {

    /** The transaction was accepted into the peer's mempool. */
    record Accepted(byte[] genTxCbor) implements SubmissionResult {
      public Accepted {
        genTxCbor = Objects.requireNonNull(genTxCbor, "genTxCbor").clone();
      }

      @Override
      public byte[] genTxCbor() {
        return genTxCbor.clone();
      }
    }

    /** The transaction was rejected with an era-specific opaque reason. */
    record Rejected(byte[] genTxCbor, byte[] reasonCbor) implements SubmissionResult {
      public Rejected {
        genTxCbor = Objects.requireNonNull(genTxCbor, "genTxCbor").clone();
        reasonCbor = Objects.requireNonNull(reasonCbor, "reasonCbor").clone();
      }

      @Override
      public byte[] genTxCbor() {
        return genTxCbor.clone();
      }

      @Override
      public byte[] reasonCbor() {
        return reasonCbor.clone();
      }
    }
  }

  /** Snapshot identity returned by {@link Monitor#acquire()}. */
  public record MempoolSnapshot(long slotNo) {}

  /** Size counters for an acquired mempool snapshot. */
  public record MempoolSize(long capacityBytes, long sizeBytes, long numberOfTransactions) {}

  /** Typed session-scoped access to LocalTxMonitor. */
  public final class Monitor {

    private boolean acquired;

    private Monitor() {}

    /** Acquire a consistent mempool snapshot; release it before acquiring another. */
    public synchronized MempoolSnapshot acquire() {
      requireOpen();
      if (acquired) {
        throw new IllegalStateException("a LocalTxMonitor snapshot is already acquired");
      }
      long slotNo = monitorClient.acquire();
      acquired = true;
      return new MempoolSnapshot(slotNo);
    }

    /** Size counters for the currently acquired snapshot. */
    public synchronized MempoolSize size() {
      requireAcquired();
      LocalTxMonitorClient.Sizes sizes = monitorClient.getSizes();
      return new MempoolSize(sizes.capacityBytes(), sizes.sizeBytes(), sizes.numberOfTxs());
    }

    /**
     * Next era-wrapped GenTx in the snapshot, or empty once exhausted. The bytes are the decode's
     * own (its record already cloned at construction and never escapes), so no further copy is
     * made.
     */
    public synchronized Optional<byte[]> nextTransaction() {
      requireAcquired();
      return monitorClient.nextTx();
    }

    /** Release the current snapshot and return the mini-protocol to idle. */
    public synchronized void release() {
      requireAcquired();
      monitorClient.release();
      acquired = false;
    }

    private void requireAcquired() {
      requireOpen();
      if (!acquired) {
        throw new IllegalStateException("no LocalTxMonitor snapshot is acquired");
      }
    }
  }

  /** A chain point independent of the underlying ChainSync protocol records. */
  public record ChainPoint(long slotNo, byte[] hash) {

    /** The point before the first block. */
    public static final ChainPoint ORIGIN = new ChainPoint(-1, new byte[0]);

    public ChainPoint {
      hash = Objects.requireNonNull(hash, "hash").clone();
      if (slotNo < 0 && hash.length != 0) {
        throw new IllegalArgumentException("negative slot with non-empty hash is not an origin");
      }
    }

    /** A concrete chain point. */
    public static ChainPoint at(long slotNo, byte[] hash) {
      if (slotNo < 0) {
        throw new IllegalArgumentException("a concrete chain point requires a non-negative slot");
      }
      return new ChainPoint(slotNo, hash);
    }

    /** Whether this is the chain origin. */
    public boolean isOrigin() {
      return slotNo < 0;
    }

    @Override
    public byte[] hash() {
      return hash.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof ChainPoint point
          && slotNo == point.slotNo
          && Arrays.equals(hash, point.hash);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(slotNo) + Arrays.hashCode(hash);
    }
  }

  /** A peer's chain tip at the time of a ChainSync response. */
  public record ChainTip(ChainPoint point, long blockNo) {
    public ChainTip {
      Objects.requireNonNull(point, "point");
    }
  }

  /** Outcome of proposing ChainSync intersection points. */
  public sealed interface Intersection {

    /** The peer found a common point. */
    record Found(ChainPoint point, ChainTip tip) implements Intersection {
      public Found {
        Objects.requireNonNull(point, "point");
        Objects.requireNonNull(tip, "tip");
      }
    }

    /** The peer found no common point. */
    record NotFound(ChainTip tip) implements Intersection {
      public NotFound {
        Objects.requireNonNull(tip, "tip");
      }
    }
  }

  /** One forward or backward update from LocalChainSync. */
  public sealed interface ChainUpdate {

    /**
     * Advance by one block.
     *
     * @param blockCbor the complete block encoded as the protocol's outer CBOR-in-CBOR item
     */
    record RollForward(byte[] blockCbor, ChainTip tip) implements ChainUpdate {
      public RollForward {
        blockCbor = Objects.requireNonNull(blockCbor, "blockCbor").clone();
        Objects.requireNonNull(tip, "tip");
      }

      @Override
      public byte[] blockCbor() {
        return blockCbor.clone();
      }
    }

    /** Move the cursor back to a prior point. */
    record RollBackward(ChainPoint point, ChainTip tip) implements ChainUpdate {
      public RollBackward {
        Objects.requireNonNull(point, "point");
        Objects.requireNonNull(tip, "tip");
      }
    }
  }

  /**
   * Typed session-owned LocalChainSync capability.
   *
   * <p>Its synchronized methods preserve the protocol's single-initiator agency. No constructor
   * accepts a mux channel, so transport ownership cannot escape through the facade's signatures.
   */
  public final class ChainSync {

    private ChainSync() {}

    /** Propose candidate points, returning whether the peer found an intersection. */
    public Intersection findIntersect(List<ChainPoint> points) {
      Objects.requireNonNull(points, "points");
      List<ChainPoint> candidates = List.copyOf(points);
      List<Point> rawPoints =
          candidates.stream()
              .map(
                  point -> {
                    return point.isOrigin() ? Point.ORIGIN : Point.at(point.slotNo(), point.hash());
                  })
              .toList();
      synchronized (this) {
        requireOpen();
        ChainSyncMessage reply = rawChainSyncClient.findIntersect(rawPoints);
        return switch (reply) {
          case ChainSyncMessage.IntersectFound found ->
              new Intersection.Found(chainPoint(found.point()), chainTip(found.tip()));
          case ChainSyncMessage.IntersectNotFound notFound ->
              new Intersection.NotFound(chainTip(notFound.tip()));
          default -> throw new ProtocolException("expected ChainSync intersection, got " + reply);
        };
      }
    }

    /** Request the next forward or backward chain update. */
    public synchronized ChainUpdate requestNext() {
      requireOpen();
      ChainSyncMessage reply = rawChainSyncClient.requestNext();
      return switch (reply) {
        // The shared N2N record calls this field "header"; LocalChainSync id 5 deliberately puts
        // the complete CBOR-in-CBOR wrapped block in that position.
        case ChainSyncMessage.RollForward forward ->
            new ChainUpdate.RollForward(forward.header(), chainTip(forward.tip()));
        case ChainSyncMessage.RollBackward backward ->
            new ChainUpdate.RollBackward(chainPoint(backward.point()), chainTip(backward.tip()));
        default -> throw new ProtocolException("expected ChainSync update, got " + reply);
      };
    }
  }

  private static ChainPoint chainPoint(Point point) {
    return point.isOrigin() ? ChainPoint.ORIGIN : ChainPoint.at(point.slotNo(), point.hash());
  }

  private static ChainTip chainTip(Tip tip) {
    return new ChainTip(chainPoint(tip.point()), tip.blockNo());
  }
}
