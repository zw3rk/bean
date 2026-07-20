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
import static org.junit.jupiter.api.Assertions.assertNotEquals;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * CLI dispatch tests: help output per subcommand, missing/invalid arguments exit non-zero with
 * usage, {@code --dry-run} builds but never submits, a live run submits in order, and a node
 * rejection surfaces as exit code 2. All through a fake {@link NodeSession} — no network.
 */
class WalletCliMainTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] SKEY = filled(32, 0x2a);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SKEY);
  private static final String SELF_ADDR =
      AddressBuilder.buildEnterpriseAddress(Blake2b.hash224(VKEY), AddressBuilder.NETWORK_TESTNET);
  private static final String OTHER_ADDR =
      AddressBuilder.buildEnterpriseAddress(filled(28, 0x99), AddressBuilder.NETWORK_TESTNET);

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

  /** Fake node session: canned UTxOs, records every submitted tx, scripted accept/reject. */
  private static final class FakeSession implements NodeSession {
    final List<CoinSelector.Utxo> utxos;
    final List<byte[]> submitted = new ArrayList<>();
    boolean accept = true;
    boolean closed;

    /**
     * Mocked {@code minFeeA}/{@code minFeeB} — present by default (deployed-Conway-ish values), so
     * every existing test that never passes {@code --fee} still auto-fees successfully. Tests of
     * the "pparams unavailable" negative path overwrite this to {@link Optional#empty()}.
     */
    Optional<ProtocolParams> pparams =
        Optional.of(
            new ProtocolParams(
                TransactionBuilder.DEFAULT_MIN_FEE_A, TransactionBuilder.DEFAULT_MIN_FEE_B));

    /**
     * Canned stake info, keyed by hex-encoded 28-byte credential hash; a hash absent here answers
     * {@link StakeInfo#UNREGISTERED}, mirroring the real node's "absent = unregistered" contract.
     */
    Map<String, StakeInfo> staked = new LinkedHashMap<>();

    /** Every {@code stakeInfo} call's argument, recorded so tests can assert "one call only". */
    final List<List<byte[]>> stakeInfoCalls = new ArrayList<>();

    FakeSession(List<CoinSelector.Utxo> utxos) {
      this.utxos = utxos;
    }

    @Override
    public List<CoinSelector.Utxo> utxosAt(byte[] addressBytes) {
      return utxos;
    }

    @Override
    public Optional<ProtocolParams> protocolParams() {
      return pparams;
    }

    @Override
    public List<StakeInfo> stakeInfo(List<byte[]> stakeKeyHashes) {
      stakeInfoCalls.add(stakeKeyHashes);
      List<StakeInfo> out = new ArrayList<>(stakeKeyHashes.size());
      for (byte[] hash : stakeKeyHashes) {
        out.add(staked.getOrDefault(HEX.formatHex(hash), StakeInfo.UNREGISTERED));
      }
      return out;
    }

    @Override
    public SubmitResult submit(byte[] fullTx) {
      submitted.add(fullTx.clone());
      return new SubmitResult(accept, accept ? new byte[0] : new byte[] {(byte) 0x82});
    }

    @Override
    public void close() {
      closed = true;
    }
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
            new PrintStream(errBuf, true, StandardCharsets.UTF_8));
    return new RunResult(
        exit, outBuf.toString(StandardCharsets.UTF_8), errBuf.toString(StandardCharsets.UTF_8));
  }

  private static WalletCliMain.NodeSessionFactory never() {
    return (socket, magic) -> {
      throw new AssertionError("must not connect to a node");
    };
  }

  private static CoinSelector.Utxo selfUtxo(long lovelace) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(Blake2b.hash224(VKEY), 0, addr, 1, 28);
    return new CoinSelector.Utxo(filled(32, 0x11), 0, lovelace, addr);
  }

  // --- usage / help ---

  @Test
  void no_args_prints_usage_and_fails() {
    RunResult r = run(never());
    assertNotEquals(0, r.exit());
    assertTrue((r.out() + r.err()).contains("send"), "usage lists subcommands");
  }

  @Test
  void help_flag_succeeds() {
    RunResult r = run(never(), "--help");
    assertEquals(0, r.exit());
    assertTrue(r.out().contains("braid"));
    assertTrue(r.out().contains("pool"));
  }

  @Test
  void send_help_documents_flags() {
    RunResult r = run(never(), "send", "--help");
    assertEquals(0, r.exit());
    for (String flag :
        List.of("--socket", "--magic", "--skey", "--from", "--to", "--amount", "--dry-run")) {
      assertTrue(r.out().contains(flag), "send --help must document " + flag);
    }
  }

  @Test
  void braid_help_documents_flags() {
    RunResult r = run(never(), "braid", "--help");
    assertEquals(0, r.exit());
    for (String flag : List.of("--socket", "--magic", "--skey", "--addr", "--count", "--amount")) {
      assertTrue(r.out().contains(flag), "braid --help must document " + flag);
    }
  }

  @Test
  void pool_help_documents_reregister() {
    RunResult r = run(never(), "pool", "--help");
    assertEquals(0, r.exit());
    assertTrue(r.out().contains("reregister"));
  }

  @Test
  void unknown_subcommand_fails_with_usage() {
    RunResult r = run(never(), "frobnicate");
    assertNotEquals(0, r.exit());
    assertTrue(r.err().contains("frobnicate"));
  }

  @Test
  void send_missing_required_flag_fails_with_flag_name() {
    RunResult r = run(never(), "send", "--to", OTHER_ADDR);
    assertNotEquals(0, r.exit());
    assertTrue(r.err().contains("--"), "error names a missing flag: " + r.err());
  }

  @Test
  void send_invalid_amount_fails(@TempDir Path dir) throws Exception {
    RunResult r =
        run(
            never(),
            "send",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--skey",
            skeyFile(dir).toString(),
            "--from",
            SELF_ADDR,
            "--to",
            OTHER_ADDR,
            "--amount",
            "lots");
    assertNotEquals(0, r.exit());
    assertTrue(r.err().contains("--amount"));
  }

  @Test
  void send_invalid_bech32_address_fails(@TempDir Path dir) throws Exception {
    RunResult r =
        run(
            never(),
            "send",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--skey",
            skeyFile(dir).toString(),
            "--from",
            SELF_ADDR,
            "--to",
            "not-an-address",
            "--amount",
            "2000000");
    assertNotEquals(0, r.exit());
    assertTrue(r.err().contains("address"), r.err());
  }

  // --- send through the fake node ---

  @Test
  void send_dry_run_builds_but_does_not_submit(@TempDir Path dir) throws Exception {
    FakeSession session = new FakeSession(List.of(selfUtxo(10_000_000)));
    RunResult r =
        run(
            (socket, magic) -> session,
            "send",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--skey",
            skeyFile(dir).toString(),
            "--from",
            SELF_ADDR,
            "--to",
            OTHER_ADDR,
            "--amount",
            "2000000",
            "--dry-run");
    assertEquals(0, r.exit(), r.err());
    assertEquals(0, session.submitted.size(), "dry-run must not submit");
    assertTrue(r.out().contains("txid"), "dry-run still reports the txid");
    assertTrue(r.out().contains("dry-run"));
    assertTrue(session.closed, "session is closed");
  }

  @Test
  void send_submits_and_reports_acceptance(@TempDir Path dir) throws Exception {
    FakeSession session = new FakeSession(List.of(selfUtxo(10_000_000)));
    RunResult r =
        run(
            (socket, magic) -> session,
            "send",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--skey",
            skeyFile(dir).toString(),
            "--from",
            SELF_ADDR,
            "--to",
            OTHER_ADDR,
            "--amount",
            "2000000");
    assertEquals(0, r.exit(), r.err());
    assertEquals(1, session.submitted.size());
    assertTrue(r.out().contains("accepted"), r.out());
  }

  @Test
  void send_rejection_exits_2(@TempDir Path dir) throws Exception {
    FakeSession session = new FakeSession(List.of(selfUtxo(10_000_000)));
    session.accept = false;
    RunResult r =
        run(
            (socket, magic) -> session,
            "send",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--skey",
            skeyFile(dir).toString(),
            "--from",
            SELF_ADDR,
            "--to",
            OTHER_ADDR,
            "--amount",
            "2000000");
    assertEquals(2, r.exit());
    assertTrue(r.err().contains("REJECTED"), r.err());
  }

  @Test
  void send_insufficient_funds_fails_before_submitting(@TempDir Path dir) throws Exception {
    FakeSession session = new FakeSession(List.of(selfUtxo(1_000_000)));
    RunResult r =
        run(
            (socket, magic) -> session,
            "send",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--skey",
            skeyFile(dir).toString(),
            "--from",
            SELF_ADDR,
            "--to",
            OTHER_ADDR,
            "--amount",
            "2000000");
    assertEquals(1, r.exit());
    assertEquals(0, session.submitted.size());
  }

  // --- auto-fee (P1-b: send/braid no longer require a hand-passed --fee) ---

  @Test
  void send_no_fee_auto_computes_the_exact_size_based_fee(@TempDir Path dir) throws Exception {
    FakeSession session = new FakeSession(List.of(selfUtxo(10_000_000)));
    RunResult r =
        run(
            (socket, magic) -> session,
            "send",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--skey",
            skeyFile(dir).toString(),
            "--from",
            SELF_ADDR,
            "--to",
            OTHER_ADDR,
            "--amount",
            "2000000",
            "--dry-run");
    assertEquals(0, r.exit(), r.err());

    // Oracle: the same production builder, called directly with the mocked pparams — proves the
    // CLI wires --fee-omitted through to it, not that the fee math itself is right (that is
    // PaymentTxBuilderAutoFeeTest's job).
    PaymentTxBuilder.BuiltTx expected =
        PaymentTxBuilder.buildSendAuto(
            session.utxos,
            decode(SELF_ADDR),
            decode(OTHER_ADDR),
            2_000_000,
            TransactionBuilder.DEFAULT_MIN_FEE_A,
            TransactionBuilder.DEFAULT_MIN_FEE_B,
            SKEY);
    assertNotEquals(
        200_000,
        expected.fee(),
        "sanity: the scenario must not coincide with the old flat default");
    assertTrue(
        r.out().contains(String.format("fee: %.6f ADA (auto)", expected.fee() / 1_000_000.0)),
        "expected the auto-resolved fee tagged (auto): " + r.out());
  }

  @Test
  void send_explicit_fee_is_used_verbatim_and_tagged_manual(@TempDir Path dir) throws Exception {
    FakeSession session = new FakeSession(List.of(selfUtxo(10_000_000)));
    RunResult r =
        run(
            (socket, magic) -> session,
            "send",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--skey",
            skeyFile(dir).toString(),
            "--from",
            SELF_ADDR,
            "--to",
            OTHER_ADDR,
            "--amount",
            "2000000",
            "--fee",
            "250000",
            "--dry-run");
    assertEquals(0, r.exit(), r.err());
    assertTrue(r.out().contains("fee: 0.250000 ADA (manual)"), r.out());
  }

  @Test
  void send_without_fee_fails_clearly_when_pparams_unavailable(@TempDir Path dir) throws Exception {
    FakeSession session = new FakeSession(List.of(selfUtxo(10_000_000)));
    session.pparams = Optional.empty(); // simulate an older node with no GetCurrentPParams support
    RunResult r =
        run(
            (socket, magic) -> session,
            "send",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--skey",
            skeyFile(dir).toString(),
            "--from",
            SELF_ADDR,
            "--to",
            OTHER_ADDR,
            "--amount",
            "2000000");
    assertEquals(1, r.exit());
    assertTrue(r.err().contains("--fee"), "error must tell the user to pass --fee: " + r.err());
    assertEquals(0, session.submitted.size(), "must not silently fall back to a guessed fee");
  }

  // --- braid through the fake node ---

  @Test
  void braid_dry_run_prints_all_txids_without_submitting(@TempDir Path dir) throws Exception {
    FakeSession session = new FakeSession(List.of(selfUtxo(100_000_000)));
    RunResult r =
        run(
            (socket, magic) -> session,
            "braid",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--skey",
            skeyFile(dir).toString(),
            "--addr",
            SELF_ADDR,
            "--count",
            "4",
            "--amount",
            "2000000",
            "--dry-run");
    assertEquals(0, r.exit(), r.err());
    assertEquals(0, session.submitted.size(), "dry-run must not submit");
    assertEquals(4, countMatches(r.out(), "txid"), "one txid line per chained tx");
  }

  @Test
  void braid_submits_all_in_chain_order(@TempDir Path dir) throws Exception {
    FakeSession session = new FakeSession(List.of(selfUtxo(100_000_000)));
    RunResult r =
        run(
            (socket, magic) -> session,
            "braid",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--skey",
            skeyFile(dir).toString(),
            "--addr",
            SELF_ADDR,
            "--count",
            "4",
            "--amount",
            "2000000");
    assertEquals(0, r.exit(), r.err());
    assertEquals(4, session.submitted.size(), "all four txs submitted");
  }

  @Test
  void braid_stops_at_first_rejection_with_exit_2(@TempDir Path dir) throws Exception {
    FakeSession session = new FakeSession(List.of(selfUtxo(100_000_000)));
    session.accept = false;
    RunResult r =
        run(
            (socket, magic) -> session,
            "braid",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--skey",
            skeyFile(dir).toString(),
            "--addr",
            SELF_ADDR,
            "--count",
            "4",
            "--amount",
            "2000000");
    assertEquals(2, r.exit());
    assertEquals(1, session.submitted.size(), "stop at the first rejection — never hammer");
  }

  @Test
  void braid_that_runs_dry_fails_without_submitting(@TempDir Path dir) throws Exception {
    FakeSession session = new FakeSession(List.of(selfUtxo(5_000_000)));
    RunResult r =
        run(
            (socket, magic) -> session,
            "braid",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--skey",
            skeyFile(dir).toString(),
            "--addr",
            SELF_ADDR,
            "--count",
            "4",
            "--amount",
            "2000000");
    assertEquals(1, r.exit());
    assertEquals(0, session.submitted.size());
  }

  // --- braid auto-fee ---

  @Test
  void braid_no_fee_auto_fees_every_hop(@TempDir Path dir) throws Exception {
    FakeSession session = new FakeSession(List.of(selfUtxo(100_000_000)));
    RunResult r =
        run(
            (socket, magic) -> session,
            "braid",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--skey",
            skeyFile(dir).toString(),
            "--addr",
            SELF_ADDR,
            "--count",
            "4",
            "--amount",
            "2000000",
            "--dry-run");
    assertEquals(0, r.exit(), r.err());
    assertEquals(4, countMatches(r.out(), "(auto)"), "every hop's fee line is tagged auto");
    assertEquals(0, countMatches(r.out(), "(manual)"));
  }

  @Test
  void braid_explicit_fee_is_used_verbatim_on_every_hop(@TempDir Path dir) throws Exception {
    FakeSession session = new FakeSession(List.of(selfUtxo(100_000_000)));
    RunResult r =
        run(
            (socket, magic) -> session,
            "braid",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--skey",
            skeyFile(dir).toString(),
            "--addr",
            SELF_ADDR,
            "--count",
            "4",
            "--amount",
            "2000000",
            "--fee",
            "250000",
            "--dry-run");
    assertEquals(0, r.exit(), r.err());
    assertEquals(4, countMatches(r.out(), "fee 0.250000 ADA (manual)"));
  }

  @Test
  void braid_without_fee_fails_clearly_when_pparams_unavailable(@TempDir Path dir)
      throws Exception {
    FakeSession session = new FakeSession(List.of(selfUtxo(100_000_000)));
    session.pparams = Optional.empty();
    RunResult r =
        run(
            (socket, magic) -> session,
            "braid",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--skey",
            skeyFile(dir).toString(),
            "--addr",
            SELF_ADDR,
            "--count",
            "4",
            "--amount",
            "2000000");
    assertEquals(1, r.exit());
    assertTrue(r.err().contains("--fee"), r.err());
    assertEquals(0, session.submitted.size());
  }

  // --- balance ---

  private static CoinSelector.Utxo otherUtxo(long lovelace) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(filled(28, 0x99), 0, addr, 1, 28);
    return new CoinSelector.Utxo(filled(32, 0x22), 1, lovelace, addr);
  }

  @Test
  void balance_help_documents_flags() {
    RunResult r = run(never(), "balance", "--help");
    assertEquals(0, r.exit());
    for (String flag : List.of("--socket", "--magic", "--addr", "--addr-file", "--utxos")) {
      assertTrue(r.out().contains(flag), "balance --help must document " + flag);
    }
  }

  @Test
  void balance_single_address_reports_total(@TempDir Path dir) throws Exception {
    FakeSession session = new FakeSession(List.of(selfUtxo(3_000_000), selfUtxo(7_000_000)));
    RunResult r =
        run(
            (socket, magic) -> session,
            "balance",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--addr",
            SELF_ADDR);
    assertEquals(0, r.exit(), r.err());
    assertTrue(
        r.out().contains("addr " + SELF_ADDR + ": 2 UTxO(s), total 10.000000 ADA"),
        "per-address line: " + r.out());
    assertTrue(
        r.out().contains("TOTAL 1 address(es), 2 UTxO(s), 10.000000 ADA"),
        "grand total line: " + r.out());
    assertTrue(session.closed, "session is closed");
  }

  @Test
  void balance_multiple_addr_flags_reports_per_address_and_grand_total(@TempDir Path dir)
      throws Exception {
    // Two distinct fakes for two distinct addresses — dispatch each connect() to its address's
    // canned UTxOs, exactly like a real node would answer per-address queries.
    FakeSession selfSession = new FakeSession(List.of(selfUtxo(5_000_000)));
    FakeSession otherSession = new FakeSession(List.of(otherUtxo(2_000_000)));
    WalletCliMain.NodeSessionFactory factory =
        new WalletCliMain.NodeSessionFactory() {
          int calls = 0;

          @Override
          public NodeSession connect(Path socket, long magic) {
            calls++;
            // A single connection is opened once and reused for every --addr; return the same
            // session object every call so the test can also assert "one connect() only" below.
            assertEquals(1, calls, "balance must open exactly one node connection");
            return new NodeSession() {
              @Override
              public List<CoinSelector.Utxo> utxosAt(byte[] addressBytes) {
                return Arrays.equals(addressBytes, decode(SELF_ADDR))
                    ? selfSession.utxos
                    : otherSession.utxos;
              }

              @Override
              public Optional<ProtocolParams> protocolParams() {
                throw new AssertionError("balance must never query protocol parameters");
              }

              @Override
              public List<StakeInfo> stakeInfo(List<byte[]> stakeKeyHashes) {
                throw new AssertionError("balance must never query stake info");
              }

              @Override
              public NodeSession.SubmitResult submit(byte[] fullTx) {
                throw new AssertionError("balance must never submit");
              }

              @Override
              public void close() {
                selfSession.closed = true;
              }
            };
          }
        };

    RunResult r =
        run(
            factory,
            "balance",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--addr",
            SELF_ADDR,
            "--addr",
            OTHER_ADDR);
    assertEquals(0, r.exit(), r.err());
    assertTrue(r.out().contains("addr " + SELF_ADDR + ": 1 UTxO(s), total 5.000000 ADA"), r.out());
    assertTrue(r.out().contains("addr " + OTHER_ADDR + ": 1 UTxO(s), total 2.000000 ADA"), r.out());
    assertTrue(
        r.out().contains("TOTAL 2 address(es), 2 UTxO(s), 7.000000 ADA"),
        "grand total sums both addresses: " + r.out());
    assertTrue(selfSession.closed, "session is closed");
  }

  private static byte[] decode(String bech32) {
    return com.zw3rk.bean.wallet.core.Bech32.decode(bech32).data();
  }

  @Test
  void balance_addr_file_reads_bech32_lines_ignoring_blanks_and_comments(@TempDir Path dir)
      throws Exception {
    Path addrFile = dir.resolve("addrs.txt");
    Files.writeString(
        addrFile, "# pool addresses\n" + SELF_ADDR + "\n\n" + OTHER_ADDR + "\n# trailing\n");
    FakeSession session = new FakeSession(List.of(selfUtxo(1_000_000)));
    RunResult r =
        run(
            (socket, magic) -> session,
            "balance",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--addr-file",
            addrFile.toString());
    assertEquals(0, r.exit(), r.err());
    assertTrue(r.out().contains("addr " + SELF_ADDR + ":"), r.out());
    assertTrue(r.out().contains("addr " + OTHER_ADDR + ":"), r.out());
    assertTrue(r.out().contains("TOTAL 2 address(es)"), r.out());
  }

  @Test
  void balance_utxos_flag_lists_each_utxo(@TempDir Path dir) throws Exception {
    CoinSelector.Utxo u1 = selfUtxo(1_000_000);
    CoinSelector.Utxo u2 = otherUtxo(2_500_000);
    FakeSession session = new FakeSession(List.of(u1, u2));
    RunResult r =
        run(
            (socket, magic) -> session,
            "balance",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--addr",
            SELF_ADDR,
            "--utxos");
    assertEquals(0, r.exit(), r.err());
    assertTrue(r.out().contains(HEX.formatHex(u1.txId()) + "#" + u1.index()), r.out());
    assertTrue(r.out().contains(HEX.formatHex(u2.txId()) + "#" + u2.index()), r.out());
    assertTrue(r.out().contains("1.000000 ADA"), r.out());
    assertTrue(r.out().contains("2.500000 ADA"), r.out());
  }

  @Test
  void balance_empty_address_reports_zero_not_an_error(@TempDir Path dir) throws Exception {
    FakeSession session = new FakeSession(List.of());
    RunResult r =
        run(
            (socket, magic) -> session,
            "balance",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--addr",
            SELF_ADDR);
    assertEquals(0, r.exit(), r.err());
    assertTrue(
        r.out().contains("addr " + SELF_ADDR + ": 0 UTxO(s), total 0.000000"),
        "empty address is not an error: " + r.out());
  }

  @Test
  void balance_no_address_fails_with_usage() {
    RunResult r = run(never(), "balance", "--socket", "/tmp/x.sock", "--magic", "164");
    assertEquals(1, r.exit());
    assertTrue(r.err().contains("--addr"), r.err());
  }

  @Test
  void balance_invalid_bech32_address_fails() {
    RunResult r =
        run(
            never(),
            "balance",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--addr",
            "not-an-address");
    assertEquals(1, r.exit());
    assertTrue(r.err().contains("address"), r.err());
  }

  // --- rewards --- see WalletCliMainRewardsTest (split out to keep this file's size in check;
  // rewards shares no fixtures — FakeSession's stakeInfo() above exists only for interface
  // compliance, unused by the tests here).

  // --- pool namespace ---

  @Test
  void pool_without_subcommand_fails_with_usage() {
    RunResult r = run(never(), "pool");
    assertNotEquals(0, r.exit());
    assertTrue((r.out() + r.err()).contains("reregister"));
  }

  @Test
  void pool_reregister_help_documents_flags() {
    RunResult r = run(never(), "pool", "reregister", "--help");
    assertEquals(0, r.exit());
    for (String flag : List.of("--operator", "--vrf", "--margin", "--funding-skey")) {
      assertTrue(r.out().contains(flag), "pool reregister --help must document " + flag);
    }
  }

  private static int countMatches(String haystack, String needle) {
    int count = 0;
    int idx = 0;
    while ((idx = haystack.indexOf(needle, idx)) >= 0) {
      count++;
      idx += needle.length();
    }
    return count;
  }
}
