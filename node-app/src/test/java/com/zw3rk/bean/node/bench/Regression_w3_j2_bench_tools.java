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
package com.zw3rk.bean.node.bench;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Wave 3 batch J2: the bench tools fail loudly (usage exit 2) on bad arguments, and the
 * vacuous-pass classes are closed. One (+) and (-) per row, each named by its row ID.
 */
final class Regression_w3_j2_bench_tools {

  @TempDir private Path tmp;

  /** Runs {@code main} of {@code cls} in a child JVM (they end in System.exit) and returns its exit. */
  private static int exit(Class<?> cls, String... args) throws Exception {
    List<String> cmd = new ArrayList<>();
    cmd.add(Path.of(System.getProperty("java.home"), "bin", "java").toString());
    cmd.add("-cp");
    cmd.add(System.getProperty("java.class.path"));
    cmd.add(cls.getName());
    cmd.addAll(List.of(args));
    Process p =
        new ProcessBuilder(cmd)
            .redirectErrorStream(true)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .start();
    assertTrue(p.waitFor(120, TimeUnit.SECONDS), "child JVM finished");
    return p.exitValue();
  }

  private static byte[] fixture() throws IOException {
    try (InputStream in =
        Regression_w3_j2_bench_tools.class.getResourceAsStream(
            "/block/preview-conway-block-txs.cbor")) {
      return in.readAllBytes();
    }
  }

  // ---- AD34 ----

  @Test
  void ad34_faultWithoutAtAndTrailingFlagAreUsageErrors() throws Exception {
    assertEquals(2, exit(CatchUpParityMain.class, "--fault", "BODY"));
    assertEquals(2, exit(CatchUpParityMain.class, "--fault", "body@x"));
    assertEquals(2, exit(CatchUpParityMain.class, "--driver"));
    // (+) a well-formed command line without the required paths is the plain usage exit too
    assertEquals(2, exit(CatchUpParityMain.class, "--fault", "body@3"));
  }

  // ---- AD35 ----

  @Test
  void ad35_ledgerDirPicksTheNewestExtractDeterministically() throws Exception {
    for (String ts : new String[] {"2000", "1000", "3000"}) {
      Path d = Files.createDirectories(tmp.resolve("ledger").resolve(ts));
      Files.write(d.resolve("state"), new byte[] {1});
    }
    assertEquals("3000", CatchUpParityMain.ledgerDir(tmp).getFileName().toString());
    // (-) no extract at all is still refused
    assertThrows(
        IllegalArgumentException.class, () -> CatchUpParityMain.ledgerDir(tmp.resolve("none")));
  }

  // ---- AD36 ----

  @Test
  void ad36_negativeLimitIsRefusedAndZeroStillMeansAll() throws Exception {
    assertThrows(
        IllegalArgumentException.class,
        () ->
            new CatchUpParityRun.Plan(
                CatchUpParityRun.Driver.CONVENTIONAL,
                true,
                0,
                0,
                100,
                -1,
                CatchUpParityRun.Fault.NONE,
                0,
                0,
                false,
                false,
                false,
                CatchUpParityRun.Stop.NONE));
    new CatchUpParityRun.Plan(
        CatchUpParityRun.Driver.CONVENTIONAL,
        true,
        0,
        0,
        100,
        0,
        CatchUpParityRun.Fault.NONE,
        0,
        0,
        false,
        false,
        false,
        CatchUpParityRun.Stop.NONE);
    Files.write(tmp.resolve("00000.chunk"), fixture());
    assertThrows(
        IllegalArgumentException.class, () -> ParityBlocks.fromChunks(tmp, new byte[32], -1));
  }

  // ---- AD37 ----

  @Test
  void ad37_aStrayNonNumericChunkNameIsSkipped() throws Exception {
    Files.write(tmp.resolve("00001.chunk"), new byte[] {1});
    Files.write(tmp.resolve("00000.chunk"), new byte[] {1});
    Files.write(tmp.resolve("foo.chunk"), new byte[] {1});
    Files.write(tmp.resolve(".chunk"), new byte[] {1});
    assertEquals(
        List.of("00000.chunk", "00001.chunk"),
        MonitoredRuleSoakMain.chunkFiles(tmp).stream().map(p -> p.getFileName().toString()).toList());
    assertEquals(
        List.of("00000.chunk", "00001.chunk"),
        MultiPeerGateLatencyMain.chunkFiles(tmp).stream()
            .map(p -> p.getFileName().toString())
            .toList());
    assertTrue(ParityBlocks.isChunkName("12345.chunk"));
    assertFalse(ParityBlocks.isChunkName("12x45.chunk"));
    assertFalse(ParityBlocks.isChunkName("12345.primary"));
  }

  // ---- AD38 ----

  @Test
  void ad38_trailingFlagIsTheUsageExit() throws Exception {
    assertEquals(2, exit(MultiPeerGateLatencyMain.class, "--snapshot"));
    assertEquals(2, exit(MultiPeerGateLatencyMain.class, "--warmup", "x"));
    assertEquals(IllegalArgumentException.class, assertThrows(
        IllegalArgumentException.class, () -> CliArgs.value(new String[] {"--out"}, 1)).getClass());
    assertEquals("v", CliArgs.value(new String[] {"--out", "v"}, 1)); // (+)
  }

  // ---- AD40 ----

  @Test
  void ad40_notApplicableItemsAreNotCompared() {
    StateDigest a = StateDigest.empty().put("settled.checkpoint", "n/a (checkpoint mode off)");
    StateDigest b = StateDigest.empty().put("settled.checkpoint", "abc");
    assertEquals(List.of(), StateDigest.diff(a, b)); // mixed-config digests (regression)
    assertEquals(List.of(), StateDigest.diff(b, a));
    assertEquals(
        List.of(),
        StateDigest.diff(StateDigest.empty().put("utxo.touched", "n/a"), StateDigest.empty().put("utxo.touched", "5")));
    // (-) a real difference, and a one-sided item, are still reported
    assertEquals(
        1, StateDigest.diff(StateDigest.empty().put("k", "1"), StateDigest.empty().put("k", "2")).size());
    assertEquals(1, StateDigest.diff(StateDigest.empty().put("k", "1"), StateDigest.empty()).size());
    // (-) a value that merely starts with the letters n/a is a value
    assertEquals(
        1, StateDigest.diff(StateDigest.empty().put("k", "n/ax"), StateDigest.empty().put("k", "2")).size());
  }

  // ---- AD121 ----

  @Test
  void ad121_wrongShapeVectorIsAnIoException() throws Exception {
    for (String json :
        new String[] {
          "[]",
          "{}",
          "{\"epoch\":\"x\",\"stake_distribution\":{}}",
          "{\"epoch\":1}",
          "{\"epoch\":1,\"stake_distribution\":[]}",
          "{\"epoch\":1,\"stake_distribution\":{\"poolX\":\"s\"}}",
          "not json"
        }) {
      Path f = Files.writeString(tmp.resolve("v.json"), json);
      assertThrows(IOException.class, () -> CsdBoundaryCheck.load(f, null, null), json);
    }
    // (+) the right shape still loads
    Path ok = Files.writeString(tmp.resolve("ok.json"), "{\"epoch\":5,\"stake_distribution\":{\"pool100wj94uzf54vup2hdzk0afng4dhjaqggt7j434mtgm8v2gfvfgp\":7}}");
    CsdBoundaryCheck.load(ok, null, null);
  }

  // ---- AD122 ----

  @Test
  void ad122_harnessTrailingFlagAndBadRewardAreUsageExits() throws Exception {
    assertEquals(2, DeployGateHarnessMain.run(new String[] {"serve", "--store"}));
    assertEquals(2, DeployGateHarnessMain.run(new String[] {"serve", "--reward", "x"}));
    assertEquals(2, DeployGateHarnessMain.run(new String[] {"serve", "--magic", "x"}));
    assertEquals(2, DeployGateHarnessMain.run(new String[] {"scan", "--store"}));
    assertEquals(2, DeployGateHarnessMain.run(new String[] {"rebuild", "--out"}));
    assertEquals(2, DeployGateHarnessMain.run(new String[] {"bogus"})); // (+) unchanged
  }

  // ---- AD123 ----

  @Test
  void ad123_aChunkWhoseSecondBlockDoesNotLinkIsRefusedByTheLoader() throws Exception {
    byte[] block = fixture();
    byte[] parent =
        com.zw3rk.bean.network.protocols.blockfetch.BlockView.decode(block).header().prevHash();
    Files.write(tmp.resolve("00000.chunk"), block);
    assertEquals(1, ParityBlocks.fromChunks(tmp, parent, 0).size()); // (+)
    Path two = Files.createDirectories(tmp.resolve("two"));
    byte[] doubled = new byte[block.length * 2];
    System.arraycopy(block, 0, doubled, 0, block.length);
    System.arraycopy(block, 0, doubled, block.length, block.length);
    Files.write(two.resolve("00000.chunk"), doubled);
    assertThrows(IllegalStateException.class, () -> ParityBlocks.fromChunks(two, parent, 0));
  }

  // ---- AD125 / AD126 ----

  @Test
  void ad125_ad126_txStreamImportUsageErrorsExitTwo() throws Exception {
    Path f = tmp.resolve("one.framed");
    Files.write(f, TxStreamFrames.encodeFramed(List.of(new byte[] {(byte) 0x84, 1, 2, 3, 4})));
    String s = f.toString();
    assertEquals(0, exit(TxStreamImportMain.class, "--stream", s, "--dry-run")); // (+)
    assertEquals(2, exit(TxStreamImportMain.class, "--stream", s, "--dry-run", "--rate", "NaN"));
    assertEquals(
        2, exit(TxStreamImportMain.class, "--stream", s, "--dry-run", "--rate", "Infinity"));
    assertEquals(2, exit(TxStreamImportMain.class, "--stream", s, "--rate", "fast"));
    assertEquals(2, exit(TxStreamImportMain.class, "--stream", s, "--magic", "x"));
    assertEquals(2, exit(TxStreamImportMain.class, "--stream", s, "--era", "bogus"));
    assertEquals(2, exit(TxStreamImportMain.class, "--stream", s, "--framing", "bogus"));
    assertEquals(2, exit(TxStreamImportMain.class, "--stream"));
    assertEquals(
        2, exit(TxStreamImportMain.class, "--stream", tmp.resolve("missing").toString(), "--dry-run"));
  }

  // ---- AD127 ----

  @Test
  void ad127_blankPeersAreRefused() {
    String[] base = {
      "--genesis-dir", "g", "--listen", "3001", "--socket", "s", "--network", "preview"
    };
    assertEquals(
        List.of("a:1", "b:2"), WbBootDryRunMain.parse(with(base, "--peers", "a:1,b:2")).peers()); // (+)
    for (String bad : new String[] {"", "a:1,,b:2", "a:1,", " "}) {
      assertThrows(
          IllegalArgumentException.class, () -> WbBootDryRunMain.parse(with(base, "--peers", bad)), bad);
    }
  }

  private static String[] with(String[] base, String... extra) {
    List<String> l = new ArrayList<>(List.of(base));
    l.addAll(List.of(extra));
    return l.toArray(String[]::new);
  }
}
