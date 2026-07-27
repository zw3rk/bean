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
package com.zw3rk.bean.network.protocols.api;

import com.zw3rk.bean.cbor.CborException;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.handshake.HandshakeClient;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosBlockNotify;
import com.zw3rk.bean.network.protocols.leios.LeiosBlockNotifyClient;
import com.zw3rk.bean.network.protocols.leios.LeiosFetch;
import com.zw3rk.bean.network.protocols.leios.LeiosFetchClient;
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import com.zw3rk.bean.network.protocols.leios.LeiosVotesClient;
import java.time.Duration;
import java.util.Arrays;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A bounded, wire-neutral observation session for the experimental pre-freeze Leios protocols.
 *
 * <p>This facade intentionally does not stabilize the working Leios message-record hierarchy.
 * Observations carry only an explicit experimental version, a small stable kind, an optional slot,
 * a copied object identifier, an honest per-kind encoding label, and copied payload bytes.
 * Structured working messages are canonical re-encodings; fetched transactions are the opaque bytes
 * received inside the fetched block and make no canonical-CBOR claim. The implementation owns the
 * handshake, mux, clients, fetches, tasks, and cancellation.
 */
public final class LeiosObservationSession implements AutoCloseable {

  /** This is deliberately pre-freeze, not a stable compatibility promise. */
  public static final String EXPERIMENTAL_VERSION = "cip-0164-pre-freeze-v1";

  public static final int MAX_QUEUE_CAPACITY = 65_536;
  private static final long SHUTDOWN_JOIN_MILLIS = 5_000;

  private final Source source;
  private final Object lifecycle = new Object();
  private boolean closed;

  private LeiosObservationSession(Source source) {
    this.source = source;
  }

  /** Connect, negotiate N2N, and start bounded offer/body/transaction/vote observation. */
  public static LeiosObservationSession connect(Settings settings) {
    Objects.requireNonNull(settings, "settings");
    return new LeiosObservationSession(QueueSource.connect(settings));
  }

  /** Package-private deterministic factory for offline unit tests. */
  static LeiosObservationSession fromSource(Source source) {
    return new LeiosObservationSession(Objects.requireNonNull(source, "source"));
  }

  /**
   * Poll one observation. Terminal corruption/protocol/disconnect/overflow is reported once as a
   * typed exception; closure is explicit rather than masquerading as an empty stream.
   */
  public Optional<Observation> poll(Duration timeout)
      throws InterruptedException, ObservationException {
    requireTimeout(timeout);
    Item item = source.poll(timeout);
    if (item == null) {
      return Optional.empty();
    }
    return switch (item) {
      case Item.Observed observed -> Optional.of(observed.observation());
      case Item.Failure failure -> throw new ObservationException(failure.kind(), failure.detail());
    };
  }

  /** Idempotently cancel both protocol streams and close the owned connection. */
  @Override
  public void close() {
    synchronized (lifecycle) {
      if (closed) {
        return;
      }
      closed = true;
      source.close();
    }
  }

  /** Network and bounded-resource settings. */
  public record Settings(
      String host,
      int port,
      long networkMagic,
      int credit,
      int queueCapacity,
      Duration connectTimeout,
      Duration readTimeout) {
    public Settings {
      if (host == null || host.isBlank()) {
        throw new IllegalArgumentException("host must not be blank");
      }
      if (port < 1 || port > 65_535) {
        throw new IllegalArgumentException("port must be in [1,65535]");
      }
      if (networkMagic < 0 || networkMagic > 0xFFFF_FFFFL) {
        throw new IllegalArgumentException("networkMagic must be an unsigned word32");
      }
      if (credit < 1 || credit > 10_000) {
        throw new IllegalArgumentException("credit must be in [1,10000]");
      }
      if (queueCapacity < 1 || queueCapacity > MAX_QUEUE_CAPACITY) {
        throw new IllegalArgumentException(
            "queueCapacity must be in [1," + MAX_QUEUE_CAPACITY + "]");
      }
      requirePositive(connectTimeout, "connectTimeout");
      requirePositive(readTimeout, "readTimeout");
    }
  }

  /** The deliberately small observation taxonomy. */
  public enum Kind {
    OFFER,
    ENDORSER_BLOCK,
    TRANSACTION,
    VOTE
  }

  /** How {@link Observation#payloadCbor()} was obtained. */
  public enum Encoding {
    CANONICAL_REENCODED,
    OPAQUE_RECEIVED
  }

  /** A copied observation projection; no working Leios wire record is exposed as API. */
  public record Observation(
      String experimentalVersion,
      Kind kind,
      OptionalLong slot,
      byte[] objectId,
      Encoding encoding,
      byte[] payloadCbor) {
    public Observation {
      if (!EXPERIMENTAL_VERSION.equals(experimentalVersion)) {
        throw new IllegalArgumentException("Leios observations must name " + EXPERIMENTAL_VERSION);
      }
      Objects.requireNonNull(kind, "kind");
      Objects.requireNonNull(slot, "slot");
      if (slot.isPresent() && slot.getAsLong() < 0) {
        throw new IllegalArgumentException("slot must be non-negative when present");
      }
      Objects.requireNonNull(objectId, "objectId");
      if (objectId.length != 32) {
        throw new IllegalArgumentException("objectId must be 32 bytes");
      }
      Objects.requireNonNull(encoding, "encoding");
      if ((kind == Kind.TRANSACTION) != (encoding == Encoding.OPAQUE_RECEIVED)) {
        throw new IllegalArgumentException(
            "transactions are opaque received bytes; every other kind is canonically re-encoded");
      }
      Objects.requireNonNull(payloadCbor, "payloadCbor");
      if (payloadCbor.length == 0) {
        throw new IllegalArgumentException("payloadCbor must not be empty");
      }
      objectId = objectId.clone();
      payloadCbor = payloadCbor.clone();
    }

    /** Return a copy; callers never borrow the session's backing bytes. */
    @Override
    public byte[] objectId() {
      return objectId.clone();
    }

    /** Return a copy; callers never borrow the session's backing bytes. */
    @Override
    public byte[] payloadCbor() {
      return payloadCbor.clone();
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof Observation observation
          && experimentalVersion.equals(observation.experimentalVersion)
          && kind == observation.kind
          && slot.equals(observation.slot)
          && Arrays.equals(objectId, observation.objectId)
          && encoding == observation.encoding
          && Arrays.equals(payloadCbor, observation.payloadCbor);
    }

    @Override
    public int hashCode() {
      int hash = Objects.hash(experimentalVersion, kind, slot, encoding);
      hash = 31 * hash + Arrays.hashCode(objectId);
      return 31 * hash + Arrays.hashCode(payloadCbor);
    }
  }

  /** Stable terminal categories; implementation exception types stay private. */
  public enum FailureKind {
    CORRUPTION,
    PROTOCOL,
    DISCONNECTED,
    OVERFLOW,
    CLOSED
  }

  /** Typed terminal session failure. */
  public static final class ObservationException extends Exception {
    private final FailureKind kind;

    public ObservationException(FailureKind kind, String message) {
      super(message);
      this.kind = Objects.requireNonNull(kind, "kind");
    }

    public FailureKind kind() {
      return kind;
    }
  }

  /** Package-private deterministic stream seam; no implementation type appears publicly. */
  interface Source extends AutoCloseable {
    Item poll(Duration timeout) throws InterruptedException;

    @Override
    void close();
  }

  sealed interface Item {
    record Observed(Observation observation) implements Item {
      public Observed {
        Objects.requireNonNull(observation, "observation");
      }
    }

    record Failure(FailureKind kind, String detail) implements Item {
      public Failure {
        Objects.requireNonNull(kind, "kind");
        if (detail == null || detail.isBlank()) {
          throw new IllegalArgumentException("failure detail must not be blank");
        }
      }
    }
  }

  private static final class QueueSource implements Source {
    private final Mux mux;
    private final BlockingQueue<Item> items;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean terminal = new AtomicBoolean();
    private volatile List<Thread> tasks = List.of();

    private QueueSource(Mux mux, int capacity) {
      this.mux = mux;
      this.items = new ArrayBlockingQueue<>(capacity);
    }

    private static QueueSource connect(Settings settings) {
      Mux mux = null;
      try {
        mux =
            Mux.connectTcp(
                settings.host(),
                settings.port(),
                millis(settings.connectTimeout()),
                millis(settings.readTimeout()),
                Mux.N2N_PROTOCOLS);
        HandshakeResult result =
            HandshakeClient.negotiate(
                mux.channel(MiniProtocolId.HANDSHAKE), settings.networkMagic());
        if (!(result instanceof HandshakeResult.Accepted)) {
          mux.close();
          throw new IllegalStateException("Leios N2N handshake refused: " + result);
        }
        QueueSource source = new QueueSource(mux, settings.queueCapacity());
        source.start(settings.credit());
        return source;
      } catch (RuntimeException failure) {
        if (mux != null) {
          mux.close();
        }
        throw failure;
      }
    }

    private void start(int credit) {
      LeiosFetchClient fetch = new LeiosFetchClient(mux.channel(MiniProtocolId.LEIOS_FETCH));
      LeiosBlockNotifyClient notify =
          new LeiosBlockNotifyClient(mux.channel(MiniProtocolId.LEIOS_BLOCK_NOTIFY), credit);
      LeiosVotesClient votes =
          new LeiosVotesClient(mux.channel(MiniProtocolId.LEIOS_VOTES), credit);
      Thread notifyTask =
          Thread.ofVirtual()
              .name("leios-observation-notify")
              .unstarted(
                  () -> {
                    try {
                      notify.run(message -> observeOffer(message, fetch));
                      fail(FailureKind.DISCONNECTED, "Leios block-notify stream ended");
                    } catch (RuntimeException failure) {
                      fail(classify(failure), detail(failure));
                    }
                  });
      Thread voteTask =
          Thread.ofVirtual()
              .name("leios-observation-votes")
              .unstarted(
                  () -> {
                    try {
                      votes.run(this::observeVote);
                      fail(FailureKind.DISCONNECTED, "Leios vote stream ended");
                    } catch (RuntimeException failure) {
                      fail(classify(failure), detail(failure));
                    }
                  });
      tasks = List.of(notifyTask, voteTask);
      notifyTask.start();
      voteTask.start();
    }

    private void observeOffer(LeiosBlockNotify message, LeiosFetchClient fetch) {
      switch (message) {
        case LeiosBlockNotify.BlockOffer offer -> {
          emit(
              observation(
                  Kind.OFFER,
                  OptionalLong.of(offer.slot()),
                  offer.ebHash(),
                  Encoding.CANONICAL_REENCODED,
                  offer.encode()));
          List<LeiosFetch.Block> blocks = fetch.fetchBlocks(List.of(offer.ebHash()));
          for (LeiosFetch.Block block : blocks) {
            observeBlock(offer.slot(), offer.ebHash(), block);
          }
        }
        case LeiosBlockNotify.BlockTxsOffer offer ->
            emit(
                observation(
                    Kind.OFFER,
                    OptionalLong.empty(),
                    offer.ebHash(),
                    Encoding.CANONICAL_REENCODED,
                    offer.encode()));
        case LeiosBlockNotify.RequestNext ignored ->
            throw new ProtocolException("observer received RequestNext");
        case LeiosBlockNotify.Done ignored -> {
          // The notify client consumes Done before invoking the sink.
        }
      }
    }

    private void observeBlock(long slot, byte[] expectedHash, LeiosFetch.Block block) {
      EndorserBlock endorserBlock = block.eb();
      byte[] actualHash = endorserBlock.id();
      if (!Arrays.equals(expectedHash, actualHash)) {
        throw new CborException("fetched endorser-block hash does not match its offer");
      }
      emit(
          observation(
              Kind.ENDORSER_BLOCK,
              OptionalLong.of(slot),
              actualHash,
              Encoding.CANONICAL_REENCODED,
              endorserBlock.encode()));
      List<EndorserBlock.TxRef> references = endorserBlock.references();
      List<byte[]> transactions = block.txs();
      if (transactions.size() != references.size()) {
        throw new CborException("fetched transaction count does not match endorser-block refs");
      }
      for (int index = 0; index < transactions.size(); index++) {
        emit(
            observation(
                Kind.TRANSACTION,
                OptionalLong.of(slot),
                references.get(index).txHash(),
                Encoding.OPAQUE_RECEIVED,
                transactions.get(index)));
      }
    }

    private void observeVote(LeiosVote vote) {
      emit(
          observation(
              Kind.VOTE,
              OptionalLong.empty(),
              vote.ebHash(),
              Encoding.CANONICAL_REENCODED,
              vote.encode()));
    }

    private static Observation observation(
        Kind kind, OptionalLong slot, byte[] objectId, Encoding encoding, byte[] payloadCbor) {
      return new Observation(EXPERIMENTAL_VERSION, kind, slot, objectId, encoding, payloadCbor);
    }

    private void emit(Observation observation) {
      if (closed.get() || terminal.get()) {
        return;
      }
      if (!items.offer(new Item.Observed(observation))) {
        fail(FailureKind.OVERFLOW, "Leios observation queue capacity exceeded");
      }
    }

    private void fail(FailureKind kind, String detail) {
      if (closed.get() || !terminal.compareAndSet(false, true)) {
        return;
      }
      if (!items.offer(new Item.Failure(kind, detail))) {
        items.poll();
        items.offer(new Item.Failure(kind, detail));
      }
      mux.close();
    }

    @Override
    public Item poll(Duration timeout) throws InterruptedException {
      return items.poll(timeout.toNanos(), TimeUnit.NANOSECONDS);
    }

    @Override
    public void close() {
      if (closed.compareAndSet(false, true)) {
        mux.close();
        RuntimeException failure = null;
        for (Thread task : tasks) {
          try {
            join(task);
          } catch (RuntimeException closeFailure) {
            if (failure == null) {
              failure = closeFailure;
            } else {
              failure.addSuppressed(closeFailure);
            }
          }
        }
        items.clear();
        items.offer(new Item.Failure(FailureKind.CLOSED, "Leios observation session is closed"));
        if (failure != null) {
          throw failure;
        }
      }
    }
  }

  private static void join(Thread task) {
    if (task == Thread.currentThread()) {
      return;
    }
    try {
      task.join(SHUTDOWN_JOIN_MILLIS);
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException("interrupted while closing Leios observation", interrupted);
    }
    if (task.isAlive()) {
      throw new IllegalStateException("Leios observation task survived close");
    }
  }

  private static FailureKind classify(RuntimeException failure) {
    if (failure instanceof CborException) {
      return FailureKind.CORRUPTION;
    }
    if (failure instanceof ProtocolException) {
      return FailureKind.PROTOCOL;
    }
    if (failure instanceof MuxException) {
      return FailureKind.DISCONNECTED;
    }
    return FailureKind.PROTOCOL;
  }

  private static String detail(RuntimeException failure) {
    return failure.getMessage() == null ? failure.getClass().getSimpleName() : failure.getMessage();
  }

  private static int millis(Duration duration) {
    long millis = duration.toMillis();
    if (millis > Integer.MAX_VALUE) {
      throw new IllegalArgumentException("timeout exceeds the supported millisecond range");
    }
    return Math.toIntExact(millis);
  }

  private static void requirePositive(Duration duration, String field) {
    Objects.requireNonNull(duration, field);
    if (duration.isNegative() || duration.isZero()) {
      throw new IllegalArgumentException(field + " must be positive");
    }
    millis(duration);
  }

  private static void requireTimeout(Duration timeout) {
    Objects.requireNonNull(timeout, "timeout");
    if (timeout.isNegative()) {
      throw new IllegalArgumentException("timeout must not be negative");
    }
  }
}
