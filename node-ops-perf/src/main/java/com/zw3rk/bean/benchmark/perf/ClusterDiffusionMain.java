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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Stream;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordingFile;

/**
 * {@code bean-perf cluster} CLI — reads every {@code *.jfr} in a directory (one recording per node,
 * the file stem as the node id) and prints the cross-host diffusion report
 * (lode/plan/live-performance-framework.md §6 D10). Driven by {@code make perf-cluster RECS=<dir>}.
 */
public final class ClusterDiffusionMain {

  private ClusterDiffusionMain() {}

  public static void main(String[] args) throws Exception {
    String dirProp = System.getProperty("bean.perf.recs", args.length > 0 ? args[0] : null);
    if (dirProp == null || dirProp.isBlank()) {
      System.err.println("usage: bean-perf cluster  RECS=<dir of per-node .jfr>");
      System.exit(2);
      return;
    }
    Path dir = Path.of(dirProp);
    if (!Files.isDirectory(dir)) {
      System.err.println("perf-cluster: not a directory: " + dir);
      System.exit(2);
      return;
    }
    Map<String, List<RecordedEvent>> byNode = new LinkedHashMap<>();
    try (Stream<Path> files = Files.list(dir)) {
      for (Path p : files.filter(f -> f.toString().endsWith(".jfr")).sorted().toList()) {
        String node = p.getFileName().toString().replaceFirst("\\.jfr$", "");
        try {
          byNode.put(node, RecordingFile.readAllEvents(p));
        } catch (IOException corrupt) {
          System.err.println("perf-cluster: skipping unreadable recording " + p + ": " + corrupt);
        }
      }
    }
    if (byNode.isEmpty()) {
      System.err.println("no .jfr recordings found in " + dir);
      System.exit(2);
      return;
    }

    ClusterDiffusion.Report report =
        ClusterDiffusion.reduce(ClusterDiffusion.ingest(byNode).values(), byNode.size());
    System.out.println(report.toText());
    String out = System.getProperty("bean.perf.out");
    if (out != null && !out.isBlank()) {
      Files.writeString(Path.of(out), report.toJson() + "\n");
      System.err.println("wrote JSON → " + out);
    } else {
      System.out.println();
      System.out.println(report.toJson());
    }
  }
}
