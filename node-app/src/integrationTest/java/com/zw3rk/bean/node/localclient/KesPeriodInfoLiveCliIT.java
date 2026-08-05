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
package com.zw3rk.bean.node.localclient;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.junit.jupiter.api.Assertions.fail;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.network.protocols.ChainReader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.Tip;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The live-{@code cardano-cli} half of the {@code GetCBOR(DebugChainDepState)} exposure-gap fix:
 * a real, stock {@code cardano-cli} generates a throwaway pool identity and operational
 * certificate, then queries a <em>locally-run</em> bean instance — serving the exact production
 * {@link SnapshotNodeQueryState#bindOcertCounters} wiring {@code FullNodeMain#followMultiPeer}
 * uses — and must decode a real, non-empty {@code ocertCounters} entry for that pool out of our
 * reply. Mirrors the method the {@code fix/n2c-lsq-kes-period-info} branch used (a locally-run
 * bean instance driven by a real cardano-cli, never node-1 itself).
 *
 * <p>Exercises both {@code cardano-cli query protocol-state} and the full {@code query
 * kes-period-info} command. The latter additionally calls cardano-api's {@code getLocalChainTip},
 * which sends an immediate LocalChainSync {@code MsgRequestNext} without first finding an
 * intersection. The harness deliberately models production's non-archival, snapshot-bootstrapped
 * reader, so this also prevents the live regression where that tip probe parked forever at an
 * unservable origin. {@code --output-json} proves the protocol-state reply decodes into a
 * well-typed {@code PraosState}, then that the complete KES operator command terminates.
 *
 * <p>Skipped unless {@code -Dkes.crosscheck.cardanoCli=<path>} names an executable {@code
 * cardano-cli} (a real 10.15.1 binary was used to develop and verify this fix; any stock build
 * should do). Run: {@code nix develop -c gradle :node-app:integrationTest --tests
 * '*KesPeriodInfoLiveCliIT*' -Dkes.crosscheck.cardanoCli=<path>}.
 */
final class KesPeriodInfoLiveCliIT {

  private static final long MAGIC = 2; // Preview — fixes only the handshake/genesis constants
  private static final HexFormat HEX = HexFormat.of();

  private Path socket;

  @AfterEach
  void cleanup() throws IOException {
    if (socket != null) {
      Files.deleteIfExists(socket);
    }
  }

  @Test
  @Timeout(60)
  void queryProtocolStateDecodesTheRealOcertCounterOverARealSocket() throws Exception {
    String cli = System.getProperty("kes.crosscheck.cardanoCli");
    Assumptions.assumeTrue(
        cli != null && !cli.isBlank() && Files.isExecutable(Path.of(cli)),
        "live cardano-cli cross-check skipped: set -Dkes.crosscheck.cardanoCli=<path to a real"
            + " cardano-cli>");

    Path dir = Files.createTempDirectory("kes-live-it-");
    try {
      // A throwaway cold + KES key pair and a real, self-issued operational certificate — no
      // secrets from any live pool are used or needed. "opcert.cert" is the exact filename
      // PoolKeys.loadFrom expects (the same production parser FullNodeMain's forge path uses).
      Path coldVkey = dir.resolve("cold.vkey");
      Path coldSkey = dir.resolve("cold.skey");
      Path counter = dir.resolve("cold.counter");
      run(
          cli,
          "node",
          "key-gen",
          "--cold-verification-key-file",
          coldVkey.toString(),
          "--cold-signing-key-file",
          coldSkey.toString(),
          "--operational-certificate-issue-counter-file",
          counter.toString());
      Path kesVkey = dir.resolve("kes.vkey");
      Path kesSkey = dir.resolve("kes.skey");
      run(
          cli,
          "node",
          "key-gen-KES",
          "--verification-key-file",
          kesVkey.toString(),
          "--signing-key-file",
          kesSkey.toString());
      Path opcert = dir.resolve("opcert.cert");
      run(
          cli,
          "node",
          "issue-op-cert",
          "--kes-verification-key-file",
          kesVkey.toString(),
          "--cold-signing-key-file",
          coldSkey.toString(),
          "--operational-certificate-issue-counter-file",
          counter.toString(),
          "--kes-period",
          "10",
          "--out-file",
          opcert.toString());

      // The pool identity: KeyHash 'BlockIssuer = Blake2b-224(cold vkey) — bean's OWN hash
      // (BlockHeader#issuerVkeyHash — the same one PoolKeys applies in production forge code),
      // applied to the SAME cold verification key bytes the .opcert embeds and cardano-cli reads
      // (verificationKeyHash stakePoolVKey, EraBased/Query/Run.hs:opCertOnDiskAndStateCounters).
      byte[] coldVerificationKey = readTextEnvelopeByteString(coldVkey);
      String issuerHex = HEX.formatHex(Blake2b.hash224(coldVerificationKey));
      long counterValue = 0L; // the on-disk opcert's own counter (fresh key-gen starts at 0)

      // Serve the production query surface with that counter bound exactly as
      // FullNodeMain#followMultiPeer binds SettledNonceCheckpointer::opcertCountersSnapshot.
      // Regression control: cross the 23-entry CBOR map boundary that the production mainnet map
      // crosses. PraosState's serialisation version 0 requires an exact-length map here; the old
      // generic variable-map encoding emitted 0xbf at 24 entries and a real cardano-cli rejected
      // it with `DeserialiseFailure ... "expected map len"` before it could read this issuer.
      Map<String, Long> counters = new LinkedHashMap<>();
      counters.put(issuerHex, counterValue);
      for (int i = 0; counters.size() < 24; i++) {
        counters.put("00".repeat(27) + "%02x".formatted(i), (long) i);
      }
      ChainReader reader = nonArchivalTipReader();
      SnapshotNodeQueryState state = new SnapshotNodeQueryState(null, reader);
      state.bindOcertCounters(() -> counters);
      LocalStateQueryDispatcher dispatcher = new LocalStateQueryDispatcher(MAGIC, state);

      // A short path: Unix socket paths are length-limited (~104 bytes) — avoid a deep temp dir.
      socket = Path.of("/tmp", "kes-live-it-" + System.nanoTime() + ".sock");
      Mempool mempool = Mempool.witnessesValid(1 << 20);
      try (NodeToClientServer server =
          new NodeToClientServer(socket, MAGIC, mempool, dispatcher, reader)) {
        server.start();

        Path out = dir.resolve("protocol-state.json");
        run(
            Map.of("CARDANO_NODE_SOCKET_PATH", socket.toString()),
            cli,
            "query",
            "protocol-state",
            "--testnet-magic",
            String.valueOf(MAGIC),
            "--output-json",
            "--out-file",
            out.toString());
        String json = Files.readString(out);
        System.out.println("[KesPeriodInfoLiveCliIT] real cardano-cli decoded: " + json);
        assertTrue(
            json.contains(issuerHex),
            "a real cardano-cli should decode our issuer's KeyHash out of"
                + " GetCBOR(DebugChainDepState)'s ocertCounters — got:\n"
                + json);
        assertTrue(
            json.contains(String.valueOf(counterValue)),
            "…paired with the real counter we bound, not a placeholder — got:\n" + json);

        Path kesOut = dir.resolve("kes-period-info.json");
        run(
            Map.of("CARDANO_NODE_SOCKET_PATH", socket.toString()),
            cli,
            "query",
            "kes-period-info",
            "--testnet-magic",
            String.valueOf(MAGIC),
            "--op-cert-file",
            opcert.toString(),
            "--output-json",
            "--out-file",
            kesOut.toString());
        String kesJson = Files.readString(kesOut);
        assertTrue(
            kesJson.contains("\"qKesOnDiskOperationalCertificateNumber\": 0"),
            "the complete KES command should return the throwaway certificate counter — got:\n"
                + kesJson);
        assertTrue(
            kesJson.contains("\"qKesNodeStateOperationalCertificateNumber\": 0"),
            "the node-state counter should match the on-disk certificate — got:\n" + kesJson);
      }
    } finally {
      deleteRecursively(dir);
    }
  }

  private static final Pattern CBOR_HEX = Pattern.compile("\"cborHex\"\\s*:\\s*\"([0-9a-fA-F]+)\"");

  /**
   * The contents of a cardano-cli TextEnvelope file whose {@code cborHex} is a single CBOR byte
   * string (mirrors {@code PoolKeys}'s private helper of the same shape — not reused directly
   * since that record additionally requires a VRF key pair this test has no use for).
   */
  private static byte[] readTextEnvelopeByteString(Path file) throws IOException {
    Matcher m = CBOR_HEX.matcher(Files.readString(file));
    if (!m.find()) {
      throw new IOException("no cborHex in TextEnvelope " + file);
    }
    byte[] cbor = HEX.parseHex(m.group(1));
    return new CborReader(MemorySegment.ofArray(cbor))
        .readByteString()
        .toArray(ValueLayout.JAVA_BYTE);
  }

  /** Run {@code argv}, failing the test with its captured output on a non-zero exit. */
  private static void run(String... argv) throws IOException, InterruptedException {
    run(Map.of(), argv);
  }

  private static void run(Map<String, String> env, String... argv)
      throws IOException, InterruptedException {
    ProcessBuilder pb = new ProcessBuilder(argv).redirectErrorStream(true);
    pb.environment().putAll(env);
    Process p = pb.start();
    String output = new String(p.getInputStream().readAllBytes());
    if (!p.waitFor(30, java.util.concurrent.TimeUnit.SECONDS) || p.exitValue() != 0) {
      fail("command failed: " + String.join(" ", argv) + "\n" + output);
    }
  }

  private static void deleteRecursively(Path dir) throws IOException {
    if (!Files.exists(dir)) {
      return;
    }
    try (var walk = Files.walk(dir)) {
      List<Path> paths = new ArrayList<>(walk.toList());
      paths.sort((a, b) -> b.getNameCount() - a.getNameCount()); // children before parents
      for (Path p : paths) {
        Files.deleteIfExists(p);
      }
    }
  }

  /** Snapshot-style retained tip: current and queryable, but unable to stream from genesis. */
  private static ChainReader nonArchivalTipReader() {
    Point current = Point.at(1_000, new byte[] {1});
    return new ChainReader() {
      @Override
      public Tip tip() {
        return new Tip(current, 10);
      }

      @Override
      public Optional<Point> findIntersect(List<Point> points) {
        return Optional.empty();
      }

      @Override
      public Optional<ServedHeader> nextHeader(Point cursor) {
        return Optional.empty();
      }

      @Override
      public Optional<byte[]> block(Point point) {
        return Optional.empty();
      }

      @Override
      public boolean servesCursor(Point cursor) {
        return cursor.equals(current);
      }
    };
  }
}
