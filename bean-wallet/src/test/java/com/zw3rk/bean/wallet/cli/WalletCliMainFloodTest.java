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
 * possible). Also covers {@code flood}'s reject-resilience: a transient node reject (e.g. a
 * mempool/forge visibility race on the just-submitted output) no longer halts the run — it
 * re-anchors on a fresh on-ledger UTxO and keeps going, bounded so a persistently rejecting node
 * still gives up (see the "resilience" tests below). Split out of {@link WalletCliMainTest} to keep
 * both files under the project's ~1000-line guideline, following the same split {@link
 * WalletCliMainRewardsTest} already established; shares no fixtures with either — its own minimal
 * {@link FloodFakeSession}.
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
    return selfUtxo(lovelace, 0x11);
  }

  /**
   * Like {@link #selfUtxo(long)} but with a caller-chosen txid-fill byte, so a test can hand back a
   * UTxO on a recovery re-query that is distinguishable (by txid) from the one the run started with
   * — proving flood actually re-anchored rather than reusing stale state.
   */
  private static CoinSelector.Utxo selfUtxo(long lovelace, int txIdFillByte) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(VKEY), 0, addr, 1, 28);
    return new CoinSelector.Utxo(filled(32, txIdFillByte), 0, lovelace, addr);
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
   * many times {@code utxosAt} was called — {@code flood} queries it once at start, and again on
   * each reject-triggered recovery — see {@code reQueryUtxos}), scripted per-submit-number and
   * open-ended rejection. {@code stakeInfo} throws — {@code flood} never calls it.
   */
  private static final class FloodFakeSession implements NodeSession {
    final List<CoinSelector.Utxo> utxos;
    final List<byte[]> submitted = new ArrayList<>();
    int utxosAtCalls;
    boolean closed;

    /** 1-based submit number to reject exactly once; 0 (default) means never reject. */
    int rejectAtSubmitNumber;

    /**
     * When set (&gt; 0), every submit numbered at or past this one is rejected — unlike {@link
     * #rejectAtSubmitNumber}'s single one-off reject, this simulates a persistently rejecting node
     * (used to prove the give-up-after-N-recoveries bound). 0 (default) disables it.
     */
    int rejectFromSubmitNumber;

    /**
     * What {@code utxosAt} returns on the SECOND and later calls — i.e. every reject-triggered
     * recovery re-query. Defaults to the same UTxO(s) the constructor was given; tests that need to
     * observe a distinct re-anchor point (a fresh UTxO, or exhaustion via an empty list) overwrite
     * this field before running.
     */
    List<CoinSelector.Utxo> reQueryUtxos;

    Optional<ProtocolParams> pparams =
        Optional.of(
            new ProtocolParams(
                TransactionBuilder.DEFAULT_MIN_FEE_A, TransactionBuilder.DEFAULT_MIN_FEE_B));

    FloodFakeSession(List<CoinSelector.Utxo> utxos) {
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
      boolean reject =
          n == rejectAtSubmitNumber || (rejectFromSubmitNumber > 0 && n >= rejectFromSubmitNumber);
      boolean accept = !reject;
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
        List.of(
            "--socket",
            "--magic",
            "--skey",
            "--addr",
            "--rate",
            "--duration",
            "--amount",
            "--roll-forward")) {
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
        r.out().contains("flood done: 10 submitted (10 accepted, 0 rejected, 0 recoveries)"),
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

  // --- resilience: a transient reject recovers and the run continues ---

  @Test
  void flood_recovers_from_a_transient_reject_and_continues(@TempDir Path dir) throws Exception {
    // Submit #5 is rejected exactly once (a stand-in for the live-observed "input not found in
    // UTxO" mempool/forge visibility race) — everything before and after it is accepted. On the
    // reject, flood must re-query the address (utxosAtCalls: 1 -> 2), re-anchor on the fresh UTxO
    // the re-query returns, and keep running to the full --duration rather than stopping at #5.
    FloodFakeSession session = new FloodFakeSession(List.of(selfUtxo(1_000_000_000)));
    session.rejectAtSubmitNumber = 5;
    session.reQueryUtxos = List.of(selfUtxo(500_000_000, 0x22));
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
            "3",
            "--fee",
            "200000");
    assertEquals(0, r.exit(), "a recovered run reaching its duration exits 0: " + r.err());
    assertEquals(
        21, session.submitted.size(), "4 accepted + 1 rejected + 16 accepted after recovery");
    assertEquals(2, session.utxosAtCalls, "one query at start, one re-query on the reject");
    assertTrue(r.out().contains("RECOVER"), "must report the recovery: " + r.out());
    assertTrue(
        r.out().contains("flood done: 21 submitted (20 accepted, 1 rejected, 1 recoveries)"),
        "final summary counts the recovery and the continued run: " + r.out());
    assertTrue(session.closed, "session is closed");
  }

  @Test
  void flood_gives_up_after_max_consecutive_recoveries(@TempDir Path dir) throws Exception {
    // Every submit is rejected, and the re-query always returns a (differently-anchored, but still
    // rejecting) UTxO — i.e. no progress is ever made. flood must bound its patience: after 5
    // consecutive recoveries with no accepted submit in between, it gives up rather than spinning
    // for the rest of --duration.
    FloodFakeSession session = new FloodFakeSession(List.of(selfUtxo(1_000_000_000)));
    session.rejectFromSubmitNumber = 1;
    session.reQueryUtxos = List.of(selfUtxo(1_000_000_000, 0x33));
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
    assertEquals(2, r.exit(), "giving up on a persistently rejecting node still exits 2");
    assertEquals(6, session.submitted.size(), "5 recoveries attempted, the 6th reject gives up");
    assertTrue(r.out().contains("gave up after 5 recoveries"), r.out());
    assertTrue(
        r.out().contains("flood done: 6 submitted (0 accepted, 6 rejected, 5 recoveries)"),
        "final summary: " + r.out());
    assertTrue(session.closed, "session is closed even after giving up");
  }

  @Test
  void flood_recovery_requery_finds_no_utxo_stops_cleanly(@TempDir Path dir) throws Exception {
    // Submit #2 is rejected, and this time the recovery re-query comes back empty — the address's
    // on-ledger funds are genuinely gone, not just momentarily invisible. That's the same "expected
    // end state" as the up-front UTxO-exhaustion guard: a clean exit 0, not exit 2.
    FloodFakeSession session = new FloodFakeSession(List.of(selfUtxo(1_000_000_000)));
    session.rejectAtSubmitNumber = 2;
    session.reQueryUtxos = List.of();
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
            "200000");
    assertEquals(0, r.exit(), "exhaustion discovered via recovery is a clean stop, not exit 2");
    assertEquals(2, session.submitted.size(), "1 accepted + the 1 rejected hop that triggers it");
    assertTrue(r.out().contains("UTxO exhausted"), r.out());
    assertTrue(
        r.out().contains("flood done: 2 submitted (1 accepted, 1 rejected, 0 recoveries)"),
        "final summary: " + r.out());
    assertTrue(session.closed, "session is closed");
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
    assertTrue(
        r.out().contains("flood done: 1 submitted (1 accepted, 0 rejected, 0 recoveries)"),
        r.out());
  }

  // --- roll-forward (P1: non-siphoning fuel — fee-only cost per hop) ---

  @Test
  void flood_roll_forward_burns_only_the_fee_per_hop(@TempDir Path dir) throws Exception {
    // Without --roll-forward, 10 hops at rate=10/duration=1 burn amount+fee each (see the
    // regression-guard test below). With it, the SAME run must burn only the fee — proven by an
    // exact remaining-balance check via the final summary line.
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
            "1",
            "--roll-forward",
            "--fee",
            "200000");
    assertEquals(0, r.exit(), r.err());
    assertEquals(10, session.submitted.size(), "rate=10 for duration=1s -> ~10 submitted");
    long expectedRemaining = 1_000_000_000L - 10L * 200_000L;
    assertTrue(
        r.out().contains("remaining UTxO " + adaText(expectedRemaining)),
        "roll-forward must burn ONLY the fee per hop: " + r.out());
    assertTrue(
        r.out().contains("flood done: 10 submitted (10 accepted, 0 rejected, 0 recoveries)"),
        "roll-forward keeps the same summary shape: " + r.out());
  }

  @Test
  void flood_roll_forward_auto_fee_builds_and_paces(@TempDir Path dir) throws Exception {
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
            "5",
            "--duration",
            "1",
            "--roll-forward");
    assertEquals(0, r.exit(), r.err());
    assertEquals(5, session.submitted.size(), "rate=5 for duration=1s -> ~5 submitted (auto fee)");
  }

  @Test
  void flood_roll_forward_ignores_amount(@TempDir Path dir) throws Exception {
    // --amount is documented as a no-op in --roll-forward mode: a value that would blow the budget
    // under the old (siphoning) shape must have zero effect here.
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
            "1",
            "--roll-forward",
            "--amount",
            "999999999",
            "--fee",
            "200000");
    assertEquals(0, r.exit(), r.err());
    assertEquals(10, session.submitted.size(), "--amount must be ignored in roll-forward mode");
  }

  @Test
  void flood_default_still_siphons_amount_plus_fee_per_hop(@TempDir Path dir) throws Exception {
    // Negative/regression guard: WITHOUT --roll-forward, the pre-P1 siphoning behaviour must be
    // completely unchanged — each hop still burns amount+fee.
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
            "1",
            "--amount",
            "2000000",
            "--fee",
            "200000");
    assertEquals(0, r.exit(), r.err());
    assertEquals(10, session.submitted.size());
    long expectedRemaining = 1_000_000_000L - 10L * (2_000_000L + 200_000L);
    assertTrue(
        r.out().contains("remaining UTxO " + adaText(expectedRemaining)),
        "default mode must still siphon amount+fee per hop: " + r.out());
  }

  /**
   * Same formatting {@code WalletCliMain.ada} uses — duplicated here since that helper is private.
   */
  private static String adaText(long lovelace) {
    return String.format("%.6f ADA", lovelace / 1_000_000.0);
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
