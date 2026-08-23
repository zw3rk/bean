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

import java.io.PrintStream;
import java.text.MessageFormat;
import java.util.ResourceBundle;

/**
 * The node's {@link System.Logger} backend: a deliberately plain console logger that preserves the
 * exact stream behaviour the codebase had before the logging seam existed.
 *
 * <p>Before the seam, operational signals were {@code System.out.println} (stdout) and errors were
 * {@code System.err.println}/{@code printStackTrace} (stderr). The 626-site migration replaces those
 * raw prints with {@link System.Logger} calls (CLEAN-1); this backend keeps them going to the SAME
 * streams and in the SAME plain, prefix-free form, so a live producer's stdout/stderr and any
 * operator tooling that greps them are unchanged. It intentionally does NOT adopt the JDK default
 * {@code java.util.logging} routing (everything to stderr with a timestamped multi-line format),
 * which would have moved and reformatted every operational line.
 *
 * <p>Routing: {@link Level#ERROR} and {@link Level#WARNING} go to stderr; everything else
 * ({@link Level#INFO} and, when enabled, the finer levels) goes to stdout. {@link Level#TRACE}/
 * {@link Level#DEBUG} are suppressed unless {@code -Dcardano.bean.log.debug=true} is set, matching
 * the pre-seam reality where there were no debug-level prints on the hot path.
 *
 * <p>Kept minimal on purpose: a {@link System.LoggerFinder} is consulted extremely early in process
 * startup, so this class has no static state and touches nothing that might not be ready yet.
 */
final class BeanConsoleLogger implements System.Logger {

  private static final boolean DEBUG = Boolean.getBoolean("cardano.bean.log.debug");

  private final String name;

  BeanConsoleLogger(String name) {
    this.name = name;
  }

  @Override
  public String getName() {
    return name;
  }

  @Override
  public boolean isLoggable(Level level) {
    if (level == Level.OFF) {
      return false;
    }
    if (level == Level.ALL) {
      return true;
    }
    if (level == Level.TRACE || level == Level.DEBUG) {
      return DEBUG;
    }
    return true; // INFO, WARNING, ERROR — always emitted, as the pre-seam prints were
  }

  private static PrintStream streamFor(Level level) {
    return (level == Level.ERROR || level == Level.WARNING) ? System.err : System.out;
  }

  @Override
  public void log(Level level, ResourceBundle bundle, String msg, Throwable thrown) {
    if (!isLoggable(level)) {
      return;
    }
    PrintStream out = streamFor(level);
    // Synchronize on the stream so a message and its stack trace stay contiguous under concurrency,
    // exactly as a single println was atomic per line.
    synchronized (out) {
      out.println(msg);
      if (thrown != null) {
        thrown.printStackTrace(out);
      }
    }
  }

  @Override
  public void log(Level level, ResourceBundle bundle, String format, Object... params) {
    if (!isLoggable(level)) {
      return;
    }
    String msg =
        (params == null || params.length == 0) ? format : MessageFormat.format(format, params);
    streamFor(level).println(msg);
  }
}
