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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.wallet.core.AddressBuilder;
import com.zw3rk.bean.wallet.core.Bech32;
import com.zw3rk.bean.wallet.core.CoinSelector;
import com.zw3rk.bean.wallet.core.ProtocolParams;
import com.zw3rk.bean.wallet.core.StakeInfo;
import com.zw3rk.bean.wallet.core.TxCborEncoder;
import com.zw3rk.bean.wallet.reg.PoolRegMain;
import com.zw3rk.bean.wallet.reg.TextEnvelope;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;

/**
 * The unified headless bean-wallet CLI: {@code bean-wallet <subcommand>} with {@code send} (single
 * payment), {@code braid} (a pre-computed chain of self-payments — the load-gen shape for the forge
 * land-proof), and the {@code pool} namespace wrapping the proven pool re-registration flow.
 * Era-agnostic by construction: txs are built Conway-shaped and the node reshapes at mempool
 * admission on a Dijkstra tip, so this works on magic-164 where a stock cardano-cli cannot.
 *
 * <p>Gradle entrypoint: {@code gradle :bean-wallet:cli --args="send --help"}. Exit codes: 0 =
 * success (including {@code --dry-run}), 1 = usage/build error, 2 = the node rejected a submit.
 */
public final class WalletCliMain {

  private static final HexFormat HEX = HexFormat.of();

  private WalletCliMain() {}

  /** Opens {@link NodeSession}s; swapped for a fake in unit tests. */
  @FunctionalInterface
  public interface NodeSessionFactory {
    NodeSession connect(Path socket, long magic) throws Exception;
  }

  /**
   * Wall-clock time + pacing seam for {@code flood} — the only command that paces itself against a
   * duration rather than reacting to a fixed count. Production always uses {@link #SYSTEM}; tests
   * inject a virtual clock whose {@link #sleep} advances the reading instantly instead of blocking
   * a test thread, so a multi-second paced run's pacing math is asserted in milliseconds of real
   * test time (see {@code WalletCliMainFloodTest}).
   */
  interface Clock {
    /** Milliseconds on some monotonic-enough timeline; only differences are meaningful. */
    long nowMillis();

    /** Sleep ~{@code millis} ms; a no-op for {@code millis <= 0}. */
    void sleep(long millis);

    Clock SYSTEM =
        new Clock() {
          @Override
          public long nowMillis() {
            return System.currentTimeMillis();
          }

          @Override
          public void sleep(long millis) {
            if (millis <= 0) {
              return;
            }
            try {
              Thread.sleep(millis);
            } catch (InterruptedException e) {
              Thread.currentThread().interrupt();
            }
          }
        };
  }

  public static void main(String[] args) {
    System.exit(run(args, BeanNodeSession::connect, System.out, System.err));
  }

  /** Dispatch; returns the process exit code (testable — no {@code System.exit} in here). */
  static int run(String[] args, NodeSessionFactory factory, PrintStream out, PrintStream err) {
    return run(args, factory, out, err, Clock.SYSTEM);
  }

  /**
   * Overload taking the {@code flood} pacing seam; production always calls the 4-arg form above.
   */
  static int run(
      String[] args, NodeSessionFactory factory, PrintStream out, PrintStream err, Clock clock) {
    if (args.length == 0) {
      usage(err);
      return 1;
    }
    String[] rest = Arrays.copyOfRange(args, 1, args.length);
    return switch (args[0]) {
      case "--help", "-h", "help" -> {
        usage(out);
        yield 0;
      }
      case "send" ->
          command(rest, factory, out, err, WalletCliMain::sendUsage, WalletCliMain::send);
      case "braid" ->
          command(rest, factory, out, err, WalletCliMain::braidUsage, WalletCliMain::braid);
      case "flood" ->
          command(
              rest,
              factory,
              out,
              err,
              WalletCliMain::floodUsage,
              (a, f, o) -> flood(a, f, o, clock));
      case "balance" ->
          command(rest, factory, out, err, WalletCliMain::balanceUsage, WalletCliMain::balance);
      case "rewards" ->
          command(rest, factory, out, err, WalletCliMain::rewardsUsage, WalletCliMain::rewards);
      case "pool" -> pool(rest, out, err);
      default -> {
        err.println("unknown subcommand: " + args[0]);
        usage(err);
        yield 1;
      }
    };
  }

  // --- shared command plumbing ---

  @FunctionalInterface
  private interface Command {
    int run(CliArgs a, NodeSessionFactory factory, PrintStream out) throws Exception;
  }

  /** Help interception + uniform error handling: usage errors and build failures exit 1. */
  private static int command(
      String[] rest,
      NodeSessionFactory factory,
      PrintStream out,
      PrintStream err,
      java.util.function.Consumer<PrintStream> usage,
      Command body) {
    if (Arrays.asList(rest).contains("--help")) {
      usage.accept(out);
      return 0;
    }
    try {
      return body.run(new CliArgs(rest), factory, out);
    } catch (IllegalArgumentException e) {
      err.println("error: " + e.getMessage());
      usage.accept(err);
      return 1;
    } catch (RejectedException e) {
      err.println(e.getMessage());
      return 2;
    } catch (Exception e) {
      err.println("error: " + e.getMessage());
      return 1;
    }
  }

  /** A node-side submit rejection — mapped to exit code 2 (distinct from build/usage errors). */
  private static final class RejectedException extends RuntimeException {
    RejectedException(String message) {
      super(message);
    }
  }

  private static byte[] decodeAddr(String flag, String bech32) {
    Bech32.Bech32Data decoded = Bech32.decode(bech32);
    if (decoded == null) {
      throw new IllegalArgumentException(flag + " is not a valid bech32 address: " + bech32);
    }
    return decoded.data();
  }

  private static String ada(long lovelace) {
    return String.format("%.6f ADA", lovelace / 1_000_000.0);
  }

  // --- send ---

  private static int send(CliArgs a, NodeSessionFactory factory, PrintStream out) throws Exception {
    Path socket = Path.of(a.require("--socket"));
    long magic = a.longValue("--magic");
    byte[] skey = TextEnvelope.ed25519SecretKey(Path.of(a.require("--skey")));
    String fromBech = a.require("--from");
    byte[] from = decodeAddr("--from", fromBech);
    byte[] to = decodeAddr("--to", a.require("--to"));
    long amount = a.longValue("--amount");
    OptionalLong feeOverride = a.longValueOptional("--fee");
    boolean dryRun = a.has("--dry-run");

    try (NodeSession session = factory.connect(socket, magic)) {
      List<CoinSelector.Utxo> utxos = session.utxosAt(from);
      long total = utxos.stream().mapToLong(CoinSelector.Utxo::lovelace).sum();
      out.printf("from %s: %d UTxO(s), total %s%n", fromBech, utxos.size(), ada(total));

      PaymentTxBuilder.BuiltTx tx;
      String feeMode;
      if (feeOverride.isPresent()) {
        tx = PaymentTxBuilder.buildSend(utxos, from, to, amount, feeOverride.getAsLong(), skey);
        feeMode = "manual";
      } else {
        ProtocolParams params = resolveProtocolParams(session);
        tx =
            PaymentTxBuilder.buildSendAuto(
                utxos, from, to, amount, params.minFeeA(), params.minFeeB(), skey);
        feeMode = "auto";
      }
      report(out, tx, feeMode);

      if (dryRun) {
        out.println("dry-run: not submitting");
        return 0;
      }
      submitOrThrow(session, tx, out, "");
      return 0;
    }
  }

  /**
   * Resolve the node's live fee parameters for auto-fee, or fail loudly — never silently fall back
   * to a guessed constant: a wrong fee is not caught here, it is rejected on-chain later, invisibly
   * to this process.
   */
  private static ProtocolParams resolveProtocolParams(NodeSession session) {
    return session
        .protocolParams()
        .orElseThrow(
            () ->
                new IllegalStateException(
                    "cannot auto-compute the fee: the node did not return protocol parameters "
                        + "(older node?) — pass --fee <lovelace> explicitly"));
  }

  // --- braid ---

  private static int braid(CliArgs a, NodeSessionFactory factory, PrintStream out)
      throws Exception {
    Path socket = Path.of(a.require("--socket"));
    long magic = a.longValue("--magic");
    byte[] skey = TextEnvelope.ed25519SecretKey(Path.of(a.require("--skey")));
    String addrBech = a.require("--addr");
    byte[] addr = decodeAddr("--addr", addrBech);
    int count = a.intValue("--count");
    long amount = a.longValue("--amount");
    OptionalLong feeOverride = a.longValueOptional("--fee");
    boolean dryRun = a.has("--dry-run");

    try (NodeSession session = factory.connect(socket, magic)) {
      List<CoinSelector.Utxo> utxos = session.utxosAt(addr);
      long total = utxos.stream().mapToLong(CoinSelector.Utxo::lovelace).sum();
      out.printf("addr %s: %d UTxO(s), total %s%n", addrBech, utxos.size(), ada(total));

      // The whole chain is built (and every txid known) before anything is submitted.
      List<PaymentTxBuilder.BuiltTx> chain;
      String feeMode;
      if (feeOverride.isPresent()) {
        chain =
            PaymentTxBuilder.buildBraid(utxos, addr, count, amount, feeOverride.getAsLong(), skey);
        feeMode = "manual";
      } else {
        ProtocolParams params = resolveProtocolParams(session);
        chain =
            PaymentTxBuilder.buildBraidAuto(
                utxos, addr, count, amount, params.minFeeA(), params.minFeeB(), skey);
        feeMode = "auto";
      }
      for (int i = 0; i < chain.size(); i++) {
        PaymentTxBuilder.BuiltTx tx = chain.get(i);
        // The chain-forward (rolling remainder) output, derived by VALUE (total outputs - the
        // fixed self-payment), not position: the manual and auto builders place it at different
        // output indices (see PaymentTxBuilder.buildBraidAuto's javadoc) — indexing by position
        // here would silently mislabel one of the two paths.
        long totalOut = tx.outputs().stream().mapToLong(TxCborEncoder.Output::lovelace).sum();
        long chainForward = totalOut - amount;
        out.printf(
            "tx %d/%d txid %s  spends %s#%d  chain->%s  pay %s  fee %s (%s)%n",
            i + 1,
            chain.size(),
            HEX.formatHex(tx.txId()),
            HEX.formatHex(tx.inputs().get(0).txId()),
            tx.inputs().get(0).index(),
            ada(chainForward),
            ada(amount),
            ada(tx.fee()),
            feeMode);
      }

      if (dryRun) {
        out.println("dry-run: not submitting");
        return 0;
      }
      for (int i = 0; i < chain.size(); i++) {
        submitOrThrow(session, chain.get(i), out, String.format(" %d/%d", i + 1, chain.size()));
      }
      return 0;
    }
  }

  // --- flood ---

  /**
   * Progress line + final-summary cadence: print a progress line roughly this often (ms), never
   * more than once per hop.
   */
  private static final long FLOOD_PROGRESS_INTERVAL_MS = 5_000;

  /** Default self-payment amount when {@code --amount} is omitted (~2 ADA — braid's convention). */
  private static final long FLOOD_DEFAULT_AMOUNT = 2_000_000;

  /**
   * Bound on consecutive recoveries (reject → re-anchor → retry) with no intervening accepted
   * submit before {@code flood} gives up. Guards against a genuinely rejecting node (bad key, wrong
   * network, a real double-spend) spinning forever — as opposed to the transient mempool/forge
   * visibility race this whole mechanism exists to ride out, which self-heals within a handful of
   * attempts.
   */
  private static final int FLOOD_MAX_CONSECUTIVE_RECOVERIES = 5;

  /**
   * Wait after a reject, before re-querying the on-ledger UTxO set, to let the node's mempool/forge
   * settle — so the re-query has a fair chance of seeing the tx that raced it (see the flood
   * javadoc). Applied via {@link Clock#sleep}, so tests inject a virtual clock and stay instant.
   */
  private static final long FLOOD_RECOVER_SETTLE_MS = 1_000;

  private static int flood(CliArgs a, NodeSessionFactory factory, PrintStream out, Clock clock)
      throws Exception {
    Path socket = Path.of(a.require("--socket"));
    long magic = a.longValue("--magic");
    byte[] skey = TextEnvelope.ed25519SecretKey(Path.of(a.require("--skey")));
    String addrBech = a.require("--addr");
    byte[] addr = decodeAddr("--addr", addrBech);
    double rate = a.doubleValue("--rate");
    if (!(rate > 0)) {
      throw new IllegalArgumentException("--rate must be positive, got " + rate);
    }
    long durationSeconds = a.longValue("--duration");
    if (durationSeconds <= 0) {
      throw new IllegalArgumentException("--duration must be positive, got " + durationSeconds);
    }
    long amount = a.longValue("--amount", FLOOD_DEFAULT_AMOUNT);
    OptionalLong feeOverride = a.longValueOptional("--fee");
    // P1: a non-siphoning chain shape — each hop is a single-input, single-output self-send (spend
    // `working` -> ONE output = working - fee), so the fuel cost per hop is the fee ONLY, not
    // amount+fee. --amount has no effect in this mode (documented in floodUsage).
    boolean rollForward = a.has("--roll-forward");

    // Checked ONCE up front, like buildBraid — buildFloodHop/buildFloodHopAuto skip this per hop.
    PaymentTxBuilder.requireKeyOwnsAddress(skey, addr, "--addr");
    long intervalMs = Math.max(0, Math.round(1000.0 / rate));
    long durationMs = durationSeconds * 1000;

    try (NodeSession session = factory.connect(socket, magic)) {
      // ONE query at start; every subsequent hop forward-chains off the prior tx's own remainder
      // output — never re-queried — UNLESS a submit is REJECTED, in which case the in-flight chain
      // is abandoned and we fall back to a re-query to re-anchor on a confirmed UTxO (see the
      // reject branch below). So the happy path still isn't bottlenecked on node round trips.
      List<CoinSelector.Utxo> utxos = session.utxosAt(addr);
      long total = utxos.stream().mapToLong(CoinSelector.Utxo::lovelace).sum();
      out.printf("addr %s: %d UTxO(s), total %s%n", addrBech, utxos.size(), ada(total));
      CoinSelector.Utxo working =
          utxos.stream()
              .max(Comparator.comparingLong(CoinSelector.Utxo::lovelace))
              .orElseThrow(() -> new IllegalStateException("no UTxO at the flood address"));

      ProtocolParams params = feeOverride.isPresent() ? null : resolveProtocolParams(session);
      String feeMode = feeOverride.isPresent() ? "manual" : "auto";
      out.printf(
          "flood: rate %.3f tx/s, duration %ds, amount %s, fee %s%n",
          rate, durationSeconds, ada(amount), feeMode);

      long startMs = clock.nowMillis();
      long lastProgressMs = startMs;
      long submitted = 0;
      long accepted = 0;
      long rejected = 0;
      long recoveries = 0;
      long totalFee = 0;
      // Consecutive rejects since the last accepted submit — reset to 0 by any accept, bounded by
      // FLOOD_MAX_CONSECUTIVE_RECOVERIES (see its javadoc).
      int consecutiveRecoveries = 0;
      String stopReason = null;
      // Distinguishes "gave up on a persistently rejecting node" (exit 2, like the old
      // stop-on-first-reject behavior) from every other stop (duration elapsed, funds exhausted —
      // both exit 0, expected end states rather than failures).
      boolean gaveUp = false;

      while (clock.nowMillis() - startMs < durationMs) {
        long hopStartMs = clock.nowMillis();

        Optional<PaymentTxBuilder.BuiltTx> maybeTx =
            buildFloodHop(rollForward, working, addr, amount, feeOverride, params, skey);
        if (maybeTx.isEmpty()) {
          stopReason = "UTxO exhausted after " + submitted + " txs";
          break;
        }
        PaymentTxBuilder.BuiltTx tx = maybeTx.get();
        NodeSession.SubmitResult result = session.submit(tx.fullTx());
        submitted++;

        if (!result.accepted()) {
          rejected++;
          consecutiveRecoveries++;
          if (consecutiveRecoveries > FLOOD_MAX_CONSECUTIVE_RECOVERIES) {
            stopReason =
                String.format(
                    "gave up after %d recoveries — reject persisted (last: txid %s reason %s)",
                    FLOOD_MAX_CONSECUTIVE_RECOVERIES,
                    HEX.formatHex(tx.txId()),
                    HEX.formatHex(result.reasonCbor()));
            gaveUp = true;
            break;
          }
          // A transient mempool/forge race (e.g. the just-submitted output isn't momentarily
          // visible) is recoverable: abandon the in-flight forward chain — it assumed the rejected
          // tx's own output existed — and re-anchor on the address's current CONFIRMED on-ledger
          // UTxO instead of stopping. A brief settle wait first gives the node a chance to catch up
          // so the re-query has a fair shot at seeing what raced it.
          clock.sleep(FLOOD_RECOVER_SETTLE_MS);
          List<CoinSelector.Utxo> freshUtxos = session.utxosAt(addr);
          Optional<CoinSelector.Utxo> fresh =
              freshUtxos.stream().max(Comparator.comparingLong(CoinSelector.Utxo::lovelace));
          if (fresh.isEmpty()) {
            stopReason = "UTxO exhausted after " + submitted + " txs (recovery found none)";
            break;
          }
          recoveries++;
          working = fresh.get();
          out.printf(
              "flood: RECOVER txid %s reason %s — re-anchored to %s#%d (%s), attempt %d/%d%n",
              HEX.formatHex(tx.txId()),
              HEX.formatHex(result.reasonCbor()),
              HEX.formatHex(working.txId()),
              working.index(),
              ada(working.lovelace()),
              consecutiveRecoveries,
              FLOOD_MAX_CONSECUTIVE_RECOVERIES);
          continue; // retry now (still bounded by the duration check at the top of the loop)
        }

        accepted++;
        consecutiveRecoveries = 0; // an accepted submit is progress — reset the bound
        totalFee += tx.fee();
        // Forward-chain: the next hop spends THIS tx's own remainder output — no re-query. Index
        // differs by mode: roll-forward's sole output lives at 0, the siphoning shape's remainder
        // at 1 (see buildFloodHop above).
        int rollingOutputIx = rollForward ? 0 : 1;
        working =
            new CoinSelector.Utxo(
                tx.txId(), rollingOutputIx, tx.outputs().get(rollingOutputIx).lovelace(), addr);

        // Pace: sleep out the rest of this hop's 1/rate window. If building+submitting already took
        // longer than the window, sleepMs is <= 0 — run flat out and let the achieved rate (printed
        // below) show the shortfall, rather than trying to bank/burst to catch up later.
        long now = clock.nowMillis();
        long sleepMs = intervalMs - (now - hopStartMs);
        if (sleepMs > 0) {
          clock.sleep(sleepMs);
        }

        now = clock.nowMillis();
        if (now - lastProgressMs >= FLOOD_PROGRESS_INTERVAL_MS) {
          out.printf(
              "flood: t=%.1fs submitted=%d accepted=%d rejected=%d rate=%.2f tx/s%n",
              (now - startMs) / 1000.0,
              submitted,
              accepted,
              rejected,
              achievedRate(submitted, now - startMs));
          lastProgressMs = now;
        }
      }

      long endMs = clock.nowMillis();
      double elapsedS = (endMs - startMs) / 1000.0;
      if (stopReason != null) {
        out.println("flood: " + stopReason);
      }
      out.printf(
          "flood done: %d submitted (%d accepted, %d rejected, %d recoveries) over %.1fs = %.2f"
              + " tx/s (target %.2f) · fees ~%s · remaining UTxO %s%n",
          submitted,
          accepted,
          rejected,
          recoveries,
          elapsedS,
          achievedRate(submitted, endMs - startMs),
          rate,
          ada(totalFee),
          ada(working.lovelace()));
      return gaveUp ? 2 : 0;
    }
  }

  private static double achievedRate(long submitted, long elapsedMs) {
    return elapsedMs > 0 ? submitted * 1000.0 / elapsedMs : 0.0;
  }

  /**
   * Dispatch to the manual- or auto-fee flood hop builder, in either fuel mode: the default
   * siphoning [amount, remainder] shape ({@link PaymentTxBuilder#buildFloodHop}/{@code
   * buildFloodHopAuto}) or, when {@code --roll-forward} is set, the P1 non-siphoning single-output
   * shape ({@link PaymentTxBuilder#buildFloodRollHop}/{@code buildFloodRollHopAuto} — {@code
   * amount} is ignored in this mode).
   */
  private static Optional<PaymentTxBuilder.BuiltTx> buildFloodHop(
      boolean rollForward,
      CoinSelector.Utxo working,
      byte[] addr,
      long amount,
      OptionalLong feeOverride,
      ProtocolParams params,
      byte[] skey) {
    if (rollForward) {
      return feeOverride.isPresent()
          ? PaymentTxBuilder.buildFloodRollHop(working, addr, feeOverride.getAsLong(), skey)
          : PaymentTxBuilder.buildFloodRollHopAuto(
              working, addr, params.minFeeA(), params.minFeeB(), skey);
    }
    return feeOverride.isPresent()
        ? PaymentTxBuilder.buildFloodHop(working, addr, amount, feeOverride.getAsLong(), skey)
        : PaymentTxBuilder.buildFloodHopAuto(
            working, addr, amount, params.minFeeA(), params.minFeeB(), skey);
  }

  // --- balance ---

  private static int balance(CliArgs a, NodeSessionFactory factory, PrintStream out)
      throws Exception {
    Path socket = Path.of(a.require("--socket"));
    long magic = a.longValue("--magic");
    boolean showUtxos = a.has("--utxos");

    List<String> addrBechs = new ArrayList<>(a.values("--addr"));
    String addrFile = a.value("--addr-file", null);
    if (addrFile != null) {
      addrBechs.addAll(readAddrFile(Path.of(addrFile)));
    }
    if (addrBechs.isEmpty()) {
      throw new IllegalArgumentException(
          "at least one --addr <bech32> or --addr-file <path> is required");
    }
    // Decode (and so validate) every address up front — before opening the node connection — so
    // a bad bech32 anywhere in the list fails fast, matching send/braid's decode-before-connect.
    record Addr(String bech32, byte[] bytes) {}
    List<Addr> addrs = addrBechs.stream().map(b -> new Addr(b, decodeAddr("--addr", b))).toList();

    try (NodeSession session = factory.connect(socket, magic)) {
      long grandTotal = 0;
      long grandUtxoCount = 0;
      for (Addr addr : addrs) {
        List<CoinSelector.Utxo> utxos = session.utxosAt(addr.bytes());
        long total = utxos.stream().mapToLong(CoinSelector.Utxo::lovelace).sum();
        out.printf("addr %s: %d UTxO(s), total %s%n", addr.bech32(), utxos.size(), ada(total));
        if (showUtxos) {
          for (CoinSelector.Utxo u : utxos) {
            out.printf("  %s#%d  %s%n", HEX.formatHex(u.txId()), u.index(), ada(u.lovelace()));
          }
        }
        grandTotal += total;
        grandUtxoCount += utxos.size();
      }
      out.printf(
          "TOTAL %d address(es), %d UTxO(s), %s%n", addrs.size(), grandUtxoCount, ada(grandTotal));
      return 0;
    }
  }

  // --- rewards (P1-c: read-only stake-address-info over N2C tag 10) ---

  /** One resolved stake credential: how the user named it, plus the 28-byte key hash queried. */
  private record StakeCred(String label, byte[] keyHash) {}

  private static int rewards(CliArgs a, NodeSessionFactory factory, PrintStream out)
      throws Exception {
    Path socket = Path.of(a.require("--socket"));
    long magic = a.longValue("--magic");

    // Decode (and so validate) every credential up front — before opening the node connection —
    // matching send/braid/balance's decode-before-connect discipline: a bad input anywhere in the
    // list fails fast, with no partial query issued.
    List<StakeCred> creds = new ArrayList<>();
    for (String bech32 : a.values("--stake-addr")) {
      creds.add(new StakeCred(bech32, stakeKeyHashFromBech32("--stake-addr", bech32)));
    }
    String stakeAddrFile = a.value("--stake-addr-file", null);
    if (stakeAddrFile != null) {
      for (String bech32 : readAddrFile(Path.of(stakeAddrFile))) {
        creds.add(new StakeCred(bech32, stakeKeyHashFromBech32("--stake-addr-file", bech32)));
      }
    }
    for (String vkeyPath : a.values("--stake-vkey")) {
      byte[] vkey = TextEnvelope.ed25519VerificationKey(Path.of(vkeyPath));
      creds.add(new StakeCred(vkeyPath, Blake2b.hash224(vkey)));
    }
    if (creds.isEmpty()) {
      throw new IllegalArgumentException(
          "at least one --stake-addr <bech32>, --stake-addr-file <path>, or --stake-vkey <file> is"
              + " required");
    }

    try (NodeSession session = factory.connect(socket, magic)) {
      // ONE query for every credential (tag 10 takes a whole set), not one round trip per cred.
      List<StakeInfo> infos = session.stakeInfo(creds.stream().map(StakeCred::keyHash).toList());
      long totalRewards = 0;
      for (int i = 0; i < creds.size(); i++) {
        StakeInfo info = infos.get(i);
        out.printf(
            "stake %s: reward %s  ·  delegated %s  ·  registered %s%n",
            creds.get(i).label(),
            ada(info.rewardLovelace()),
            info.delegatedPoolHex().orElse("—"),
            info.registered() ? "yes" : "no");
        totalRewards += info.rewardLovelace();
      }
      out.printf("TOTAL %d account(s), rewards %s%n", creds.size(), ada(totalRewards));
      return 0;
    }
  }

  /** Decode a bech32 stake/reward address and extract its 28-byte key-hash credential. */
  private static byte[] stakeKeyHashFromBech32(String flag, String bech32) {
    return AddressBuilder.decodeStakeKeyHash(decodeAddr(flag, bech32));
  }

  /**
   * Read bech32 addresses from a file, one per line; blank lines and {@code #}-comments skipped.
   */
  private static List<String> readAddrFile(Path file) throws IOException {
    List<String> result = new ArrayList<>();
    for (String line : Files.readAllLines(file)) {
      String trimmed = line.strip();
      if (trimmed.isEmpty() || trimmed.startsWith("#")) {
        continue;
      }
      result.add(trimmed);
    }
    return result;
  }

  /**
   * Submit one tx; print acceptance or throw {@link RejectedException} (exit 2, stop the chain).
   */
  private static void submitOrThrow(
      NodeSession session, PaymentTxBuilder.BuiltTx tx, PrintStream out, String tag) {
    NodeSession.SubmitResult result = session.submit(tx.fullTx());
    if (result.accepted()) {
      out.printf("SUBMITTED%s (accepted): txid %s%n", tag, HEX.formatHex(tx.txId()));
    } else {
      throw new RejectedException(
          String.format(
              "REJECTED%s: txid %s reason %s",
              tag, HEX.formatHex(tx.txId()), HEX.formatHex(result.reasonCbor())));
    }
  }

  private static void report(PrintStream out, PaymentTxBuilder.BuiltTx tx, String feeMode) {
    out.println("txid: " + HEX.formatHex(tx.txId()));
    for (var in : tx.inputs()) {
      out.printf("  in : %s#%d%n", HEX.formatHex(in.txId()), in.index());
    }
    for (var o : tx.outputs()) {
      out.printf("  out: %s  %s%n", HEX.formatHex(o.address()), ada(o.lovelace()));
    }
    out.printf("  fee: %s (%s)%n", ada(tx.fee()), feeMode);
    out.printf("signed tx (%d bytes): %s%n", tx.fullTx().length, HEX.formatHex(tx.fullTx()));
  }

  // --- pool namespace ---

  private static int pool(String[] rest, PrintStream out, PrintStream err) {
    if (rest.length == 0) {
      poolUsage(err);
      return 1;
    }
    if (rest[0].equals("--help") || rest[0].equals("help")) {
      poolUsage(out);
      return 0;
    }
    if (!rest[0].equals("reregister")) {
      err.println("unknown pool subcommand: " + rest[0]);
      poolUsage(err);
      return 1;
    }
    String[] regArgs = Arrays.copyOfRange(rest, 1, rest.length);
    if (Arrays.asList(regArgs).contains("--help")) {
      poolReregisterUsage(out);
      return 0;
    }
    // Mechanical delegation to the proven flow — behavior (including its own exit codes on
    // failure/rejection) is unchanged; :bean-wallet:poolReregister drives the same main.
    PoolRegMain.main(regArgs);
    return 0;
  }

  // --- usage texts ---

  private static void usage(PrintStream s) {
    s.println("bean-wallet — headless CLI for cardano-bean (era-agnostic, N2C over unix socket)");
    s.println();
    s.println("  bean-wallet send   --socket <p> --magic <n> --skey <payment.skey>");
    s.println("                     --from <addr> --to <addr> --amount <lovelace>");
    s.println("                     [--fee <lovelace>] [--dry-run]");
    s.println("  bean-wallet braid  --socket <p> --magic <n> --skey <payment.skey>");
    s.println("                     --addr <self> --count <n> --amount <lovelace>");
    s.println("                     [--fee <lovelace>] [--dry-run]");
    s.println("  bean-wallet flood  --socket <p> --magic <n> --skey <payment.skey>");
    s.println("                     --addr <self> --rate <txPerSec> --duration <seconds>");
    s.println("                     [--amount <lovelace>] [--fee <lovelace>] [--roll-forward]");
    s.println("  bean-wallet balance --socket <p> --magic <n>");
    s.println("                     ( --addr <bech32> [--addr <bech32> ...] | --addr-file <p> )");
    s.println("                     [--utxos]");
    s.println("  bean-wallet rewards --socket <p> --magic <n>");
    s.println("                     ( --stake-addr <bech32> [...] | --stake-addr-file <p>");
    s.println("                       | --stake-vkey <file> [...] )");
    s.println("  bean-wallet pool reregister <flags>   (see: pool reregister --help)");
    s.println();
    s.println("  <subcommand> --help for details. Exit: 0 ok, 1 usage/build error, 2 rejected.");
  }

  private static void sendUsage(PrintStream s) {
    s.println("bean-wallet send — build, sign and submit a single payment over N2C");
    s.println();
    s.println("  --socket <path>      node N2C unix socket");
    s.println("  --magic <n>          network magic (preview 2, preprod 1, leios 164)");
    s.println("  --skey <file>        cardano-cli payment signing key (text envelope)");
    s.println("                       must own --from (vkey-hash check before signing)");
    s.println("  --from <bech32>      source address (UTxOs queried, change returned here)");
    s.println("  --to <bech32>        recipient address (output 0)");
    s.println("  --amount <lovelace>  amount to send");
    s.println("  --fee <lovelace>     manual override; omit to auto-compute the exact fee from");
    s.println("                       the node's live protocol parameters (minFeeA/minFeeB)");
    s.println("  --dry-run            build + print txid/tx, do not submit");
  }

  private static void braidUsage(PrintStream s) {
    s.println("bean-wallet braid — a chain of self-payments, each spending the previous remainder");
    s.println();
    s.println("  tx_1 spends the largest UTxO at --addr; every tx_i pays --amount to --addr and");
    s.println("  rolls the remainder forward, which tx_{i+1} spends. All txids are computed");
    s.println("  locally, so the whole chain is built before any submit.");
    s.println();
    s.println("  --socket <path>      node N2C unix socket");
    s.println("  --magic <n>          network magic (preview 2, preprod 1, leios 164)");
    s.println("  --skey <file>        cardano-cli payment signing key owning --addr");
    s.println("  --addr <bech32>      the self address");
    s.println("  --count <n>          number of chained txs");
    s.println("  --amount <lovelace>  self-payment per tx");
    s.println("  --fee <lovelace>     manual override, applied to every hop; omit to auto-compute");
    s.println("                       each hop's exact fee from the node's live protocol");
    s.println("                       parameters (minFeeA/minFeeB)");
    s.println("  --dry-run            build + print all txids, do not submit");
  }

  private static void floodUsage(PrintStream s) {
    s.println("bean-wallet flood — a rate-paced self-payment tx generator for Leios load-testing");
    s.println();
    s.println("  Unlike braid (a fixed-count chain submitted as fast as possible), flood runs for");
    s.println("  --duration seconds, pacing submits to sustain --rate tx/s: tx_1 spends the");
    s.println("  largest live UTxO at --addr; every tx_i pays --amount to self and forward-chains");
    s.println(
        "  to tx_{i+1} off its own remainder output — the UTxO is queried ONCE at start, not");
    s.println("  re-queried per tx, so pacing isn't bottlenecked on node round trips.");
    s.println();
    s.println("  --socket <path>      node N2C unix socket");
    s.println("  --magic <n>          network magic (preview 2, preprod 1, leios 164)");
    s.println("  --skey <file>        cardano-cli payment signing key owning --addr");
    s.println("  --addr <bech32>      the self address");
    s.println("  --rate <txPerSec>    target sustained submit rate (may be fractional, e.g. 0.5)");
    s.println("  --duration <seconds> how long to run");
    s.println("  --amount <lovelace>  self-payment per tx (default 2000000 = 2 ADA)");
    s.println("  --fee <lovelace>     manual override, applied to every hop; omit to auto-compute");
    s.println("                       each hop's exact fee from the node's live protocol");
    s.println("                       parameters (minFeeA/minFeeB)");
    s.println("  --roll-forward       non-siphoning fuel mode: each hop is a single-input,");
    s.println("                       single-output self-send (spend the working UTxO -> ONE");
    s.println("                       output = working - fee), so the fuel burned per hop is the");
    s.println(
        "                       fee ONLY, not amount+fee — a wallet's buildable backlog goes");
    s.println(
        "                       from balance/(amount+fee) to balance/fee. --amount is IGNORED");
    s.println(
        "                       in this mode. Default off (preserves the pre-existing shape).");
    s.println();
    s.println("  If a submit is slower than the target window, flood runs flat out for that hop");
    s.println("  rather than bursting later to catch up — the achieved rate (printed every ~5-10s");
    s.println("  and in the final summary) reports any shortfall against the target honestly.");
    s.println();
    s.println("  A node REJECT is treated as RECOVERABLE, not fatal: a rejection commonly means a");
    s.println("  transient mempool/forge race (the prior tx's own output isn't momentarily");
    s.println("  visible), not a broken chain. flood abandons the in-flight forward chain, waits");
    s.println(
        "  briefly, re-queries the address's confirmed on-ledger UTxO set, re-anchors on its");
    s.println("  largest UTxO, and keeps going — printing 'RECOVER ...' and counting the attempt.");
    s.println("  It only gives up (exit 2) after 5 consecutive recoveries with no accepted submit");
    s.println("  in between, or if a recovery re-query finds no UTxO at all. Running out of UTxO");
    s.println("  funds (either mid-chain or on a recovery re-query) stops cleanly too (exit 0) —");
    s.println("  that's an expected end state for a bounded wallet, not an error.");
    s.println();
    s.println("  WARNING: this is a load generator. Point it only at a testnet (preview, preprod,");
    s.println("  leios/Musashi) — never mainnet.");
  }

  private static void balanceUsage(PrintStream s) {
    s.println("bean-wallet balance — query live UTxO balance for one or more addresses over N2C");
    s.println();
    s.println("Usage: balance --socket <path> --magic <n>");
    s.println("               ( --addr <bech32> [--addr <bech32> ...] | --addr-file <path> )");
    s.println("               [--utxos]");
    s.println();
    s.println("  --socket <path>      node N2C unix socket");
    s.println("  --magic <n>          network magic (preview 2, preprod 1, leios 164)");
    s.println("  --addr <bech32>      address to query (repeatable — pass more than once)");
    s.println("  --addr-file <path>   file of bech32 addresses, one per line");
    s.println("                       (blank lines and '#' comments ignored)");
    s.println("  --utxos              also list each UTxO: '  <txidHex>#<ix>  <ADA>'");
    s.println();
    s.println("  At least one --addr or --addr-file is required; both may be combined.");
    s.println("  One node connection is opened for all addresses. Prints a per-address line");
    s.println("  ('addr <bech32>: <N> UTxO(s), total <ADA>') followed by a grand");
    s.println("  'TOTAL <M> address(es), <K> UTxO(s), <ADA>' line.");
  }

  private static void rewardsUsage(PrintStream s) {
    s.println(
        "bean-wallet rewards — query reward balance + delegation for one or more stake credentials"
            + " over N2C");
    s.println();
    s.println("Usage: rewards --socket <path> --magic <n>");
    s.println("               ( --stake-addr <bech32> [--stake-addr <bech32> ...]");
    s.println("                 | --stake-addr-file <path>");
    s.println("                 | --stake-vkey <file> [--stake-vkey <file> ...] )");
    s.println();
    s.println("  --socket <path>          node N2C unix socket");
    s.println("  --magic <n>              network magic (preview 2, preprod 1, leios 164)");
    s.println("  --stake-addr <bech32>    stake/reward address (repeatable — pass more than once)");
    s.println("  --stake-addr-file <path> file of bech32 stake addresses, one per line");
    s.println("                           (blank lines and '#' comments ignored)");
    s.println("  --stake-vkey <file>      cardano-cli stake verification key (text envelope);");
    s.println("                           the credential is its blake2b-224 hash (repeatable)");
    s.println();
    s.println("  At least one of --stake-addr / --stake-addr-file / --stake-vkey is required;");
    s.println("  they may be combined. One node connection queries every credential together");
    s.println("  (LocalStateQuery tag 10, GetFilteredDelegationsAndRewardAccounts). Prints a");
    s.println("  per-credential line ('stake <label>: reward <ADA>  ·  delegated <poolIdHex|—>");
    s.println("  ·  registered <yes|no>') followed by a grand 'TOTAL <M> account(s), rewards");
    s.println("  <ADA>' line. An unregistered/undelegated credential is not an error — it reports");
    s.println("  reward 0, delegated —, registered no.");
    s.println();
    s.println("  CAVEAT: on the snapshot-less (magic-164) path, the reward BALANCE reflects");
    s.println("  bean's own from-genesis Dijkstra reward accounting, unverified against an");
    s.println("  external oracle on Dijkstra (no stock cardano-cli can query magic-164 at all).");
    s.println("  Delegation and registered status are authoritative — they come from the tracked");
    s.println("  delegation state, not the reward-accrual computation.");
  }

  private static void poolUsage(PrintStream s) {
    s.println("bean-wallet pool — stake-pool operations");
    s.println();
    s.println("  bean-wallet pool reregister <flags>   re-register (update) a stake pool");
    s.println("  see: bean-wallet pool reregister --help");
  }

  private static void poolReregisterUsage(PrintStream s) {
    s.println("bean-wallet pool reregister — build/sign/submit a pool_registration update");
    s.println(
        "(delegates to the proven PoolRegMain flow; also: gradle :bean-wallet:poolReregister)");
    s.println();
    s.println("  --socket <p> --magic <n>");
    s.println("  --input <txidHex#ix> --input-value <lovelace>   (or --funding-addr <bech32>)");
    s.println("  --change-addr <bech32> --fee <lovelace>");
    s.println("  --operator <hex28> --vrf <hex32> --pledge <n> --cost <n> --margin <num>/<den>");
    s.println("  --reward-account <hex29> --owner <hex28>[,...] --relay <port>:<dns>[,...]");
    s.println("  --metadata-url <url> --metadata-hash <hex32>");
    s.println("  --funding-skey <file> --sign-key <file>[,...]");
    s.println("  [--ttl <slot> | --ttl-from-tip <slots>] [--dry-run]");
    s.println();
    s.println("  see lode/runbooks/leios-pool-reregistration.md for the full method");
  }
}
