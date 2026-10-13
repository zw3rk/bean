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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.ImmutableChunk;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * The history decode scan on hand-built chunks (a refused block, a contained transaction, a clean
 * block) and on the committed real-chain excerpts, offline: counts, findings, exit code, resume,
 * and the trust checks it shares with the backfill.
 */
class HistoryDecodeScanTest {

  @TempDir Path work;

  // ── hand-built Conway blocks ───────────────────────────────────────────────────────────────

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A Conway header linking to {@code prev} (null = chain start); the scan never checks sizes. */
  private static byte[] header(long slot, byte[] prev) {
    return header(slot, prev, 0, new byte[32]);
  }

  private static byte[] header(long slot, byte[] prev, long protocolMinor, byte[] bodyHash) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(10)
            .writeUInt(slot) // block number
            .writeUInt(slot);
    if (prev == null) {
      w.writeNull();
    } else {
      w.writeBytes(prev);
    }
    return w.writeBytes(filled(32, 0x11))
        .writeBytes(filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(filled(64, 0x33))
        .writeBytes(filled(80, 0x44))
        .writeUInt(4)
        .writeBytes(bodyHash)
        .writeArrayHeader(4)
        .writeBytes(filled(32, 0x55))
        .writeUInt(0)
        .writeUInt(0)
        .writeBytes(filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(protocolMinor)
        .writeBytes(filled(448, 0x77))
        .toByteArray();
  }

  private static byte[] hex(String h) {
    return java.util.HexFormat.of().parseHex(h);
  }

  /** A Conway block {@code [7, [header, bodies, witnesses, aux, invalid]]}. */
  private static byte[] block(byte[] header, String bodies, String witnesses) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(7)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeEncoded(hex(bodies))
        .writeEncoded(hex(witnesses))
        .writeEncoded(hex("a0"))
        .writeEncoded(hex("80"))
        .toByteArray();
  }

  /**
   * A Conway header committing to the body's real hash, so the fetch verifier's and the follow
   * path's body-hash check passes. A body the grammar refuses keeps the zero hash: the refusal
   * comes first.
   */
  private static byte[] sealedHeader(
      long slot, byte[] prev, long protocolMinor, String bodies, String witnesses) {
    byte[] hash = new byte[32];
    try {
      byte[] unsealed = block(header(slot, prev, protocolMinor, hash), bodies, witnesses);
      hash = BlockView.decode(unsealed).computedBodyHash();
    } catch (RuntimeException refused) {
      // keep the zero hash
    }
    return header(slot, prev, protocolMinor, hash);
  }

  /** Bodies and witnesses that decode: no transactions. */
  private static final String[] CLEAN = {"80", "80"};

  /** One transaction whose body declares the Dijkstra key 23, which Conway's decoder refuses. */
  private static final String[] CONTAINED = {"81a11780", "81a0"};

  /** One transaction body holding an indefinite-length byte string, which the grammar refuses. */
  private static final String[] GRAMMAR = {"81a1005f40ff", "81a0"};

  /**
   * One transaction body {0: [], 1: [], 2: 0, 4: [pool_registration]} whose reward account is 28
   * bytes, not the 29-byte stake address. {@code ConwayTx.decodeBody} refuses it, as the Haskell
   * {@code AccountAddress} decoder does, so the block decoder contains the transaction and the
   * finding is the containment one. ({@code StakeDelegationCerts.readRewardAccount}, which the fold
   * runs, refuses the same account; the fold does not get that far.)
   */
  private static final String[] REWARD_ACCOUNT_REFUSED = {
    "81a4008001800200"
        + "0481"
        + "8a03581c"
        + "11".repeat(28)
        + "5820"
        + "22".repeat(32)
        + "0000d81e8201025"
        + "81c"
        + "33".repeat(28)
        + "80"
        + "80"
        + "f6",
    "81a0"
  };

  /** A chain of Conway blocks, each linking to the previous block's header hash. */
  private static byte[] chunkOf(byte[] prev, String[]... shapes) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    long slot = 100;
    for (String[] shape : shapes) {
      byte[] h = sealedHeader(slot++, prev, 0, shape[0], shape[1]);
      out.writeBytes(block(h, shape[0], shape[1]));
      prev = Blake2b.hash256(h);
    }
    return out.toByteArray();
  }

  private static byte[] lastHash(byte[] prev, int blocks) {
    for (int i = 0; i < blocks; i++) {
      prev = Blake2b.hash256(sealedHeader(100 + i, prev, 0, CLEAN[0], CLEAN[1]));
    }
    return prev;
  }

  // ── sources ────────────────────────────────────────────────────────────────────────────────

  private static final class Chunks implements ImmutableChunkSource {
    final Map<Long, ImmutableFileReconstructor.Trio> trios = new HashMap<>();
    final Map<String, String> digests = new HashMap<>();
    int fetches;

    Chunks put(long no, byte[] chunk) {
      byte[] primary = {1, 2, 3};
      byte[] secondary = {4, 5, 6};
      trios.put(no, new ImmutableFileReconstructor.Trio(chunk, primary, secondary));
      String p = "%05d".formatted(no);
      digests.put(p + ".chunk", SyntheticChunkSource.sha256Hex(chunk));
      digests.put(p + ".primary", SyntheticChunkSource.sha256Hex(primary));
      digests.put(p + ".secondary", SyntheticChunkSource.sha256Hex(secondary));
      return this;
    }

    @Override
    public ImmutableFileReconstructor.Trio fetch(long chunkNo) throws IOException {
      fetches++;
      var t = trios.get(chunkNo);
      if (t == null) {
        throw new IOException("no chunk " + chunkNo);
      }
      return t;
    }
  }

  private HistoryDecodeScanRunner runner(Chunks c, byte[] firstPrev) {
    return new HistoryDecodeScanRunner(
        c, c.digests, work, "mainnet", firstPrev, HistoryFixtures.MAINNET);
  }

  private List<String> findings() throws IOException {
    return Files.readAllLines(work.resolve("scan-findings.tsv"), StandardCharsets.UTF_8);
  }

  // ── the red cases from the brief ───────────────────────────────────────────────────────────

  @Test
  void aChunkOfCleanBlocksHasNoFindingsAndExitsZero() throws Exception {
    Chunks c = new Chunks().put(0, chunkOf(null, CLEAN, CLEAN, CLEAN));
    var r = runner(c, null).run(0, 0);
    assertEquals(0, r.findings());
    assertEquals(0, r.exitCode());
    assertEquals(3, r.byEra().get("conway").blocks());
    assertTrue(findings().isEmpty());
  }

  @Test
  void aTransactionTheGrammarRefusesIsExactlyOneFindingAndExitsNonZero() throws Exception {
    Chunks c = new Chunks().put(0, chunkOf(null, CLEAN, GRAMMAR, CLEAN));
    var r = runner(c, null).run(0, 0);
    assertEquals(1, r.findings());
    assertEquals(1, r.exitCode());
    assertEquals(3, r.byEra().get("conway").blocks(), "the blocks around the refused one count");
    List<String> lines = findings();
    assertEquals(1, lines.size(), lines.toString());
    String[] f = lines.get(0).split("\t");
    assertEquals("0", f[0]); // chunk
    assertEquals("101", f[1]); // slot
    assertEquals(64, f[2].length()); // block hash
    assertEquals("block", f[3]); // a refused block, not one transaction
    assertEquals("com.zw3rk.bean.cbor.CborException", f[4], lines.get(0));
    assertTrue(f[6].startsWith("com.zw3rk.bean.cbor."), "first bean frame: " + f[6]);
  }

  @Test
  void aTransactionTheTypedDecodeRefusesIsAFindingNotASkip() throws Exception {
    Chunks c = new Chunks().put(0, chunkOf(null, CLEAN, CONTAINED));
    var r = runner(c, null).run(0, 0);
    assertEquals(1, r.findings());
    // Owner's ruling, 2026-10-13: a transaction the typed decode refuses refuses the whole block,
    // so the scan reports the block (it used to report the transaction's index in a kept block).
    assertEquals(
        0, r.byEra().get("conway").txs(), "a refused block's transactions are not counted");
    String[] f = findings().get(0).split("\t");
    assertEquals("101", f[1]);
    assertEquals("block", f[3], "the block is the finding: its decode fails as a whole");
  }

  @Test
  void aPoolRewardAccountOfTheWrongLengthIsExactlyOneFinding() throws Exception {
    Chunks c = new Chunks().put(0, chunkOf(null, CLEAN, REWARD_ACCOUNT_REFUSED, CLEAN));
    var r = runner(c, null).run(0, 0);
    assertEquals(1, r.findings(), findings().toString());
    assertEquals(1, r.exitCode());
    String[] f = findings().get(0).split("\t");
    assertEquals("101", f[1]);
    assertEquals("block", f[3], "the block: one refused transaction refuses its decode");
    assertTrue(f[6].contains("ConwayTx"), "first bean frame: " + f[6]);
  }

  @Test
  void aChunkRemainderThatCannotBeFramedReportsTheFramingRefusal() throws Exception {
    byte[] good = chunkOf(null, CLEAN);
    byte[] torn = new byte[good.length + 2];
    System.arraycopy(good, 0, torn, 0, good.length);
    torn[good.length] = (byte) 0x82; // an array of two ...
    torn[good.length + 1] = 0x07; // ... with one element: no framing is possible
    Chunks c = new Chunks().put(0, torn);
    var r = runner(c, null).run(0, 0);
    assertEquals(1, r.findings(), findings().toString());
    String[] f = findings().get(0).split("\t");
    assertTrue(f[5].contains("cannot be framed"), f[5]);
    assertTrue(f[5].contains("grammar refused"), f[5]);
  }

  @Test
  void aBodyThatDoesNotHashToTheHeaderIsABlockFinding() throws Exception {
    byte[] unsealed = block(header(100, null), CLEAN[0], CLEAN[1]); // zero body hash
    Chunks c = new Chunks().put(0, unsealed);
    var r = runner(c, null).run(0, 0);
    assertEquals(1, r.findings(), findings().toString());
    assertEquals(1, r.exitCode());
    String[] f = findings().get(0).split("\t");
    assertEquals("block", f[3]);
    assertTrue(f[5].contains("body hash"), findings().get(0));
  }

  @Test
  void anUncaughtRuntimeExceptionIsExitTwoNotExitOne() throws Exception {
    // A cursor without its "network" line: the runner dereferences it, a NullPointerException.
    Files.writeString(
        work.resolve("scan.cursor"),
        "fromChunk=0\nlastChunk=0\nlastBlockHash=00\nchunksLen=0\nfindingsLen=0\n");
    Files.writeString(work.resolve("digests.json"), "[]");
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    ByteArrayOutputStream startup = new ByteArrayOutputStream();
    int code =
        MithrilHistoryDecodeScanMain.run(
            new String[] {
              "--to-chunk",
              "0",
              "--work-dir",
              work.toString(),
              "--digests-file",
              work.resolve("digests.json").toString()
            },
            digestsJson -> {},
            new PrintStream(startup, true, StandardCharsets.UTF_8),
            new PrintStream(err, true, StandardCharsets.UTF_8));
    assertEquals(2, code, err.toString(StandardCharsets.UTF_8));
    assertTrue(
        startup.toString(StandardCharsets.UTF_8).contains("strictWireEnforce="),
        "the startup line names the strict-wire posture");
  }

  // ── the consensus-side header decoders ─────────────────────────────────────────────────────

  /**
   * A Conway header whose protocol minor is 2^32. Upstream {@code pvMinor} is a Word32
   * (cardano-ledger {@code libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs:212} at
   * a8202cd7 and d93c6546), so 2^32 is refused there too; 2^31 would be valid and must not be
   * pinned here.
   */
  @Test
  void aHeaderWhoseProtocolMinorIsAboveWord32IsABlockFinding() throws Exception {
    byte[] chunk = block(sealedHeader(100, null, 1L << 32, CLEAN[0], CLEAN[1]), CLEAN[0], CLEAN[1]);
    Chunks c = new Chunks().put(0, chunk);
    var r = runner(c, null).run(0, 0);
    assertEquals(1, r.findings(), findings().toString());
    assertEquals(1, r.exitCode());
    String[] f = findings().get(0).split("\t");
    assertEquals("block", f[3]);
    assertTrue(
        !f[5].equals("malformed Praos header") && !f[5].equals("malformed era block"),
        "the message column carries more than the wrapper text: " + f[5]);
  }

  /**
   * A Babbage-arm block {@code [6, [header, bodies, witnesses, aux, invalid]]}, no transactions.
   */
  private static byte[] babbageBlock(byte[] bodyHash) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(6)
        .writeArrayHeader(5)
        .writeEncoded(header(100, null, 0, bodyHash))
        .writeEncoded(hex("80"))
        .writeEncoded(hex("80"))
        .writeEncoded(hex("a0"))
        .writeEncoded(hex("80"))
        .toByteArray();
  }

  /** A chain of Babbage-arm blocks sealed with their real body hash, linked by header hash. */
  private static byte[] babbageChunkOf(String[]... shapes) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    byte[] prev = null;
    long slot = 100;
    for (String[] shape : shapes) {
      byte[] hash = new byte[32];
      try {
        hash =
            com.zw3rk.bean.consensus.SegwitBlock.decode(
                    babbageBlockOf(header(slot, prev, 0, hash), shape))
                .computedBodyHash();
      } catch (RuntimeException refused) {
        // a body the grammar refuses keeps the zero hash: the refusal comes first
      }
      byte[] h = header(slot++, prev, 0, hash);
      out.writeBytes(babbageBlockOf(h, shape));
      prev = Blake2b.hash256(h);
    }
    return out.toByteArray();
  }

  private static byte[] babbageBlockOf(byte[] header, String[] shape) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(6)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeEncoded(hex(shape[0]))
        .writeEncoded(hex(shape[1]))
        .writeEncoded(hex("a0"))
        .writeEncoded(hex("80"))
        .toByteArray();
  }

  @Test
  void aPreConwayTransactionTheGrammarRefusesIsExactlyOneFindingWithTheRealRefusal()
      throws Exception {
    Chunks c = new Chunks().put(0, babbageChunkOf(CLEAN, GRAMMAR, CLEAN));
    var r = runner(c, null).run(0, 0);
    assertEquals(1, r.findings(), findings().toString());
    assertEquals(1, r.exitCode());
    List<String> lines = findings();
    assertEquals(1, lines.size(), lines.toString());
    String[] f = lines.get(0).split("\t");
    assertEquals("101", f[1]);
    assertEquals("block", f[3]);
    assertEquals("com.zw3rk.bean.cbor.CborException", f[4], lines.get(0));
    assertTrue(f[6].startsWith("com.zw3rk.bean.cbor."), "first bean frame: " + f[6]);
  }

  @Test
  void aPreConwayTransactionTheTypedDecodeRefusesIsOneFindingAndTheBlockIsCounted()
      throws Exception {
    Chunks c = new Chunks().put(0, babbageChunkOf(CLEAN, CONTAINED));
    var r = runner(c, null).run(0, 0);
    assertEquals(1, r.findings(), findings().toString());
    String[] f = findings().get(0).split("\t");
    assertEquals("101", f[1]);
    assertEquals("block", f[3], "the block: one refused transaction refuses its decode");
    assertEquals(2, r.byEra().get("babbage").blocks());
    assertEquals(
        0,
        r.byEra().get("babbage").txs(),
        "a refused block's transactions are not counted, the clean one beside it included");
  }

  @Test
  void aPreConwayBodyThatHashesToTheHeaderIsClean() throws Exception {
    byte[] hash =
        com.zw3rk.bean.consensus.SegwitBlock.decode(babbageBlock(new byte[32]))
            .computedBodyHash();
    Chunks c = new Chunks().put(0, babbageBlock(hash));
    var r = runner(c, null).run(0, 0);
    assertEquals(0, r.findings(), findings().toString());
  }

  @Test
  void aPreConwayBodyThatDoesNotHashToTheHeaderIsABlockFinding() throws Exception {
    Chunks c =
        new Chunks().put(0, babbageBlock(new byte[32])); // the header carries the zero body hash
    var r = runner(c, null).run(0, 0);
    assertEquals(1, r.findings(), findings().toString());
    assertTrue(findings().get(0).contains("body hash"), findings().get(0));
  }

  @Test
  void theScanPrintsItsPhaseTimes() throws Exception {
    Chunks c = new Chunks().put(0, chunkOf(null, CLEAN));
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    MithrilHistoryDecodeScanMain.scan(
        c,
        c.digests,
        work,
        "mainnet",
        null,
        HistoryFixtures.MAINNET,
        0,
        0,
        Duration.ZERO,
        new PrintStream(buf, true, StandardCharsets.UTF_8));
    String text = buf.toString(StandardCharsets.UTF_8);
    assertTrue(text.contains("phases this run: fetch+verify wait="), text);
    assertTrue(text.contains("framing+decode="), text);
  }

  @Test
  void anArmAboveDijkstraIsABlockFindingNotDecodedAsPreConway() throws Exception {
    byte[] chunk =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(9)
            .writeArrayHeader(2)
            .writeEncoded(header(100, null))
            .writeEncoded(hex("80"))
            .toByteArray();
    Chunks c = new Chunks().put(0, chunk);
    var r = runner(c, null).run(0, 0);
    assertEquals(1, r.findings(), findings().toString());
    assertTrue(findings().get(0).contains("unparsed era"), findings().get(0));
  }

  // ── counts on real chain bytes ─────────────────────────────────────────────────────────────

  @Test
  void realShelleyBlocksDecodeCleanAndAreCountedUnderTheirEra() throws Exception {
    Chunks c = new Chunks().put(209, HistoryFixtures.resource("history/shelley-209-first3.chunk"));
    var r =
        new HistoryDecodeScanRunner(c, c.digests, work, "mainnet", null, HistoryFixtures.MAINNET)
            .run(209, 209);
    assertEquals(0, r.findings());
    assertEquals(3, r.byEra().get("shelley").blocks());
    assertEquals(20, r.byEra().get("shelley").txs());
  }

  @Test
  void realByronBlocksAreCountedApartFromTheSegwitEras() throws Exception {
    Chunks c = new Chunks().put(0, HistoryFixtures.resource("history/byron-3299-3340.chunk"));
    var r = runner(c, null).run(0, 0);
    assertEquals(0, r.findings());
    assertEquals(1, r.byEra().size());
    assertEquals(42, r.byEra().get("byron").blocks());
    assertTrue(r.byEra().get("byron").txs() >= 1);
  }

  @Test
  void aRealConwayChunkDecodesClean() throws Exception {
    byte[] chunk = HistoryFixtures.resource("immutable/27201.chunk");
    int expected = ImmutableChunk.blocks(chunk).size();
    Chunks c = new Chunks().put(27201, chunk);
    var r =
        new HistoryDecodeScanRunner(c, c.digests, work, "preview", null, HistoryFixtures.PREVIEW)
            .run(27201, 27201);
    assertEquals(0, r.findings(), findings().toString());
    assertEquals(expected, r.blocks());
  }

  // ── trust checks, cursor, summary ──────────────────────────────────────────────────────────

  @Test
  void aDigestMismatchStopsTheScan() {
    Chunks c = new Chunks().put(0, chunkOf(null, CLEAN));
    c.digests.put("00000.chunk", "00".repeat(32));
    assertThrows(RuntimeException.class, () -> runner(c, null).run(0, 0));
  }

  @Test
  void aHashChainBreakBetweenBlocksStopsTheScan() {
    Chunks c = new Chunks().put(0, chunkOf(null, CLEAN, CLEAN));
    assertThrows(IOException.class, () -> runner(c, filled(32, 9)).run(0, 0));
  }

  @Test
  void aResumedRunContinuesAfterTheCursorAndDropsLinesLeftByACrash() throws Exception {
    byte[] second = chunkOf(lastHash(null, 2), CLEAN, GRAMMAR);
    Chunks c = new Chunks().put(0, chunkOf(null, CLEAN, CLEAN)).put(1, second);
    runner(c, null).run(0, 0);
    assertEquals(1, c.fetches);
    // a crash after the findings write but before the cursor save leaves a line the cursor lacks
    Files.writeString(
        work.resolve("scan-findings.tsv"),
        "1\t9\tdead\tblock\tX\tmsg\tf\n",
        StandardCharsets.UTF_8,
        java.nio.file.StandardOpenOption.APPEND);
    var r = runner(c, null).run(0, 1);
    assertEquals(2, c.fetches, "chunk 0 is not fetched again");
    assertEquals(1, r.chunksThisRun());
    assertEquals(1, r.findings());
    assertEquals(4, r.byEra().get("conway").blocks(), "totals cover the resumed chunk too");
    assertEquals(1, findings().size());
  }

  @Test
  void aCursorOfAnotherSpanIsRefused() throws Exception {
    Chunks c = new Chunks().put(0, chunkOf(null, CLEAN)).put(5, chunkOf(null, CLEAN));
    runner(c, null).run(0, 0);
    assertThrows(IOException.class, () -> runner(c, null).run(5, 5));
  }

  @Test
  void theSummaryNamesTheTotalsAndTheErasAndTheExitCode() throws Exception {
    Chunks c = new Chunks().put(0, chunkOf(null, CLEAN, GRAMMAR));
    runner(c, null).run(0, 0);
    String json = Files.readString(work.resolve("scan-summary.json"));
    assertTrue(json.contains("\"findings\": 1"), json);
    assertTrue(json.contains("\"exitCode\": 1"), json);
    assertTrue(
        json.contains("\"conway\": {\"firstChunk\": 0, \"lastChunk\": 0, \"blocks\": 2"), json);
  }

  @Test
  void theCliReturnsTheExitCodeAndPrintsATotalLine() throws Exception {
    Chunks dirty = new Chunks().put(0, chunkOf(null, GRAMMAR));
    ByteArrayOutputStream buf = new ByteArrayOutputStream();
    PrintStream out = new PrintStream(buf, true, StandardCharsets.UTF_8);
    int code =
        MithrilHistoryDecodeScanMain.scan(
            dirty,
            dirty.digests,
            work,
            "mainnet",
            null,
            HistoryFixtures.MAINNET,
            0,
            0,
            Duration.ZERO,
            out);
    assertEquals(1, code);
    String text = buf.toString(StandardCharsets.UTF_8);
    assertTrue(text.contains("TOTAL blocks=1 transactions=0 findings=1"), text);
    assertTrue(text.contains("marginal="), text);
  }

  @Test
  void theCliRefusesAWorkDirectoryInUseWithExitCodeTwo() throws Exception {
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    try (WorkDirLock held = WorkDirLock.acquire(work)) {
      int code =
          MithrilHistoryDecodeScanMain.run(
              new String[] {
                "--to-chunk",
                "0",
                "--work-dir",
                work.toString(),
                "--digests-file",
                work.resolve("n").toString()
              },
              null,
              new PrintStream(new ByteArrayOutputStream()),
              new PrintStream(err, true, StandardCharsets.UTF_8));
      assertEquals(2, code);
      assertTrue(err.toString(StandardCharsets.UTF_8).contains("in use"));
    }
  }

  @Test
  void theCliRejectsABackfillOnlyFlag() {
    ByteArrayOutputStream err = new ByteArrayOutputStream();
    int code =
        MithrilHistoryDecodeScanMain.run(
            new String[] {"--per-range-fsync"},
            null,
            new PrintStream(new ByteArrayOutputStream()),
            new PrintStream(err, true, StandardCharsets.UTF_8));
    assertEquals(2, code);
  }
}
