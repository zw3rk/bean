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
package com.zw3rk.bean.node.log;

/**
 * The node's {@link System.LoggerFinder}, discovered process-wide via {@code
 * META-INF/services/java.lang.System$LoggerFinder}. Every {@link System#getLogger(String)} call the
 * node (and the libraries it runs) makes resolves to a {@link BeanConsoleLogger}, giving the whole
 * process one plain, stdout/stderr-preserving logging backend instead of the JDK default
 * {@code java.util.logging} routing.
 *
 * <p>This is the seam CLEAN-1 asked for: a single place the backend can later be swapped (structured
 * output, a file sink, a test capture) without touching any of the ~626 call sites. It ships in
 * {@code node-app} (the executable), so it is only active when the node runs — library unit tests,
 * which run without node-app on their classpath, keep the JDK default finder, which is fine because
 * they do not assert on operational log formatting.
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
