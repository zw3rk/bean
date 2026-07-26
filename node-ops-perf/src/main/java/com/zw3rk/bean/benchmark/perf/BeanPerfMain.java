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
package com.zw3rk.bean.benchmark.perf;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

/**
 * {@code bean-perf} — the offline analyser CLI, bean's locli
 * (lode/plan/live-performance-framework.md §5). Reads a {@code .jfr} recording and prints the
 * requested analysis (a human table on stdout and a machine-parseable JSON line, optionally to
 * {@code -Dbean.perf.out}).
 *
 * <p>Driven by {@code make perf-analyse REC=run.jfr MODE=blockprop|machperf|all}. Parameters arrive
 * as system properties ({@code bean.perf.rec/mode/out}, forwarded by the build), with positional
 * args as a fallback.
 */
public final class BeanPerfMain {

  private BeanPerfMain() {}

  public static void main(String[] args) throws Exception {
    String recProp = prop("bean.perf.rec", args, 0);
    if (recProp == null || recProp.isBlank()) {
      System.err.println(
          "usage: bean-perf  REC=<recording.jfr>  [MODE=blockprop|machperf|forge|all]");
      System.exit(2);
      return;
    }
    Path rec = Path.of(recProp);
    if (!Files.isRegularFile(rec)) {
      System.err.println("bean-perf: not a readable recording: " + rec);
      System.exit(2);
      return;
    }
    String mode = orDefault(prop("bean.perf.mode", args, 1), "blockprop");
    List<RecordedEvent> events;
    try {
      events = RecordingFile.readAllEvents(rec);
    } catch (IOException unreadable) {
      // A truncated (crash-dumped) or non-JFR file — exit 2 with a clear message rather than a
      // raw EOFException/IOException stack trace.
      System.err.println("bean-perf: could not read recording " + rec + ": " + unreadable);
      System.exit(2);
      return;
    }

    StringBuilder json = new StringBuilder();
    StringBuilder text = new StringBuilder();
    boolean all = mode.equals("all");
    if (all || mode.equals("blockprop")) {
      BlockProp.Report r = BlockProp.reduce(BlockProp.ingest(events).values());
      text.append(r.toText()).append('\n');
      json.append(r.toJson()).append('\n');
    }
    if (all || mode.equals("machperf")) {
      MachPerf.Report r = MachPerf.reduce(events);
      text.append(r.toText()).append('\n');
      json.append(r.toJson()).append('\n');
    }
    if (all || mode.equals("forge")) {
      ForgePerf.Report r = ForgePerf.reduce(events);
      text.append(r.toText()).append('\n');
      json.append(r.toJson()).append('\n');
    }
    if (text.isEmpty()) {
      System.err.println("unknown MODE '" + mode + "' (blockprop|machperf|forge|all)");
      System.exit(2);
      return;
    }

    System.out.print(text);
    String out = System.getProperty("bean.perf.out");
    if (out != null && !out.isBlank()) {
      Files.writeString(Path.of(out), json.toString());
      System.err.println("wrote JSON → " + out);
    } else {
      System.out.println();
      System.out.print(json);
    }
  }

  private static String prop(String key, String[] args, int argIndex) {
    String v = System.getProperty(key);
    if (v != null) {
      return v;
    }
    return args.length > argIndex ? args[argIndex] : null;
  }

  private static String orDefault(String v, String def) {
    return v == null || v.isBlank() ? def : v;
  }
}
