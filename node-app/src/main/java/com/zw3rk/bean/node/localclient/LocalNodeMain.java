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

import com.zw3rk.bean.ledger.conway.AdmissionMode;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.TxObserver;
import com.zw3rk.bean.network.protocols.localstatequery.LocalStateQueryHandler;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;

/**
 * Run cardano-bean as the local node a client such as {@code cardano-cli} talks to (milestone M4):
 * open a Unix-domain socket, serve the N2C handshake + LocalTxSubmission, and admit each submitted
 * transaction to a {@link Mempool}. This is the smallest useful N2C node — a relaxed mempool with
 * no ledger loaded — so a real {@code cardano-cli transaction submit --socket-path <socket>}
 * round-trips end-to-end (the inverse of the M3.5 block-adoption gate: here a stock client drives
 * us).
 *
 * <p>Usage: {@code LocalNodeMain [--socket <path>] [--magic <n>] [--admission-mode strict|lenient]}
 * (defaults {@code db/node.socket}, Preview magic {@code 2}, strict). It logs each accepted
 * transaction id and blocks until interrupted; the full node ({@code ForgeServeMain}) wires the
 * same {@link NodeToClientServer} alongside forging and N2N diffusion. {@code --admission-mode
 * lenient} additionally logs invalid/malformed submissions (the passive-observer door) instead of
 * dropping them — still never admitting them to the forge/diffuse set.
 */
public final class LocalNodeMain {

  private LocalNodeMain() {}

  /** Default mempool byte budget (4 MiB), matching cardano-node's default. */
  private static final long DEFAULT_MEMPOOL_BYTES = 4L << 20;

  /** The parsed command line. */
  record Options(Path socket, long magic, AdmissionMode admissionMode) {}

  /**
   * AD51: parse the options; a missing value or a non-numeric {@code --magic} is an argument error
   * ({@link IllegalArgumentException}), never an ArrayIndexOutOfBounds/NumberFormat crash.
   */
  static Options parseArgs(String[] args, AdmissionMode defaultMode) {
    Path socket = Path.of("db/node.socket");
    long magic = 2L; // Preview
    AdmissionMode admissionMode = defaultMode;
    for (int i = 0; i < args.length; i++) {
      String arg = args[i];
      switch (arg) {
        case "--socket", "--magic", "--admission-mode" -> {
          if (i + 1 >= args.length) {
            throw new IllegalArgumentException("missing value for " + arg);
          }
          String value = args[++i];
          switch (arg) {
            case "--socket" -> socket = Path.of(value);
            case "--magic" -> {
              try {
                magic = Long.parseLong(value);
              } catch (NumberFormatException e) {
                throw new IllegalArgumentException("--magic is not a number: " + value, e);
              }
            }
            default -> admissionMode = AdmissionMode.parse(value);
          }
        }
        default -> throw new IllegalArgumentException("unknown argument: " + arg);
      }
    }
    return new Options(socket, magic, admissionMode);
  }

  public static void main(String[] args) throws Exception {
    com.zw3rk.bean.node.NativeCrypto
        .requireLibsodiumEd25519(); // match cardano-node Ed25519 (CRY-1/POOLCRY-1)
    com.zw3rk.bean.node.NativeCrypto
        .installLibsodiumBlake2b(); // before any hashing latches BouncyCastle
    Options options;
    try {
      options = parseArgs(args, AdmissionMode.parse(System.getenv("BEAN_ADMISSION_MODE")));
    } catch (IllegalArgumentException bad) {
      System.err.println(bad.getMessage());
      System.err.println(
          "usage: LocalNodeMain [--socket <path>] [--magic <n>] [--admission-mode strict|lenient]");
      System.exit(2);
      return;
    }
    Path socket = options.socket();
    long magic = options.magic();
    AdmissionMode admissionMode = options.admissionMode();
    if (socket.getParent() != null) {
      Files.createDirectories(socket.getParent());
    }

    // A relaxed mempool: no ledger state, admit any decodable transaction with valid vkey witnesses
    // — enough for a local client to get a transaction accepted (then forged / diffused).
    Mempool mempool = Mempool.witnessesValid(DEFAULT_MEMPOOL_BYTES);
    mempool.setAdmissionMode(admissionMode);
    if (admissionMode == AdmissionMode.LENIENT) {
      // Observing mode: surface every invalid/malformed submission instead of dropping it silently
      // (still never admitting it to the forge/diffuse set).
      HexFormat h = HexFormat.of();
      mempool.observe(
          obs -> {
            if (obs.verdict() != TxObserver.Verdict.ACCEPTED) {
              System.out.printf(
                  "  ⚑ %-9s %s — %s%n",
                  obs.verdict(),
                  obs.txId().map(h::formatHex).orElse("<undecodable>"),
                  obs.reason());
            }
          });
    }

    // LocalStateQuery dispatcher: answer the node-level queries (system-start, era, tip) a fresh
    // node can serve from genesis; ledger-backed queries (pparams, UTxO) are added with a snapshot.
    LocalStateQueryHandler queryHandler = new LocalStateQueryDispatcher(magic);

    try (NodeToClientServer server = new NodeToClientServer(socket, magic, mempool, queryHandler)) {
      server.start();
      System.out.printf(
          "🫘 cardano-bean: serving N2C on %s (network magic %d) — point "
              + "`cardano-cli ... --socket-path %s` here%n",
          socket.toAbsolutePath(), magic, socket);

      // Report each transaction as it is admitted (so a live submit is visible), then idle.
      // Event-driven: block on the mempool's change signal (no 250ms poll); capture the version
      // before reading so a tx admitted between the read and the wait is not missed.
      HexFormat hex = HexFormat.of();
      java.util.Set<java.nio.ByteBuffer> reported = new java.util.HashSet<>();
      while (!Thread.currentThread().isInterrupted()) {
        long version = mempool.changeVersion();
        for (byte[] id : newlyAdmitted(reported, mempool.txIds())) {
          System.out.printf("  ✓ admitted tx %s%n", hex.formatHex(id));
        }
        mempool.awaitChange(version, java.time.Duration.ofSeconds(5));
      }
    }
  }

  /**
   * ZD186: the ids in {@code ids} not reported before, updating {@code reported}. Tracking ids
   * rather than a count keeps the report aligned when the mempool evicts a transaction (a count
   * cursor then skipped the next admissions and re-reported shifted ids). Ids no longer held are
   * forgotten so the set stays bounded by the mempool.
   */
  static List<byte[]> newlyAdmitted(
      java.util.Set<java.nio.ByteBuffer> reported, List<byte[]> ids) {
    java.util.Set<java.nio.ByteBuffer> held = new java.util.HashSet<>();
    List<byte[]> fresh = new java.util.ArrayList<>();
    for (byte[] id : ids) {
      java.nio.ByteBuffer key = java.nio.ByteBuffer.wrap(id.clone());
      held.add(key);
      if (reported.add(key)) {
        fresh.add(id);
      }
    }
    reported.retainAll(held);
    return fresh;
  }
}
