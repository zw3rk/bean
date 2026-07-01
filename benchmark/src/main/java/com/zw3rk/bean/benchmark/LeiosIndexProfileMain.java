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
package com.zw3rk.bean.benchmark;

import com.zw3rk.bean.index.leios.LeiosDecodeRate;
import com.zw3rk.bean.index.leios.LeiosEb;
import com.zw3rk.bean.index.leios.LeiosEbTxRefs;
import com.zw3rk.bean.index.leios.LeiosStats;
import com.zw3rk.bean.index.leios.LeiosVote;
import com.zw3rk.bean.index.leios.RocksDbLeiosIndex;
import com.zw3rk.bean.index.leios.VoterParticipation;
import java.io.BufferedWriter;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.stream.Stream;

/** Synthetic RocksDB-backed Leios store profile used by the readiness evidence scripts. */
public final class LeiosIndexProfileMain {

  private LeiosIndexProfileMain() {}

  public static void main(String[] args) throws Exception {
    Config config = Config.parse(args);
    Files.createDirectories(config.outDir);
    Path dbParent = Files.createTempDirectory("bean-index-leios-profile-");
    Path dbDir = dbParent.resolve("rocksdb");

    Samples samples = new Samples();
    Workload workload = Workload.create(config);

    LeiosStats statsBeforeClose;
    try {
      try (RocksDbLeiosIndex index = RocksDbLeiosIndex.open(dbDir)) {
        for (int duplicate = 0; duplicate < config.duplicates; duplicate++) {
          for (int i = 0; i < config.ebs; i++) {
            LeiosEb eb = workload.ebs.get(i);
            LeiosEbTxRefs txRefs = workload.txRefs.get(i);
            LeiosDecodeRate decodeRate = workload.decodeRates.get(i);
            List<LeiosVote> votes = workload.votes.get(i);

            samples.measure("putEb", "load", () -> index.putEb(eb));
            samples.measure("putEbTxs", "load", () -> index.putEbTxs(txRefs));
            samples.measure("putDecodeRate", "load", () -> index.putDecodeRate(decodeRate));
            samples.measure("putVotes", "load", () -> index.putVotes(votes));
          }
        }
        statsBeforeClose = index.stats();
        assertCounts(config, statsBeforeClose);
      }

      RocksDbLeiosIndex reopened =
          samples.measure("reopen", "reopen", () -> RocksDbLeiosIndex.open(dbDir));
      try (reopened) {
        assertCounts(config, reopened.stats());
        for (int sample = 0; sample < config.querySamples; sample++) {
          int i = sample % config.ebs;
          byte[] ebHash = workload.ebs.get(i).ebHash();
          long slot = workload.ebs.get(i).slot();
          samples.measure(
              "query.ebByHash", "query", () -> require(!reopened.ebByHash(ebHash).isEmpty()));
          samples.measure(
              "query.ebsInRange",
              "query",
              () -> require(!reopened.ebsInRange(slot, slot).isEmpty()));
          samples.measure(
              "query.votesByEb",
              "query",
              () -> require(reopened.votesByEb(ebHash).size() == config.votesPerEb));
          samples.measure(
              "query.ebTxRefs",
              "query",
              () -> require(reopened.ebTxRefs(ebHash).orElseThrow().size() == config.txRefsPerEb));
          int from = Math.max(0, i - 10);
          int to = Math.min(config.ebs - 1, i + 10);
          long fromSlot = workload.ebs.get(from).slot();
          long toSlot = workload.ebs.get(to).slot() + 1;
          samples.measure(
              "query.voterParticipation",
              "query",
              () -> {
                List<VoterParticipation> participation =
                    reopened.voterParticipation(fromSlot, toSlot);
                require(!participation.isEmpty());
              });
        }
      }
    } finally {
      deleteDirectory(dbParent);
    }

    writeReports(config, statsBeforeClose, samples);
  }

  private static void assertCounts(Config config, LeiosStats stats) {
    long expectedVotes = (long) config.ebs * config.votesPerEb;
    long expectedTxRefs = (long) config.ebs * config.txRefsPerEb;
    require(stats.ebCount() == config.ebs, "unexpected EB count: " + stats);
    require(stats.voteCount() == expectedVotes, "unexpected vote count: " + stats);
    require(stats.ebTxRefCount() == expectedTxRefs, "unexpected tx-ref count: " + stats);
    require(stats.decodeRateCount() == config.ebs, "unexpected decode-rate count: " + stats);
  }

  private static void writeReports(Config config, LeiosStats stats, Samples samples)
      throws IOException {
    try (BufferedWriter out = Files.newBufferedWriter(config.outDir.resolve("operation-samples.tsv"))) {
      out.write("operation\tphase\tsample_index\tduration_nanos\n");
      for (Sample sample : samples.orderedSamples) {
        out.write(sample.operation);
        out.write('\t');
        out.write(sample.phase);
        out.write('\t');
        out.write(Integer.toString(sample.sampleIndex));
        out.write('\t');
        out.write(Long.toString(sample.durationNanos));
        out.write('\n');
      }
    }

    try (BufferedWriter out = Files.newBufferedWriter(config.outDir.resolve("operation-summary.tsv"))) {
      out.write("operation\tsamples\tp50_nanos\tp95_nanos\tmin_nanos\tmax_nanos\n");
      for (Map.Entry<String, List<Long>> entry : samples.byOperation.entrySet()) {
        List<Long> values = new ArrayList<>(entry.getValue());
        Collections.sort(values);
        out.write(entry.getKey());
        out.write('\t');
        out.write(Integer.toString(values.size()));
        out.write('\t');
        out.write(Long.toString(percentile(values, 0.50)));
        out.write('\t');
        out.write(Long.toString(percentile(values, 0.95)));
        out.write('\t');
        out.write(Long.toString(values.getFirst()));
        out.write('\t');
        out.write(Long.toString(values.getLast()));
        out.write('\n');
      }
    }

    Files.writeString(
        config.outDir.resolve("summary.properties"),
        "created_utc=" + Instant.now() + "\n"
            + "ebs=" + config.ebs + "\n"
            + "votes_per_eb=" + config.votesPerEb + "\n"
            + "tx_refs_per_eb=" + config.txRefsPerEb + "\n"
            + "duplicate_factor=" + config.duplicates + "\n"
            + "query_samples=" + config.querySamples + "\n"
            + "actual_eb_count=" + stats.ebCount() + "\n"
            + "actual_vote_count=" + stats.voteCount() + "\n"
            + "actual_tx_ref_count=" + stats.ebTxRefCount() + "\n"
            + "actual_decode_rate_count=" + stats.decodeRateCount() + "\n"
            + "errors=0\n",
        StandardCharsets.UTF_8);

    Files.writeString(
        config.outDir.resolve("README.md"),
        "# Leios Index Profile\n\n"
            + "Synthetic RocksDB-backed Leios object-store profile. The harness writes raw samples "
            + "and p50/p95 summaries for duplicate-delivery insert, query, and reopen operations.\n\n"
            + "This report is evidence only; latency thresholds are compared by review or by the "
            + "canonical query-profile comparison script, not by flaky unit-test assertions.\n",
        StandardCharsets.UTF_8);
  }

  private static long percentile(List<Long> sortedValues, double quantile) {
    require(!sortedValues.isEmpty(), "empty percentile input");
    int index = (int) Math.ceil(quantile * sortedValues.size()) - 1;
    return sortedValues.get(Math.max(0, Math.min(index, sortedValues.size() - 1)));
  }

  private static void deleteDirectory(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    try (Stream<Path> paths = Files.walk(dir)) {
      for (Path path : paths.sorted(java.util.Comparator.reverseOrder()).toList()) {
        Files.delete(path);
      }
    }
  }

  private static void require(boolean condition) {
    require(condition, "profile invariant failed");
  }

  private static void require(boolean condition, String message) {
    if (!condition) {
      throw new IllegalStateException(message);
    }
  }

  private record Sample(String operation, String phase, int sampleIndex, long durationNanos) {}

  @FunctionalInterface
  private interface TimedRunnable {
    void run() throws Exception;
  }

  @FunctionalInterface
  private interface TimedSupplier<T> {
    T get() throws Exception;
  }

  private static final class Samples {
    private final List<Sample> orderedSamples = new ArrayList<>();
    private final Map<String, List<Long>> byOperation = new TreeMap<>();

    void measure(String operation, String phase, TimedRunnable runnable) {
      measure(
          operation,
          phase,
          () -> {
            runnable.run();
            return null;
          });
    }

    <T> T measure(String operation, String phase, TimedSupplier<T> supplier) {
      int sampleIndex = byOperation.computeIfAbsent(operation, ignored -> new ArrayList<>()).size() + 1;
      long started = System.nanoTime();
      try {
        return supplier.get();
      } catch (Exception e) {
        throw new IllegalStateException("profile operation failed: " + operation, e);
      } finally {
        long duration = System.nanoTime() - started;
        byOperation.get(operation).add(duration);
        orderedSamples.add(new Sample(operation, phase, sampleIndex, duration));
      }
    }
  }

  private record Config(
      Path outDir,
      int ebs,
      int votesPerEb,
      int txRefsPerEb,
      int duplicates,
      int querySamples) {

    static Config parse(String[] args) {
      Map<String, String> values = new HashMap<>();
      for (String arg : args) {
        int equals = arg.indexOf('=');
        if (!arg.startsWith("--") || equals < 0) {
          throw new IllegalArgumentException("expected --name=value argument, got " + arg);
        }
        values.put(arg.substring(2, equals), arg.substring(equals + 1));
      }
      Path outDir = Path.of(values.getOrDefault("out-dir", "build/reports/leios-index-profile"));
      Config config =
          new Config(
              outDir,
              positiveInt(values, "ebs", 500),
              positiveInt(values, "votes-per-eb", 8),
              positiveInt(values, "tx-refs-per-eb", 2),
              positiveInt(values, "duplicates", 3),
              positiveInt(values, "query-samples", 500));
      require(config.querySamples >= config.ebs / 2, "query-samples must cover a representative range");
      return config;
    }

    private static int positiveInt(Map<String, String> values, String key, int defaultValue) {
      int parsed = Integer.parseInt(values.getOrDefault(key, Integer.toString(defaultValue)));
      if (parsed <= 0) {
        throw new IllegalArgumentException(key + " must be positive: " + parsed);
      }
      return parsed;
    }
  }

  private record Workload(
      List<LeiosEb> ebs,
      List<LeiosEbTxRefs> txRefs,
      List<LeiosDecodeRate> decodeRates,
      List<List<LeiosVote>> votes) {

    static Workload create(Config config) {
      ArrayList<LeiosEb> ebs = new ArrayList<>(config.ebs);
      ArrayList<LeiosEbTxRefs> txRefs = new ArrayList<>(config.ebs);
      ArrayList<LeiosDecodeRate> decodeRates = new ArrayList<>(config.ebs);
      ArrayList<List<LeiosVote>> votes = new ArrayList<>(config.ebs);
      for (int i = 0; i < config.ebs; i++) {
        long slot = 1_000L + i;
        byte[] ebHash = hash("eb", i);
        ebs.add(new LeiosEb(ebHash, slot, slot, config.txRefsPerEb, config.txRefsPerEb * 128L, raw(i)));
        ArrayList<byte[]> refs = new ArrayList<>(config.txRefsPerEb);
        for (int tx = 0; tx < config.txRefsPerEb; tx++) {
          refs.add(hash("tx", i * 1_000 + tx));
        }
        txRefs.add(new LeiosEbTxRefs(ebHash, refs));
        decodeRates.add(new LeiosDecodeRate(ebHash, config.txRefsPerEb, config.txRefsPerEb));

        ArrayList<LeiosVote> ebVotes = new ArrayList<>(config.votesPerEb);
        for (int voter = 0; voter < config.votesPerEb; voter++) {
          ebVotes.add(
              new LeiosVote(
                  ebHash,
                  ByteBuffer.allocate(Integer.BYTES).putInt(voter).array(),
                  slot + 1,
                  hash("sig", i * 1_000 + voter),
                  raw(voter)));
        }
        votes.add(List.copyOf(ebVotes));
      }
      return new Workload(List.copyOf(ebs), List.copyOf(txRefs), List.copyOf(decodeRates), List.copyOf(votes));
    }
  }

  private static byte[] hash(String domain, int value) {
    try {
      MessageDigest digest = MessageDigest.getInstance("SHA-256");
      digest.update(domain.getBytes(StandardCharsets.UTF_8));
      digest.update((byte) ':');
      digest.update(ByteBuffer.allocate(Integer.BYTES).putInt(value).array());
      return digest.digest();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 unavailable", e);
    }
  }

  private static byte[] raw(int value) {
    return ByteBuffer.allocate(Integer.BYTES).putInt(value).array();
  }
}
