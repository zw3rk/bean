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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.wallet.core.AddressBuilder;
import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.ProtocolParams;
import com.zw3rk.bean.wallet.core.StakeInfo;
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
 * {@code rewards} verb dispatch tests (P1-c — the read-side completion of P1-a's node plumbing; see
 * {@code lode/plan/bean-wallet-gaps.md} §Gap 1). Split out of {@link WalletCliMainTest} to keep
 * both files under the project's ~1000-line guideline; shares no fixtures with it — {@link
 * WalletCliMainTest}'s {@code FakeSession} is private to that file, so this file uses its own
 * minimal {@link RewardsFakeSession} that only implements what {@code rewards} touches.
 */
class WalletCliMainRewardsTest {

  private static final HexFormat HEX = HexFormat.of();

  private static final byte[] STAKE_HASH_1 = filled(28, 0x71);
  private static final String STAKE_ADDR_1 =
      AddressBuilder.buildStakeAddress(STAKE_HASH_1, AddressBuilder.NETWORK_TESTNET);
  private static final byte[] STAKE_HASH_2 = filled(28, 0x72);
  private static final String STAKE_ADDR_2 =
      AddressBuilder.buildStakeAddress(STAKE_HASH_2, AddressBuilder.NETWORK_TESTNET);
  private static final String POOL_HEX_1 = "aa".repeat(28);

  private static byte[] filled(int len, int b) {
    byte[] out = new byte[len];
    Arrays.fill(out, (byte) b);
    return out;
  }

  /** A cardano-cli-shaped text-envelope verification-key file wrapping {@code vkey}. */
  private static Path vkeyFile(Path dir, String name, byte[] vkey) throws Exception {
    Path f = dir.resolve(name);
    Files.writeString(
        f,
        "{ \"type\": \"StakeVerificationKeyShelley_ed25519\", \"description\": \"\","
            + " \"cborHex\": \"5820"
            + HEX.formatHex(vkey)
            + "\" }");
    return f;
  }

  /**
   * Minimal fake node session for {@code rewards}: canned {@code stakeInfo} answers, keyed by
   * hex-encoded 28-byte credential hash (absent = {@link StakeInfo#UNREGISTERED}, mirroring the
   * real node's "absent = unregistered" contract). Every other {@link NodeSession} method throws —
   * {@code rewards} never calls them, so a stray call is a bug this fake catches immediately.
   */
  private static final class RewardsFakeSession implements NodeSession {
    final Map<String, StakeInfo> staked = new LinkedHashMap<>();
    final List<List<byte[]>> stakeInfoCalls = new ArrayList<>();
    boolean closed;

    @Override
    public List<CoinSelector.Utxo> utxosAt(byte[] addressBytes) {
      throw new AssertionError("rewards must never query UTxOs");
    }

    @Override
    public Optional<ProtocolParams> protocolParams() {
      throw new AssertionError("rewards must never query protocol parameters");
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
      throw new AssertionError("rewards must never submit");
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

  @Test
  void rewards_help_documents_flags() {
    RunResult r = run(never(), "rewards", "--help");
    assertEquals(0, r.exit());
    for (String flag :
        List.of("--socket", "--magic", "--stake-addr", "--stake-addr-file", "--stake-vkey")) {
      assertTrue(r.out().contains(flag), "rewards --help must document " + flag);
    }
    assertTrue(
        r.out().contains("bean's own from-genesis Dijkstra reward accounting"),
        "rewards --help must surface the magic-164 reward-accuracy caveat: " + r.out());
  }

  @Test
  void rewards_single_stake_addr_reports_reward_and_delegation() {
    RewardsFakeSession session = new RewardsFakeSession();
    session.staked.put(
        HEX.formatHex(STAKE_HASH_1), new StakeInfo(true, 5_000_000, Optional.of(POOL_HEX_1)));
    RunResult r =
        run(
            (socket, magic) -> session,
            "rewards",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--stake-addr",
            STAKE_ADDR_1);
    assertEquals(0, r.exit(), r.err());
    assertTrue(
        r.out()
            .contains(
                "stake "
                    + STAKE_ADDR_1
                    + ": reward 5.000000 ADA  ·  delegated "
                    + POOL_HEX_1
                    + "  ·  registered yes"),
        "per-credential line: " + r.out());
    assertTrue(r.out().contains("TOTAL 1 account(s), rewards 5.000000 ADA"), r.out());
    assertTrue(session.closed, "session is closed");
    assertEquals(1, session.stakeInfoCalls.size(), "exactly one stakeInfo query");
  }

  @Test
  void rewards_multiple_stake_addr_flags_reports_per_line_and_grand_total() {
    RewardsFakeSession session = new RewardsFakeSession();
    session.staked.put(
        HEX.formatHex(STAKE_HASH_1), new StakeInfo(true, 3_000_000, Optional.of(POOL_HEX_1)));
    session.staked.put(
        HEX.formatHex(STAKE_HASH_2), new StakeInfo(true, 2_000_000, Optional.empty()));
    RunResult r =
        run(
            (socket, magic) -> session,
            "rewards",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--stake-addr",
            STAKE_ADDR_1,
            "--stake-addr",
            STAKE_ADDR_2);
    assertEquals(0, r.exit(), r.err());
    assertTrue(
        r.out()
            .contains(
                "stake "
                    + STAKE_ADDR_1
                    + ": reward 3.000000 ADA  ·  delegated "
                    + POOL_HEX_1
                    + "  ·  registered yes"),
        r.out());
    assertTrue(
        r.out()
            .contains(
                "stake "
                    + STAKE_ADDR_2
                    + ": reward 2.000000 ADA  ·  delegated —  ·  registered yes"),
        r.out());
    assertTrue(r.out().contains("TOTAL 2 account(s), rewards 5.000000 ADA"), r.out());
    // Both credentials go through ONE stakeInfo call (one round trip for the whole set), not one
    // per credential.
    assertEquals(1, session.stakeInfoCalls.size());
    assertEquals(2, session.stakeInfoCalls.get(0).size());
  }

  @Test
  void rewards_stake_addr_file_reads_bech32_lines_ignoring_blanks_and_comments(@TempDir Path dir)
      throws Exception {
    Path addrFile = dir.resolve("stake-addrs.txt");
    Files.writeString(
        addrFile, "# pool reward accounts\n" + STAKE_ADDR_1 + "\n\n" + STAKE_ADDR_2 + "\n# end\n");
    RewardsFakeSession session = new RewardsFakeSession();
    session.staked.put(
        HEX.formatHex(STAKE_HASH_1), new StakeInfo(true, 1_000_000, Optional.empty()));
    RunResult r =
        run(
            (socket, magic) -> session,
            "rewards",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--stake-addr-file",
            addrFile.toString());
    assertEquals(0, r.exit(), r.err());
    assertTrue(r.out().contains("stake " + STAKE_ADDR_1 + ":"), r.out());
    assertTrue(r.out().contains("stake " + STAKE_ADDR_2 + ":"), r.out());
    assertTrue(r.out().contains("TOTAL 2 account(s)"), r.out());
  }

  @Test
  void rewards_stake_vkey_derives_the_correct_credential(@TempDir Path dir) throws Exception {
    byte[] stakeVkey = Ed25519.derivePublicKey(filled(32, 0x5c));
    byte[] expectedHash =
        Blake2b.hash224(stakeVkey); // the oracle: same hash the wallet must derive
    Path vkey = vkeyFile(dir, "stake.vkey", stakeVkey);

    RewardsFakeSession session = new RewardsFakeSession();
    session.staked.put(
        HEX.formatHex(expectedHash), new StakeInfo(true, 7_500_000, Optional.empty()));
    RunResult r =
        run(
            (socket, magic) -> session,
            "rewards",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--stake-vkey",
            vkey.toString());
    assertEquals(0, r.exit(), r.err());
    assertTrue(
        r.out()
            .contains("stake " + vkey + ": reward 7.500000 ADA  ·  delegated —  ·  registered yes"),
        r.out());
    // Directly confirm the queried hash was the vkey's blake2b-224 — not just that the CLI printed
    // *something* plausible.
    assertEquals(1, session.stakeInfoCalls.size());
    assertArrayEquals(expectedHash, session.stakeInfoCalls.get(0).get(0));
  }

  @Test
  void rewards_mixed_registered_and_unregistered_credentials() {
    RewardsFakeSession session = new RewardsFakeSession();
    session.staked.put(
        HEX.formatHex(STAKE_HASH_1), new StakeInfo(true, 4_000_000, Optional.of(POOL_HEX_1)));
    // STAKE_HASH_2 deliberately left unregistered (absent from session.staked).
    RunResult r =
        run(
            (socket, magic) -> session,
            "rewards",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--stake-addr",
            STAKE_ADDR_1,
            "--stake-addr",
            STAKE_ADDR_2);
    assertEquals(0, r.exit(), r.err());
    assertTrue(
        r.out()
            .contains(
                "stake "
                    + STAKE_ADDR_2
                    + ": reward 0.000000 ADA  ·  delegated —  ·  registered no"),
        "an unregistered credential is not an error: " + r.out());
    assertTrue(r.out().contains("TOTAL 2 account(s), rewards 4.000000 ADA"), r.out());
  }

  @Test
  void rewards_no_credential_fails_with_usage() {
    RunResult r = run(never(), "rewards", "--socket", "/tmp/x.sock", "--magic", "164");
    assertEquals(1, r.exit());
    assertTrue(r.err().contains("--stake-addr"), r.err());
  }

  @Test
  void rewards_invalid_bech32_address_fails() {
    RunResult r =
        run(
            never(),
            "rewards",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--stake-addr",
            "not-an-address");
    assertEquals(1, r.exit());
    assertTrue(r.err().contains("address"), r.err());
  }

  @Test
  void rewards_invalid_vkey_file_fails(@TempDir Path dir) throws Exception {
    Path bad = dir.resolve("bad.vkey");
    Files.writeString(bad, "{\"type\":\"StakeVerificationKeyShelley_ed25519\"}"); // no cborHex
    RunResult r =
        run(
            never(),
            "rewards",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--stake-vkey",
            bad.toString());
    assertEquals(1, r.exit());
    assertTrue(r.err().contains("error:"), r.err());
  }

  @Test
  void rewards_connects_to_the_node_exactly_once_for_multiple_credentials() {
    RewardsFakeSession session = new RewardsFakeSession();
    session.staked.put(
        HEX.formatHex(STAKE_HASH_1), new StakeInfo(true, 1_000_000, Optional.empty()));
    session.staked.put(
        HEX.formatHex(STAKE_HASH_2), new StakeInfo(true, 2_000_000, Optional.empty()));
    WalletCliMain.NodeSessionFactory factory =
        new WalletCliMain.NodeSessionFactory() {
          int calls = 0;

          @Override
          public NodeSession connect(Path socket, long magic) {
            calls++;
            assertEquals(1, calls, "rewards must open exactly one node connection");
            return session;
          }
        };
    RunResult r =
        run(
            factory,
            "rewards",
            "--socket",
            "/tmp/x.sock",
            "--magic",
            "164",
            "--stake-addr",
            STAKE_ADDR_1,
            "--stake-addr",
            STAKE_ADDR_2);
    assertEquals(0, r.exit(), r.err());
    assertEquals(1, session.stakeInfoCalls.size(), "one query call carrying the whole cred set");
  }
}
