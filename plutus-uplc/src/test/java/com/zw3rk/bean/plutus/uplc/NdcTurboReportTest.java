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
package com.zw3rk.bean.plutus.uplc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.NdcTurboStats.Row;
import java.io.BufferedWriter;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Writes bean's {@code uplc-turbo} pragma report (conformance/ndc/README.md, REPORT 3.4 NDC-12):
 * the 10,000 benchmark ids of the reference report, measured by {@link NdcTurboMeasure}. Read-only
 * on the evaluator; it measures and optimises nothing.
 *
 * <p>Inputs: {@code <ndc.cache>/turbo/subset/{ids.tsv, <epoch>/<id>}} (made by {@code
 * conformance/ndc/turbo.sh}). Outputs in {@code ndc.reportDir}: {@code uplc-turbo.json} (the
 * report) and {@code uplc-turbo.diagnostics.json} (JVM, wall time, warm-up and the DeepStack
 * comparison). Development knobs, all system properties: {@code ndc.turbo.limit=N} measures only
 * the first N ids and writes {@code uplc-turbo.smoke.json} instead (never mistakable for the real
 * report), {@code ndc.turbo.warmup} (scripts used to warm the JIT, default 300), {@code
 * ndc.turbo.deepstackSample} (scripts re-measured through the public DeepStack entries for the
 * diagnostics, default 200).
 *
 * <p>The whole run happens on one dedicated thread with a 512 MiB stack, so the evaluator and the
 * decoder run on a thread this test controls (see {@link NdcTurboMeasure}).
 */
@Tag("ndc")
@Tag("ndc-turbo")
class NdcTurboReportTest {

  private record Entry(String id, int epoch) {}

  @Test
  void writesTheTurboReport() throws Exception {
    Path cache = Path.of(requiredProperty("ndc.cache"));
    Path reportDir = Path.of(requiredProperty("ndc.reportDir"));
    Path subset = cache.resolve("turbo").resolve("subset");
    Path idsFile = subset.resolve("ids.tsv");
    assertTrue(
        Files.isRegularFile(idsFile),
        "no subset at " + subset + "; run conformance/ndc/turbo.sh --extract-only");

    List<Entry> entries = new ArrayList<>();
    for (String line : Files.readAllLines(idsFile, StandardCharsets.UTF_8)) {
      if (line.isBlank()) {
        continue;
      }
      String[] f = line.split("\t");
      entries.add(new Entry(f[0], Integer.parseInt(f[1])));
    }
    int limit = Integer.getInteger("ndc.turbo.limit", 0);
    boolean smoke = limit > 0;
    if (smoke) {
      entries = entries.subList(0, Math.min(limit, entries.size()));
    } else {
      assertEquals(
          10_000, entries.size(), "the real report holds exactly the 10,000 reference ids");
    }
    int warmup = Integer.getInteger("ndc.turbo.warmup", 300);
    int sample = Integer.getInteger("ndc.turbo.deepstackSample", 200);

    var rows = new AtomicReference<List<Row>>();
    var diag = new AtomicReference<String>();
    var publicRows = new AtomicReference<List<Row>>();
    var failure = new AtomicReference<Throwable>();
    List<Entry> work = entries;
    Thread worker =
        new Thread(
            null,
            () -> {
              try {
                run(subset, work, warmup, sample, rows, diag, publicRows);
              } catch (Throwable t) {
                failure.set(t);
              }
            },
            "ndc-turbo",
            512L << 20);
    worker.start();
    worker.join();
    if (failure.get() != null) {
      throw new AssertionError("turbo measurement failed", failure.get());
    }

    Files.createDirectories(reportDir);
    Path out = reportDir.resolve(smoke ? "uplc-turbo.smoke.json" : "uplc-turbo.json");
    writeReport(out, rows.get());
    Files.writeString(reportDir.resolve("uplc-turbo.diagnostics.json"), diag.get());
    if (publicRows.get() != null) {
      // Diagnostic only, never the report: every script re-measured through the PUBLIC entries
      // (a DeepStack thread per decode and per evaluation), mem_bytes and the budgets taken from
      // the
      // current-thread measurement because the public path hides its allocation from the caller.
      writeReport(reportDir.resolve("uplc-turbo.public-entries.json"), publicRows.get());
    }
    long measured = rows.get().stream().filter(r -> r.error() == null).count();
    System.out.println(
        "ndc-turbo: wrote "
            + out
            + ": "
            + rows.get().size()
            + " benchmarks, "
            + measured
            + " measured, "
            + (rows.get().size() - measured)
            + " error rows");
    assertEquals(entries.size(), rows.get().size());
    assertTrue(measured > 0, "no script could be measured");
  }

  private static String requiredProperty(String name) {
    String v = System.getProperty(name);
    assertNotNull(v, "system property " + name + " is not set (run through ndcTurboReport)");
    return v;
  }

  private static byte[] readFlat(Path subset, Entry e) throws IOException {
    return NdcTurboMeasure.unwrapCborBytes(
        Files.readAllBytes(subset.resolve(Integer.toString(e.epoch())).resolve(e.id())));
  }

  private static void run(
      Path subset,
      List<Entry> entries,
      int warmup,
      int sample,
      AtomicReference<List<Row>> rowsOut,
      AtomicReference<String> diagOut,
      AtomicReference<List<Row>> publicOut)
      throws IOException {
    long start = System.nanoTime();
    NdcTurboMeasure m = new NdcTurboMeasure();

    // Warm-up: decode + evaluate an evenly spaced sample of the scripts three times each, twice
    // over, discarding the results, so the interpreter is JIT-compiled before the first
    // measurement (the best-30-of-50 rule then absorbs what is left).
    int step = Math.max(1, entries.size() / Math.max(1, warmup));
    int warmed = 0;
    for (int pass = 0; pass < 2; pass++) {
      for (int i = 0; i < entries.size() && warmed < 2 * warmup; i += step, warmed++) {
        Entry e = entries.get(i);
        try {
          m.warm(
              readFlat(subset, e),
              NdcTurboStats.plutusVersionOf(e.id()),
              NdcTurboStats.protocolMajorForEpoch(e.epoch()),
              3);
        } catch (RuntimeException ignored) {
          // unreadable: reported when measured
        }
      }
    }
    long warmEnd = System.nanoTime();
    System.out.printf("ndc-turbo: warm-up %d scripts in %.1f s%n", warmed, (warmEnd - start) / 1e9);

    List<Row> rows = new ArrayList<>(entries.size());
    List<byte[]> flats = new ArrayList<>();
    int n = entries.size();
    for (int i = 0; i < n; i++) {
      Entry e = entries.get(i);
      String pv = null;
      int major = NdcTurboStats.protocolMajorForEpoch(e.epoch());
      try {
        pv = NdcTurboStats.plutusVersionOf(e.id());
        byte[] flat = readFlat(subset, e);
        rows.add(m.measure(e.id(), pv, major, flat));
      } catch (IOException | RuntimeException ex) {
        rows.add(
            Row.failed(
                e.id(),
                pv == null ? "V1" : pv,
                major,
                null,
                "script file unusable: " + ex.getClass().getSimpleName() + ": " + ex.getMessage()));
      }
      if ((i + 1) % 250 == 0 || i + 1 == n) {
        double el = (System.nanoTime() - warmEnd) / 1e9;
        System.out.printf(
            "ndc-turbo: %d/%d measured, %.0f s elapsed, eta %.0f s%n",
            i + 1, n, el, el / (i + 1) * (n - i - 1));
      }
    }
    long measureEnd = System.nanoTime();

    // Diagnostics, after the report's own measurements: the same regions through the public
    // entries (DeepStack thread per decode and per evaluation) on an evenly spaced sample.
    List<double[]> pairs =
        new ArrayList<>(); // {flatCur, flatPub, cpuCur, cpuPub, allocCur, allocPub}
    boolean everyScript = sample >= n;
    List<Row> publicRows = new ArrayList<>();
    int dsStep = Math.max(1, n / Math.max(1, sample));
    for (int i = 0; i < n && pairs.size() < sample; i += dsStep) {
      Row r = rows.get(i);
      if (r.error() != null) {
        publicRows.add(r);
        continue;
      }
      Entry e = entries.get(i);
      double[] pub =
          m.measurePublicEntries(r.plutusVersion(), r.protocolMajor(), readFlat(subset, e));
      if (pub != null) {
        pairs.add(new double[] {r.flatUs(), pub[0], r.cpuUs(), pub[1], r.memBytes(), pub[2]});
        publicRows.add(
            Row.measured(
                r.bench(),
                r.plutusVersion(),
                r.protocolMajor(),
                r.budgetCpu(),
                r.budgetMem(),
                pub[1],
                pub[0],
                r.memBytes(),
                r.sizeBytes()));
      } else {
        publicRows.add(
            Row.failed(
                r.bench(),
                r.plutusVersion(),
                r.protocolMajor(),
                r.sizeBytes(),
                "public entry failed"));
      }
    }
    if (everyScript) {
      publicOut.set(publicRows);
    }
    long end = System.nanoTime();
    diagOut.set(
        diagnostics(rows, pairs, warmed, (end - start) / 1e9, (measureEnd - warmEnd) / 1e9));
    rowsOut.set(rows);
  }

  private static double median(List<double[]> pairs, int col) {
    double[] v = pairs.stream().mapToDouble(p -> p[col]).sorted().toArray();
    return v.length == 0 ? Double.NaN : v[v.length / 2];
  }

  private static String diagnostics(
      List<Row> rows, List<double[]> pairs, int warmed, double totalS, double measureS) {
    Map<String, Integer> errors = new TreeMap<>();
    for (Row r : rows) {
      if (r.error() != null) {
        String key = r.error().length() > 60 ? r.error().substring(0, 60) : r.error();
        errors.merge(key, 1, Integer::sum);
      }
    }
    var rt = ManagementFactory.getRuntimeMXBean();
    StringBuilder b = new StringBuilder();
    b.append("{\n");
    b.append("  \"vm\": ").append(NdcTurboStats.str(rt.getVmName() + " " + rt.getVmVersion()));
    b.append(",\n  \"java_version\": ")
        .append(NdcTurboStats.str(System.getProperty("java.version")));
    b.append(",\n  \"jvm_args\": ")
        .append(NdcTurboStats.str(String.join(" ", rt.getInputArguments())));
    b.append(",\n  \"max_heap_bytes\": ").append(Runtime.getRuntime().maxMemory());
    b.append(",\n  \"total_seconds\": ").append(NdcTurboStats.dec(totalS));
    b.append(",\n  \"measure_seconds\": ").append(NdcTurboStats.dec(measureS));
    b.append(",\n  \"warmup_scripts\": ").append(warmed);
    b.append(",\n  \"benchmarks\": ").append(rows.size());
    b.append(",\n  \"error_rows\": ").append(errors.values().stream().mapToInt(i -> i).sum());
    b.append(",\n  \"errors\": {");
    boolean first = true;
    for (var en : errors.entrySet()) {
      b.append(first ? "" : ",").append("\n    ").append(NdcTurboStats.str(en.getKey()));
      b.append(": ").append(en.getValue());
      first = false;
    }
    b.append(first ? "}" : "\n  }");
    b.append(",\n  \"deepstack_sample\": {\"n\": ").append(pairs.size());
    b.append(", \"median_flat_us_current_thread\": ").append(NdcTurboStats.dec(median(pairs, 0)));
    b.append(", \"median_flat_us_public_entry\": ").append(NdcTurboStats.dec(median(pairs, 1)));
    b.append(", \"median_cpu_us_current_thread\": ").append(NdcTurboStats.dec(median(pairs, 2)));
    b.append(", \"median_cpu_us_public_entry\": ").append(NdcTurboStats.dec(median(pairs, 3)));
    b.append(", \"median_alloc_bytes_current_thread\": ")
        .append(NdcTurboStats.dec(median(pairs, 4)));
    b.append(", \"median_alloc_bytes_public_entry_caller_thread\": ")
        .append(NdcTurboStats.dec(median(pairs, 5)));
    b.append("}\n}\n");
    return b.toString();
  }

  private static void writeReport(Path out, List<Row> rows) throws IOException {
    try (BufferedWriter w = Files.newBufferedWriter(out, StandardCharsets.UTF_8)) {
      w.write("{\"schema_version\":\"1\",\"scenario\":\"uplc-turbo\",\"generated_at\":");
      w.write(NdcTurboStats.str(Instant.now().toString()));
      w.write(",\"implementation\":{\"name\":\"cardano-bean\",\"language\":\"Java\"},");
      w.write("\"machine\":" + machineJson() + ",\"benchmarks\":[\n");
      for (int i = 0; i < rows.size(); i++) {
        w.write(rows.get(i).toJson());
        w.write(i + 1 < rows.size() ? ",\n" : "\n");
      }
      w.write("]}\n");
    }
  }

  private static String machineJson() {
    var os =
        (com.sun.management.OperatingSystemMXBean) ManagementFactory.getOperatingSystemMXBean();
    StringBuilder b = new StringBuilder("{");
    b.append("\"os\":").append(NdcTurboStats.str(System.getProperty("os.name")));
    b.append(",\"os_version\":").append(NdcTurboStats.str(System.getProperty("os.version")));
    b.append(",\"architecture\":").append(NdcTurboStats.str(System.getProperty("os.arch")));
    String cpu = cpuModel();
    b.append(",\"cpu\":").append(cpu == null ? "null" : NdcTurboStats.str(cpu));
    b.append(",\"logical_cores\":").append(Runtime.getRuntime().availableProcessors());
    b.append(",\"memory_bytes\":").append(os.getTotalMemorySize());
    return b.append('}').toString();
  }

  /** The CPU model string: sysctl on macOS, /proc/cpuinfo on Linux, else {@code null}. */
  private static String cpuModel() {
    try {
      if (System.getProperty("os.name").toLowerCase(java.util.Locale.ROOT).contains("mac")) {
        Process p = new ProcessBuilder("sysctl", "-n", "machdep.cpu.brand_string").start();
        String s = new String(p.getInputStream().readAllBytes(), StandardCharsets.UTF_8).trim();
        return s.isEmpty() ? null : s;
      }
      for (String line : Files.readAllLines(Path.of("/proc/cpuinfo"))) {
        if (line.startsWith("model name")) {
          return line.substring(line.indexOf(':') + 1).trim();
        }
      }
    } catch (IOException | RuntimeException e) {
      // the schema allows null
    }
    return null;
  }
}
