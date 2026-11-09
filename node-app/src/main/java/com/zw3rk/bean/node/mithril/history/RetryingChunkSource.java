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
package com.zw3rk.bean.node.mithril.history;

import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import java.io.EOFException;
import java.io.IOException;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.UnknownHostException;
import java.net.http.HttpTimeoutException;
import java.security.cert.CertificateException;
import java.time.Duration;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.LongSupplier;
import java.util.regex.Pattern;
import javax.net.ssl.SSLException;

/**
 * Wall-clock-bounded retry of a network-class fetch failure, for the history tools. {@link
 * MithrilCdnClient} already retries a fixed number of times with a short backoff; a longer outage
 * or one {@code Connection reset} that outlasts that stopped the full-mainnet backfill for 5.5
 * hours. This wrapper keeps trying one chunk, with a doubling backoff capped at {@code maxBackoff},
 * until {@code window} of wall-clock time has passed since the first failure, then rethrows the
 * last failure. Every retry logs a WARNING.
 *
 * <p>Only an {@link IOException} of the network class is retried (see {@link #isNetworkClass}).
 * Anything else, a {@link com.zw3rk.bean.node.mithril.MithrilVerificationException} and a
 * digest mismatch (raised later by the runner) included, passes through at once. Wrap the CDN
 * client with it BELOW the certified-digests gate so that a verification failure of the list is
 * never retried.
 */
final class RetryingChunkSource implements ImmutableChunkSource {

  /** The sleep, replaceable by a test. */
  @FunctionalInterface
  interface Sleeper {
    void sleep(Duration d) throws InterruptedException;
  }

  /** A server error as {@link MithrilCdnClient} words it: "chunk N (url) -> HTTP 5xx". */
  private static final Pattern SERVER_ERROR = Pattern.compile("-> HTTP (?:5\\d\\d|408|425|429)\\b");

  /**
   * A body stream that the JDK HTTP client ended under the reader, mid-download. The body {@code
   * InputStream} ({@code ResponseSubscribers.HttpResponseInputStream}) throws {@code
   * IOException("closed", cause)} on every read after the exchange failed, and the HTTP/2 stream
   * layer words a server-side stream end as "Received RST_STREAM: ...", "RST_STREAM received ...",
   * "Stream N cancelled", "stream closed", "Connection closed" or "request not processed by peer".
   * None is a {@link java.net.SocketException}, so such a mid-body failure used to be classified as
   * permanent: the 17 h 56 min full-mainnet run died at chunk 7295 with a bare
   * "java.io.IOException: closed" (the wrapped cause was not logged) and not one retry. They are
   * connection failures, not content failures: the chunk is verified against the certified digest
   * list after the retry anyway.
   */
  private static final Pattern STREAM_ENDED =
      Pattern.compile(
          "closed|stream closed|Connection closed|request not processed by peer"
              + "|Received RST_STREAM.*|RST_STREAM received.*|Stream \\d+ cancelled.*");

  private final ImmutableChunkSource delegate;
  private final Duration window;
  private final Duration initialBackoff;
  private final Duration maxBackoff;
  private final Consumer<String> warn;
  private final Sleeper sleeper;
  private final LongSupplier nanoClock;

  RetryingChunkSource(
      ImmutableChunkSource delegate,
      Duration window,
      Duration initialBackoff,
      Duration maxBackoff,
      Consumer<String> warn,
      Sleeper sleeper,
      LongSupplier nanoClock) {
    this.delegate = Objects.requireNonNull(delegate, "delegate");
    this.window = Objects.requireNonNull(window, "window");
    this.initialBackoff = Objects.requireNonNull(initialBackoff, "initialBackoff");
    this.maxBackoff = Objects.requireNonNull(maxBackoff, "maxBackoff");
    this.warn = Objects.requireNonNull(warn, "warn");
    this.sleeper = Objects.requireNonNull(sleeper, "sleeper");
    this.nanoClock = Objects.requireNonNull(nanoClock, "nanoClock");
  }

  /** The production wiring: real clock, 5 s first backoff, 60 s cap. */
  static ImmutableChunkSource wrap(
      ImmutableChunkSource delegate, Duration window, Consumer<String> warn) {
    return window.isZero() || window.isNegative()
        ? delegate
        : new RetryingChunkSource(
            delegate,
            window,
            Duration.ofSeconds(5),
            Duration.ofSeconds(60),
            warn,
            d -> Thread.sleep(d.toMillis()),
            System::nanoTime);
  }

  @Override
  public ImmutableFileReconstructor.Trio fetch(long chunkNo) throws IOException {
    // ZD207: the window runs from the FIRST FAILURE, not from the first attempt, so a slow first
    // failure (a long download that then resets) cannot use the whole window up with no retry.
    Long firstFailure = null;
    Duration backoff = initialBackoff;
    for (int attempt = 1; ; attempt++) {
      try {
        return delegate.fetch(chunkNo);
      } catch (IOException e) {
        long now = nanoClock.getAsLong();
        if (firstFailure == null) {
          firstFailure = now;
        }
        Duration elapsed = Duration.ofNanos(now - firstFailure);
        if (!isNetworkClass(e) || elapsed.compareTo(window) >= 0) {
          throw e;
        }
        Duration remaining = window.minus(elapsed);
        Duration pause = backoff.compareTo(remaining) < 0 ? backoff : remaining;
        warn.accept(
            "WARNING: chunk "
                + chunkNo
                + " fetch attempt "
                + attempt
                + " failed ("
                + e
                + "); retrying in "
                + pause.toSeconds()
                + " s, "
                + remaining.toSeconds()
                + " s of the retry window left");
        try {
          sleeper.sleep(pause);
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          throw new IOException("interrupted waiting to retry chunk " + chunkNo, e);
        }
        Duration next = backoff.multipliedBy(2);
        backoff = next.compareTo(maxBackoff) < 0 ? next : maxBackoff;
      }
    }
  }

  /**
   * A failure of the connection, not of the content: a socket error (reset, refused, timeout), an
   * HTTP timeout, a name-resolution error, a stream cut short, a TLS transport error that is not a
   * certificate rejection, a body stream the HTTP client ended mid-download (see {@link
   * #STREAM_ENDED}), or a 5xx answer. A 4xx, a corrupt archive and a missing entry are not.
   */
  static boolean isNetworkClass(Throwable e) {
    int depth = 0;
    for (Throwable t = e; t != null && depth < 8; t = t.getCause(), depth++) {
      if (t instanceof CertificateException) {
        return false;
      }
    }
    depth = 0;
    for (Throwable t = e; t != null && depth < 8; t = t.getCause(), depth++) {
      if (t instanceof SocketException
          || t instanceof SocketTimeoutException
          || t instanceof HttpTimeoutException
          || t instanceof UnknownHostException
          || t instanceof EOFException
          || t instanceof SSLException) {
        return true;
      }
      String m = t.getMessage();
      if (m != null
          && (SERVER_ERROR.matcher(m).find()
              || STREAM_ENDED.matcher(m).matches()
              || m.contains("Connection reset")
              || m.contains("header parser received no bytes"))) {
        return true;
      }
    }
    return false;
  }
}
