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
package com.zw3rk.bean.observability.trace;

import java.io.Closeable;
import java.io.Flushable;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetAddress;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * Writes bean trace events as JSON lines for the upstream workbench analysis tool (locli).
 *
 * <p>Envelope per line, in this key order: at, ns, data, sev, thread, host — the
 * upstream machine format verbatim. The ns value is emitted as a plain string; locli also
 * accepts a one-element array, but the string form is what upstream nodes write.
 *
 * <ul>
 *   <li>{@code at}: UTC {@code YYYY-MM-DDTHH:MM:SS[.fraction]Z}. The fraction is omitted when
 *       zero, otherwise up to 9 digits (Java clock resolution) with trailing zeros removed — the
 *       same rule as upstream, which prints up to 12 digits from the GHC clock.
 *   <li>{@code thread}: the decimal id of the emitting thread, as a string (upstream prints the
 *       GHC thread id). MachPerf pairs {@code TxSubmission.TxInbound.Collected} with {@code
 *       Processed} on this id: a second {@code Collected} overwrites the timestamp, {@code
 *       Processed} consumes it, and an unmatched {@code Processed} adds 1.0 s. Tests assert the
 *       id. Do not drop the key.
 *   <li>{@code host}: {@code TRACE_DISPATCHER_LOGGING_HOSTNAME} when set, else the system
 *       hostname cut at the first dot (same rule as upstream).
 * </ul>
 *
 * <p>JSON string escaping follows the upstream aeson rules: only backslash, double quote,
 * line feed, carriage return, tab and bytes below 0x20 (as four-hex-digit escapes) are escaped;
 * everything else is raw UTF-8. Integral numbers print as plain decimals. The rendering of
 * non-integral (floating-point) numbers upstream was not read, so doubles use Java's
 * {@link Double#toString(double)}; treat byte-equality of fractional fields as unverified.
 *
 * <p>Two modes: the {@code LocliTraceEmitter(Appendable, ...)} constructors are synchronous — each
 * {@code emit} formats and writes one {@code putStrLn}-style line under a write lock, flushing per
 * line when the sink is a {@link java.io.Writer}. The {@link #async(Appendable)} factories return a
 * buffered emitter: the caller thread only stamps {@code at} and the thread id and enqueues, while
 * a single daemon {@code bean-locli-trace-writer} thread drains batches into a reused buffer and
 * flushes once per batch.
 */
public final class LocliTraceEmitter implements Flushable, Closeable {

  private static final DateTimeFormatter AT_SECONDS =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

  /** Bounded async queue depth: large enough to absorb mempool bursts, small enough to bound. */
  static final int ASYNC_QUEUE_CAPACITY = 16_384;

  /** Max events formatted into one background write. */
  static final int ASYNC_BATCH_MAX = 256;

  private static final System.Logger LOG = System.getLogger(LocliTraceEmitter.class.getName());

  private final Appendable out;
  private final Supplier<Instant> clock;
  private final String host;
  private final Supplier<String> thread;

  /** Serialises synchronous writes so lines never interleave. Unused on the async path. */
  private final Object writeLock = new Object();

  private final boolean async;
  private final ArrayBlockingQueue<Object> queue;
  private final Thread writer;
  private final AtomicLong dropped = new AtomicLong();
  private final AtomicBoolean closed = new AtomicBoolean(false);
  private final Object lifecycle = new Object();
  private final Set<FlushBarrier> pendingBarriers = new HashSet<>();
  private volatile IOException writerFailure;
  static final long SHUTDOWN_TIMEOUT_MILLIS = 5_000;

  /**
   * @param out sink receiving one JSON line plus {@code '\n'} per event
   * @param clock source of the {@code at} timestamp (inject a fixed clock for golden tests)
   * @param host value of the {@code host} key (see {@link #defaultHost()})
   * @param thread source of the {@code thread} key (inject a fixed value for golden tests)
   */
  public LocliTraceEmitter(
      Appendable out, Supplier<Instant> clock, String host, Supplier<String> thread) {
    this(out, clock, host, thread, false);
  }

  /** Emitter writing to the given sink with the live clock, host and thread id. */
  public LocliTraceEmitter(Appendable out) {
    this(out, Instant::now, defaultHost(), () -> String.valueOf(Thread.currentThread().threadId()));
  }

  private LocliTraceEmitter(
      Appendable out,
      Supplier<Instant> clock,
      String host,
      Supplier<String> thread,
      boolean async) {
    this.out = Objects.requireNonNull(out, "out");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.host = Objects.requireNonNull(host, "host");
    this.thread = Objects.requireNonNull(thread, "thread");
    this.async = async;
    if (async) {
      this.queue = new ArrayBlockingQueue<>(ASYNC_QUEUE_CAPACITY);
      Thread writerThread = new Thread(this::writerLoop, "bean-locli-trace-writer");
      writerThread.setDaemon(true);
      writerThread.setUncaughtExceptionHandler(
          (t, e) -> LOG.log(System.Logger.Level.WARNING, "locli trace writer died: " + e));
      this.writer = writerThread;
      writerThread.start();
    } else {
      this.queue = null;
      this.writer = null;
    }
  }

  /**
   * Buffered emitter: {@code emit} never blocks on I/O and never takes the write lock. Events that
   * arrive while the bounded queue is full are dropped and counted in {@link #droppedCount()}.
   *
   * @param out sink receiving one JSON line plus {@code '\n'} per event
   */
  public static LocliTraceEmitter async(Appendable out) {
    return new LocliTraceEmitter(
        out,
        Instant::now,
        defaultHost(),
        () -> String.valueOf(Thread.currentThread().threadId()),
        true);
  }

  /**
   * Test seam for {@link #async(Appendable)} with a fixed clock, host and thread id.
   *
   * @param out sink receiving one JSON line plus {@code '\n'} per event
   * @param clock source of the {@code at} timestamp
   * @param host value of the {@code host} key
   * @param thread source of the {@code thread} key
   */
  public static LocliTraceEmitter async(
      Appendable out, Supplier<Instant> clock, String host, Supplier<String> thread) {
    return new LocliTraceEmitter(out, clock, host, thread, true);
  }

  /** Whether this emitter background-batches writes ({@code true}) or writes inline. */
  public boolean isAsync() {
    return async;
  }

  /** Events dropped because the async queue was full. Always zero for synchronous emitters. */
  public long droppedCount() {
    return dropped.get();
  }

  /**
   * The upstream host rule: {@code TRACE_DISPATCHER_LOGGING_HOSTNAME} when set and non-blank,
   * else the system hostname cut at the first dot, else {@code "unknownhost"}.
   */
  public static String defaultHost() {
    String env = System.getenv("TRACE_DISPATCHER_LOGGING_HOSTNAME");
    if (env != null && !env.isBlank()) {
      return env;
    }
    try {
      String name = InetAddress.getLocalHost().getHostName();
      int dot = name.indexOf('.');
      return dot < 0 ? name : name.substring(0, dot);
    } catch (Exception e) {
      return "unknownhost";
    }
  }

  /** Emits one event: stamps {@code at}/{@code thread} and writes the envelope line. */
  public void emit(TraceEvent event) {
    Objects.requireNonNull(event, "event");
    if (async) {
      emitAsync(event.namespace(), event.data(), event.sev());
    } else {
      synchronized (writeLock) {
        emitFormatted(event.namespace(), event.data(), event.sev(), clock.get(), thread.get());
      }
    }
  }

  /**
   * Emits one raw namespace plus data payload (must contain {@code kind}) at {@code Info}
   * severity.
   */
  public void emit(String namespace, Map<String, Object> data) {
    if (async) {
      emitAsync(namespace, data, "Info");
    } else {
      synchronized (writeLock) {
        emitFormatted(namespace, data, "Info", clock.get(), thread.get());
      }
    }
  }

  /**
   * Async fast path: validates and stamps on the caller thread, then enqueues without holding any
   * I/O lock. A full queue drops and counts rather than waiting for space. The queued map must not
   * be mutated after this call returns; every {@code TraceEvents} factory hands over a fresh map.
   */
  private void emitAsync(String namespace, Map<String, Object> data, String sev) {
    Objects.requireNonNull(namespace, "namespace");
    Objects.requireNonNull(data, "data");
    Objects.requireNonNull(sev, "sev");
    if (!data.containsKey("kind")) {
      throw new IllegalArgumentException("trace data must carry a 'kind' key");
    }
    Instant at = clock.get();
    Objects.requireNonNull(at, "at");
    String tid = thread.get();
    Objects.requireNonNull(tid, "thread");
    synchronized (lifecycle) {
      if (closed.get()) {
        throw new IllegalStateException("locli trace emitter is closed");
      }
      if (!queue.offer(new QueuedEvent(namespace, data, sev, at, tid))) {
        dropped.incrementAndGet();
      }
    }
  }

  private void emitFormatted(
      String namespace, Map<String, Object> data, String sev, Instant at, String tid) {
    Objects.requireNonNull(namespace, "namespace");
    Objects.requireNonNull(data, "data");
    Objects.requireNonNull(sev, "sev");
    Objects.requireNonNull(at, "at");
    Objects.requireNonNull(tid, "thread");
    if (!data.containsKey("kind")) {
      throw new IllegalArgumentException("trace data must carry a 'kind' key");
    }
    StringBuilder line = new StringBuilder(256);
    formatLine(line, namespace, data, sev, at, tid);
    try {
      out.append(line);
      if (out instanceof java.io.Writer writer) {
        writer.flush();
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Formats one envelope line; the caller owns buffering, locking and flushing. */
  private void formatLine(
      StringBuilder line,
      String namespace,
      Map<String, Object> data,
      String sev,
      Instant at,
      String tid) {
    line.append("{\"at\":\"");
    appendAt(line, at);
    line.append("\",\"ns\":\"");
    appendStringBody(line, namespace);
    line.append("\",\"data\":");
    appendValue(line, data);
    line.append(",\"sev\":\"");
    appendStringBody(line, sev);
    line.append("\",\"thread\":\"");
    appendStringBody(line, tid);
    line.append("\",\"host\":\"");
    appendStringBody(line, host);
    line.append("\"}\n");
  }

  /**
   * Formats {@code at} per the upstream rule: no fraction when zero, otherwise the 9-digit
   * nanosecond fraction with trailing zeros removed. Integer arithmetic only: no {@code
   * String.format}, no regex, locale-independent ASCII digits.
   */
  static void appendAt(StringBuilder sb, Instant at) {
    sb.append(AT_SECONDS.format(at));
    int nano = at.getNano();
    if (nano != 0) {
      int n = nano;
      int digits = 9;
      while (n % 10 == 0) {
        n /= 10;
        digits--;
      }
      int pow = 1;
      for (int i = 1; i < digits; i++) {
        pow *= 10;
      }
      sb.append('.');
      for (int i = 0; i < digits; i++) {
        int d = n / pow;
        sb.append((char) ('0' + d));
        n -= d * pow;
        pow /= 10;
      }
    }
    sb.append('Z');
  }

  /**
   * Renders {@code map} with ascending key order (aeson order) while avoiding a {@code TreeMap}
   * copy when the map is already sorted: empty and single-entry maps are trivially ordered, and
   * naturally-ordered sorted maps (including {@code TreeMap}) plus any map whose iteration
   * already ascends are used as-is. Anything else falls back to a {@code TreeMap} copy, so the
   * bytes are identical either way.
   */
  @SuppressWarnings("unchecked")
  private static Iterable<Map.Entry<String, Object>> sortedEntries(Map<?, ?> map) {
    if (map.size() <= 1) {
      return (Iterable<Map.Entry<String, Object>>) (Iterable<?>) map.entrySet();
    }
    if (map instanceof TreeMap<?, ?> tree && tree.comparator() == null) {
      return (Iterable<Map.Entry<String, Object>>) (Iterable<?>) tree.entrySet();
    }
    if (map instanceof java.util.SortedMap<?, ?> sorted && sorted.comparator() == null) {
      return (Iterable<Map.Entry<String, Object>>) (Iterable<?>) sorted.entrySet();
    }
    String prev = null;
    boolean ordered = true;
    for (Object key : map.keySet()) {
      if (!(key instanceof String current)) {
        ordered = false;
        break;
      }
      if (prev != null && prev.compareTo(current) > 0) {
        ordered = false;
        break;
      }
      prev = current;
    }
    if (ordered) {
      return (Iterable<Map.Entry<String, Object>>) (Iterable<?>) map.entrySet();
    }
    return new TreeMap<>((Map<String, Object>) map).entrySet();
  }

  @SuppressWarnings("unchecked")
  static void appendValue(StringBuilder sb, Object value) {
    if (value == null) {
      sb.append("null");
    } else if (value instanceof String s) {
      sb.append('"');
      appendStringBody(sb, s);
      sb.append('"');
    } else if (value instanceof Boolean b) {
      sb.append(b.booleanValue() ? "true" : "false");
    } else if (value instanceof Long
        || value instanceof Integer
        || value instanceof Short
        || value instanceof Byte) {
      sb.append(value);
    } else if (value instanceof Double d) {
      // AD193: NaN/Infinity are not JSON; aeson renders a non-finite Double as null.
      sb.append(Double.isFinite(d) ? Double.toString(d) : "null");
    } else if (value instanceof Float f) {
      sb.append(Float.isFinite(f) ? Float.toString(f) : "null");
    } else if (value instanceof Map<?, ?> map) {
      sb.append('{');
      boolean first = true;
      for (Map.Entry<String, Object> entry : sortedEntries(map)) {
        if (!first) {
          sb.append(',');
        }
        first = false;
        sb.append('"');
        appendStringBody(sb, entry.getKey());
        sb.append("\":");
        appendValue(sb, entry.getValue());
      }
      sb.append('}');
    } else if (value instanceof List<?> list) {
      sb.append('[');
      boolean first = true;
      for (Object item : list) {
        if (!first) {
          sb.append(',');
        }
        first = false;
        appendValue(sb, item);
      }
      sb.append(']');
    } else {
      throw new IllegalArgumentException("unsupported trace value: " + value.getClass());
    }
  }

  /** Appends a string body with upstream aeson escaping (caller adds the quotes). */
  static void appendStringBody(StringBuilder sb, String s) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      switch (c) {
        case '"' -> sb.append("\\\"");
        case '\\' -> sb.append("\\\\");
        case '\n' -> sb.append("\\n");
        case '\r' -> sb.append("\\r");
        case '\t' -> sb.append("\\t");
        default -> {
          if (c < 0x20) {
            sb.append(String.format("\\u%04x", (int) c));
          } else {
            sb.append(c);
          }
        }
      }
    }
  }

  @Override
  public void flush() throws IOException {
    if (!async) {
      synchronized (writeLock) {
        flushOut();
      }
      return;
    }
    if (Thread.currentThread() == writer) {
      flushOut();
      return;
    }
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(SHUTDOWN_TIMEOUT_MILLIS);
    FlushBarrier barrier = new FlushBarrier();
    synchronized (lifecycle) {
      while (true) {
        if (writerFailure != null) {
          throw writerFailure;
        }
        if (closed.get()) {
          throw new IOException("locli trace emitter is closed");
        }
        if (queue.offer(barrier)) {
          pendingBarriers.add(barrier);
          break;
        }
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
          throw new IOException("timed out admitting locli trace flush");
        }
        try {
          TimeUnit.NANOSECONDS.timedWait(lifecycle, remaining);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
          throw new IOException("interrupted while flushing locli trace", e);
        }
      }
    }
    barrier.await(deadline);
  }

  @Override
  public void close() throws IOException {
    if (!async) {
      synchronized (writeLock) {
        flushOut();
      }
      return;
    }
    synchronized (lifecycle) {
      closed.set(true);
      lifecycle.notifyAll();
    }
    if (Thread.currentThread() == writer) {
      return;
    }
    try {
      writer.join(SHUTDOWN_TIMEOUT_MILLIS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IOException("interrupted while closing locli trace", e);
    }
    if (writer.isAlive()) {
      IOException failure = new IOException("timed out closing locli trace");
      failBarriers(failure);
      writer.interrupt();
      throw failure;
    }
    if (writerFailure != null) {
      throw writerFailure;
    }
  }

  private void failBarriers(IOException failure) {
    synchronized (lifecycle) {
      closed.set(true);
      if (writerFailure == null) {
        writerFailure = failure;
      }
      for (FlushBarrier barrier : pendingBarriers) {
        barrier.complete(writerFailure);
      }
      pendingBarriers.clear();
      lifecycle.notifyAll();
    }
  }

  private void flushOut() throws IOException {
    if (out instanceof Flushable flushable) {
      flushable.flush();
    }
  }

  /**
   * Background writer: drains up to {@link #ASYNC_BATCH_MAX} queued entries per batch into a
   * reused buffer, writes once, and flushes once per batch. Flush barriers cut the batch: lines
   * buffered so far are written and flushed before the barrier releases its waiter.
   */
  private void writerLoop() {
    StringBuilder buf = new StringBuilder(65_536);
    List<Object> batch = new ArrayList<>(ASYNC_BATCH_MAX);
    try {
      while (true) {
        batch.clear();
        Object first = queue.poll(100, TimeUnit.MILLISECONDS);
        if (first == null) {
          synchronized (lifecycle) {
            if (closed.get() && queue.isEmpty()) {
              break;
            }
          }
          continue;
        }
        batch.add(first);
        queue.drainTo(batch, ASYNC_BATCH_MAX - 1);
        synchronized (lifecycle) {
          lifecycle.notifyAll();
        }
        for (Object item : batch) {
          if (item instanceof FlushBarrier barrier) {
            writeAndFlushBuffer(buf);
            flushOut();
            synchronized (lifecycle) {
              pendingBarriers.remove(barrier);
              barrier.complete(null);
            }
            continue;
          }
          QueuedEvent event = (QueuedEvent) item;
          formatLine(buf, event.namespace, event.data, event.sev, event.at, event.threadId);
        }
        writeAndFlushBuffer(buf);
        flushOut();
      }
      flushOut();
    } catch (Throwable failure) {
      failBarriers(new IOException("locli trace writer failed", failure));
      LOG.log(System.Logger.Level.WARNING, "locli trace writer failed: " + failure);
      if (failure instanceof Error error) {
        throw error;
      }
    } finally {
      // Includes barriers already drained into the local batch when formatting or I/O failed.
      synchronized (lifecycle) {
        closed.set(true);
        for (FlushBarrier barrier : pendingBarriers) {
          barrier.complete(
              writerFailure != null
                  ? writerFailure
                  : new IOException("locli trace writer stopped before flush"));
        }
        pendingBarriers.clear();
        queue.clear();
        lifecycle.notifyAll();
      }
    }
  }

  private void writeAndFlushBuffer(StringBuilder buf) throws IOException {
    if (buf.length() != 0) {
      out.append(buf);
      buf.setLength(0);
    }
  }

  /** One queued event with its caller-stamped timestamp and emitting thread id. */
  private record QueuedEvent(
      String namespace, Map<String, Object> data, String sev, Instant at, String threadId) {}

  /** Flush checkpoint: the writer drains everything ahead of it, then releases the waiter. */
  private static final class FlushBarrier {
    final CountDownLatch latch = new CountDownLatch(1);

    private volatile IOException failure;

    synchronized void complete(IOException failure) {
      if (latch.getCount() != 0) {
        this.failure = failure;
        latch.countDown();
      }
    }

    void await(long deadline) throws IOException {
      try {
        if (!latch.await(Math.max(0, deadline - System.nanoTime()), TimeUnit.NANOSECONDS)) {
          throw new IOException("timed out flushing locli trace");
        }
        if (failure != null) {
          throw failure;
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("interrupted while flushing locli trace", e);
      }
    }
  }
}
