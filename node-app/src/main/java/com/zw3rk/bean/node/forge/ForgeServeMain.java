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

import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.SlotClock;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.PraosParams;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.localclient.NodeToClientServer;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.node.relay.MempoolTxConsumer;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * The M3.5 cross-check driver: forge a genesis-successor block <em>as a real pool</em> (keys loaded
 * from cardano-cli files via {@link PoolKeys}) and serve it over Node-to-Node, so a stock
 * cardano-node — run as a relay peering with us — can sync, validate and adopt it. That adoption is
 * the acceptance gate: byte-exact interop of our KES signature, VRF cert, header_body and leader
 * election against the real ledger.
 *
 * <p>Args: {@code <pool-keys-dir> <epoch-nonce-hex> [port] [testnet-magic] [activeSlotsCoeff-den]
 * [tx-file] [n2c-socket]}. k, f and the KES bounds are read from {@code
 * <pool-keys-dir>/../../shelley-genesis.json}; {@code activeSlotsCoeff-den}, when given, must agree
 * with it. The epoch nonce is the genesis epoch's (from {@code cardano-cli query protocol-state});
 * a fresh relay node on the same genesis computes the same nonce. Forges block 0 (prev_hash null,
 * the genesis successor) at the first slot the pool leads, then serves it.
 *
 * <p>Beyond the M3.5 cross-check it now runs a shared {@link Mempool}: peers' transactions arrive
 * over N2N TxSubmission2 and a local client's (e.g. {@code cardano-cli transaction submit
 * --socket-path}) over the N2C {@link NodeToClientServer} on {@code n2c-socket}; the forge draws
 * each block's transactions from the mempool. So submitting via cardano-cli through cardano-bean
 * results in a forged block carrying the transaction.
 */
public final class ForgeServeMain {

  private static final System.Logger LOG = System.getLogger(ForgeServeMain.class.getName());

  private ForgeServeMain() {}

  /** Default mempool byte budget (4 MiB). */
  private static final long DEFAULT_MEMPOOL_BYTES = 4L << 20;

  /**
   * The {@code protocol_version} <b>major</b> to stamp into forged headers when none is configured
   * — the Conway devnet bootstrap protocol (9), used by the M3.5 genesis-successor cross-check.
   * Unlike the {@link BlockForge#BEAN_PROTOCOL_MINOR minor} (a bean fingerprint), the major
   * is <em>chain-specific</em> and must equal the network's enacted protocol major or the block is
   * rejected (obsolete-node check). On a real network forging on top of an existing chain, the
   * major must come from the loaded snapshot's enacted protocol parameters ({@code
   * Enact.protocolVersionOf}); this constant is only the genesis-devnet default.
   */
  public static final int DEFAULT_FORGE_PROTOCOL_MAJOR = 9;

  /** System property to override {@link #DEFAULT_FORGE_PROTOCOL_MAJOR} per network. */
  public static final String FORGE_PROTOCOL_MAJOR_PROP = "cardano.bean.forge.protocol-major";

  /**
   * The protocol-version major to forge at: {@code -D}{@value #FORGE_PROTOCOL_MAJOR_PROP} if set
   * (e.g. for Preview/Preprod/mainnet, whose enacted major differs from the devnet default),
   * otherwise {@link #DEFAULT_FORGE_PROTOCOL_MAJOR}. Shared by the full node's {@code --producer}.
   */
  public static int forgeProtocolMajor() {
    return Integer.getInteger(FORGE_PROTOCOL_MAJOR_PROP, DEFAULT_FORGE_PROTOCOL_MAJOR);
  }

  public static void main(String[] args) throws Exception {
    com.zw3rk.bean.node.NativeCrypto
        .requireLibsodiumEd25519(); // match cardano-node Ed25519 (CRY-1/POOLCRY-1)
    com.zw3rk.bean.node.NativeCrypto
        .installLibsodiumBlake2b(); // before any hashing latches BouncyCastle
    // A producer cannot forge without a VRF and there is no pure-JVM fallback, so refuse to start
    // rather than fail at the first elected slot (ADR-0003/ADR-0008).
    com.zw3rk.bean.node.NativeCrypto.requireLibsodiumVrf();
    if (args.length < 2) {
      LOG.log(
          System.Logger.Level.WARNING,
          "usage: ForgeServeMain <pool-keys-dir> <epoch-nonce-hex> [port=4001] [magic=42]"
              + " [f-den, a cross-check: f comes from the genesis] [tx-file]"
              + " [n2c-socket=db/node.socket]");
      System.exit(2);
    }
    Path poolDir = Path.of(args[0]);
    byte[] epochNonce = HexFormat.of().parseHex(args[1].trim());
    int port = args.length > 2 ? Integer.parseInt(args[2]) : 4001;
    long magic = args.length > 3 ? Long.parseLong(args[3]) : 42L;
    // KGP-RESIDUE: k, f and the KES bounds come from the devnet's shelley-genesis (the sibling
    // file the system start is read from), never from compiled mainnet constants.
    PraosParams praos =
        praosFromGenesis(
            siblingGenesis(poolDir),
            magic,
            args.length > 4 ? OptionalLong.of(Long.parseLong(args[4])) : OptionalLong.empty());
    Ratio f = praos.activeSlotCoeff();
    Ratio sigma = Ratio.of(1, 1); // the sole pool holds all active stake

    // The shared mempool: seeded from the optional tx-file (one standalone tx CBOR hex per line),
    // fed by N2N TxSubmission2 (peers) and N2C LocalTxSubmission (cardano-cli), and drained by the
    // forge. A genesis-successor/devnet node has no ledger loaded, so it admits on decode + witness
    // validity.
    Mempool mempool = Mempool.witnessesValid(DEFAULT_MEMPOOL_BYTES);
    seedMempool(mempool, args.length > 5 ? args[5] : null);
    Path n2cSocket = Path.of(args.length > 6 ? args[6] : "db/node.socket");

    PoolKeys keys = PoolKeys.loadForForging(poolDir); // C-KESOC: kes.skey must match the op-cert
    Vrf.KeyPair vrf = new Vrf.KeyPair(keys.vrfVerificationKey(), keys.vrfSecretKey());

    Path dbDir = Files.createTempDirectory("cardano-bean-forge-serve");
    ChainDb chainDb =
        new ChainDb(new ImmutableDb(dbDir.resolve("immutable")), praos.securityParam());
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
    // The genesis maxKESEvolutions the network enforces on operational certificates — the forge
    // must stop at this bound, not the KES scheme's structural 64, or it would produce a block the
    // network rejects as KESAfterEndOCERT near KES end-of-life (CONS-7, C-KESGEN).
    ForgeLoop loop =
        new ForgeLoop(
            chainDb,
            vrf,
            keys.coldVerificationKey(),
            keys.opcert(),
            keys.kes(),
            praos.slotsPerKesPeriod(),
            praos.maxKesEvolutions(),
            // protocol_version: the major is chain-specific (devnet default, overridable per
            // network via the system property; on a real network it must equal the enacted
            // major). The minor is bean's producer fingerprint (default 67, overridable). See
            // forgeProtocolMajor + BlockForge.protocolMinor.
            forgeProtocolMajor(),
            BlockForge.protocolMinor());
    // #169 (Lat-1) opportunistic announce: publish each forged block into a lock-free fast-path
    // buffer the RelayServer's reader consults FIRST, so a peer parked at our tip is rolled the
    // header forward at forge-time (byte-identical to the ChainDB serve).
    com.zw3rk.bean.network.protocols.PendingHeaderBuffer announceBuffer =
        new com.zw3rk.bean.network.protocols.PendingHeaderBuffer();
    loop.setAnnounceBuffer(announceBuffer);

    // Wall-clock slot timing from the chain's genesis (a fresh relay peer derives the same nonce
    // and timing). ZD74: the slot length is the genesis's own (a devnet need not use 1 s slots).
    SlotClock slotClock =
        new SlotClock(
            readSystemStart(poolDir), slotLengthFromGenesis(siblingGenesis(poolDir)));
    // The forge draws block transactions from the mempool; remember exactly what each forge took so
    // those — and only those — are drained once the block is built (a tx that arrives mid-forge
    // stays for the next block).
    AtomicReference<List<Mempool.Tx>> forged = new AtomicReference<>(List.of());
    ForgeService service =
        new ForgeService(
            loop,
            slotClock,
            () -> {
              List<Mempool.Tx> snapshot = mempool.snapshot();
              forged.set(snapshot);
              return snapshot.stream().flatMap(t -> t.toRawTx().stream()).toList();
            });

    // Pull peers' mempool transactions over N2N TxSubmission2 into the same mempool, and expose a
    // Node-to-Client socket so a local client (cardano-cli) can submit transactions to forge.
    MempoolTxConsumer txConsumer = new MempoolTxConsumer(mempool);
    Files.createDirectories(n2cSocket.toAbsolutePath().getParent());
    try (RelayServer relay =
            new RelayServer(
                    port, magic, new ChainDbChainReader(chainDb, false, announceBuffer), txConsumer)
                // Task #26: same empty-store Leios wiring as a light relay or observer — a v16
                // leios
                // peer dialing this dev-forge relay must get a protocol-legal held-open
                // Notify(18)/Fetch(19) instead of an un-serviced protocol.
                // lode/plan/relay-leios-notify-fetch-serving.md
                .leiosRelay(new LeiosRelayStore());
        NodeToClientServer localClient = new NodeToClientServer(n2cSocket, magic, mempool)) {
      relay.start();
      localClient.start();
      System.out.printf(
          "relay on port %d, N2C socket %s (magic %d); forging as the pool over wall-clock slots%n",
          port, n2cSocket, magic);
      // The real-time forge loop: each slot, forge if the pool leads it (block 0 is the genesis
      // successor — prev_hash null), then sleep to the next slot's start. The relay serves the
      // growing chain to any peer (e.g. a stock cardano-node run as a relay).
      while (true) {
        // Sample wall-clock time once and pin the iteration to it: reading the clock separately for
        // the forge tick, the current slot, and the sleep target lets time advance between them and
        // drift across the slot boundary (M-8).
        Instant now = Instant.now();
        Clock clock = Clock.fixed(now, ZoneOffset.UTC);
        // POOL-9: do NOT hold the mempool monitor across the forge's VRF/KES/assembly — that
        // stalled
        // admission and diffusion for the whole forge tick. The forged bytes are deterministic from
        // the snapshot the pendingTxs supplier captured (mempool.snapshot() is itself
        // synchronized),
        // and the drain removes exactly that snapshotted set (mempool.remove() is synchronized), so
        // the snapshot-then-drain stays precise without an outer lock: a tx admitted during the
        // forge
        // is neither in this block nor removed, so it simply waits for the next one. The forge loop
        // is the mempool's only remover, so there is no competing drain to race.
        service
            .tick(clock, epochNonce, sigma, f)
            .ifPresent(
                b -> {
                  List<Mempool.Tx> included = forged.get();
                  // Drain exactly the transactions this block carried, so they are not re-forged.
                  mempool.remove(
                      included.stream().map(t -> t.transaction().txId()).toList(), b.slot());
                  System.out.printf(
                      "forged block %d at slot %d (%d tx), hash %s%n",
                      b.blockNo(), b.slot(), included.size(), HexFormat.of().formatHex(b.hash()));
                });
        Thread.sleep(sleepMillisToNextSlot(slotClock, slotClock.currentSlot(clock), Instant.now()));
      }
    }
  }

  /**
   * Seed the mempool from a tx-file: one standalone tx CBOR (hex) per non-blank, non-{@code #} line
   * of {@code file} (none when {@code file} is null/blank), each admitted to the mempool so it is
   * forged like any submitted transaction.
   */
  private static void seedMempool(Mempool mempool, String file) throws java.io.IOException {
    if (file == null || file.isBlank()) {
      return;
    }
    int seeded = 0;
    for (String line : Files.readAllLines(Path.of(file.trim()))) {
      String hex = line.trim();
      if (hex.isEmpty() || hex.startsWith("#")) {
        continue;
      }
      if (mempool.admit(HexFormat.of().parseHex(hex)) instanceof Mempool.Accepted) {
        seeded++;
      }
    }
    System.out.printf("seeded %d transaction(s) into the mempool from %s%n", seeded, file);
  }

  /** The devnet genesis: {@code <pool-keys-dir>/../../shelley-genesis.json}. */
  static Path siblingGenesis(Path poolDir) {
    return poolDir.toAbsolutePath().getParent().getParent().resolve("shelley-genesis.json");
  }

  /**
   * Resolve the devnet's Praos constants from its genesis (KGP-RESIDUE, K-KPARAM).
   *
   * <p>The harness used to forge with mainnet's k = 2160, {@code slotsPerKESPeriod} 129 600 and
   * {@code maxKESEvolutions} 62, and with f from an argument. On a devnet with other values it
   * signed blocks that every other node rejects. It already required the sibling genesis for the
   * system start, so it now reads its constants from the same file instead of taking a second
   * argument. There is no fallback: a missing or unreadable genesis refuses the start, as {@code
   * SecurityParam} does for the node.
   *
   * @param fDenominatorArg the legacy {@code [f-den]} argument, if given. Existing invocations
   *     still parse, but the value is only a cross-check now: one that contradicts the genesis
   *     refuses the start, because with two values of f the forge elects itself on slots that every
   *     validator rejects
   * @throws java.io.IOException when the genesis cannot be read
   * @throws IllegalStateException when the genesis is invalid or contradicts {@code [f-den]}
   */
  static PraosParams praosFromGenesis(Path genesis, long magic, OptionalLong fDenominatorArg)
      throws java.io.IOException {
    PraosParams praos =
        PraosParams.resolve(magic, Optional.of(ShelleyGenesis.parse(Files.readString(genesis))));
    if (fDenominatorArg.isPresent()) {
      praos.requireSameActiveSlotCoeff(
          Ratio.of(1, fDenominatorArg.getAsLong()), "the ForgeServeMain [f-den] argument");
    }
    return praos;
  }

  /** The slot length from {@code genesis} (ZD74); no fallback, as for the other constants. */
  static Duration slotLengthFromGenesis(Path genesis) throws java.io.IOException {
    return Duration.ofMillis(ShelleyGenesis.parse(Files.readString(genesis)).slotLengthMillis());
  }

  /**
   * Milliseconds to sleep, measured from {@code after} (the instant the forge tick FINISHED), until
   * the start of the slot after {@code slot} (ZD177). Measuring from the iteration's start instead
   * slept a whole slot from before the tick, so every slot was entered one tick late and a tick of
   * a slot or more skipped the next slot. At least 1 ms.
   */
  static long sleepMillisToNextSlot(SlotClock slotClock, long slot, Instant after) {
    return Math.max(1, Duration.between(after, slotClock.startOf(slot + 1)).toMillis());
  }

  /** The chain's system start (UTC) from the sibling {@code shelley-genesis.json}. */
  private static Instant readSystemStart(Path poolDir) throws java.io.IOException {
    Path genesis = siblingGenesis(poolDir);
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
