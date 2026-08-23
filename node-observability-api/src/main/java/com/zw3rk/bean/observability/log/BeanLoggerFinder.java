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

/**
 * The node's {@link System.LoggerFinder}, discovered process-wide via {@code
 * META-INF/services/java.lang.System$LoggerFinder}. Every {@link System#getLogger(String)} call the
 * node (and the libraries it runs) makes resolves to a {@link BeanConsoleLogger}, giving the whole
 * process one plain, stdout/stderr-preserving logging backend instead of the JDK default
 * {@code java.util.logging} routing.
 *
 * <p>This is the seam CLEAN-1 asked for: a single place the backend can later be swapped (structured
 * output, a file sink, a test capture) without touching any of the ~626 call sites. It lives in
 * {@code node-observability-api} — the zero-dependency observability seam module — so a single
 * registration reaches both production (node-app depends on it at runtime) and every module's test
 * JVM (testkit depends on it, and every logging module depends on testkit for tests). That parity
 * matters: a test that captures {@code System.out}/{@code System.err} to assert on a migrated log
 * line only works if this backend — which resolves the stream lazily per call — is the one active,
 * rather than the JDK default {@code java.util.logging} finder (whose ConsoleHandler binds the
 * original stderr at init and so misses a later {@code setErr}).
 */
public final class BeanLoggerFinder extends System.LoggerFinder {

  public BeanLoggerFinder() {
    // Explicit no-arg constructor: a LoggerFinder is instantiated by ServiceLoader reflectively and
    // extremely early in startup. Keep it trivial — no field init, no class-load side effects.
  }

  @Override
  public System.Logger getLogger(String name, Module module) {
    return new BeanConsoleLogger(name);
  }
}
