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
import java.util.ArrayList;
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
 * {@code flood --independent} tests (P3 — see
 * lode/research/consensus/2026-07-22-leios-sustained-load-tip-wedge.md §5, hypothesis H4): every
 * hop spends a DISTINCT, pre-existing UTxO at {@code --addr} instead of the previous hop's own
 * output, so submitted txs have no producer-order dependency on each other. Split out (following
 * {@link WalletCliMainFloodChainsTest}'s precedent) rather than folded into {@link
 * WalletCliMainFloodTest}/{@code WalletCliMainFloodChainsTest}, and — per that same precedent —
 * deliberately self-contained (its own minimal fakes, no shared fixtures).
 *
 * <p>Single-worker tests use a virtual {@link FakeClock} (byte-identical technique to {@link
 * WalletCliMainFloodTest}); {@code --chains}-partitioned tests use the REAL {@link
 * WalletCliMain.Clock#SYSTEM} at a very high rate + zero-length pacing sleeps (byte-identical
 * technique to {@link WalletCliMainFloodChainsTest}) since a single mutable {@code FakeClock} is
 * not safe to share across concurrent virtual threads.
 */
class WalletCliMainFloodIndependentTest {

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
   * Decode the txid of a signed tx's SOLE input. Every independent-mode hop (like roll-forward) is
   * a single-input, single-output self-send, and the body map's key 0 is always the inputs array
   * (see {@code TxCborEncoder.encodeTxBody}) — used to prove exactly which pre-existing UTxO a
   * given submit spent.
   */
  private static byte[] soleInputTxId(byte[] fullTx) {
    CborReader r = new CborReader(MemorySegment.ofArray(fullTx));
    r.readArrayHeader(); // [body, wits, isValid, aux]
    r.readMapHeader(); // body map
    long key0 = r.readUInt();
    assertEquals(0, key0, "body map's first key must be 0 (inputs)");
    r.readArrayHeader(); // inputs array
    r.readArrayHeader(); // [txid, index] for the sole input
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  private record RunResult(int exit, String out, String err) {}

  private static RunResult run(
      WalletCliMain.Clock clock, WalletCliMain.NodeSessionFactory factory, String... args) {
    ByteArrayOutputStream outBuf = new ByteArrayOutputStream();
    ByteArrayOutputStream errBuf = new ByteArrayOutputStream();
    int exit =
        WalletCliMain.run(
            args,
            factory,
            new PrintStream(outBuf, true, StandardCharsets.UTF_8),
            new PrintStream(errBuf, true, StandardCharsets.UTF_8),
            clock);
    return new RunResult(
        exit, outBuf.toString(StandardCharsets.UTF_8), errBuf.toString(StandardCharsets.UTF_8));
  }

  private static RunResult run(WalletCliMain.NodeSessionFactory factory, String... args) {
    return run(WalletCliMain.Clock.SYSTEM, factory, args);
  }

  private static WalletCliMain.NodeSessionFactory never() {
    return (socket, magic) -> {
      throw new AssertionError("must not connect to a node");
    };
  }

  // --- single-worker fake session + virtual clock (mirrors WalletCliMainFloodTest) ---

  /** Virtual clock: {@link #sleep} advances the reading instantly instead of blocking. */
  private static final class FakeClock implements WalletCliMain.Clock {
    long now;

    @Override
    public long nowMillis() {
      return now;
    }

    @Override
    public void sleep(long millis) {
      if (millis > 0) {
        now += millis;
      }
    }
  }

  /**
   * Minimal fake session for single-worker {@code --independent} tests: canned UTxOs, records every
   * submit, scripted one-off rejection + a re-query result for the recovery path.
   */
  private static final class IndependentFakeSession implements NodeSession {
    final List<CoinSelector.Utxo> utxos;
    final List<byte[]> submitted = new ArrayList<>();
    int utxosAtCalls;
    boolean closed;

    /** 1-based submit number to reject exactly once; 0 (default) means never reject. */
    int rejectAtSubmitNumber;

    /** What {@code utxosAt} returns on the SECOND and later calls (recovery re-queries). */
    List<CoinSelector.Utxo> reQueryUtxos;

    Optional<ProtocolParams> pparams =
        Optional.of(
            new ProtocolParams(
                TransactionBuilder.DEFAULT_MIN_FEE_A, TransactionBuilder.DEFAULT_MIN_FEE_B));

    IndependentFakeSession(List<CoinSelector.Utxo> utxos) {
      this.utxos = utxos;
      this.reQueryUtxos = utxos;
    }

    @Override
    public List<CoinSelector.Utxo> utxosAt(byte[] addressBytes) {
      utxosAtCalls++;
      return utxosAtCalls == 1 ? utxos : reQueryUtxos;
    }

    @Override
    public Optional<ProtocolParams> protocolParams() {
      return pparams;
    }

    @Override
    public List<StakeInfo> stakeInfo(List<byte[]> stakeKeyHashes) {
      throw new AssertionError("flood must never query stake info");
    }

    @Override
    public SubmitResult submit(byte[] fullTx) {
      submitted.add(fullTx.clone());
      int n = submitted.size();
      boolean reject = n == rejectAtSubmitNumber;
      boolean accept = !reject;
      return new SubmitResult(accept, accept ? new byte[0] : new byte[] {(byte) 0x82});
    }

    @Override
    public void close() {
      closed = true;
    }
  }

  // --- multi-worker (--chains) fake session + factory (mirrors WalletCliMainFloodChainsTest) ---

  /**
   * A minimal per-connection fake session for {@code --independent --chains K}: every worker opens
   * its OWN connection (never a shared session), so each dedicated instance is used by exactly ONE
   * worker's thread for its whole run. {@code submit} never rejects here.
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
   * discovery query) gets the full UTxO set; every later call (one per {@code --chains} worker)
   * gets an independent, empty-on-requery session.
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

    List<ChainSession> chainSessions() {
      return allSessions.subList(1, allSessions.size());
    }
  }

  // --- help ---

  @Test
  void flood_help_documents_independent_flag() {
    RunResult r = run(never(), "flood", "--help");
    assertEquals(0, r.exit());
    assertTrue(r.out().contains("--independent"), "flood --help must document --independent");
  }

  // --- positive: single worker spends every UTxO exactly once, never chains ---

  @Test
  void flood_independent_spends_each_utxo_exactly_once_no_chaining(@TempDir Path dir)
      throws Exception {
    List<CoinSelector.Utxo> seeds =
        List.of(
            selfUtxo(5_000_000, 0x51),
            selfUtxo(5_000_000, 0x52),
            selfUtxo(5_000_000, 0x53),
            selfUtxo(5_000_000, 0x54),
            selfUtxo(5_000_000, 0x55));
    IndependentFakeSession session = new IndependentFakeSession(seeds);
    FakeClock clock = new FakeClock();
    RunResult r =
        run(
            clock,
            (socket, magic) -> session,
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
            "3600", // generously long — the pool (5 UTxOs), not the duration, must be the stop
            "--fee",
            "200000",
            "--independent");

    assertEquals(0, r.exit(), r.err());
    assertEquals(5, session.submitted.size(), "one tx per seed UTxO, no more");
    assertTrue(
        r.out().contains("independent: 5 spendable UTxO(s)"),
        "must log the spendable-UTxO count up front: " + r.out());
    assertTrue(r.out().contains("UTxO exhausted after 5 txs"), r.out());
    assertTrue(
        r.out().contains("flood done: 5 submitted (5 accepted, 0 rejected, 0 recoveries)"),
        "final summary: " + r.out());

    // The defining property: every submitted tx's SOLE input is one of the 5 known seed UTxOs
    // (never a prior submit's own output — that would prove chaining slipped back in), and all 5
    // are pairwise distinct.
    Set<String> seedIds =
        seeds.stream()
            .map(u -> HEX.formatHex(u.txId()))
            .collect(java.util.stream.Collectors.toSet());
    Set<String> spentIds = new HashSet<>();
    for (byte[] tx : session.submitted) {
      String inputId = HEX.formatHex(soleInputTxId(tx));
      assertTrue(seedIds.contains(inputId), "input must be a known seed UTxO: " + inputId);
      assertTrue(spentIds.add(inputId), "no UTxO may be spent twice: " + inputId);
    }
    assertEquals(5, spentIds.size(), "all 5 seeds must have been spent, none chained onto");
  }

  // --- negative: empty / too-small UTxO set stops cleanly, never falls back to chaining ---

  @Test
  void flood_independent_empty_utxo_set_stops_cleanly(@TempDir Path dir) throws Exception {
    IndependentFakeSession session = new IndependentFakeSession(List.of());
    FakeClock clock = new FakeClock();
    RunResult r =
        run(
            clock,
            (socket, magic) -> session,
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
            "5",
            "--fee",
            "200000",
            "--independent");
    assertEquals(0, r.exit(), "an empty UTxO set is a clean stop, not an error: " + r.err());
    assertEquals(0, session.submitted.size(), "nothing to spend, nothing submitted");
    assertTrue(
        r.out().contains("no UTxO at the flood address") || r.out().contains("UTxO exhausted"),
        "must report a clear exhaustion/nothing-to-do reason: " + r.out());
  }

  @Test
  void flood_independent_too_small_utxo_set_stops_cleanly_with_exhaustion_reason(@TempDir Path dir)
      throws Exception {
    // 1 ADA - 0.2 ADA fee = 0.8 ADA remainder, below the 1 ADA chain floor: this UTxO can never
    // fund a hop, so the pool is (deterministically) unspendable from the very first attempt.
    IndependentFakeSession session = new IndependentFakeSession(List.of(selfUtxo(1_000_000, 0x61)));
    FakeClock clock = new FakeClock();
    RunResult r =
        run(
            clock,
            (socket, magic) -> session,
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
            "5",
            "--fee",
            "200000",
            "--independent");
    assertEquals(0, r.exit(), "a too-small UTxO set is a clean stop, not an error: " + r.err());
    assertEquals(0, session.submitted.size(), "the sole UTxO is unspendable — nothing submits");
    assertTrue(r.out().contains("UTxO exhausted after 0 txs"), r.out());
    // NOT just "coincidentally the same message the old chained/siphoning path would also print
    // for this fixture" — pin down that this genuinely went through the independent-mode pool
    // path (which is the only path that ever prints this line), proving --independent did not
    // silently fall back to chaining.
    assertTrue(
        r.out().contains("independent: 1 spendable UTxO(s)"),
        "must have gone through the independent-mode pool path, not a chained fallback: "
            + r.out());
  }

  // --- negative: --independent never silently falls back to --roll-forward's chaining ---

  @Test
  void flood_independent_and_roll_forward_are_mutually_exclusive(@TempDir Path dir)
      throws Exception {
    RunResult r =
        run(
            never(),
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
            "--independent",
            "--roll-forward");
    assertEquals(1, r.exit());
    assertTrue(r.err().contains("--independent"), "error must name --independent: " + r.err());
    assertTrue(r.err().contains("--roll-forward"), "error must name --roll-forward: " + r.err());
  }

  // --- resilience: a transient reject refreshes the pool and keeps going ---

  @Test
  void flood_independent_recovers_from_a_transient_reject_and_continues(@TempDir Path dir)
      throws Exception {
    List<CoinSelector.Utxo> seeds =
        List.of(selfUtxo(5_000_000, 0x71), selfUtxo(5_000_000, 0x72), selfUtxo(5_000_000, 0x73));
    IndependentFakeSession session = new IndependentFakeSession(seeds);
    session.rejectAtSubmitNumber = 2; // the 2nd hop (spending seed 0x72) is rejected exactly once
    session.reQueryUtxos = seeds; // the on-ledger view is unchanged — a transient race, not a spend
    FakeClock clock = new FakeClock();
    RunResult r =
        run(
            clock,
            (socket, magic) -> session,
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
            "3600",
            "--fee",
            "200000",
            "--independent");
    assertEquals(0, r.exit(), "a recovered run reaching pool exhaustion exits 0: " + r.err());
    assertEquals(
        4,
        session.submitted.size(),
        "seed 1 accepted, seed 2 rejected once then retried+accepted, seed 3 accepted");
    assertEquals(2, session.utxosAtCalls, "one query at start, one re-query on the reject");
    assertTrue(r.out().contains("RECOVER"), "must report the recovery: " + r.out());
    assertTrue(
        r.out().contains("flood done: 4 submitted (3 accepted, 1 rejected, 1 recoveries)"),
        "final summary counts the recovery and the continued run: " + r.out());
  }

  // --- positive: --chains partitions the UTxO set round-robin, no cross-worker double-spend ---

  @Test
  void flood_independent_chains_partitions_utxos_with_no_double_spend(@TempDir Path dir)
      throws Exception {
    List<CoinSelector.Utxo> seeds =
        List.of(
            selfUtxo(5_000_000, 0x81),
            selfUtxo(5_000_000, 0x82),
            selfUtxo(5_000_000, 0x83),
            selfUtxo(5_000_000, 0x84),
            selfUtxo(5_000_000, 0x85),
            selfUtxo(5_000_000, 0x86));
    MultiConnectFactory factory = new MultiConnectFactory(seeds);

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
            "--fee",
            "200000",
            "--independent",
            "--chains",
            "3");

    assertEquals(0, r.exit(), r.err());
    assertEquals(
        4, factory.allSessions.size(), "1 discovery connection + 3 independent worker connections");
    assertEquals(3, factory.chainSessions().size());

    long totalSubmitted = factory.chainSessions().stream().mapToLong(s -> s.submitted.size()).sum();
    assertEquals(6, totalSubmitted, "all 6 UTxOs get spent, round-robin across 3 workers");
    for (ChainSession s : factory.chainSessions()) {
      assertEquals(2, s.submitted.size(), "6 UTxOs / 3 workers round-robin -> 2 each");
    }

    // No two workers may ever spend the same UTxO: the union of every worker's spent input ids
    // must be exactly the 6 known seeds, each appearing exactly once.
    Set<String> seedIds =
        seeds.stream()
            .map(u -> HEX.formatHex(u.txId()))
            .collect(java.util.stream.Collectors.toSet());
    Set<String> spentIds = new HashSet<>();
    for (ChainSession s : factory.chainSessions()) {
      for (byte[] tx : s.submitted) {
        String inputId = HEX.formatHex(soleInputTxId(tx));
        assertTrue(seedIds.contains(inputId), "input must be a known seed UTxO: " + inputId);
        assertTrue(spentIds.add(inputId), "no UTxO may be spent by two workers: " + inputId);
      }
    }
    assertEquals(6, spentIds.size());

    assertTrue(
        r.out().contains("independent: 6 spendable UTxO(s)")
            && r.out().contains("partitioned across 3 chain(s)"),
        "must log the partition up front: " + r.out());
    assertFalse(
        r.out().contains("requested --chains"), "6 UTxOs / 3 chains needs no shortfall warning");
    assertTrue(
        r.out().contains("flood done: 6 submitted (6 accepted, 0 rejected, 0 recoveries)"),
        "combined aggregate summary: " + r.out());
  }
}
