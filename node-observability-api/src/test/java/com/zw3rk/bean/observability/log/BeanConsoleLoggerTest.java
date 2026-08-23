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
package com.zw3rk.bean.observability.log;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.System.Logger.Level;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The logging seam's backend (CLEAN-1) must preserve the pre-seam {@code println} behaviour exactly:
 * INFO to stdout, WARNING/ERROR to stderr, plain (prefix-free) one line per message, with a
 * throwable's stack trace on the same stream. If it drifted to the JDK default {@code
 * java.util.logging} routing (everything to stderr, timestamped multi-line), a live producer's
 * stdout and any operator grep would silently change.
 */
final class BeanConsoleLoggerTest {

  private final PrintStream realOut = System.out;
  private final PrintStream realErr = System.err;
  private final ByteArrayOutputStream out = new ByteArrayOutputStream();
  private final ByteArrayOutputStream err = new ByteArrayOutputStream();

  private void capture() {
    System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
    System.setErr(new PrintStream(err, true, StandardCharsets.UTF_8));
  }

  @AfterEach
  void restore() {
    System.setOut(realOut);
    System.setErr(realErr);
  }

  private String out() {
    return out.toString(StandardCharsets.UTF_8);
  }

  private String err() {
    return err.toString(StandardCharsets.UTF_8);
  }

  @Test
  void infoGoesToStdoutPlain() {
    capture();
    System.Logger log = new BeanConsoleLogger("test");
    log.log(Level.INFO, "hello world");
    assertEquals("hello world" + System.lineSeparator(), out(), "INFO is plain stdout, no prefix");
    assertEquals("", err(), "INFO must not touch stderr");
  }

  @Test
  void warningAndErrorGoToStderrPlain() {
    capture();
    System.Logger log = new BeanConsoleLogger("test");
    log.log(Level.WARNING, "careful");
    log.log(Level.ERROR, "boom");
    assertEquals("", out(), "WARNING/ERROR must not touch stdout");
    assertEquals(
        "careful" + System.lineSeparator() + "boom" + System.lineSeparator(),
        err(),
        "WARNING and ERROR are plain stderr");
  }

  @Test
  void throwableStackTraceFollowsOnTheSameStream() {
    capture();
    System.Logger log = new BeanConsoleLogger("test");
    log.log(Level.ERROR, "failed", new IllegalStateException("nope"));
    String e = err();
    assertTrue(e.startsWith("failed" + System.lineSeparator()), "message first, on stderr");
    assertTrue(e.contains("java.lang.IllegalStateException: nope"), "stack trace on the same stream");
    assertEquals("", out(), "an error's trace never leaks to stdout");
  }

  @Test
  void parameterizedMessagesUseMessageFormat() {
    capture();
    System.Logger log = new BeanConsoleLogger("test");
    // System.Logger's parameterized form is java.text.MessageFormat: keep the args grouping-free
    // (a small int + a String) so the assertion is locale-independent — MessageFormat would render
    // e.g. 1000 as "1,000" under en-* locales. Migration sites almost always pass one pre-built
    // string, so this path is exercised rarely, but the backend must honour the contract.
    log.log(Level.INFO, "epoch {0} pool {1}", 42, "beanX");
    assertEquals("epoch 42 pool beanX" + System.lineSeparator(), out());
  }

  @Test
  void debugAndTraceSuppressedByDefault() {
    System.Logger log = new BeanConsoleLogger("test");
    assertFalse(log.isLoggable(Level.DEBUG), "DEBUG suppressed unless -Dcardano.bean.log.debug");
    assertFalse(log.isLoggable(Level.TRACE), "TRACE suppressed unless -Dcardano.bean.log.debug");
    assertTrue(log.isLoggable(Level.INFO), "INFO always emitted");
    assertTrue(log.isLoggable(Level.WARNING), "WARNING always emitted");
    assertTrue(log.isLoggable(Level.ERROR), "ERROR always emitted");
    assertFalse(log.isLoggable(Level.OFF), "OFF never emits");

    capture();
    log.log(Level.DEBUG, "noise");
    assertEquals("", out(), "a suppressed level writes nothing");
    assertEquals("", err(), "a suppressed level writes nothing");
  }

  @Test
  void finderReturnsAConsoleLogger() {
    System.Logger log = new BeanLoggerFinder().getLogger("some.name", BeanConsoleLoggerTest.class.getModule());
    assertEquals("some.name", log.getName());
    assertTrue(log instanceof BeanConsoleLogger, "the finder hands out the plain console backend");
  }
}
