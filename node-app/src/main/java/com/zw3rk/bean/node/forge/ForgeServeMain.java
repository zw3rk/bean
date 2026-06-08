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
package com.zw3rk.bean.node.forge;

import com.zw3rk.bean.crypto.SodiumVrf;
import com.zw3rk.bean.ledger.conway.BlockForge;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.node.relay.LoggingTxConsumer;
import com.zw3rk.bean.node.relay.RelayServer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The M3.5 cross-check driver: forge a genesis-successor block <em>as a real pool</em> (keys loaded
 * from cardano-cli files via {@link PoolKeys}) and serve it over Node-to-Node, so a stock
 * cardano-node — run as a relay peering with us — can sync, validate and adopt it. That adoption is
 * the acceptance gate: byte-exact interop of our KES signature, VRF cert, header_body and leader
 * election against the real ledger.
 *
 * <p>Args: {@code <pool-keys-dir> <epoch-nonce-hex> [port] [testnet-magic] [activeSlotsCoeff-den]}.
 * The epoch nonce is the genesis epoch's (from {@code cardano-cli query protocol-state}); a fresh
 * relay node on the same genesis computes the same nonce. Forges block 0 (prev_hash null, the
 * genesis successor) at the first slot the pool leads, then serves it and blocks.
 */
public final class ForgeServeMain {

  private ForgeServeMain() {}

  public static void main(String[] args) throws Exception {
    if (args.length < 2) {
      System.err.println(
          "usage: ForgeServeMain <pool-keys-dir> <epoch-nonce-hex> [port=4001] [magic=42]"
              + " [f-den=10] [tx-file]");
      System.exit(2);
    }
    Path poolDir = Path.of(args[0]);
    byte[] epochNonce = HexFormat.of().parseHex(args[1].trim());
    int port = args.length > 2 ? Integer.parseInt(args[2]) : 4001;
    long magic = args.length > 3 ? Long.parseLong(args[3]) : 42L;
    Ratio f = Ratio.of(1, args.length > 4 ? Long.parseLong(args[4]) : 10);
    Ratio sigma = Ratio.of(1, 1); // the sole pool holds all active stake
    long slotsPerKesPeriod = 129_600;

    // Optional transactions to forge into the first led block (one tx CBOR hex per line). Each is
    // spliced verbatim into the block body and validated by the adopting node (phase-1); drained
    // once forged (below), so later blocks are empty.
    List<BlockForge.RawTx> pending = loadPendingTxs(args.length > 5 ? args[5] : null);

    PoolKeys keys = PoolKeys.loadFrom(poolDir);
    SodiumVrf.KeyPair vrf = new SodiumVrf.KeyPair(keys.vrfVerificationKey(), keys.vrfSecretKey());

    Path dbDir = Files.createTempDirectory("cardano-bean-forge-serve");
    ChainDb chainDb = new ChainDb(new ImmutableDb(dbDir.resolve("immutable")), 2160);
    // The forge loop below runs forever, so on a graceful shutdown (SIGTERM/SIGINT) close
    // (flush + fsync) the chain DB (C-2) and delete the temp DB directory (which we would
    // otherwise leak, M-8).
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  chainDb.close();
                  deleteRecursively(dbDir);
                },
                "forge-shutdown"));
    ForgeLoop loop =
        new ForgeLoop(
            chainDb,
            vrf,
            keys.coldVerificationKey(),
            keys.opcert(),
            keys.kes(),
            slotsPerKesPeriod,
            9,
            0);

    // Wall-clock slot timing from the chain's genesis (a fresh relay peer derives the same nonce
    // and timing), 1-second slots (Shelley onward).
    SlotClock slotClock = new SlotClock(readSystemStart(poolDir), Duration.ofSeconds(1));
    ForgeService service = new ForgeService(loop, slotClock, () -> pending);

    // Also pull peers' mempool transactions over TxSubmission2 (logged), so a stock node that
    // submits a tx and announces it to us exercises our consumer end-to-end.
    LoggingTxConsumer txConsumer = new LoggingTxConsumer();
    try (RelayServer relay =
        new RelayServer(port, magic, new ChainDbChainReader(chainDb), txConsumer)) {
      relay.start();
      System.out.printf(
          "relay serving on port %d (magic %d); forging as the pool over wall-clock slots%n",
          port, magic);
      // The real-time forge loop: each slot, forge if the pool leads it (block 0 is the genesis
      // successor — prev_hash null), then sleep to the next slot's start. The relay serves the
      // growing chain to any peer (e.g. a stock cardano-node run as a relay).
      while (true) {
        // Sample wall-clock time once and pin the iteration to it: reading the clock separately for
        // the forge tick, the current slot, and the sleep target lets time advance between them and
        // drift across the slot boundary (M-8).
        Instant now = Instant.now();
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        service
            .tick(clock, epochNonce, sigma, f)
            .ifPresent(
                b -> {
                  int txCount = pending.size();
                  pending.clear(); // drained: the tx(s) are now in a block; later blocks are empty
                  System.out.printf(
                      "forged block %d at slot %d (%d tx), hash %s%n",
                      b.blockNo(), b.slot(), txCount, HexFormat.of().formatHex(b.hash()));
                });
        long slot = slotClock.currentSlot(clock);
        long sleepMs = Math.max(50, Duration.between(now, slotClock.startOf(slot + 1)).toMillis());
        Thread.sleep(sleepMs);
      }
    }
  }

  /**
   * Load transactions to forge: one standalone tx CBOR (hex) per non-blank, non-{@code #}-comment
   * line of {@code file} (none when {@code file} is null/blank). Each is decoded into its raw body /
   * witness / auxiliary parts ({@link ConwayTx#decodeTransaction}) for verbatim block inclusion.
   */
  private static List<BlockForge.RawTx> loadPendingTxs(String file) throws java.io.IOException {
    List<BlockForge.RawTx> txs = new ArrayList<>();
    if (file == null || file.isBlank()) {
      return txs;
    }
    for (String line : Files.readAllLines(Path.of(file.trim()))) {
      String hex = line.trim();
      if (hex.isEmpty() || hex.startsWith("#")) {
        continue;
      }
      ConwayTx.DecodedTransaction tx = ConwayTx.decodeTransaction(HexFormat.of().parseHex(hex));
      txs.add(
          new BlockForge.RawTx(tx.rawBody(), tx.rawWitnessSet(), tx.rawAuxiliaryData(), tx.valid()));
    }
    System.out.printf("loaded %d transaction(s) to forge from %s%n", txs.size(), file);
    return txs;
  }

  /** The chain's system start (UTC) from the sibling {@code shelley-genesis.json}. */
  private static Instant readSystemStart(Path poolDir) throws java.io.IOException {
    Path genesis = poolDir.getParent().getParent().resolve("shelley-genesis.json");
    Matcher m =
        Pattern.compile("\"systemStart\"\\s*:\\s*\"([^\"]+)\"").matcher(Files.readString(genesis));
    if (!m.find()) {
      throw new java.io.IOException("no systemStart in " + genesis);
    }
    return Instant.parse(m.group(1));
  }

  /** Best-effort recursive delete of the temp DB directory on shutdown (deepest paths first). */
  private static void deleteRecursively(Path dir) {
    try (var paths = Files.walk(dir)) {
      paths
          .sorted(Comparator.reverseOrder())
          .forEach(
              p -> {
                try {
                  Files.deleteIfExists(p);
                } catch (java.io.IOException ignored) {
                  // best-effort: we are shutting down
                }
              });
    } catch (java.io.IOException ignored) {
      // the directory may already be gone
    }
  }
}
