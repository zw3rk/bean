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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.consensus.ConsensusConstants;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.consensus.leios.LeiosEbTx;
import com.zw3rk.bean.consensus.leios.LeiosVotingKey;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.mux.Mux;
import com.zw3rk.bean.network.mux.MuxChannel;
import com.zw3rk.bean.network.mux.MuxException;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.Tip;
import com.zw3rk.bean.network.protocols.blockfetch.BlockFetchClient;
import com.zw3rk.bean.network.protocols.blockfetch.FetchedBlockVerifier;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncClient;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage;
import com.zw3rk.bean.network.protocols.chainsync.ChainSyncMessage.IntersectFound;
import com.zw3rk.bean.network.protocols.handshake.HandshakeResult;
import com.zw3rk.bean.network.protocols.handshake.PeerConnectionException;
import com.zw3rk.bean.network.protocols.handshake.PeerConnector;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveClient;
import com.zw3rk.bean.network.protocols.keepalive.KeepAliveRunner;
import com.zw3rk.bean.network.protocols.leios.LeiosResourceLimits.WireGeneration;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosFetch;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.network.protocols.leios.demo.DemoPoint;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyConsumer;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosNotifyWindow;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosOfferDiscipline;
import com.zw3rk.bean.network.protocols.leios.demo.LeiosRelayStore;
import com.zw3rk.bean.network.protocols.relay.RelayServer;
import com.zw3rk.bean.node.NativeCrypto;
import com.zw3rk.bean.node.relay.ChainDbChainReader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Run bean as a <b>follower of the live Ouroboros Leios testnet</b> (CIP-0164; M9.1) — the running
 * counterpart to the integration probes. Over one mux connection it follows the <b>RB chain</b>
 * (chain-sync forward → decode each Dijkstra/Leios ranking-block header → block-fetch → persist to
 * the {@link ChainDb}) <em>and</em> the <b>EB layer</b> (LeiosNotify offers/votes + LeiosFetch EB
 * bodies <em>and</em> EB transaction bodies). Reconnects with backoff; resumes from the chain
 * store's tip.
 *
 * <p><b>Mocked/throwaway demo wire</b> matching the prototype testnet (real BLS12-381 G1 votes,
 * trust-no-verify certs; see {@code lode/research/leios/testnet-wire.md}). It follows + persists
 * the chain, downloads EB bodies + their transaction bodies, and <b>attempts to decode</b> those
 * transactions ({@link LeiosEbTx}; participation Level 4), reporting their phase-1 content.
 * <b>NB:</b> the live <em>prototype</em>'s EB tx payloads <em>hash-verify</em> against the EB
 * references but do <em>not</em> parse as Conway transactions (observed {@code 0/N decoded}) — they
 * appear to be synthetic load, not real ledger txs — so the count is {@code 0/N} on the demo wire;
 * the decode (and the would-be apply) are correct for the real CIP/Dijkstra transactions. It does
 * <em>not</em> apply them to ledger state — that needs a magic-164 ledger snapshot (none exists) +
 * the Dijkstra validator. With {@code --listen <port>} it additionally <b>serves as a dial-able
 * Leios relay</b> (participation Level 1): inbound peers pull our followed RB chain
 * (ChainSync/BlockFetch) <em>and</em> the Leios layer (LeiosNotify/LeiosFetch) from a {@link
 * LeiosRelayStore} the follow keeps current. With {@code --vote-key <dir>} it additionally <b>casts
 * committee votes</b> (participation Level 2): on each validated EB it BLS-signs a {@link
 * LeiosVoteCaster} vote and diffuses it over LeiosNotify. (Real committee membership + {@code
 * --voter-id} are owner-gated — see {@code lode/plan/leios-participation.md}.) Usage:
 *
 * <pre>gradle :node-app:leiosFollow -PleiosArgs="[--host H] [--port P] [--magic N] [--db DIR] \
 *     [--listen PORT] [--wire w42] [--pool-id HEX --voter-id N] [--committee-pool-ids HEX,HEX,…] \
 *     [--vote-key DIR --voter-id N]"
 * </pre>
 *
 * <p>{@code --pool-id} (the pool's cold-key hash) is the testnet voter path — the BLS vote key is
 * derived from it (the prototype's scheme). {@code --committee-pool-ids} arms live-vote
 * verification (confirms the scheme against the live wire + reveals the voter_id↔pool mapping).
 * {@code --vote-key} is the CIP/standalone (loopback) path.
 */
public final class LeiosFollowMain {

  private static final System.Logger LOG = System.getLogger(LeiosFollowMain.class.getName());

  private LeiosFollowMain() {}

  /**
   * K-KPARAM residual: <b>mainnet's</b> k. This Leios follow tool takes {@code --magic} but no
   * genesis, so it cannot resolve magic-164's real k (108) the way {@link
   * com.zw3rk.bean.node.FullNodeMain} does via {@code SecurityParam}; its store's rollback
   * bound is 20× too loose. It is a diagnostic follower, never a producing node.
   */
  private static final int SECURITY_PARAM_K = ConsensusConstants.MAINNET_SECURITY_PARAM_K;

  private static final int KEEP_ALIVE_COOKIE = 0x1234;

  /**
   * One-shot diagnostic: dump the first EB tx that fails to decode, to learn the demo wire's form.
   */
  private static final java.util.concurrent.atomic.AtomicBoolean EB_TX_DUMPED =
      new java.util.concurrent.atomic.AtomicBoolean();

  /** {@code --wire w42}. Anything else is an operator error: the w36 wire is retired. */
  private static WireGeneration wireArg(String raw) {
    return switch (raw) {
      case "w42" -> WireGeneration.W42;
      default -> throw new IllegalArgumentException("--wire must be w42, not '" + raw + "'");
    };
  }

  public static void main(String[] args) throws Exception {
    NativeCrypto.installLibsodiumBlake2b(); // before any hashing latches BouncyCastle
    String host = "leios-node.play.dev.cardano.org";
    int port = 3001;
    long magic = 164L;
    Path dbDir = Path.of("db", "leios");
    int listenPort = 0; // 0 = follow only; >0 = also serve as a Leios relay
    Path voteKeyDir = null; // CIP/standalone vote key (loopback); --pool-id is the testnet path
    byte[] poolId = null; // our pool id (cold-key hash) — vote key is DERIVED from it (prototype)
    int voterId = 0; // our committee index (word16) — owner-supplied until the stake snapshot lands
    java.util.List<byte[]> committeePoolIds = new java.util.ArrayList<>(); // verify live votes
    // This diagnostic follower reads no genesis. It speaks W42 unless the operator names the
    // generation (only w42 remains).
    WireGeneration wire = WireGeneration.W42;
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--host" -> host = args[++i];
        case "--port" -> port = Integer.parseInt(args[++i]);
        case "--magic" -> magic = Long.parseLong(args[++i]);
        case "--db" -> dbDir = Path.of(args[++i]);
        case "--listen" -> listenPort = Integer.parseInt(args[++i]);
        case "--vote-key" -> voteKeyDir = Path.of(args[++i]);
        case "--pool-id" -> poolId = java.util.HexFormat.of().parseHex(args[++i]);
        case "--voter-id" -> voterId = Integer.parseInt(args[++i]);
        case "--committee-pool-ids" -> {
          for (String h : args[++i].split(",")) {
            if (!h.isBlank()) {
              committeePoolIds.add(java.util.HexFormat.of().parseHex(h.trim()));
            }
          }
        }
        case "--wire" -> wire = wireArg(args[++i]);
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    Files.createDirectories(dbDir);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dbDir.resolve("immutable")), SECURITY_PARAM_K);
    // Store-and-forward state: the EBs/txs/votes we follow, re-served to downstream peers (Level
    // 1). Votes are relayed under the rc-2026w47 window, as by the node (see relayStoreFor).
    LeiosRelayStore relayStore = relayStoreFor(chainDb);

    // Level 2: when a BLS voting key is given, cast a committee vote on each validated EB and
    // diffuse it over LeiosNotify (via the relay store). Real committee membership + the voter_id
    // are owner-gated (they derive from the magic-164 stake distribution bean does not track), so
    // voter_id is supplied explicitly here. Print our voting public key for on-chain registration.
    LeiosVoteCaster voteCaster = null;
    if (poolId != null) {
      // REFUSED. This path derived the voting key from the pool id (the prototype's
      // getLeiosCommittee scheme) and diffused the result onto the wire. Upstream deleted that
      // derivation: under w32 a seat holds the pool's REGISTERED leios_key, so a pool-id-derived
      // vote resolves to the wrong key and nothing on the network can verify it. Emitting such
      // votes is precisely what cost sixteen days of unverifiable voting, so this diagnostic
      // follower must not do it either — not voting is recoverable, voting wrongly is not.
      LOG.log(
          System.Logger.Level.WARNING,
          "🗳  --pool-id voting REFUSED: it derives the voting key from the pool id, a scheme the"
              + " network no longer implements. A vote needs the operator's registered leios_key;"
              + " run a real producer (--leios-produce) to vote. Following read-only.");
    } else if (voteKeyDir != null) {
      LeiosVotingKey key = LeiosVotingKey.loadFrom(voteKeyDir);
      voteCaster = new LeiosVoteCaster(key.secretKey(), voterId);
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🗳  Leios voter enabled (standalone key): voterId=%d, voting public key = %s",
              voterId, java.util.HexFormat.of().formatHex(voteCaster.publicKey())));
    }

    // (a) Live-vote verification: derive each candidate pool's voting key and check observed votes
    // —
    // confirms bean's vote scheme byte-exact against the live wire (no registration) + reveals the
    // voter_id ↔ pool mapping. Candidates come from --committee-pool-ids (+ our own --pool-id).
    LeiosVoteVerifier voteVerifier = LeiosVoteVerifier.of(committeePoolIds);
    if (!voteVerifier.isEmpty()) {
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "🔎 live-vote verification armed for %d candidate pool(s)",
              voteVerifier.candidateCount()));
    }
    AtomicBoolean running = new AtomicBoolean(true);
    Runtime.getRuntime()
        .addShutdownHook(
            new Thread(
                () -> {
                  running.set(false);
                  chainDb.close();
                },
                "leios-follow-shutdown"));

    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "🫘 cardano-bean: following the Leios testnet %s:%d (magic %d) — RB chain + EB layer",
            host, port, magic));

    // Level 1: when --listen is set, accept inbound peers and serve them our followed RB chain
    // (ChainDb) + the Leios layer (relayStore) — bean as a dial-able Leios relay.
    if (listenPort > 0) {
      RelayServer relay =
          new RelayServer(listenPort, magic, new ChainDbChainReader(chainDb))
              .leiosRelay(relayStore, wire);
      relay.start();
      Runtime.getRuntime().addShutdownHook(new Thread(relay::close, "leios-relay-shutdown"));
      LOG.log(
          System.Logger.Level.INFO,
          String.format(
              "📡 serving as a Leios relay on port %d (RB chain + EB layer)", relay.port()));
    }

    while (running.get()) {
      try {
        PeerConnector.Connected connected = PeerConnector.connect(host, port, 10_000, magic);
        try (Mux mux = connected.mux()) {
          HandshakeResult.Accepted accepted = connected.accepted();
          LOG.log(
              System.Logger.Level.INFO, "✓ handshake accepted — N2N version " + accepted.version());

          KeepAliveClient keepAlive = new KeepAliveClient(mux.channel(MiniProtocolId.KEEP_ALIVE));
          keepAlive.probe(KEEP_ALIVE_COOKIE);
          Thread.ofVirtual()
              .name("leios-keepalive")
              .start(
                  () ->
                      KeepAliveRunner.runPeriodic(
                          keepAlive, KEEP_ALIVE_COOKIE, 15_000, running::get, mux::close));

          // followRbChain establishes chain-sync first, then starts the EB layer (the relay
          // appears to
          // offer LeiosNotify only once ChainSync is established — the order the focused IT used).
          followRbChain(mux, chainDb, relayStore, voteCaster, voteVerifier, running, wire);
        }
      } catch (PeerConnectionException refused) {
        // A refused handshake is fatal for this tool (unlike a routine disconnect below) — stop
        // rather than reconnect-loop against a peer that will keep refusing us.
        LOG.log(System.Logger.Level.WARNING, "handshake refused: " + refused.result());
        break;
      } catch (RuntimeException disconnected) {
        LOG.log(System.Logger.Level.WARNING, "⚠ connection ended: " + disconnected.getMessage());
      }
      if (running.get()) {
        sleep(5_000);
        LOG.log(System.Logger.Level.INFO, "↻ reconnecting…");
      }
    }
  }

  /**
   * Follow the RB chain forward from our tip (or the relay's tip on a cold start), persisting each.
   */
  private static void followRbChain(
      Mux mux,
      ChainDb chainDb,
      LeiosRelayStore relayStore,
      LeiosVoteCaster voteCaster,
      LeiosVoteVerifier voteVerifier,
      AtomicBoolean running,
      WireGeneration wire) {
    ChainSyncClient cs = new ChainSyncClient(mux.channel(MiniProtocolId.CHAIN_SYNC));
    BlockFetchClient bf = new BlockFetchClient(mux.channel(MiniProtocolId.BLOCK_FETCH));

    Point resume = chainDb.tip().map(b -> Point.at(b.slotNo(), b.hash())).orElse(null);
    Tip tip = ((ChainSyncMessage.IntersectFound) cs.findIntersect(List.of(Point.ORIGIN))).tip();
    Point start = establishStart(cs::findIntersect, resume, tip);
    LOG.log(
        System.Logger.Level.INFO,
        String.format(
            "▶ following RB chain from slot %d (relay tip blockNo %d)",
            start.slotNo(), tip.blockNo()));
    cs.requestNext(); // initial RollBackward to the intersection

    // Respin vote binding: a vote signs the ANNOUNCING RB header hash, and an EB's announce slot
    // is the announcing RB's slot — so the followed chain's slot → header-hash map resolves an EB
    // offer back to the RB the vote must bind. Populated by the RollForward loop below, read by
    // the EB-layer vote cast (bounded: entries for old slots are never read again; the tool is a
    // diagnostic follower, so the map's growth over a session is acceptable).
    java.util.concurrent.ConcurrentHashMap<Long, byte[]> rbHashBySlot =
        new java.util.concurrent.ConcurrentHashMap<>();

    // Now that chain-sync is established, start the EB-layer consumers (LeiosNotify/Fetch),
    // depositing each verified EB/txs/vote into the relay store for onward serving (Level 1) and,
    // when a voting key is configured, casting + diffusing our own committee vote (Level 2).
    // This diagnostic follower reads no genesis. --wire selects the generation; the default is the
    // W42 LeiosNotify the live testnet runs.
    startEbLayer(mux, relayStore, voteCaster, voteVerifier, rbHashBySlot, running, wire);

    while (running.get()) {
      ChainSyncMessage msg = cs.requestNext();
      if (msg instanceof ChainSyncMessage.RollForward rf) {
        BlockHeader h = BlockHeader.decode(rf.header());
        if (h.eraIndex() != BlockHeader.DIJKSTRA_ERA && !h.isConway()) {
          LOG.log(System.Logger.Level.INFO, "  · skipping unparsed era " + h.eraIndex());
          continue;
        }
        rbHashBySlot.put(h.slot(), h.headerHash());
        Point point = Point.at(h.slot(), h.headerHash());
        List<byte[]> blocks = bf.fetchRange(point, point);
        if (blocks.size() != 1) {
          throw new ProtocolException(
              "block-fetch returned " + blocks.size() + " block(s) for Leios RB " + point);
        }
        // Store the BARE cardanoBlock arm only after it is bound to the ChainSync header. The
        // verifier accepts BlockFetch's #6.24(...) wrapper and returns the storage form.
        byte[] raw = FetchedBlockVerifier.verify(blocks.get(0), h, point).bareBlock();
        boolean stored =
            chainDb.addBlock(
                new ChainDb.Block(
                    h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), h.rawHeader(), raw));
        LOG.log(
            System.Logger.Level.INFO,
            String.format(
                "  ↳ RB blockNo=%d slot=%d %dB%s",
                h.blockNo(), h.slot(), raw.length, stored ? "" : " (not linked)"));
        // Decode the Dijkstra RB body: transactions + the on-chain Leios fields (announced EB /
        // certificate), and verify the body hash binds them to the header. This is the on-chain
        // link from the RB chain back to the off-chain EB layer.
        if (raw.length > 0) {
          try {
            DijkstraBlock rb = DijkstraBlock.decode(raw);
            LOG.log(
                System.Logger.Level.INFO,
                String.format(
                    "      ⊢ body: %d tx(s), leiosCert=%s perasCert=%s bodyHash=%s",
                    rb.transactionCount(),
                    rb.carriesLeiosCert(),
                    rb.carriesPerasCert(),
                    rb.bodyHashValid() ? "ok" : "MISMATCH"));
          } catch (RuntimeException badBody) {
            LOG.log(
                System.Logger.Level.INFO, "      ⚠ RB body decode failed: " + badBody.getMessage());
          }
        }
      } else if (msg instanceof ChainSyncMessage.RollBackward rb) {
        LOG.log(System.Logger.Level.INFO, "  ⟲ rollback to " + rb.point());
        applyRollback(chainDb, rb.point());
      }
    }
  }

  /**
   * Choose where chain-sync is anchored: our stored tip when the relay still knows it, else the
   * relay's current tip. Every accepted anchor is confirmed by an {@code IntersectFound}; a relay
   * that cannot serve the tip it just reported would otherwise leave chain-sync anchored at ORIGIN
   * and replay the whole chain from genesis (ZD181), so that case throws and the outer loop
   * reconnects.
   */
  static Point establishStart(
      java.util.function.Function<List<Point>, ChainSyncMessage> findIntersect,
      Point resume,
      Tip tip) {
    if (resume != null && findIntersect.apply(List.of(resume)) instanceof IntersectFound) {
      return resume;
    }
    // Cold start (or our tip was pruned): follow forward from the relay's current tip — we do not
    // replay pre-Dijkstra history (those eras are not decodable here).
    Point start = tip.point();
    if (!(findIntersect.apply(List.of(start)) instanceof IntersectFound)) {
      throw new ProtocolException("relay cannot intersect at the tip it reported: " + start);
    }
    return start;
  }

  /**
   * The follower's store-and-forward store, relaying votes as the node does (rc-2026w47,
   * ouroboros-consensus #2534): a vote goes downstream only while its announcing RB is among the
   * newest 8 blocks of the followed chain, once, and only with a signature that decodes as a G1
   * point in the subgroup. Unfiltered, this diagnostic tool re-relayed every vote it received and
   * so took part in a storm like any node.
   */
  static LeiosRelayStore relayStoreFor(ChainDb chainDb) {
    LeiosRelayStore store = new LeiosRelayStore();
    store.setVotable(
        LeiosChainVoteWindow.of(chainDb), com.zw3rk.bean.crypto.BlsVote::isSignaturePoint);
    return store;
  }

  /**
   * Apply a ChainSync {@code RollBackward} to the stored chain (ZD17): without it every later
   * ranking block fails to link after a relay fork switch and the follower stalls across
   * restarts. A rollback to our own tip (or to the origin on an empty store) is a no-op; a
   * target we cannot roll to (unknown or deeper than k) throws so the outer loop reconnects and
   * re-intersects from the stored tip instead of silently diverging.
   */
  static void applyRollback(ChainDb chainDb, Point target) {
    if (target.isOrigin()) {
      if (chainDb.tip().isPresent()) {
        throw new ProtocolException("relay rolled back to origin; stored chain is non-empty");
      }
      return;
    }
    if (chainDb.tip().filter(t -> java.util.Arrays.equals(t.hash(), target.hash())).isPresent()) {
      return;
    }
    if (!chainDb.rollbackTo(target.hash())) {
      throw new ProtocolException("cannot roll the stored chain back to " + target);
    }
  }

  /** Cap on distinct announcing-RB keys in the vote tally of this diagnostic follower (ZD182). */
  static final int MAX_VOTE_TALLY_KEYS = 4096;

  /** Cap on queued LeiosFetch jobs; a flooding relay's surplus offers are dropped (AD45). */
  static final int MAX_FETCH_QUEUE = 1024;

  private static final java.util.concurrent.atomic.LongAdder FETCH_QUEUE_DROPPED =
      new java.util.concurrent.atomic.LongAdder();

  /** Offers dropped because the fetch queue was full (AD45). */
  static long fetchQueueDropped() {
    return FETCH_QUEUE_DROPPED.sum();
  }

  /** Queue a fetch job; a full queue drops it (counted, never blocks the notify thread). AD45. */
  static boolean enqueueFetch(LinkedBlockingQueue<FetchJob> queue, FetchJob job) {
    if (queue.offer(job)) {
      return true;
    }
    if (FETCH_QUEUE_DROPPED.sum() % 1000 == 0) {
      LOG.log(System.Logger.Level.WARNING, "[leios-notify] fetch queue full; dropping offers");
    }
    FETCH_QUEUE_DROPPED.increment();
    return false;
  }

  /** Count a vote for {@code rbKey}; a new key beyond the cap is not tracked (remote-fed map). */
  static void tallyVote(
      java.util.concurrent.ConcurrentHashMap<String, Integer> tally, String rbKey) {
    if (tally.size() < MAX_VOTE_TALLY_KEYS || tally.containsKey(rbKey)) {
      tally.merge(rbKey, 1, Integer::sum);
    }
  }

  /**
   * Number of {@code txs} whose Blake2b-256 equals the EB reference at the same index. A reply
   * with more bodies than the EB has references counts the surplus as unverified rather than
   * throwing (ZD183).
   */
  static int countVerified(List<byte[]> txs, List<byte[]> refHashes) {
    int verified = 0;
    for (int i = 0; i < txs.size() && i < refHashes.size(); i++) {
      if (java.util.Arrays.equals(Blake2b.hash256(txs.get(i)), refHashes.get(i))) {
        verified++;
      }
    }
    return verified;
  }

  /**
   * A queued LeiosFetch job: fetch the EB body, and (when {@code wantTxs}) its transaction bodies.
   */
  record FetchJob(DemoPoint point, boolean wantTxs) {}

  /**
   * Follow the EB layer: log LeiosNotify offers/votes and download via LeiosFetch. A {@code
   * BlockOffer} (key 2) enqueues an EB-body fetch; a {@code BlockTxsOffer} (key 3) enqueues a
   * tx-body fetch — the relay only serves {@code BlockTxs} for an EB it has <em>offered txs</em>
   * for (the offer-driven {@code missingEbTxs} flow; verified live against the testnet).
   */
  private static void startEbLayer(
      Mux mux,
      LeiosRelayStore relayStore,
      LeiosVoteCaster voteCaster,
      LeiosVoteVerifier voteVerifier,
      java.util.concurrent.ConcurrentHashMap<Long, byte[]> rbHashBySlot,
      AtomicBoolean running,
      WireGeneration wire) {
    LinkedBlockingQueue<FetchJob> toFetch = new LinkedBlockingQueue<>();
    // Tally committee votes per announcing-RB hash (the respin vote binding; real BLS12-381 G1 —
    // here we only track + forward, quorum/cert assembly is the producer service's job).
    java.util.concurrent.ConcurrentHashMap<String, Integer> votesByRb =
        new java.util.concurrent.ConcurrentHashMap<>();

    Thread.ofVirtual()
        .name("leios-notify")
        .start(
            () -> {
              MuxChannel notify = mux.channel(DemoLeiosNotify.MINI_PROTOCOL_ID);
              LOG.log(System.Logger.Level.INFO, "  · EB-layer: LeiosNotify(18) consumer started");
              try {
                consumeNotify(notify, wire, running, toFetch, votesByRb, voteVerifier, relayStore);
              } catch (MuxException closed) {
                // connection ended — the outer loop reconnects
              } catch (Throwable t) {
                LOG.log(System.Logger.Level.WARNING, "[leios-notify] stopped: " + t);
                // AD46: the EB layer is dead; end the connection so the outer loop reconnects
                // instead of following the RB chain alone until an unrelated error.
                try {
                  mux.close();
                } catch (RuntimeException ignored) {
                  // already closing
                }
              }
            });

    Thread.ofVirtual()
        .name("leios-fetch")
        .start(
            () -> {
              MuxChannel fetch = mux.channel(DemoLeiosFetch.MINI_PROTOCOL_ID);
              try {
                while (running.get()) {
                  FetchJob job = toFetch.poll(2, TimeUnit.SECONDS);
                  if (job == null) {
                    continue;
                  }
                  DemoPoint p = job.point();
                  fetch.send(new DemoLeiosFetch.BlockRequest(p).encode(wire));
                  if (!(DemoLeiosFetch.decode(fetch.receiveItem(), wire)
                      instanceof DemoLeiosFetch.Block eb)) {
                    continue;
                  }
                  // Verify the EB body integrity: bean's Blake2b256 over the verbatim eb bytes must
                  // match the ebHash the relay addressed it by (byte-exact compatibility).
                  boolean hashOk = java.util.Arrays.equals(eb.computeEbHash(), p.ebHash());
                  LOG.log(
                      System.Logger.Level.INFO,
                      String.format(
                          "  ⤓ fetched EB slot=%d: %d tx refs, %d B (hash %s)",
                          p.slot(),
                          eb.references().size(),
                          eb.totalTxBytes(),
                          hashOk ? "ok" : "MISMATCH"));
                  // Store-and-forward (relay): only re-serve EBs that are byte-exact (hash back to
                  // the offered point) — never propagate a corrupt body downstream.
                  if (hashOk) {
                    relayStore.putEb(p, eb);
                    // Level 2 (respin): a vote binds the ANNOUNCING RB header hash — the RB at the
                    // EB's announce slot on the followed chain (pointSlotNo IS the announcer's
                    // slot upstream). Cast our committee vote (at most once per RB) and diffuse it
                    // over LeiosNotify once the RB is known; skipped when the follow has not yet
                    // delivered that header. NB: the full tip==announcer/window policy lives in
                    // the producer service; this diagnostic follower votes on availability.
                    byte[] announcingRb = rbHashBySlot.get(p.slot());
                    if (voteCaster != null && announcingRb != null) {
                      voteCaster
                          .castFor(announcingRb)
                          .ifPresent(
                              v -> {
                                // Our own vote: the OwnVoteDelivery overload bypasses the
                                // relay filter (no seat check against a peer's forgery).
                                relayStore.putVotes(List.of(v), Runnable::run);
                                LOG.log(
                                    System.Logger.Level.INFO,
                                    String.format(
                                        "  🗳 cast + diffused vote for RB slot=%d voterId=%d",
                                        p.slot(), voteCaster.voterId()));
                              });
                    } else if (voteCaster != null) {
                      LOG.log(
                          System.Logger.Level.INFO,
                          String.format(
                              "  🗳 · vote skipped: announcing RB for slot %d not yet followed",
                              p.slot()));
                    }
                  }
                  // For a tx-offered EB, pull the actual tx bodies for (up to) the first 64 refs.
                  int want = Math.min(eb.references().size(), 64);
                  if (job.wantTxs() && want > 0) {
                    fetch.send(
                        new DemoLeiosFetch.BlockTxsRequest(p, DemoLeiosFetch.selectFirst(want))
                            .encode(wire));
                    if (DemoLeiosFetch.decode(fetch.receiveItem(), wire)
                        instanceof DemoLeiosFetch.BlockTxs txs) {
                      long bytes = txs.txs().stream().mapToLong(t -> t.length).sum();
                      // Verify-before-apply: each tx hashes (Blake2b256 of its full bytes — IOG's
                      // tx_hash convention) to its EB reference (selectFirst preserves index
                      // order).
                      int verified =
                          countVerified(
                              txs.txs(),
                              eb.references().stream()
                                  .map(DemoLeiosFetch.TxRef::txHash)
                                  .toList());
                      // Store-and-forward (relay): only re-serve a tx set that fully hash-verifies
                      // against the (byte-exact) EB's references, so the indices we serve
                      // downstream
                      // are exactly the references the EB binds.
                      if (hashOk && verified == txs.txs().size()) {
                        relayStore.putTxs(p, txs.txs());
                      }
                      LOG.log(
                          System.Logger.Level.INFO,
                          String.format(
                              "    ⤓ EB tx bodies: %d/%d txs, %d B (%d/%d hash-verified)",
                              txs.txs().size(), want, bytes, verified, txs.txs().size()));
                      // Level 4: read (decode) the EB's transactions — they are standalone Conway
                      // txs — and summarise their phase-1 content. Applying them to ledger state is
                      // gated on a magic-164 ledger snapshot + the Dijkstra validator (see
                      // LeiosEbTx); here we prove bean can decode the live EB layer's transactions.
                      int decoded = 0;
                      long ins = 0;
                      long outs = 0;
                      long fees = 0;
                      for (byte[] txBytes : txs.txs()) {
                        try {
                          LeiosEbTx.Info info = LeiosEbTx.inspect(txBytes);
                          decoded++;
                          ins += info.inputs();
                          outs += info.outputs();
                          fees += info.fee();
                        } catch (RuntimeException notConway) {
                          // a non-Conway-shaped EB tx — count it, do not abort the batch.
                          // One-shot diagnostic dump to learn what the demo wire's tx bytes are.
                          if (EB_TX_DUMPED.compareAndSet(false, true)) {
                            int show = Math.min(160, txBytes.length);
                            LOG.log(
                                System.Logger.Level.INFO,
                                String.format(
                                    "    🔬 EB tx decode failed (%s): %d bytes; hex[0..%d]=%s",
                                    notConway.getMessage(),
                                    txBytes.length,
                                    show,
                                    java.util.HexFormat.of()
                                        .formatHex(java.util.Arrays.copyOf(txBytes, show))));
                          }
                        }
                      }
                      LOG.log(
                          System.Logger.Level.INFO,
                          String.format(
                              "    ⊢ EB txs decoded: %d/%d (%d in, %d out, %d lovelace fees)",
                              decoded, txs.txs().size(), ins, outs, fees));
                    }
                  }
                }
              } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
              } catch (MuxException closed) {
                // connection ended — the outer loop reconnects
              }
            });
  }

  /**
   * The EB layer's LeiosNotify consumer: request, log and route each notification until {@code
   * running} goes false (or, under W36, the producer sends {@code Done}). Offers become {@link
   * FetchJob}s, votes are tallied, checked against {@code voteVerifier} and forwarded to {@code
   * relayStore}. Speaks {@code wire}'s LeiosNotify ({@link LeiosNotifyConsumer}): under {@link
   * WireGeneration#W41} a {@code MsgDone} without our {@code MsgQuit}, or a {@code MsgCanceled}
   * before it, throws, and a stop ends the protocol with {@code MsgQuit} → {@code MsgDone}.
   */
  static void consumeNotify(
      MuxChannel notify,
      WireGeneration wire,
      AtomicBoolean running,
      LinkedBlockingQueue<FetchJob> toFetch,
      java.util.concurrent.ConcurrentHashMap<String, Integer> votesByRb,
      LeiosVoteVerifier voteVerifier,
      LeiosRelayStore relayStore) {
    // One call is one connection: its offer state lives here. This diagnostic follower keeps no
    // immutable tip, so the too-old rule is not applied.
    LeiosOfferDiscipline.Receiver offers =
        new LeiosOfferDiscipline.Receiver(LeiosOfferDiscipline.ORIGIN);
    // One call is one connection: so is its request window (LeiosNotifyWindow).
    LeiosNotifyWindow window = LeiosNotifyWindow.forConnection("follow", notify.mux().peerLabel());
    try {
      consumeNotify(
          notify, wire, running, toFetch, votesByRb, voteVerifier, relayStore, offers, window);
    } finally {
      window.close();
    }
  }

  private static void consumeNotify(
      MuxChannel notify,
      WireGeneration wire,
      AtomicBoolean running,
      LinkedBlockingQueue<FetchJob> toFetch,
      java.util.concurrent.ConcurrentHashMap<String, Integer> votesByRb,
      LeiosVoteVerifier voteVerifier,
      LeiosRelayStore relayStore,
      LeiosOfferDiscipline.Receiver offers,
      LeiosNotifyWindow window) {
    while (running.get()) {
      DemoLeiosNotify message =
          LeiosNotifyConsumer.reply(window.receive(notify, wire), wire, offers);
      window.observe(message);
      switch (message) {
        case DemoLeiosNotify.BlockOffer o -> {
          LOG.log(
              System.Logger.Level.INFO,
              String.format("  ⊕ EB offer slot=%d size=%d", o.point().slot(), o.ebSize()));
          enqueueFetch(toFetch, new FetchJob(o.point(), false));
        }
        case DemoLeiosNotify.BlockTxsOffer to -> {
          LOG.log(
              System.Logger.Level.INFO,
              String.format("  ⊞ EB tx-offer slot=%d", to.point().slot()));
          enqueueFetch(toFetch, new FetchJob(to.point(), true));
        }
        case DemoLeiosNotify.Votes v -> {
          for (DemoLeiosNotify.Vote vote : v.votes()) {
            tallyVote(votesByRb, hex(vote.rbHash()));
            // (a) Confirm the scheme against the live wire: a candidate pool whose DERIVED voting
            // key verifies this vote (over the respin 34-byte 0x5820‖rbHash preimage) proves bean
            // signs exactly as the network does (and reveals which pool owns this voter_id).
            if (!voteVerifier.isEmpty()) {
              voteVerifier
                  .whichPool(vote.rbHash(), vote.signature())
                  .ifPresentOrElse(
                      pool ->
                          LOG.log(
                              System.Logger.Level.INFO,
                              String.format(
                                  "  🔎 ✓ live vote voterId=%d verified — scheme matches; pool=%s",
                                  vote.voterId(), hex(pool))),
                      () ->
                          LOG.log(
                              System.Logger.Level.INFO,
                              String.format(
                                  "  🔎 · live vote voterId=%d not matched by any candidate pool",
                                  vote.voterId())));
            }
          }
          relayStore.putVotes(v.votes()); // forward to downstream peers (relay)
          LOG.log(
              System.Logger.Level.INFO,
              String.format("  ✎ %d vote(s) over %d RB(s)", v.votes().size(), votesByRb.size()));
        }
        case DemoLeiosNotify.Done ignored -> {
          // W36 only: under W41 a Done without our MsgQuit does not reach here.
          LOG.log(System.Logger.Level.INFO, "  · EB-layer: LeiosNotify producer sent Done");
          return;
        }
        default -> {
          /* announcement */
        }
      }
    }
    window.quit(notify, wire);
  }

  private static String hex(byte[] b) {
    return java.util.HexFormat.of().formatHex(b);
  }

  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
