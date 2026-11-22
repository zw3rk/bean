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
package com.zw3rk.bean.node.mithril;

import com.zw3rk.bean.node.NetworkTarget;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.Semaphore;

/**
 * Backtest bean's Mithril signer and verifier against the certificates an aggregator published
 * ({@link MithrilBacktest}). Read-only; it never posts anything.
 *
 * <pre>
 *   --network &lt;net&gt;          mainnet|preprod|preview (default mainnet)
 *   --aggregator &lt;url&gt;       default: the network's public aggregator
 *   --from-epoch N --to-epoch M  CardanoDatabase and CardanoStakeDistribution epochs (default: the
 *                             current epoch only)
 *   --stores &lt;dir&gt;           holds cdb-digests.bin(+.crc) and/or ctx-ranges.bin(+.ckpt); copied
 *                             to a scratch directory before opening
 *   --ctx-certificates &lt;file&gt; extra CardanoTransactions certificate hashes, one per line
 *   --kinds cdb,csd,msd,ctx   default all
 *   --threads N               concurrent epochs (default 8)
 *   --verify-every N          run bean's STM verifier on every N-th certificate (default 1 = all)
 *   --out &lt;file.tsv&gt;         one row per certificate (required)
 * </pre>
 *
 * Prints one summary line per kind. Exit 0 when no row is FAIL or MISMATCH, 1 otherwise, 2 on bad
 * arguments.
 */
public final class MithrilBacktestMain {

  private MithrilBacktestMain() {}

  record Args(
      String network,
      String aggregator,
      Long fromEpoch,
      Long toEpoch,
      Path stores,
      Path ctxCertificates,
      List<String> kinds,
      int threads,
      Path out) {}

  static Args parseArgs(String[] args) {
    String network = "mainnet";
    String aggregator = null;
    Long from = null;
    Long to = null;
    Path stores = null;
    Path ctxCerts = null;
    List<String> kinds = List.of("cdb", "csd", "msd", "ctx");
    int threads = 8;
    Path out = null;
    for (int i = 0; i < args.length; i++) {
      if (i + 1 >= args.length) {
        throw new IllegalArgumentException(args[i] + " requires a value");
      }
      switch (args[i]) {
        case "--network" -> network = args[++i];
        case "--aggregator" -> aggregator = args[++i];
        case "--from-epoch" -> from = Long.parseLong(args[++i]);
        case "--to-epoch" -> to = Long.parseLong(args[++i]);
        case "--stores" -> stores = Path.of(args[++i]);
        case "--ctx-certificates" -> ctxCerts = Path.of(args[++i]);
        case "--kinds" -> kinds = List.of(args[++i].split(","));
        case "--threads" -> threads = Integer.parseInt(args[++i]);
        case "--verify-every" -> MithrilBacktest.verifyEvery = Integer.parseInt(args[++i]);
        case "--out" -> out = Path.of(args[++i]);
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    if (out == null) {
      throw new IllegalArgumentException("--out is required");
    }
    return new Args(network, aggregator, from, to, stores, ctxCerts, kinds, threads, out);
  }

  public static void main(String[] args) throws Exception {
    Args a;
    try {
      a = parseArgs(args);
      NetworkTarget.resolve(a.network());
    } catch (IllegalArgumentException e) {
      System.err.println("MithrilBacktestMain: " + e.getMessage());
      System.exit(2);
      return;
    }
    String url =
        a.aggregator() != null ? a.aggregator() : CertifiedRoots.defaultAggregator(a.network());
    MithrilAggregatorClient http = new MithrilAggregatorClient(url);
    HttpSignerAggregatorClient certs = new HttpSignerAggregatorClient(url);
    MithrilBacktest.Source src =
        new MithrilBacktest.Source() {
          @Override
          public Object json(String path) throws IOException {
            return retrying(() -> http.getJson(url + path));
          }

          @Override
          public Optional<SignerAggregatorClient.CertificateEntry> certificate(String hash)
              throws IOException {
            return retrying(() -> certs.certificate(hash));
          }
        };
    System.exit(run(a, src, System.out));
  }

  static int run(Args a, MithrilBacktest.Source src, PrintStream out) throws Exception {
    int magic = (int) NetworkTarget.resolve(a.network()).magic();
    Path scratch = Files.createTempDirectory("bean-mithril-backtest-");
    FileImmutableDigestCache cache = null;
    TxRangeRootStoreFile ctxStore = null;
    try {
      if (a.stores() != null) {
        if (copy(a.stores(), scratch, "cdb-digests.bin", "cdb-digests.bin.crc")) {
          cache = FileImmutableDigestCache.open(scratch, magic);
          out.println("digest store: files 0.." + (cache.contiguousFrom0() - 1));
        }
        if (copy(a.stores(), scratch, "ctx-ranges.bin", "ctx-ranges.ckpt")) {
          ctxStore = TxRangeRootStoreFile.open(scratch, magic);
          out.println("range store: blocks below " + ctxStore.settledEnd());
        }
      }
      long current = ((Number) ((Map<?, ?>) src.json("/epoch-settings")).get("epoch")).longValue();
      long from = a.fromEpoch() != null ? a.fromEpoch() : current;
      long to = a.toEpoch() != null ? a.toEpoch() : current;
      List<MithrilBacktest.Row> rows = new ArrayList<>();
      final ImmutableDigestCache c = cache;
      try (ExecutorService pool = Executors.newVirtualThreadPerTaskExecutor()) {
        Semaphore permits = new Semaphore(Math.max(1, a.threads()));
        List<Future<List<MithrilBacktest.Row>>> jobs = new ArrayList<>();
        for (long e = from; e <= to; e++) {
          final long epoch = e;
          if (a.kinds().contains("cdb")) {
            jobs.add(pool.submit(() -> bounded(permits, () -> cdb(src, epoch, c))));
          }
          if (a.kinds().contains("csd")) {
            jobs.add(
                pool.submit(
                    () ->
                        bounded(
                            permits, () -> MithrilBacktest.cardanoStakeDistribution(src, epoch))));
          }
        }
        if (a.kinds().contains("msd")) {
          jobs.add(
              pool.submit(
                  () -> bounded(permits, () -> MithrilBacktest.mithrilStakeDistributions(src))));
        }
        for (Future<List<MithrilBacktest.Row>> f : jobs) {
          try {
            rows.addAll(f.get());
          } catch (java.util.concurrent.ExecutionException e) {
            // One epoch's fetch gave up after the retries: record it, keep the rest of the run.
            rows.add(
                new MithrilBacktest.Row(
                    "FETCH", "-", "-", "ERROR(" + e.getCause() + ")", "NOT_COMPUTABLE", "fetch"));
          }
        }
      }
      if (a.kinds().contains("ctx")) {
        List<String> hashes = new ArrayList<>(MithrilBacktest.listedCardanoTransactions(src));
        if (a.ctxCertificates() != null) {
          for (String line : Files.readAllLines(a.ctxCertificates())) {
            String h = line.strip();
            if (!h.isEmpty() && !h.startsWith("#") && !hashes.contains(h)) {
              hashes.add(h);
            }
          }
        }
        rows.addAll(MithrilBacktest.cardanoTransactions(src, hashes, ctxStore));
      }
      List<String> lines = new ArrayList<>();
      lines.add("kind\tbeacon\tcertificate\tverify\tentity\tdetail");
      rows.forEach(r -> lines.add(r.tsv()));
      Files.write(a.out(), lines);
      out.print(MithrilBacktest.summary(a.network(), rows));
      boolean bad =
          rows.stream()
              .anyMatch(
                  r ->
                      r.verify().startsWith("FAIL")
                          || r.verify().startsWith("ERROR")
                          || r.entity().equals(MithrilBacktest.MISMATCH));
      out.println(bad ? "RESULT: FAIL or MISMATCH present" : "RESULT: no FAIL, no MISMATCH");
      return bad ? 1 : 0;
    } finally {
      if (cache != null) {
        cache.close();
      }
      if (ctxStore != null) {
        ctxStore.close();
      }
    }
  }

  private static List<MithrilBacktest.Row> cdb(
      MithrilBacktest.Source src, long epoch, ImmutableDigestCache cache) throws IOException {
    try {
      return MithrilBacktest.cardanoDatabase(src, epoch, cache);
    } catch (IOException e) {
      return List.of(
          new MithrilBacktest.Row(
              "CardanoDatabase",
              "(" + epoch + ",*)",
              "-",
              "MISSING",
              MithrilBacktest.NOT_COMPUTABLE,
              "listing: " + e.getMessage()));
    }
  }

  private interface Fetch<T> {
    T get() throws IOException;
  }

  /**
   * A public aggregator times out now and then (one timeout ended a 37-minute mainnet run): retry a
   * fetch up to 5 times, 2, 4, 8, 16 s apart. A 404 is an answer, not a failure, and is not retried
   * (both clients return it as a value or a distinct exception the caller handles).
   */
  static <T> T retrying(Fetch<T> fetch) throws IOException {
    IOException last = null;
    for (int attempt = 0; attempt < 5; attempt++) {
      try {
        return fetch.get();
      } catch (IOException e) {
        if (e.getMessage() != null && e.getMessage().contains("HTTP 404")) {
          throw e;
        }
        last = e;
        try {
          Thread.sleep(2000L << attempt);
        } catch (InterruptedException ie) {
          Thread.currentThread().interrupt();
          throw new IOException("interrupted while retrying", ie);
        }
      }
    }
    throw last;
  }

  private interface Job {
    List<MithrilBacktest.Row> run() throws Exception;
  }

  private static List<MithrilBacktest.Row> bounded(Semaphore permits, Job job) throws Exception {
    permits.acquire();
    try {
      return job.run();
    } finally {
      permits.release();
    }
  }

  private static boolean copy(Path from, Path to, String data, String companion)
      throws IOException {
    Path d = from.resolve(data);
    if (!Files.isRegularFile(d)) {
      return false;
    }
    Files.copy(d, to.resolve(data), StandardCopyOption.REPLACE_EXISTING);
    Path c = from.resolve(companion);
    if (Files.isRegularFile(c)) {
      Files.copy(c, to.resolve(companion), StandardCopyOption.REPLACE_EXISTING);
    }
    return true;
  }
}
