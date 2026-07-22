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
package com.zw3rk.bean.wallet.cli;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.wallet.core.AddressBuilder;
import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.ProtocolParams;
import com.zw3rk.bean.wallet.core.StakeInfo;
import com.zw3rk.bean.wallet.core.TransactionBuilder;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code flood --chains N} tests (P2): N concurrent {@code --roll-forward} chains, seeded from the
 * N largest UTxOs at the flood address, each on its own N2C connection + virtual thread, with a
 * thread-safe aggregate (submitted/accepted/rejected/fee) summary. Split out of {@link
 * WalletCliMainFloodTest} (single-chain flood, unchanged by P2) to keep both files under the
 * project's ~1000-line guideline.
 *
 * <p>Deliberately avoids the reject/recovery path (already covered for the single-chain case in
 * {@link WalletCliMainFloodTest}) and uses the REAL {@link WalletCliMain.Clock#SYSTEM} at a very
 * high rate + zero-length pacing sleeps, so every test finishes in milliseconds of real wall-clock
 * time with UTxO EXHAUSTION (not the duration) as the deterministic stop condition — a single
 * mutable {@code FakeClock} (as {@link WalletCliMainFloodTest} uses) is not safe to share across
 * concurrent virtual threads, and per-chain hop counts here don't need millisecond pacing
 * assertions, only exact totals.
 */
class WalletCliMainFloodChainsTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] SKEY = filled(32, 0x2a);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SKEY);
  private static final String SELF_ADDR =
      AddressBuilder.buildEnterpriseAddress(Blake2b.hash224(VKEY), AddressBuilder.NETWORK_TESTNET);

  private static byte[] filled(int len, int b) {
    byte[] out = new byte[len];
    Arrays.fill(out, (byte) b);
    return out;
  }

  private static Path skeyFile(Path dir) throws Exception {
    Path f = dir.resolve("payment.skey");
    Files.writeString(
        f,
        "{ \"type\": \"PaymentSigningKeyShelley_ed25519\", \"description\": \"\","
            + " \"cborHex\": \"5820"
            + HEX.formatHex(SKEY)
            + "\" }");
    return f;
  }

  private static CoinSelector.Utxo selfUtxo(long lovelace, int txIdFillByte) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(VKEY), 0, addr, 1, 28);
    return new CoinSelector.Utxo(filled(32, txIdFillByte), 0, lovelace, addr);
  }

  /**
   * A minimal per-connection fake session. Every {@code flood --chains > 1} chain opens its OWN
   * connection (never a shared session — see {@code FloodRunner}'s class javadoc), so each
   * dedicated instance here is used by exactly ONE chain's thread for its whole run: this is part
   * of the correctness proof itself, since {@link MultiConnectFactory#allSessions} lets a test
   * assert exactly how many independent connections were opened. {@code submit} never rejects — the
   * reject/recovery path is out of scope here (covered in {@link WalletCliMainFloodTest}).
   */
  private static final class ChainSession implements NodeSession {
    final List<byte[]> submitted = new CopyOnWriteArrayList<>();
    final List<CoinSelector.Utxo> utxosAtResult;
    volatile boolean closed;

    ChainSession(List<CoinSelector.Utxo> utxosAtResult) {
      this.utxosAtResult = utxosAtResult;
    }

    @Override
    public List<CoinSelector.Utxo> utxosAt(byte[] addressBytes) {
      return utxosAtResult;
    }

    @Override
    public Optional<ProtocolParams> protocolParams() {
      return Optional.of(
          new ProtocolParams(
              TransactionBuilder.DEFAULT_MIN_FEE_A, TransactionBuilder.DEFAULT_MIN_FEE_B));
    }

    @Override
    public List<StakeInfo> stakeInfo(List<byte[]> stakeKeyHashes) {
      throw new AssertionError("flood must never query stake info");
    }

    @Override
    public SubmitResult submit(byte[] fullTx) {
      submitted.add(fullTx.clone());
      return new SubmitResult(true, new byte[0]);
    }

    @Override
    public void close() {
      closed = true;
    }
  }

  /**
   * Hands out a fresh {@link ChainSession} on every {@code connect()}: the FIRST call (flood's
   * discovery query, made by the caller thread BEFORE any chain is spawned) gets the full candidate
   * seed list; every later call (one per concurrent chain worker) gets an independent,
   * empty-on-requery session. Thread-safe via {@link CopyOnWriteArrayList}.
   */
  private static final class MultiConnectFactory implements WalletCliMain.NodeSessionFactory {
    final List<CoinSelector.Utxo> discoveryUtxos;
    final List<ChainSession> allSessions = new CopyOnWriteArrayList<>();

    MultiConnectFactory(List<CoinSelector.Utxo> discoveryUtxos) {
      this.discoveryUtxos = discoveryUtxos;
    }

    @Override
    public NodeSession connect(Path socket, long magic) {
      ChainSession s =
          allSessions.isEmpty() ? new ChainSession(discoveryUtxos) : new ChainSession(List.of());
      allSessions.add(s);
      return s;
    }

    /** Sessions opened for actual chain work — everything AFTER the discovery connection. */
    List<ChainSession> chainSessions() {
      return allSessions.subList(1, allSessions.size());
    }
  }

  /**
   * Decode the txid of a signed tx's FIRST input. A roll-forward hop always has exactly one input,
   * and the body map's key 0 is always the inputs array (see {@code TxCborEncoder.encodeTxBody}) —
   * used to prove distinct chains started from distinct seed UTxOs.
   */
  private static byte[] firstInputTxId(byte[] fullTx) {
    CborReader r = new CborReader(MemorySegment.ofArray(fullTx));
    r.readArrayHeader(); // [body, wits, isValid, aux]
    r.readMapHeader(); // body map
    long key0 = r.readUInt();
    assertEquals(0, key0, "body map's first key must be 0 (inputs)");
    r.readArrayHeader(); // inputs array
    r.readArrayHeader(); // [txid, index] for the first input
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  private record RunResult(int exit, String out, String err) {}

  private static RunResult run(WalletCliMain.NodeSessionFactory factory, String... args) {
    ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    int exit =
        WalletCliMain.run(
            args,
            factory,
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8),
            WalletCliMain.Clock.SYSTEM);
    return new RunResult(
        exit, outBuf.toString(StandardCharsets.UTF_8), errBuf.toString(StandardCharsets.UTF_8));
  }

  // --- help ---

  @Test
  void flood_help_documents_chains_flag() {
    RunResult r =
        run(
            (socket, magic) -> {
              throw new AssertionError("must not connect");
            },
            "flood",
            "--help");
    assertEquals(0, r.exit());
    assertTrue(r.out().contains("--chains"), "flood --help must document --chains");
  }

  // --- usage errors ---

  @Test
  void flood_chains_zero_rejected_with_usage(@TempDir Path dir) throws Exception {
    RunResult r =
        run(
            (socket, magic) -> {
              throw new AssertionError("must not connect");
            },
            "flood",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--skey",
            skeyFile(dir).toString(),
            "--addr",
            SELF_ADDR,
            "--rate",
            "10",
            "--duration",
            "1",
            "--chains",
            "0");
    assertEquals(1, r.exit());
    assertTrue(r.err().contains("--chains"), "error must name the invalid flag: " + r.err());
  }

  // --- concurrency correctness ---

  @Test
  void flood_chains_runs_N_independent_chains_and_aggregates(@TempDir Path dir) throws Exception {
    // Manual --fee (200_000) makes each chain's roll-forward hop count exactly predictable:
    // hopCount = floor((balance - MIN_CHAIN_LOVELACE) / fee) — see PaymentTxBuilder.
    // 5_000_000 -> 20 hops, 3_000_000 -> 10 hops, 2_200_000 -> 6 hops.
    CoinSelector.Utxo seedA = selfUtxo(5_000_000, 0xA1);
    CoinSelector.Utxo seedB = selfUtxo(3_000_000, 0xB2);
    CoinSelector.Utxo seedC = selfUtxo(2_200_000, 0xC3);
    MultiConnectFactory factory = new MultiConnectFactory(List.of(seedA, seedB, seedC));

    RunResult r =
        run(
            factory,
            "flood",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--skey",
            skeyFile(dir).toString(),
            "--addr",
            SELF_ADDR,
            "--rate",
            "100000", // pacing sleeps round to 0ms -> the test runs essentially instantly
            "--duration",
            "5",
            "--roll-forward",
            "--fee",
            "200000",
            "--chains",
            "3");

    assertEquals(0, r.exit(), r.err());
    assertEquals(
        4, factory.allSessions.size(), "1 discovery connection + 3 independent chain connections");
    assertEquals(3, factory.chainSessions().size());

    long totalSubmitted = factory.chainSessions().stream().mapToLong(s -> s.submitted.size()).sum();
    assertEquals(20 + 10 + 6, totalSubmitted, "sum of the 3 independently-computed hop counts");

    // Each chain's session only ever received submits from the ONE worker that owns it (by test
    // harness construction — see ChainSession's javadoc); its first submitted tx's input must be
    // exactly one of the 3 known seeds, and no two chains may share a seed.
    Set<String> seedTxIds =
        Set.of(
            HEX.formatHex(seedA.txId()), HEX.formatHex(seedB.txId()), HEX.formatHex(seedC.txId()));
    Set<String> firstInputTxIds = new HashSet<>();
    for (ChainSession s : factory.chainSessions()) {
      assertFalse(s.submitted.isEmpty(), "every chain must have submitted at least one hop");
      String firstInput = HEX.formatHex(firstInputTxId(s.submitted.get(0)));
      assertTrue(
          seedTxIds.contains(firstInput), "first hop must spend a known seed: " + firstInput);
      assertTrue(firstInputTxIds.add(firstInput), "no two chains may start from the same seed");
    }
    assertEquals(3, firstInputTxIds.size());

    assertTrue(
        r.out().contains("flood done: 36 submitted (36 accepted, 0 rejected, 0 recoveries)"),
        "combined aggregate summary: " + r.out());
  }

  @Test
  void flood_chains_uses_fewer_when_not_enough_utxos_and_logs_it(@TempDir Path dir)
      throws Exception {
    CoinSelector.Utxo seedA = selfUtxo(5_000_000, 0xD4); // 20 hops
    CoinSelector.Utxo seedB = selfUtxo(3_000_000, 0xE5); // 10 hops
    MultiConnectFactory factory = new MultiConnectFactory(List.of(seedA, seedB));

    RunResult r =
        run(
            factory,
            "flood",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--skey",
            skeyFile(dir).toString(),
            "--addr",
            SELF_ADDR,
            "--rate",
            "100000",
            "--duration",
            "5",
            "--roll-forward",
            "--fee",
            "200000",
            "--chains",
            "5");

    assertEquals(0, r.exit(), r.err());
    assertEquals(3, factory.allSessions.size(), "1 discovery + only 2 chains could be seeded");
    assertEquals(2, factory.chainSessions().size());
    assertTrue(
        r.out().contains("requested --chains 5 but only 2 UTxO(s) available — using 2"),
        "must log the shortfall: " + r.out());

    long totalSubmitted = factory.chainSessions().stream().mapToLong(s -> s.submitted.size()).sum();
    assertEquals(20 + 10, totalSubmitted);
    assertTrue(
        r.out().contains("flood done: 30 submitted (30 accepted, 0 rejected, 0 recoveries)"),
        "combined aggregate summary: " + r.out());
  }
}
