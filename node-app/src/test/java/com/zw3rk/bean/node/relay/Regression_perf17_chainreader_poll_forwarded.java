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
package com.zw3rk.bean.node.relay;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Regression for PERF-17 (and DIFF-2's class): a {@link ChainReader} <b>decorator</b> — one that
 * wraps another reader (holds a {@code ChainReader} delegate field) — must forward the two methods
 * whose interface default would silently degrade the wrapped reader:
 *
 * <ul>
 *   <li><b>{@link ChainReader#awaitNextHeader}</b> (PERF-17): its default is a 25 ms poll loop. A
 *       decorator that does not override it re-introduces polling latency on top of the production
 *       readers' event-driven wait — a freshly forged block would roll forward up to 25 ms late.
 *   <li><b>{@link ChainReader#peekBlock}</b> (DIFF-2): its default delegates to {@code block()}, so
 *       a decorator that does not override it routes a BlockFetch preflight through its own
 *       {@code block()} — double-counting served blocks / recording phantom pulls.
 * </ul>
 *
 * <p><b>Future-proof guard.</b> The test reflectively enumerates every concrete {@code ChainReader}
 * in this package that holds a {@code ChainReader} delegate (the decorator shape) and asserts each
 * <em>declares its own</em> {@code awaitNextHeader(Point, Duration)} and {@code peekBlock(Point)} —
 * so a decorator added later that forgets either override fails here rather than silently shipping.
 * A behavioural spy check pins the two current decorators end-to-end for good measure.
 */
final class Regression_perf17_chainreader_poll_forwarded {

  private static final String RELAY_PKG = "com.zw3rk.bean.node.relay";

  /** A delegate that flags which method it was asked to serve (so we can tell forward from default). */
  private static final class SpyReader implements ChainReader {
    volatile boolean awaitCalled;
    volatile boolean peekCalled;
    volatile boolean nextHeaderCalled;
    volatile boolean blockCalled;

    @Override
    public Tip tip() {
      return new Tip(Point.ORIGIN, 0);
    }

    @Override
    public Optional<Point> findIntersect(List<Point> points) {
      return Optional.of(Point.ORIGIN);
    }

    @Override
    public Optional<ServedHeader> nextHeader(Point cursor) {
      nextHeaderCalled = true;
      return Optional.empty();
    }

    @Override
    public Optional<ServedHeader> awaitNextHeader(Point cursor, Duration timeout) {
      awaitCalled = true; // an event-driven override, distinguishable from the polling default
      return Optional.of(new ServedHeader(Point.at(1, new byte[32]), new byte[] {1}));
    }

    @Override
    public Optional<byte[]> block(Point point) {
      blockCalled = true;
      return Optional.of(new byte[] {2});
    }

    @Override
    public Optional<byte[]> peekBlock(Point point) {
      peekCalled = true; // a non-observing override, distinguishable from the block() default
      return Optional.of(new byte[] {3});
    }
  }

  // ── future-proof guard: every decorator in the package declares both overrides ────────────────

  @Test
  void everyChainReaderDecoratorDeclaresAwaitNextHeaderAndPeekBlock() {
    List<Class<?>> decorators = decoratorReaders();
    // The scan must actually see the current decorators — otherwise it is a silent no-op that would
    // never catch a future regression.
    assertTrue(
        decorators.contains(LoggingChainReader.class),
        "the scan must find LoggingChainReader (the diffusion-logging decorator)");
    assertTrue(
        decorators.contains(ParkTrackingChainReader.class),
        "the scan must find ParkTrackingChainReader (the parked-at-tip decorator)");

    for (Class<?> d : decorators) {
      assertDeclares(d, "awaitNextHeader", Point.class, Duration.class); // PERF-17
      assertDeclares(d, "peekBlock", Point.class); // DIFF-2
    }
  }

  // ── behavioural pin: the two current decorators forward, not default ──────────────────────────

  @Test
  void loggingChainReaderForwardsAwaitAndPeekToTheDelegate() {
    SpyReader spy = new SpyReader();
    LoggingChainReader reader = new LoggingChainReader(spy, "peer", (String msg) -> {});
    assertForwards(reader, spy);
  }

  @Test
  void parkTrackingChainReaderForwardsAwaitAndPeekToTheDelegate() {
    SpyReader spy = new SpyReader();
    ParkTrackingChainReader reader =
        new ParkTrackingChainReader(spy, "peer", new RelayPeerRegistry());
    assertForwards(reader, spy);
  }

  /** The decorator must hit the delegate's event-driven await + non-observing peek, not the defaults. */
  private static void assertForwards(ChainReader decorator, SpyReader spy) {
    decorator.awaitNextHeader(Point.ORIGIN, Duration.ofMillis(1));
    assertTrue(spy.awaitCalled, "awaitNextHeader must forward to the delegate's event-driven wait");
    assertFalse(
        spy.nextHeaderCalled, "must NOT fall back to the polling default (which polls nextHeader)");

    decorator.peekBlock(Point.at(1, new byte[32]));
    assertTrue(spy.peekCalled, "peekBlock must forward to the delegate's non-observing peek");
    assertFalse(spy.blockCalled, "must NOT fall back to the peekBlock->block() default (DIFF-2)");
  }

  // ── helpers ───────────────────────────────────────────────────────────────────────────────────

  private static void assertDeclares(Class<?> c, String method, Class<?>... params) {
    try {
      c.getDeclaredMethod(method, params);
    } catch (NoSuchMethodException e) {
      fail(
          c.getSimpleName()
              + " is a ChainReader decorator but does not override "
              + method
              + " — it would silently fall back to the interface default (PERF-17/DIFF-2).");
    }
  }

  /**
   * Concrete {@link ChainReader}s in the relay package that hold a {@code ChainReader} delegate
   * field (the decorator shape). Scans the compiled package directory so a decorator added later is
   * enumerated automatically. Falls back to the two known decorators if the classes are not on a
   * plain-file class path (so the guard still asserts something).
   */
  private static List<Class<?>> decoratorReaders() {
    List<Class<?>> found = new ArrayList<>();
    try {
      Path dir = packageDir();
      try (Stream<Path> files = Files.list(dir)) {
        for (Path p : (Iterable<Path>) files::iterator) {
          String file = p.getFileName().toString();
          if (!file.endsWith(".class") || file.contains("$")) {
            continue; // skip nested/anonymous/synthetic class files
          }
          Class<?> c = Class.forName(RELAY_PKG + "." + file.substring(0, file.length() - 6));
          if (isConcreteDecorator(c)) {
            found.add(c);
          }
        }
      }
    } catch (Exception scanUnavailable) {
      // Non-file class path (e.g. a jar): fall back so the assertions still run on the known set.
      found.clear();
      found.add(LoggingChainReader.class);
      found.add(ParkTrackingChainReader.class);
    }
    return found;
  }

  private static boolean isConcreteDecorator(Class<?> c) {
    if (!ChainReader.class.isAssignableFrom(c)
        || c.isInterface()
        || Modifier.isAbstract(c.getModifiers())
        || c.isSynthetic()) {
      return false;
    }
    for (Field f : c.getDeclaredFields()) {
      if (f.getType() == ChainReader.class) {
        return true; // holds a delegate ⇒ a decorator
      }
    }
    return false;
  }

  /** The directory of the compiled relay-package classes, anchored on a MAIN class in it. */
  private static Path packageDir() throws Exception {
    // Anchor on LoggingChainReader (a MAIN class) so we scan build/classes/.../main, never the test
    // output dir — test doubles must not be mistaken for production decorators.
    return Paths.get(LoggingChainReader.class.getResource("LoggingChainReader.class").toURI())
        .getParent();
  }
}
