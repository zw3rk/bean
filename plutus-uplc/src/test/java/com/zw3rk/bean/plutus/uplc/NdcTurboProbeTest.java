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

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelParts;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat.CostModelTemplate;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.NdcTurboProbe.Sample;
import com.zw3rk.bean.plutus.uplc.NdcTurboProbe.Share;
import com.zw3rk.bean.plutus.uplc.NdcTurboStats.Row;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import jdk.jfr.Recording;
import jdk.jfr.consumer.RecordedEvent;
import jdk.jfr.consumer.RecordedFrame;
import jdk.jfr.consumer.RecordingFile;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * Two measurements behind the open questions of {@code conformance/ndc/TURBO.md}; both are
 * read-only on the evaluator (it measures, it optimises nothing), neither is part of a pragma
 * report, and the result goes to {@code ../ndc-details/uplc-turbo.probe.json}:
 *
 * <ul>
 *   <li><b>allocation sites</b> of the scripts named in {@code -Dndc.turbo.probeIds=<id
 *       prefix>,...} (default: none; the report's memory-failing ids): the script is evaluated
 *       {@code -Dndc.turbo.probeEvals} times (default 4000) on this thread under JFR's sampled
 *       {@code jdk.ObjectAllocationInNewTLAB}/{@code OutsideTLAB}, and the sampled bytes are
 *       grouped by allocated class and by the first bean frame (Class.method:line). Sampled, so
 *       shares are estimates.
 *   <li><b>the cost-model rebuild</b> that {@code Phase2Validator.costModelFor} does per script and
 *       the report harness does not: {@code CostModelTemplate.forLanguageAndProtocol}, {@code
 *       CostModel.fromFlatList(language, flat, template)} and {@code new CostModel(parts, limit,
 *       template)}, best 30 of 50 (time and allocated bytes), for the language and protocol version
 *       of each probed script.
 * </ul>
 *
 * Tagged {@code ndc-turboprobe}: runs only through {@code :plutus-uplc:ndcTurboprobeReport}.
 */
@Tag("ndc")
@Tag("ndc-turboprobe")
class NdcTurboProbeTest {

  private static final int TOP = 12;

  @Test
  void writesTheProbe() throws Exception {
    Path cache = Path.of(requiredProperty("ndc.cache"));
    Path reportDir = Path.of(requiredProperty("ndc.reportDir"));
    Path subset = cache.resolve("turbo").resolve("subset");
    String[] prefixes = System.getProperty("ndc.turbo.probeIds", "").split(",");
    int evals = Integer.getInteger("ndc.turbo.probeEvals", 4000);

    List<String[]> ids = new ArrayList<>(); // {id, epoch}
    for (String line : Files.readAllLines(subset.resolve("ids.tsv"), StandardCharsets.UTF_8)) {
      String[] f = line.split("\t");
      for (String p : prefixes) {
        if (!p.isBlank() && f[0].toUpperCase().startsWith(p.trim().toUpperCase())) {
          ids.add(f);
        }
      }
    }
    assertTrue(!ids.isEmpty(), "no id of -Dndc.turbo.probeIds matches the subset");

    var out = new AtomicReference<String>();
    var failure = new AtomicReference<Throwable>();
    Thread worker =
        new Thread(
            null,
            () -> {
              try {
                out.set(probe(subset, ids, evals));
              } catch (Throwable t) {
                failure.set(t);
              }
            },
            "ndc-turbo-probe",
            512L << 20);
    worker.start();
    worker.join();
    if (failure.get() != null) {
      throw new AssertionError("turbo probe failed", failure.get());
    }
    Path file =
        reportDir.resolveSibling(NdcTurboStats.DETAILS_DIR).resolve("uplc-turbo.probe.json");
    Files.createDirectories(file.getParent());
    Files.writeString(file, out.get());
    System.out.println("ndc-turbo-probe: wrote " + file);
  }

  private static String requiredProperty(String name) {
    String v = System.getProperty(name);
    assertNotNull(v, "system property " + name + " is not set (run through ndcTurboprobeReport)");
    return v;
  }

  private static String probe(Path subset, List<String[]> ids, int evals) throws IOException {
    NdcTurboMeasure m = new NdcTurboMeasure();
    var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    long self = Thread.currentThread().threadId();
    StringBuilder b =
        new StringBuilder("{\n  \"evals_per_script\": " + evals + ",\n  \"scripts\": [");
    boolean first = true;
    for (String[] e : ids) {
      String id = e[0];
      int major = NdcTurboStats.protocolMajorForEpoch(Integer.parseInt(e[1]));
      String pv = NdcTurboStats.plutusVersionOf(id);
      PlutusLanguage language = NdcTurboMeasure.languageOf(pv);
      byte[] flat =
          NdcTurboMeasure.unwrapCborBytes(Files.readAllBytes(subset.resolve(e[1]).resolve(id)));
      Row row = m.measure(id, pv, major, flat);
      CostModelTemplate template = CostModelTemplate.forLanguageAndProtocol(language, major);
      long[] flatParams = CostModelFromFlat.flatten(language, template);

      // 1. cost-model rebuild per call, as Phase2Validator.costModelFor does it
      for (int i = 0; i < 300; i++) {
        rebuild(language, major, flatParams);
      }
      double[] ns = new double[NdcTurboStats.RUNS];
      double[] bytes = new double[NdcTurboStats.RUNS];
      for (int i = 0; i < ns.length; i++) {
        long a0 = threads.getThreadAllocatedBytes(self);
        long t0 = System.nanoTime();
        rebuild(language, major, flatParams);
        ns[i] = System.nanoTime() - t0;
        bytes[i] = threads.getThreadAllocatedBytes(self) - a0;
      }
      int[] kept = NdcTurboStats.bestIndices(ns, NdcTurboStats.KEEP);
      double keptBytes = 0;
      for (int k : kept) {
        keptBytes += bytes[k];
      }

      // 2. sampled allocation sites of the evaluation, two independent recordings
      List<Run> runs = new ArrayList<>();
      for (int rep = 0; rep < 2 && row.error() == null; rep++) {
        runs.add(sampleAllocations(flat, language, major, evals));
      }

      b.append(first ? "" : ",").append("\n    {");
      first = false;
      b.append("\"bench\": ").append(NdcTurboStats.str(id));
      b.append(", \"plutus_version\": ").append(NdcTurboStats.str(pv));
      b.append(", \"protocol_major\": ").append(major);
      b.append(", \"error\": ")
          .append(row.error() == null ? "null" : NdcTurboStats.str(row.error()));
      b.append(", \"size_bytes\": ").append(NdcTurboStats.num(row.sizeBytes()));
      b.append(", \"budget_cpu\": ").append(NdcTurboStats.num(row.budgetCpu()));
      b.append(", \"budget_mem\": ").append(NdcTurboStats.num(row.budgetMem()));
      b.append(", \"mem_bytes\": ").append(NdcTurboStats.dec(row.memBytes()));
      b.append(", \"cpu_us\": ").append(NdcTurboStats.dec(row.cpuUs()));
      b.append(", \"flat_us\": ").append(NdcTurboStats.dec(row.flatUs()));
      b.append(",\n     \"cost_model_rebuild_us\": ")
          .append(NdcTurboStats.dec(NdcTurboStats.bestMean(ns, NdcTurboStats.KEEP) / 1000.0));
      b.append(", \"cost_model_rebuild_bytes\": ")
          .append(NdcTurboStats.dec(keptBytes / kept.length));
      b.append(",\n     \"alloc_runs\": [");
      for (int r = 0; r < runs.size(); r++) {
        Run run = runs.get(r);
        b.append(r == 0 ? "" : ",").append("\n      {\"exact_bytes_per_eval\": ");
        b.append(NdcTurboStats.dec(run.exactBytesPerEval()));
        b.append(", \"sampled_bytes_per_eval\": ")
            .append(
                NdcTurboStats.dec(
                    run.samples().stream().mapToLong(Sample::weight).sum() / (double) evals));
        b.append(", \"samples\": ").append(run.samples().size());
        b.append(",\n       \"by_class\": ")
            .append(shares(NdcTurboProbe.topShares(run.samples(), Sample::objectClass, TOP)));
        b.append(",\n       \"by_bean_site\": ")
            .append(shares(NdcTurboProbe.topShares(run.samples(), Sample::beanSite, TOP)));
        b.append("}");
      }
      b.append("]");
      b.append("}");
    }
    return b.append("\n  ]\n}\n").toString();
  }

  /** Builds what {@code Phase2Validator.costModelFor} builds for one script (lines 741-755). */
  private static CostModel rebuild(PlutusLanguage language, int major, long[] flatParams) {
    CostModelTemplate template = CostModelTemplate.forLanguageAndProtocol(language, major);
    CostModelParts parts = CostModel.fromFlatList(language, flatParams, template);
    return new CostModel(parts, NdcTurboMeasure.LIMIT, template);
  }

  /** Keeps {@link #dither} from being optimised away. */
  private static volatile byte[] sink;

  /**
   * Allocates a random 0..32 KiB array. The evaluation of one script allocates the same sequence
   * every time, so without this the TLAB refills land on the same ~25 positions in every evaluation
   * (aliasing) and a site's share is quantised to multiples of 1/25. The refills this triggers are
   * skipped when the events are read.
   */
  private static void dither(java.util.SplittableRandom rnd) {
    sink = new byte[rnd.nextInt(32 * 1024)];
  }

  /** One recording: the sampled events and the exact bytes this thread allocated meanwhile. */
  private record Run(List<Sample> samples, double exactBytesPerEval) {}

  /**
   * Evaluates the script {@code evals} times on this thread under JFR's TLAB-refill allocation
   * events, after {@code evals / 4} unrecorded evaluations of warm-up. The exact allocated bytes
   * per evaluation (thread counter) come with the samples, so the sampling error is visible.
   */
  private static Run sampleAllocations(byte[] flat, PlutusLanguage language, int major, int evals)
      throws IOException {
    var threads = (com.sun.management.ThreadMXBean) ManagementFactory.getThreadMXBean();
    long self = Thread.currentThread().threadId();
    UplcAst.Program program =
        UplcFlatDecoder.decode(flat, language, major, PlutusRules.LEGACY_1_68);
    CostModelTemplate template = CostModelTemplate.forLanguageAndProtocol(language, major);
    CostModelParts parts =
        CostModel.fromFlatList(language, CostModelFromFlat.flatten(language, template), template);
    String selfName = Thread.currentThread().getName();
    for (int i = 0; i < evals / 4; i++) {
      CostModel cost = new CostModel(parts, NdcTurboMeasure.LIMIT, template);
      cost.chargeStartup();
      CekMachine.evaluate(program.term(), CekMachine.CekEnvironment.EMPTY, cost);
    }
    long a0;
    long a1;
    Path jfr = Files.createTempFile("ndc-turbo-probe", ".jfr");
    try (Recording r = new Recording()) {
      r.enable("jdk.ObjectAllocationInNewTLAB").withStackTrace();
      r.enable("jdk.ObjectAllocationOutsideTLAB").withStackTrace();
      r.start();
      a0 = threads.getThreadAllocatedBytes(self);
      var rnd = new java.util.SplittableRandom(42);
      for (int i = 0; i < evals; i++) {
        dither(rnd);
        CostModel cost = new CostModel(parts, NdcTurboMeasure.LIMIT, template);
        cost.chargeStartup();
        CekMachine.evaluate(program.term(), CekMachine.CekEnvironment.EMPTY, cost);
      }
      a1 = threads.getThreadAllocatedBytes(self);
      r.stop();
      r.dump(jfr);
    }
    List<Sample> samples = new ArrayList<>();
    try {
      for (RecordedEvent ev : RecordingFile.readAllEvents(jfr)) {
        if (ev.getThread() == null || !selfName.equals(ev.getThread().getJavaName())) {
          continue;
        }
        List<String> frames = new ArrayList<>();
        boolean dithered = false;
        if (ev.getStackTrace() != null) {
          for (RecordedFrame f : ev.getStackTrace().getFrames()) {
            dithered |= f.getMethod().getName().equals("dither");
            frames.add(
                f.getMethod().getType().getName()
                    + "."
                    + f.getMethod().getName()
                    + ":"
                    + f.getLineNumber());
          }
        }
        if (dithered) {
          continue;
        }
        // A new-TLAB event stands for the whole TLAB that the allocating object did not fit into
        // (the chance that an allocation site triggers a refill is proportional to the bytes it
        // allocates, so the sum of tlabSize per site estimates its bytes); an outside-TLAB event
        // is one large allocation of exactly allocationSize bytes.
        long weight =
            "jdk.ObjectAllocationInNewTLAB".equals(ev.getEventType().getName())
                ? ev.getLong("tlabSize")
                : ev.getLong("allocationSize");
        samples.add(
            new Sample(
                ev.getClass("objectClass").getName(),
                NdcTurboProbe.firstBeanFrame(frames),
                weight));
      }
    } finally {
      Files.deleteIfExists(jfr);
    }
    return new Run(samples, (a1 - a0) / (double) evals);
  }

  private static String shares(List<Share> shares) {
    StringBuilder b = new StringBuilder("[");
    for (int i = 0; i < shares.size(); i++) {
      Share s = shares.get(i);
      b.append(i == 0 ? "" : ",")
          .append("\n       {\"key\": ")
          .append(NdcTurboStats.str(s.key()))
          .append(", \"bytes\": ")
          .append(s.weight())
          .append(", \"share\": ")
          .append(NdcTurboStats.dec(s.fraction()))
          .append("}");
    }
    return b.append("]").toString();
  }
}
