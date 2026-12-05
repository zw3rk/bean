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
package com.zw3rk.bean.node;

import com.zw3rk.bean.consensus.ForgeTrace;
import com.zw3rk.bean.observability.trace.LocliTraceEmitter;
import java.util.ArrayList;
import java.util.List;

/**
 * Test sink for the forge clock. Installs the production {@link ProducerWiring} listener, which
 * builds each locli line only inside {@link LocliTraceHookup#emit}. Call {@link #uninstall} in a
 * {@code finally}.
 */
public final class LocliForgeCapture {

  private final StringBuilder out = new StringBuilder();

  /** Replaces any installed emitter with one that appends to this capture. */
  public void install() {
    out.setLength(0);
    LocliTraceHookup.clearInstalledForTests();
    LocliTraceHookup.setInstalledForTests(new LocliTraceEmitter(out));
  }

  /** Trace-off: no emitter, so the production listener's supplier does not run. */
  public void uninstall() {
    LocliTraceHookup.clearInstalledForTests();
    // The BlockContext tip supplier is process-global: a test that sets it must not leak it
    // into a test that expects no BlockContext lines. Production sets it once and never clears.
    ProducerWiring.setBlockContextTip(null);
  }

  /** Drops lines already written. The installed emitter keeps appending here. */
  public void reset() {
    out.setLength(0);
  }

  /** The jsonl written since {@link #install} or {@link #reset}. */
  public String text() {
    return out.toString();
  }

  /** The listener {@code ProducerWiring} installs on every pool loop. */
  public static ForgeTrace listener() {
    return ProducerWiring.locliForgeTrace();
  }

  /** {@code ns} values in file order. */
  public static List<String> namespaces(String trace) {
    List<String> names = new ArrayList<>();
    String needle = "\"ns\":\"";
    int from = 0;
    while (true) {
      int at = trace.indexOf(needle, from);
      if (at < 0) {
        break;
      }
      int start = at + needle.length();
      int end = trace.indexOf('"', start);
      names.add(trace.substring(start, end));
      from = end + 1;
    }
    return names;
  }
}
