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
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.TreeMap;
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
 * <p>One {@code putStrLn}-style line per event, flushed per line when the sink is a {@link
 * java.io.Writer}. The emitter is thread-safe: concurrent emits are serialised so lines never
 * interleave.
 */
public final class LocliTraceEmitter implements Flushable, Closeable {

  private static final DateTimeFormatter AT_SECONDS =
      DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(ZoneOffset.UTC);

  private final Appendable out;
  private final Supplier<Instant> clock;
  private final String host;
  private final Supplier<String> thread;

  /**
   * @param out sink receiving one JSON line plus {@code '\n'} per event
   * @param clock source of the {@code at} timestamp (inject a fixed clock for golden tests)
   * @param host value of the {@code host} key (see {@link #defaultHost()})
   * @param thread source of the {@code thread} key (inject a fixed value for golden tests)
   */
  public LocliTraceEmitter(
      Appendable out, Supplier<Instant> clock, String host, Supplier<String> thread) {
    this.out = Objects.requireNonNull(out, "out");
    this.clock = Objects.requireNonNull(clock, "clock");
    this.host = Objects.requireNonNull(host, "host");
    this.thread = Objects.requireNonNull(thread, "thread");
  }

  /** Emitter writing to the given sink with the live clock, host and thread id. */
  public LocliTraceEmitter(Appendable out) {
    this(out, Instant::now, defaultHost(), () -> String.valueOf(Thread.currentThread().threadId()));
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
  public synchronized void emit(TraceEvent event) {
    emit(event.namespace(), event.data(), event.sev(), clock.get());
  }

  /**
   * Emits one raw namespace plus data payload (must contain {@code kind}) at {@code Info}
   * severity.
   */
  public synchronized void emit(String namespace, Map<String, Object> data) {
    emit(namespace, data, "Info", clock.get());
  }

  private void emit(String namespace, Map<String, Object> data, String sev, Instant at) {
    Objects.requireNonNull(namespace, "namespace");
    Objects.requireNonNull(data, "data");
    Objects.requireNonNull(sev, "sev");
    if (!data.containsKey("kind")) {
      throw new IllegalArgumentException("trace data must carry a 'kind' key");
    }
    StringBuilder line = new StringBuilder(256);
    line.append("{\"at\":\"");
    appendAt(line, at);
    line.append("\",\"ns\":\"");
    appendStringBody(line, namespace);
    line.append("\",\"data\":");
    appendValue(line, new TreeMap<>(data));
    line.append(",\"sev\":\"");
    appendStringBody(line, sev);
    line.append("\",\"thread\":\"");
    appendStringBody(line, thread.get());
    line.append("\",\"host\":\"");
    appendStringBody(line, host);
    line.append("\"}\n");
    try {
      out.append(line);
      if (out instanceof java.io.Writer writer) {
        writer.flush();
      }
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  /** Formats {@code at} per the upstream rule: no fraction when zero, else trimmed to 9 digits. */
  static void appendAt(StringBuilder sb, Instant at) {
    sb.append(AT_SECONDS.format(at));
    int nano = at.getNano();
    if (nano != 0) {
      String frac = String.format(java.util.Locale.ROOT, "%09d", nano).replaceFirst("0+$", "");
      sb.append('.').append(frac);
    }
    sb.append('Z');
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
      sb.append(Double.toString(d));
    } else if (value instanceof Float f) {
      sb.append(Float.toString(f));
    } else if (value instanceof Map<?, ?> map) {
      sb.append('{');
      boolean first = true;
      for (Map.Entry<?, ?> entry : new TreeMap<>((Map<String, Object>) map).entrySet()) {
        if (!first) {
          sb.append(',');
        }
        first = false;
        sb.append('"');
        appendStringBody(sb, (String) entry.getKey());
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
  public synchronized void flush() throws IOException {
    if (out instanceof Flushable flushable) {
      flushable.flush();
    }
  }

  @Override
  public void close() throws IOException {
    flush();
  }
}
