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
package com.zw3rk.bean.node.mithril.history;

import com.zw3rk.bean.node.mithril.CertifiedRoots;
import com.zw3rk.bean.node.mithril.ImmutableChunkInfo;
import com.zw3rk.bean.node.mithril.MithrilVerificationException;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.time.Duration;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.Map;

/**
 * The off-box <b>history decode scan</b> CLI: the owner's deploy gate ("fix, replay, then deploy")
 * for decoder changes. It downloads Mithril's own {@code cardano-database} immutable archives over
 * a chunk span, verifies them exactly as the history backfill does (certified digest list, per-file
 * SHA-256, hash-chain link), and decodes every block as the node's follow path does ({@link
 * HistoryBlockDecode}) with containment off for counting. It keeps no block data. Run it off the
 * node, never from it.
 *
 * <pre>
 *   --network &lt;net&gt;          mainnet|preprod|preview (default mainnet)
 *   --from-chunk &lt;n&gt;         first immutable-file number (default 0)
 *   --to-chunk &lt;n&gt;           last immutable-file number, inclusive (required)
 *   --work-dir &lt;dir&gt;         cursor, counts, findings and summary (required; one run at a time)
 *   --digests-file &lt;file&gt;    a local certified digests-list JSON (one of --digests-file/--digests-url)
 *   --digests-url &lt;url&gt;      fetch the certified digests list from this URL at startup
 *   --cdn-template &lt;url&gt;     archive URL template with {immutable_file_number} (default: mainnet's)
 *   --genesis-hash &lt;hex&gt;     the hash the span's first block must link to (default: the network's
 *                            genesis hash for a span starting at chunk 0, else none: the first
 *                            block's link is then not checked)
 *   --fetch-threads &lt;n&gt;     archives fetched in parallel (default 8; 1 = BACKUP, for diagnosis)
 *   --fetch-retry-minutes &lt;n&gt;  keep retrying one chunk's network-class fetch failure for up to n
 *                            minutes of wall-clock time (default 30; 0 = off); a verification
 *                            failure is never retried
 *   --aggregator &lt;url&gt;       the Mithril aggregator that certifies the digest list (default: the
 *                            network's public aggregator)
 * </pre>
 *
 * <p>Exit code: 0 only when the scan finished with zero findings; 1 when it finished with findings
 * (see {@code scan-findings.tsv}); 2 when it stopped on a trust or I/O failure (digest mismatch,
 * hash-chain break, CDN error, work directory in use). Re-running with the same arguments resumes
 * after {@code scan.cursor}.
 */
public final class MithrilHistoryDecodeScanMain {

  private MithrilHistoryDecodeScanMain() {}

  private static final Duration PROGRESS_INTERVAL = Duration.ofSeconds(30);

  public static void main(String[] args) {
    System.exit(run(args, null, System.out, System.err));
  }

  /** {@link #main} with an optional certifier replacing the live aggregator check (tests only). */
  static int run(
      String[] args,
      CertifiedDigestsSource.Certifier certifierOverride,
      PrintStream out,
      PrintStream err) {
    try {
      if (Arrays.asList(args).contains("--per-range-fsync")) {
        throw new IllegalArgumentException("unknown argument: --per-range-fsync");
      }
      MithrilHistoryBackfillMain.Args a = MithrilHistoryBackfillMain.parseArgs(args);
      try (WorkDirLock ignored = WorkDirLock.acquire(a.workDir())) {
        return runLocked(a, certifierOverride, out);
      }
    } catch (IllegalArgumentException e) {
      err.println("decode scan: " + e.getMessage());
      return 2;
    } catch (IllegalStateException | IOException | MithrilVerificationException e) {
      err.println("decode scan stopped: " + e.getMessage());
      return 2;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      err.println("decode scan interrupted");
      return 2;
    } catch (RuntimeException | Error e) {
      // Exit 1 means "finished with findings"; an unexpected crash must never look like it.
      e.printStackTrace(err);
      err.println("decode scan crashed: " + e);
      return 2;
    }
  }

  private static int runLocked(
      MithrilHistoryBackfillMain.Args a,
      CertifiedDigestsSource.Certifier certifierOverride,
      PrintStream out)
      throws IOException, InterruptedException {
    ImmutableChunkInfo chunkInfo = ImmutableChunkInfo.forNetwork(a.network());
    byte[] firstPrev =
        a.genesisHashHex() != null
            ? HexFormat.of().parseHex(a.genesisHashHex())
            : a.fromChunk() == 0 ? GenesisAnchors.forNetwork(a.network()).orElse(null) : null;
    String cdnTemplate =
        a.cdnTemplate() != null
            ? a.cdnTemplate()
            : "mainnet".equals(a.network())
                ? MithrilCdnClient.MAINNET_URL_TEMPLATE
                : failMissing(a.network());
    byte[] digestsJson =
        a.digestsFile() != null
            ? Files.readAllBytes(a.digestsFile())
            : MithrilHistoryBackfillMain.fetchDigests(a.digestsUrl());
    Map<String, String> digests = DigestList.parse(digestsJson);
    CertifiedRoots roots = CertifiedRoots.forNetwork(a.network(), a.aggregator());
    out.println(
        "MithrilHistoryDecodeScanMain: network="
            + a.network()
            + " chunks=["
            + a.fromChunk()
            + ","
            + a.toChunk()
            + "] workDir="
            + a.workDir()
            + " digests="
            + digests.size()
            + " entries strictWireEnforce="
            + com.zw3rk.bean.ledger.conway.StrictWireValidation.enforcementConfigured()
            + (firstPrev == null ? " (first block's link not checked: no anchor)" : ""));

    BackfillTimers timers = BackfillTimers.disabled();
    try (MithrilCdnClient cdn = new MithrilCdnClient(cdnTemplate)) {
      ImmutableChunkSource gated =
          new CertifiedDigestsSource(
              RetryingChunkSource.wrap(cdn, a.fetchRetryWindow(), out::println),
              digestsJson,
              certifierOverride != null
                  ? certifierOverride
                  : MithrilHistoryBackfillMain.liveCertifier(roots, timers));
      try (PrefetchingChunkSource prefetch =
          a.fetchThreads() > 1
              ? new PrefetchingChunkSource(
                  gated,
                  a.fetchThreads(),
                  2 * a.fetchThreads(),
                  MithrilHistoryBackfillMain.PREFETCH_BUFFER_BYTES,
                  a.toChunk())
              : null) {
        return scan(
            prefetch != null ? prefetch : gated,
            digests,
            a.workDir(),
            a.network(),
            firstPrev,
            chunkInfo,
            a.fromChunk(),
            a.toChunk(),
            PROGRESS_INTERVAL,
            out);
      }
    }
  }

  /** The scan itself over an already trusted-or-gated source; returns the exit code. */
  static int scan(
      ImmutableChunkSource source,
      Map<String, String> digests,
      java.nio.file.Path workDir,
      String network,
      byte[] firstPrev,
      ImmutableChunkInfo chunkInfo,
      long fromChunk,
      long toChunk,
      Duration progressInterval,
      PrintStream out)
      throws IOException {
    HistoryDecodeScanRunner.Result result =
        new HistoryDecodeScanRunner(source, digests, workDir, network, firstPrev, chunkInfo)
            .withProgress(out::println, progressInterval)
            .run(fromChunk, toChunk);
    out.printf(
        "chunksThisRun=%d blocksThisRun=%d elapsed=%s (%.1f blocks/s)%n",
        result.chunksThisRun(),
        result.blocksThisRun(),
        result.elapsed(),
        result.blocksThisRun() / Math.max(1e-9, result.elapsed().toNanos() / 1e9));
    out.printf(
        "phases this run: fetch+verify wait=%.1fs framing+decode=%.1fs%n",
        result.fetchAndVerify().toNanos() / 1e9, result.decode().toNanos() / 1e9);
    result
        .byEra()
        .forEach(
            (era, t) ->
                out.printf(
                    "era %-9s chunks [%d..%d] blocks=%d transactions=%d findings=%d%n",
                    era, t.firstChunk(), t.lastChunk(), t.blocks(), t.txs(), t.findings()));
    out.printf(
        "TOTAL blocks=%d transactions=%d findings=%d%s%n",
        result.blocks(),
        result.txs(),
        result.findings(),
        result.findings() == 0
            ? ""
            : " - see " + workDir.resolve(HistoryDecodeScanRunner.FINDINGS_FILE));
    return result.exitCode();
  }

  private static String failMissing(String network) {
    throw new IllegalArgumentException(
        "--cdn-template is required for network '"
            + network
            + "' (only mainnet has a built-in default)");
  }
}
