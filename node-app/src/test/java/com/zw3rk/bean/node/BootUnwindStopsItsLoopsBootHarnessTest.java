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

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.sun.management.HotSpotDiagnosticMXBean;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.PrintStream;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * A boot that unwinds stops the loops it started (found by the t6 flake fix, {@code b4a5d9ed2}).
 * The boot harnesses end each boot by throwing at the follow seam. That path never cleared {@code
 * running}, so a producer boot's forge loop ({@code block-producer}), its σ-drift monitor and the
 * status loops kept running in the boot-harness JVM, ticking process-wide counters (the forge
 * gate's verdicts) and printing into the captures of later boots. {@link
 * FullNodeMain#stopsTheBootOnExit} now clears {@code running} on every way out of the boot. In
 * production nothing outlived such a boot even before: {@code runMain} exits the JVM with 1 after
 * an exception and {@code NodeFatal} halts it after an Error, so this was an in-process-driver
 * leak, not a node defect.
 *
 * <p>The boot is node-1's shape (the producer boot of {@code B22Node1ShapeBootHarnessTest}:
 * preview, synthesized snapshot, synthetic pool keys, {@code --monitor}). Threads are identified by
 * thread id and filtered by name, from a JVM thread dump, which lists virtual threads too (the
 * σ-drift monitor and the status loops are virtual).
 *
 * <p>Not covered, because they are not loops on {@code running} and do no periodic work: the
 * queue-fed shadow workers ({@code ratify-enact-shadow}, {@code mempool-param-shadow}) and the
 * chain store's own threads ({@code chaindb-settler}, {@code chaindb-syncer}; the harness never
 * closes the store, the node's shutdown hook does). {@code eb-tx-collector} and {@code
 * leios-closure-repair} do run on {@code running}, but wake only every few minutes.
 */
final class BootUnwindStopsItsLoopsBootHarnessTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final class Wired extends RuntimeException {
    private static final long serialVersionUID = 1L;
  }

  /**
   * Loops a boot starts on {@code running}. The slowest wakes every 60 s ({@code
   * overlay-checkpoint}), from the local-services stage on, so the wait below is bounded by that.
   */
  private static final List<String> BOOT_LOOPS =
      List.of(
          "block-producer",
          "sigma-drift-monitor",
          "mem-report",
          "consumer-summary",
          "overlay-checkpoint",
          "chain-select",
          "multipeer-gate-monitor");

  @Test
  @Timeout(300)
  void anUnwoundProducerBootLeavesNoLoopRunning(@TempDir Path dir) throws Exception {
    // By thread id, not by name: this JVM runs other boot-harness classes first, and with the fix
    // their loops are still winding down (up to 60 s) when this test starts. Only the threads this
    // boot started are judged.
    Map<Long, String> before = loopThreads();
    Map<Long, String> ours = new TreeMap<>(boot(dir));
    ours.keySet().removeAll(before.keySet());
    // The boot did start the loops this is about (else the test would prove nothing).
    for (String loop : List.of("block-producer", "sigma-drift-monitor", "mem-report")) {
      assertTrue(
          ours.containsValue(loop),
          "the producer boot started " + loop + ": its loop threads at the seam " + ours);
    }
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
    Map<Long, String> alive = stillAlive(ours);
    while (!alive.isEmpty() && System.nanoTime() < deadline) {
      Thread.sleep(500);
      alive = stillAlive(ours);
    }
    assertTrue(
        alive.isEmpty(),
        "the unwound boot's loops still run 90 s later: " + alive + " (started: " + ours + ")");
  }

  // ----- helpers

  private static Map<Long, String> stillAlive(Map<Long, String> threads) throws Exception {
    Map<Long, String> alive = new TreeMap<>(loopThreads());
    alive.keySet().retainAll(threads.keySet());
    return alive;
  }

  /**
   * Live {@link #BOOT_LOOPS} threads (platform and virtual), thread id to name, from a JVM thread
   * dump in JSON (each thread object carries its {@code tid} before its {@code name}).
   */
  private static Map<Long, String> loopThreads() throws Exception {
    Path d = Files.createTempDirectory("boot-unwind-threads");
    Path file = d.resolve("threads.json"); // dumpThreads refuses an existing file
    try {
      ManagementFactory.getPlatformMXBean(HotSpotDiagnosticMXBean.class)
          .dumpThreads(file.toString(), HotSpotDiagnosticMXBean.ThreadDumpFormat.JSON);
      String json = Files.readString(file, StandardCharsets.UTF_8);
      Map<Long, String> threads = new TreeMap<>();
      Matcher m =
          Pattern.compile("\"tid\"\\s*:\\s*\"?(\\d+)\"?[^\\[\\]{}]*?\"name\"\\s*:\\s*\"([^\"]*)\"")
              .matcher(json);
      while (m.find()) {
        if (BOOT_LOOPS.contains(m.group(2))) {
          threads.put(Long.parseLong(m.group(1)), m.group(2));
        }
      }
      return threads;
    } finally {
      Files.deleteIfExists(file);
      Files.deleteIfExists(d);
    }
  }

  /** Boot node-1's shape to the follow seam and unwind there; the loop threads at the seam. */
  private static Map<Long, String> boot(Path dir) throws Exception {
    String[] args = {
      "--network",
      "preview",
      "--shelley-genesis",
      previewGenesis(dir).toString(),
      "--db-dir",
      dir.toString(),
      "--socket",
      dir.resolve("node.socket").toString(),
      "--snapshot",
      SnapshotBootFixture.writeSnapshotDir(dir).toString(),
      "--insecure-snapshot",
      "--peers",
      "127.0.0.1:3001",
      "--producer",
      "--pool-keys",
      poolDir(dir).toString(),
      "--monitor",
    };
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    PrintStream savedOut = System.out;
    PrintStream savedErr = System.err;
    List<Map<Long, String>> atSeam = new ArrayList<>();
    Throwable thrown;
    try {
      PrintStream capture = new PrintStream(out, true);
      System.setOut(capture);
      System.setErr(capture);
      thrown =
          assertThrows(
              Throwable.class,
              () ->
                  FullNodeMain.run(
                      args,
                      wired -> {
                        try {
                          atSeam.add(loopThreads());
                        } catch (Exception e) {
                          throw new AssertionError(e);
                        }
                        throw new Wired();
                      }));
    } finally {
      System.setOut(savedOut);
      System.setErr(savedErr);
    }
    assertTrue(
        thrown instanceof Wired, "boot did not reach the follow seam: " + thrown + "\n" + out);
    return atSeam.get(0);
  }

  // ----- fixtures (as B22Node1ShapeBootHarnessTest)

  private static Path previewGenesis(Path dir) throws Exception {
    try (InputStream in =
        BootUnwindStopsItsLoopsBootHarnessTest.class.getResourceAsStream(
            "/genesis/preview-shelley-genesis.json")) {
      Path file = dir.resolve("shelley-genesis.json");
      Files.write(file, in.readAllBytes());
      return file;
    }
  }

  /** A synthetic pool key directory (kes/vrf/opcert). */
  private static Path poolDir(Path root) throws Exception {
    Path dir = Files.createDirectories(root.resolve("pool-keys"));
    Sum6Kes.SignKey kes = Sum6Kes.genKey(seedBytes(11, Sum6Kes.SEED_SIZE));
    byte[] coldSecret = seedBytes(12, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(seedBytes(13, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, Sum6Kes.verificationKey(kes), 7, 3);
    writeEnvelope(dir.resolve("kes.skey"), Sum6Kes.serialize(kes));
    writeEnvelope(dir.resolve("vrf.skey"), vrf.secretKey());
    Files.writeString(
        dir.resolve("opcert.cert"),
        "{\"cborHex\":\""
            + HEX.formatHex(
                new CborWriter()
                    .writeArrayHeader(2)
                    .writeArrayHeader(4)
                    .writeBytes(opcert.hotKesVKey())
                    .writeUInt(opcert.counter())
                    .writeUInt(opcert.kesPeriod())
                    .writeBytes(opcert.coldSignature())
                    .writeBytes(coldVkey)
                    .toByteArray())
            + "\"}");
    return dir;
  }

  private static void writeEnvelope(Path file, byte[] raw) throws Exception {
    Files.writeString(
        file,
        "{\"cborHex\":\"" + HEX.formatHex(new CborWriter().writeBytes(raw).toByteArray()) + "\"}");
  }

  private static byte[] seedBytes(int base, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (base + i);
    }
    return a;
  }
}
