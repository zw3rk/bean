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
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.mux.PeerThreadFailures;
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
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalInt;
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
 * a copied object identifier, an honest per-kind encoding label, optional fetched-body accounting,
 * and copied payload bytes. Structured working messages are canonical re-encodings; fetched
 * transactions are the opaque bytes received inside the fetched block and make no canonical-CBOR
 * claim. The implementation owns the handshake, mux, clients, fetches, tasks, and cancellation.
 */
public final class LeiosObservationSession implements AutoCloseable {

  /** This is deliberately pre-freeze, not a stable compatibility promise. */
  public static final String EXPERIMENTAL_VERSION = "cip-0164-pre-freeze-v1";

  public static final int MAX_QUEUE_CAPACITY = 65_536;
  private static final int MAX_FETCH_BATCH_SIZE = 64;
  private static final int MAX_REMEMBERED_OFFERS = 8_192;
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

  /**
   * A copied observation projection; no working Leios wire record is exposed as API.
   *
   * <p>{@code fetchedTransactionCount} is present only for an endorser block and records how many
   * transaction bodies the peer returned, including partial availability. Consumers can compare it
   * with the reference count decoded from the endorser-block payload.
   */
  public record Observation(
      String experimentalVersion,
      Kind kind,
      OptionalLong slot,
      byte[] objectId,
      Encoding encoding,
      OptionalInt fetchedTransactionCount,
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
      Objects.requireNonNull(fetchedTransactionCount, "fetchedTransactionCount");
      if ((kind == Kind.ENDORSER_BLOCK) != fetchedTransactionCount.isPresent()) {
        throw new IllegalArgumentException(
            "only endorser-block observations carry fetched transaction counts");
      }
      if (fetchedTransactionCount.isPresent() && fetchedTransactionCount.getAsInt() < 0) {
        throw new IllegalArgumentException("fetchedTransactionCount must be non-negative");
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
          && fetchedTransactionCount.equals(observation.fetchedTransactionCount)
          && Arrays.equals(payloadCbor, observation.payloadCbor);
    }

    @Override
    public int hashCode() {
      int hash = Objects.hash(experimentalVersion, kind, slot, encoding, fetchedTransactionCount);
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

  /** A unique offer admitted to the bounded per-connection fetch window. */
  record OfferFetch(OptionalLong observedSlot, long fetchSlot, byte[] objectId) {
    OfferFetch {
      Objects.requireNonNull(observedSlot, "observedSlot");
      if (observedSlot.isPresent() && observedSlot.getAsLong() < 0) {
        throw new IllegalArgumentException("observedSlot must be non-negative when present");
      }
      if (fetchSlot < 0) {
        throw new IllegalArgumentException("fetchSlot must be non-negative");
      }
      Objects.requireNonNull(objectId, "objectId");
      if (objectId.length != 32) {
        throw new IllegalArgumentException("objectId must be 32 bytes");
      }
      objectId = objectId.clone();
    }

    @Override
    public byte[] objectId() {
      return objectId.clone();
    }

    byte[] objectIdReadOnly() {
      return objectId;
    }
  }

  /**
   * Bounded FIFO duplicate suppression; its state is owned and discarded by one queue source. One
   * window entry per endorser-block hash records whether its announce slot is known. A slot-less
   * BlockTxsOffer is dropped once the hash is remembered in any form (it adds nothing, and a second
   * request for one hash would draw a duplicate reply). A BlockOffer is dropped only if the hash is
   * already remembered with its slot; otherwise it upgrades the entry and is admitted, so the real
   * announce slot is fetched.
   */
  static final class OfferFetchPolicy {
    private final int maximumRemembered;
    // Insertion-ordered set: eviction takes the eldest via the iterator and `forget` removes by
    // key, both O(1) — an ArrayDeque made `forget` an O(n) scan.
    private final LinkedHashSet<ByteKey> order = new LinkedHashSet<>();
    private final java.util.Map<ByteKey, Boolean> remembered = new java.util.HashMap<>();

    OfferFetchPolicy(int maximumRemembered) {
      if (maximumRemembered < 1) {
        throw new IllegalArgumentException("maximumRemembered must be positive");
      }
      this.maximumRemembered = maximumRemembered;
    }

    synchronized Optional<OfferFetch> firstFetch(LeiosBlockNotify message) {
      OfferFetch candidate =
          switch (message) {
            case LeiosBlockNotify.BlockOffer offer ->
                new OfferFetch(OptionalLong.of(offer.slot()), offer.slot(), offer.ebHash());
            case LeiosBlockNotify.BlockTxsOffer offer ->
                new OfferFetch(OptionalLong.empty(), 0L, offer.ebHash());
            case LeiosBlockNotify.RequestNext ignored ->
                throw new ProtocolException("observer received RequestNext");
            case LeiosBlockNotify.Done ignored ->
                throw new ProtocolException("observer cannot fetch Done");
          };
      ByteKey key = ByteKey.wrap(candidate.objectIdReadOnly());
      boolean slotted = candidate.observedSlot().isPresent();
      Boolean known = remembered.get(key);
      if (known != null) {
        if (known || !slotted) {
          return Optional.empty();
        }
        remembered.put(key, Boolean.TRUE);
        return Optional.of(candidate);
      }
      remembered.put(key, slotted);
      order.add(key);
      while (order.size() > maximumRemembered) {
        var oldest = order.iterator();
        ByteKey victim = oldest.next();
        oldest.remove();
        remembered.remove(victim);
      }
      return Optional.of(candidate);
    }

    synchronized void forget(byte[] objectId) {
      ByteKey key = ByteKey.wrap(objectId);
      remembered.remove(key);
      order.remove(key);
    }

    synchronized int rememberedOffers() {
      return order.size();
    }
  }

  private static final class ByteKey {
    private final byte[] bytes;
    private final int hash;

    private ByteKey(byte[] bytes, boolean clone) {
      Objects.requireNonNull(bytes, "bytes");
      if (bytes.length != 32) {
        throw new IllegalArgumentException("offer hash must be 32 bytes");
      }
      this.bytes = clone ? bytes.clone() : bytes;
      this.hash = Arrays.hashCode(this.bytes);
    }

    ByteKey(byte[] bytes) {
      this(bytes, true);
    }

    static ByteKey wrap(byte[] trustedBytes) {
      return new ByteKey(trustedBytes, false);
    }

    @Override
    public boolean equals(Object other) {
      return other instanceof ByteKey key && Arrays.equals(bytes, key.bytes);
    }

    @Override
    public int hashCode() {
      return hash;
    }
  }

  /**
   * Guarantee the terminal marker lands (ZD42). A full queue gives up its oldest item; an
   * emitter that passed its terminal check just before the flag flipped may refill the slot, so
   * retry until the marker is in. Only that bounded set of in-flight emitters can race the loop.
   */
  static void offerTerminal(BlockingQueue<Item> queue, Item.Failure failure) {
    while (!queue.offer(failure)) {
      queue.poll();
    }
  }

  /**
   * One request per hash: a batch may hold a slot-less and a slotted fetch of the same block, and
   * the server answers once per requested hash. The slotted request wins, at the position of the
   * hash's first request.
   */
  static List<OfferFetch> collapseByHash(List<OfferFetch> batch) {
    java.util.Map<ByteKey, OfferFetch> byHash = new java.util.LinkedHashMap<>();
    for (OfferFetch fetch : batch) {
      byHash.merge(
          ByteKey.wrap(fetch.objectIdReadOnly()),
          fetch,
          (kept, next) -> kept.observedSlot().isPresent() ? kept : next);
    }
    return new ArrayList<>(byHash.values());
  }

  /**
   * Matches fetched blocks to their requests and hands each block's observations, labelled with the
   * request's own observed slot (empty stays empty, never slot 0), to the sink. Returns the
   * requests no block answered.
   */
  static List<OfferFetch> resolveBlocks(
      List<OfferFetch> requests,
      List<LeiosFetch.Block> blocks,
      java.util.function.Consumer<Observation> sink) {
    Objects.requireNonNull(requests, "requests");
    Objects.requireNonNull(blocks, "blocks");
    Objects.requireNonNull(sink, "sink");
    if (blocks.size() > requests.size()) {
      throw new CborException(
          "fetch batch returned " + blocks.size() + " blocks for " + requests.size() + " requests");
    }
    java.util.LinkedHashMap<ByteKey, OfferFetch> unresolved =
        java.util.LinkedHashMap.newLinkedHashMap(requests.size());
    for (OfferFetch req : requests) {
      unresolved.putIfAbsent(ByteKey.wrap(req.objectIdReadOnly()), req);
    }
    for (LeiosFetch.Block block : blocks) {
      byte[] ebCbor = block.eb().encode();
      byte[] actualHash = Blake2b.hash256(ebCbor);
      OfferFetch requested = unresolved.remove(ByteKey.wrap(actualHash));
      if (requested == null) {
        throw new CborException("fetch returned an unrequested endorser block");
      }
      blockObservationsWithEncoded(
              requested.observedSlot(), requested.objectIdReadOnly(), block, actualHash, ebCbor)
          .forEach(sink);
    }
    return new ArrayList<>(unresolved.values());
  }

  static List<Observation> blockObservations(
      long slot, byte[] expectedHash, LeiosFetch.Block block) {
    return blockObservations(OptionalLong.of(slot), expectedHash, block);
  }

  /** An empty slot stays empty: a fetch triggered by a slot-less offer has no announce slot. */
  static List<Observation> blockObservations(
      OptionalLong slot, byte[] expectedHash, LeiosFetch.Block block) {
    byte[] ebCbor = block.eb().encode();
    return blockObservationsWithEncoded(slot, expectedHash, block, Blake2b.hash256(ebCbor), ebCbor);
  }

  /**
   * {@link #blockObservations(OptionalLong, byte[], LeiosFetch.Block)} over one already-computed
   * encoding and hash, so a block the caller already encoded (to match it to its offer) is not
   * encoded twice and hashed twice.
   */
  private static List<Observation> blockObservationsWithEncoded(
      OptionalLong slot,
      byte[] expectedHash,
      LeiosFetch.Block block,
      byte[] actualHash,
      byte[] ebCbor) {
    EndorserBlock endorserBlock = block.eb();
    if (!Arrays.equals(expectedHash, actualHash)) {
      throw new CborException("fetched endorser-block hash does not match its offer");
    }
    List<EndorserBlock.TxRef> references = endorserBlock.references();
    List<byte[]> transactions = block.txs();
    List<Observation> observations =
        new ArrayList<>(1 + Math.min(references.size(), transactions.size()));
    observations.add(
        new Observation(
            EXPERIMENTAL_VERSION,
            Kind.ENDORSER_BLOCK,
            slot,
            actualHash,
            Encoding.CANONICAL_REENCODED,
            OptionalInt.of(transactions.size()),
            ebCbor));
    for (int index = 0; index < Math.min(references.size(), transactions.size()); index++) {
      observations.add(
          observation(
              Kind.TRANSACTION,
              slot,
              references.get(index).txHash(),
              Encoding.OPAQUE_RECEIVED,
              transactions.get(index)));
    }
    return List.copyOf(observations);
  }

  private static Observation observation(
      Kind kind, OptionalLong slot, byte[] objectId, Encoding encoding, byte[] payloadCbor) {
    return new Observation(
        EXPERIMENTAL_VERSION, kind, slot, objectId, encoding, OptionalInt.empty(), payloadCbor);
  }

  private static final class QueueSource implements Source {
    private final Mux mux;
    private final BlockingQueue<Item> items;
    private final BlockingQueue<OfferFetch> fetchRequests;
    private final OfferFetchPolicy offers = new OfferFetchPolicy(MAX_REMEMBERED_OFFERS);
    private final AtomicBoolean closed = new AtomicBoolean();
    private final AtomicBoolean terminal = new AtomicBoolean();
    private volatile List<Thread> tasks = List.of();

    private QueueSource(Mux mux, int capacity) {
      this.mux = mux;
      this.items = new ArrayBlockingQueue<>(capacity);
      this.fetchRequests = new ArrayBlockingQueue<>(capacity);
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
              // WS78: per-connection — a RuntimeException fails the session below; an Error ends
              // the connection and is counted.
              .uncaughtExceptionHandler(
                  PeerThreadFailures.endsConnection("leios-observation-notify", mux))
              .unstarted(
                  () -> {
                    try {
                      notify.run(this::observeOffer);
                      fail(FailureKind.DISCONNECTED, "Leios block-notify stream ended");
                    } catch (RuntimeException failure) {
                      fail(classify(failure), detail(failure));
                    }
                  });
      Thread fetchTask =
          Thread.ofVirtual()
              .name("leios-observation-fetch")
              .uncaughtExceptionHandler(
                  PeerThreadFailures.endsConnection("leios-observation-fetch", mux))
              .unstarted(
                  () -> {
                    try {
                      fetchOffers(fetch);
                    } catch (InterruptedException interrupted) {
                      Thread.currentThread().interrupt();
                    } catch (RuntimeException failure) {
                      fail(classify(failure), detail(failure));
                    }
                  });
      Thread voteTask =
          Thread.ofVirtual()
              .name("leios-observation-votes")
              .uncaughtExceptionHandler(
                  PeerThreadFailures.endsConnection("leios-observation-votes", mux))
              .unstarted(
                  () -> {
                    try {
                      votes.run(this::observeVote);
                      fail(FailureKind.DISCONNECTED, "Leios vote stream ended");
                    } catch (RuntimeException failure) {
                      fail(classify(failure), detail(failure));
                    }
                  });
      tasks = List.of(notifyTask, fetchTask, voteTask);
      notifyTask.start();
      fetchTask.start();
      voteTask.start();
    }

    private void observeOffer(LeiosBlockNotify message) {
      switch (message) {
        case LeiosBlockNotify.BlockOffer offer -> {
          emit(
              observation(
                  Kind.OFFER,
                  OptionalLong.of(offer.slot()),
                  offer.ebHash(),
                  Encoding.CANONICAL_REENCODED,
                  offer.encode()));
          offers.firstFetch(offer).ifPresent(this::enqueueFetch);
        }
        case LeiosBlockNotify.BlockTxsOffer offer -> {
          emit(
              observation(
                  Kind.OFFER,
                  OptionalLong.empty(),
                  offer.ebHash(),
                  Encoding.CANONICAL_REENCODED,
                  offer.encode()));
          offers.firstFetch(offer).ifPresent(this::enqueueFetch);
        }
        case LeiosBlockNotify.RequestNext ignored ->
            throw new ProtocolException("observer received RequestNext");
        case LeiosBlockNotify.Done ignored -> {
          // The notify client consumes Done before invoking the sink.
        }
      }
    }

    private void enqueueFetch(OfferFetch offer) {
      if (!fetchRequests.offer(offer)) {
        fail(FailureKind.OVERFLOW, "Leios fetch-request queue capacity exceeded");
      }
    }

    private void fetchOffers(LeiosFetchClient fetch) throws InterruptedException {
      while (!closed.get() && !terminal.get()) {
        OfferFetch first = fetchRequests.poll(100, TimeUnit.MILLISECONDS);
        if (first == null) {
          continue;
        }
        List<OfferFetch> batch = new ArrayList<>(MAX_FETCH_BATCH_SIZE);
        batch.add(first);
        fetchRequests.drainTo(batch, MAX_FETCH_BATCH_SIZE - 1);
        fetchBatch(fetch, batch);
      }
    }

    private void fetchBatch(LeiosFetchClient fetch, List<OfferFetch> batch) {
      List<OfferFetch> requests = collapseByHash(batch);
      List<byte[]> hashes = requests.stream().map(OfferFetch::objectIdReadOnly).toList();
      List<LeiosFetch.Block> blocks = fetch.fetchBlocks(hashes);
      for (OfferFetch missing : resolveBlocks(requests, blocks, this::emit)) {
        offers.forget(missing.objectIdReadOnly());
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
      LeiosObservationSession.offerTerminal(items, new Item.Failure(kind, detail));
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
