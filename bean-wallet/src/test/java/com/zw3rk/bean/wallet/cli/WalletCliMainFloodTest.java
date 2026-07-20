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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.wallet.core.AddressBuilder;
import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.ProtocolParams;
import com.zw3rk.bean.wallet.core.StakeInfo;
import com.zw3rk.bean.wallet.core.TransactionBuilder;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code flood} verb tests: a rate-paced self-payment generator for Leios load-testing (sustain a
 * target tx/s for a duration — unlike {@code braid}, which bursts a fixed count as fast as
 * possible). Split out of {@link WalletCliMainTest} to keep both files under the project's
 * ~1000-line guideline, following the same split {@link WalletCliMainRewardsTest} already
 * established; shares no fixtures with either — its own minimal {@link FloodFakeSession}.
 *
 * <p>Pacing is asserted through {@link WalletCliMain.Clock} — a virtual clock whose {@code sleep}
 * advances the reading instantly instead of blocking, so a "run for 1 simulated second at 10 tx/s"
 * test completes in milliseconds of real wall-clock test time (see {@link FakeClock}).
 */
class WalletCliMainFloodTest {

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

  /** A cardano-cli-shaped text-envelope signing-key file for the fixed test seed. */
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

  private static CoinSelector.Utxo selfUtxo(long lovelace) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(VKEY), 0, addr, 1, 28);
    return new CoinSelector.Utxo(filled(32, 0x11), 0, lovelace, addr);
  }

  /**
   * Virtual clock: {@link #sleep} advances the reading by exactly the requested amount instead of
   * blocking, so a paced multi-hop flood run finishes in real time without ever calling {@code
   * Thread.sleep}. {@code sleeps} records how many pacing sleeps happened, for tests that want to
   * confirm the loop actually paced (as opposed to running unthrottled).
   */
  private static final class FakeClock implements WalletCliMain.Clock {
    long now;
    int sleeps;

    @Override
    public long nowMillis() {
      return now;
    }

    @Override
    public void sleep(long millis) {
      sleeps++;
      if (millis > 0) {
        now += millis;
      }
    }
  }

  /**
   * Minimal fake node session for {@code flood}: canned UTxOs, records every submitted tx (and how
   * many times {@code utxosAt} was called — {@code flood} must query it exactly ONCE and
   * forward-chain every subsequent hop off the prior tx's own output, never re-querying), scripted
   * per-submit-number rejection. {@code stakeInfo} throws — {@code flood} never calls it.
   */
  private static final class FloodFakeSession implements NodeSession {
    final List<CoinSelector.Utxo> utxos;
    final List<byte[]> submitted = new ArrayList<>();
    int utxosAtCalls;
    boolean closed;

    /** 1-based submit number to reject; 0 (default) means never reject. */
    int rejectAtSubmitNumber;

    Optional<ProtocolParams> pparams =
        Optional.of(
            new ProtocolParams(
                TransactionBuilder.DEFAULT_MIN_FEE_A, TransactionBuilder.DEFAULT_MIN_FEE_B));

    FloodFakeSession(List<CoinSelector.Utxo> utxos) {
      this.utxos = utxos;
    }

    @Override
    public List<CoinSelector.Utxo> utxosAt(byte[] addressBytes) {
      utxosAtCalls++;
      return utxos;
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
      boolean accept = rejectAtSubmitNumber == 0 || submitted.size() != rejectAtSubmitNumber;
      return new SubmitResult(accept, accept ? new byte[0] : new byte[] {(byte) 0x82});
    }

    @Override
    public void close() {
      closed = true;
    }
  }

  private record RunResult(int exit, String out, String err) {}

  private static RunResult run(WalletCliMain.NodeSessionFactory factory, String... args) {
    return run(WalletCliMain.Clock.SYSTEM, factory, args);
  }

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

  private static WalletCliMain.NodeSessionFactory never() {
    return (socket, magic) -> {
      throw new AssertionError("must not connect to a node");
    };
  }

  // --- help ---

  @Test
  void flood_help_documents_flags() {
    RunResult r = run(never(), "flood", "--help");
    assertEquals(0, r.exit());
    for (String flag :
        List.of("--socket", "--magic", "--skey", "--addr", "--rate", "--duration", "--amount")) {
      assertTrue(r.out().contains(flag), "flood --help must document " + flag);
    }
    assertTrue(r.out().contains("WARNING"), "flood --help must warn about load-testing use");
    assertTrue(
        r.out().toLowerCase().contains("testnet"), "flood --help must call out testnet-only");
  }

  // --- pacing + forward-chaining ---

  @Test
  void flood_paces_to_the_target_rate_over_the_duration(@TempDir Path dir) throws Exception {
    FloodFakeSession session = new FloodFakeSession(List.of(selfUtxo(1_000_000_000)));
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
            "1");
    assertEquals(0, r.exit(), r.err());
    assertEquals(10, session.submitted.size(), "rate=10 for duration=1s -> ~10 submitted");
    assertEquals(
        1,
        session.utxosAtCalls,
        "the UTxO is queried ONCE at start; every hop forward-chains off the prior tx's own"
            + " remainder output");
    assertTrue(clock.sleeps > 0, "pacing must actually sleep");
    assertTrue(
        r.out().contains("flood done: 10 submitted (10 accepted, 0 rejected)"),
        "final summary: " + r.out());
    assertTrue(session.closed, "session is closed");
  }

  @Test
  void flood_manual_fee_works_even_when_pparams_unavailable(@TempDir Path dir) throws Exception {
    // A manual --fee must never need the node's protocol parameters — proven by making them
    // unavailable and still succeeding (mirrors braid_without_fee_fails_clearly_when_pparams_
    // unavailable's inverse: braid's AUTO path needs pparams, flood's MANUAL path must not).
    FloodFakeSession session = new FloodFakeSession(List.of(selfUtxo(1_000_000_000)));
    session.pparams = Optional.empty();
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
            "5",
            "--duration",
            "1",
            "--fee",
            "250000");
    assertEquals(0, r.exit(), r.err());
    assertEquals(5, session.submitted.size(), "rate=5 for duration=1s -> ~5 submitted");
  }

  // --- reject stops cleanly ---

  @Test
  void flood_stops_cleanly_on_reject(@TempDir Path dir) throws Exception {
    FloodFakeSession session = new FloodFakeSession(List.of(selfUtxo(1_000_000_000)));
    session.rejectAtSubmitNumber = 3;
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
            "1");
    assertEquals(2, r.exit(), "a node reject exits 2, like send/braid");
    assertEquals(3, session.submitted.size(), "stop at the rejection — never hammer past it");
    assertTrue(r.out().contains("REJECTED"), r.out());
    assertTrue(
        r.out().contains("flood done: 3 submitted (2 accepted, 1 rejected)"),
        "final summary still prints on a mid-run stop: " + r.out());
    assertTrue(session.closed, "session is closed even after a rejection stops the run");
  }

  // --- UTxO exhaustion guard ---

  @Test
  void flood_utxo_exhaustion_guard_stops_cleanly(@TempDir Path dir) throws Exception {
    // 5 ADA funds exactly one (amount 2 + fee 0.2) ADA hop with a 2.8-ADA remainder, which then
    // cannot fund a second hop's floor (2.8 - 2.2 = 0.6 ADA < the 1-ADA chain floor) — the guard
    // must stop cleanly after the one fundable hop, not throw.
    FloodFakeSession session = new FloodFakeSession(List.of(selfUtxo(5_000_000)));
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
            "10",
            "--fee",
            "200000");
    assertEquals(0, r.exit(), r.err());
    assertEquals(1, session.submitted.size(), "only the one fundable hop submits");
    assertTrue(r.out().contains("UTxO exhausted after 1 txs"), r.out());
    assertTrue(r.out().contains("flood done: 1 submitted (1 accepted, 0 rejected)"), r.out());
  }

  // --- usage errors ---

  @Test
  void flood_missing_rate_fails_with_usage(@TempDir Path dir) throws Exception {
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
            "--duration",
            "1");
    assertEquals(1, r.exit());
    assertTrue(r.err().contains("--rate"), "error must name the missing flag: " + r.err());
  }

  @Test
  void flood_missing_duration_fails_with_usage(@TempDir Path dir) throws Exception {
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
            "10");
    assertEquals(1, r.exit());
    assertTrue(r.err().contains("--duration"), "error must name the missing flag: " + r.err());
  }
}
