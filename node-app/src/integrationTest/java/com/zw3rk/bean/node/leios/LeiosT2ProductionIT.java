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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.consensus.leios.EbCertVerifier;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosStakeLoader;
import com.zw3rk.bean.consensus.leios.LeiosVotingLoop;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.mux.MiniProtocolId;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosBlockNotify;
import com.zw3rk.bean.network.protocols.leios.LeiosBlockNotifyClient;
import com.zw3rk.bean.network.protocols.leios.LeiosBlockNotifyServer;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import com.zw3rk.bean.network.protocols.leios.LeiosFetch;
import com.zw3rk.bean.network.protocols.leios.LeiosFetchClient;
import com.zw3rk.bean.network.protocols.leios.LeiosFetchServer;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.math.BigInteger;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The <b>M9 T2 acceptance gate</b> — the full Leios EB → vote → certificate → on-chain RB loop,
 * synthesized offline (the project's "synthesize soaks" directive) with <b>3 simulated beans</b> as
 * the committee. No live devnet is required; a live multi-bean run (magic-42) is the operational
 * confirmation but is owner-gated.
 *
 * <p>The loop, end to end:
 *
 * <ol>
 *   <li><b>T2.2</b> build the Fait-Accompli committee + key registry from the 3 beans' stake +
 *       voting keys ({@link LeiosStakeLoader});
 *   <li><b>T2.1</b> bean A forges an EB from its mempool ({@link LeiosProducerNotifier}) and
 *       publishes it into a {@link LeiosProducerStore};
 *   <li><b>T2.3</b> beans B and C receive the EB announcement and fetch the EB body
 *       byte-identically over a real loopback mux (LeiosBlockNotify + LeiosFetch);
 *   <li><b>T2.4</b> every committee bean votes for the fetched EB after the equivocation window
 *       ({@link LeiosVotingLoop}); each vote verifies under {@link BlsVote};
 *   <li><b>T2.5</b> the votes are aggregated ({@link LeiosCertificateAggregator}); a quorum (τ=3/4)
 *       finalizes a {@link LeiosCertificate};
 *   <li><b>T2.6</b> bean A forges a Dijkstra ranking block embedding that certificate (body segment
 *       4); the body hash binds it and {@link EbCertVerifier} accepts the on-chain cert.
 * </ol>
 */
final class LeiosT2ProductionIT {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;

  /** One simulated bean: its pool id, BLS voting secret key, and the derived public key. */
  private record Bean(byte[] poolId, BigInteger sk, byte[] pk, long stake) {}

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  private static byte[] pid(int n) {
    byte[] b = new byte[28];
    b[0] = (byte) n;
    return b;
  }

  private static Bean bean(int n, long stake) {
    byte[] poolId = pid(n);
    BigInteger sk = BlsVote.secretKeyFromSeed(poolId);
    return new Bean(poolId, sk, BlsVote.publicKey(sk), stake);
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  /**
   * A 29-byte testnet enterprise key address (header {@code 0x60}) whose key hash is {@code b}
   * repeated: an output address the decoder can read (HC2 refuses one upstream cannot).
   */
  private static byte[] enterpriseAddress(int b) {
    byte[] address = filled(29, b);
    address[0] = 0x60;
    return address;
  }

  private static byte[] standaloneTx(byte[] inputId) {
    byte[] body =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(enterpriseAddress(0x10))
            .writeUInt(1)
            .writeUInt(5000)
            .writeUInt(2)
            .writeUInt(0)
            .toByteArray();
    byte[] wits = new com.zw3rk.bean.cbor.CborWriter().writeMapHeader(0).toByteArray();
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(wits)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  private static Mempool producerMempool(byte[]... inputs) {
    java.util.Map<Transaction.Input, UtxoEntry> tip = new java.util.HashMap<>();
    for (byte[] in : inputs) {
      tip.put(new Transaction.Input(in, 0), UtxoEntry.ofCoin(5000));
    }
    // Full validation armed (non-null ProtocolParams): a relaxed mempool forges no EB bodies (the
    // 89d778c8c gate refuses to pack an un-validated snapshot), which starved this gate's EB forge.
    Mempool mempool =
        new Mempool(tip, new com.zw3rk.bean.ledger.conway.ProtocolParams(0, 0), -1, 1 << 20);
    for (byte[] in : inputs) {
      mempool.add(Mempool.Tx.decode(standaloneTx(in)));
    }
    return mempool;
  }

  private static ForgeLoop dijkstraLoop(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(
        chainDb,
        vrf,
        coldVkey,
        opcert,
        kes,
        SLOTS_PER_KES_PERIOD,
        Era.DIJKSTRA.protocolMajorLow(),
        0);
  }

  @Test
  @Timeout(60)
  void fullEbToVoteToCertToRankingBlockLoop(@TempDir Path dir)
      throws IOException, InterruptedException {
    // 3 simulated beans, equal stake — the whole committee (σ_c = 1, every bean is persistent).
    List<Bean> beans = List.of(bean(0, 100), bean(1, 100), bean(2, 100));

    // ---- T2.2: build the committee + key registry from stake + voting keys ----
    List<PoolStake> dist = new ArrayList<>();
    List<LeiosStakeLoader.PoolEntry> loaderEntries = new ArrayList<>();
    for (Bean b : beans) {
      dist.add(new PoolStake(b.poolId(), b.stake()));
      loaderEntries.add(new LeiosStakeLoader.PoolEntry(b.poolId(), b.stake(), b.pk()));
    }
    LeiosStakeLoader.load(loaderEntries, beans.size()); // exercises the registry build (T2.2)
    LeiosCommittee committee = LeiosCommittee.select(dist, 1, 1);
    // committee keys indexed by voter_id (descending stake; equal stake → pool-id ascending)
    List<byte[]> committeeKeys = new ArrayList<>();
    for (LeiosCommittee.Member m : committee.members()) {
      committeeKeys.add(BlsVote.publicKey(BlsVote.secretKeyFromSeed(m.poolId())));
    }
    assertEquals(3, committee.size(), "all 3 beans are committee members");

    long announceSlot = 100;
    byte[] electionId = bytes(7, 8);
    LeiosParams params = new LeiosParams(2, 4, 4, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);

    // ---- T2.1 + T2.3: bean A forges an EB and publishes it; B and C fetch it over loopback ----
    LeiosProducerStore store = new LeiosProducerStore();
    Mempool mempoolA = producerMempool(filled(32, 0x0A), filled(32, 0x0B));
    LeiosProducerNotifier notifier = new LeiosProducerNotifier(mempoolA, store, 1 << 20);
    EndorserBlock forgedEb = notifier.onForgeTick(announceSlot).orElseThrow();
    store.markComplete(); // bounded: one EB, then the notify stream ends
    byte[] ebHash = forgedEb.id();

    EndorserBlock fetchedByFollower = fetchEbOverLoopback(store, ebHash);
    assertArrayEquals(
        forgedEb.encode(), fetchedByFollower.encode(), "follower fetched the EB byte-identically");
    // votes bind the EB hash the follower computes from the fetched body == the announced hash.
    assertArrayEquals(ebHash, fetchedByFollower.id());

    // ---- T2.4: every committee bean votes (after the equivocation window) ----
    long now = announceSlot + params.equivocationWindow(); // window just opened
    List<LeiosVote> votes = new ArrayList<>();
    for (Bean b : beans) {
      LeiosVotingLoop loop = new LeiosVotingLoop(committee, params);
      // before the window: no vote
      assertTrue(
          loop.maybeVote(b.poolId(), b.sk(), electionId, ebHash, announceSlot, now - 1).isEmpty(),
          "no vote before the 3*L_hdr window");
      Optional<LeiosVote> v =
          loop.maybeVote(b.poolId(), b.sk(), electionId, ebHash, announceSlot, now);
      assertTrue(v.isPresent(), "committee bean votes once the window opens");
      // each vote verifies under the bean's voting key
      LeiosVote.Persistent p = (LeiosVote.Persistent) v.get();
      assertTrue(BlsVote.verifyPersistentVote(b.pk(), electionId, ebHash, p.voteSignature()));
      votes.add(v.get());
    }
    assertEquals(3, votes.size());

    // ---- T2.5: aggregate the votes into a quorum certificate ----
    LeiosCertificateAggregator aggregator =
        LeiosCertificateAggregator.forCommittee(
            committee, committeeKeys, electionId, ebHash, params.tauNum(), params.tauDen());
    int accepted = 0;
    for (LeiosVote v : votes) {
      if (aggregator.offer(v)) {
        accepted++;
      }
    }
    assertEquals(3, accepted, "all 3 distinct votes accepted");
    assertTrue(aggregator.hasQuorum(), "3/3 stake ≥ τ=3/4 ⇒ quorum");
    LeiosCertificate cert = aggregator.certificate().orElseThrow();

    // ---- T2.6: bean A forges a Dijkstra RB embedding the certificate ----
    ForgeLoop forge = dijkstraLoop(dir);
    // reservation gate: supply the cert only while the announced EB still holds its
    // transaction reservation (LeiosParams.reservationTtl; not a certificate deadline).
    forge.setLeiosCertSource(
        slot ->
            params.withinReservation(announceSlot, slot)
                ? Optional.of(cert.encode())
                : Optional.empty());
    long forgeSlot = announceSlot + params.equivocationWindow() + 1; // within the reservation
    ForgeLoop.Forged forged =
        forge.forgeSlot(forgeSlot, bytes(4, 32), Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();

    DijkstraBlock rb = DijkstraBlock.decode(forged.block());
    assertTrue(rb.bodyHashValid(), "the RB body hash binds the embedded leios_cert");
    assertTrue(rb.carriesLeiosCert(), "the RB carries a leios_cert");
    assertFalse(rb.carriesPerasCert(), "no peras_cert");

    LeiosCertificate onChain = LeiosCertificate.decode(rb.leiosCert().orElseThrow());
    EbCertVerifier.Result verdict =
        EbCertVerifier.verify(
            committee,
            committeeKeys,
            onChain,
            ebHash,
            electionId,
            params.tauNum(),
            params.tauDen());
    assertTrue(verdict.valid(), "the on-chain Leios cert verifies: " + verdict.reason());

    System.out.printf(
        "[LeiosT2ProductionIT] EB %s: 3 beans voted, quorum cert landed in Dijkstra RB blockNo=%d"
            + " slot=%d, verified%n",
        java.util.HexFormat.of().formatHex(ebHash).substring(0, 12),
        forged.blockNo(),
        forged.slot());
  }

  /** Fetch the EB body for {@code ebHash} from {@code store} over a real loopback mux (T2.3). */
  private static EndorserBlock fetchEbOverLoopback(LeiosProducerStore store, byte[] ebHash)
      throws IOException, InterruptedException {
    try (Loopback muxes = new Loopback()) {
      // The producer is the RESPONDER on both Leios mini-protocols (sends M=1, receives the
      // follower's M=0 requests), so the servers take responderChannel(...), not channel(...) —
      // an initiator/initiator pairing routes the follower's RequestNext to an unread queue and
      // both sides block forever. The store was markComplete()'d, so the notify stream ends with
      // Done after the lone offer and the synchronous client run returns cleanly.
      CountDownLatch served = new CountDownLatch(2);
      Thread.ofVirtual()
          .start(
              () -> {
                new LeiosBlockNotifyServer(
                        muxes.server.responderChannel(MiniProtocolId.LEIOS_BLOCK_NOTIFY), store)
                    .run();
                served.countDown();
              });
      Thread.ofVirtual()
          .start(
              () -> {
                new LeiosFetchServer(
                        muxes.server.responderChannel(MiniProtocolId.LEIOS_FETCH), store)
                    .run();
                served.countDown();
              });

      List<byte[]> announced = new ArrayList<>();
      new LeiosBlockNotifyClient(muxes.client.channel(MiniProtocolId.LEIOS_BLOCK_NOTIFY), 8)
          .run(
              offer -> {
                if (offer instanceof LeiosBlockNotify.BlockOffer o) {
                  announced.add(o.ebHash());
                }
              });
      assertEquals(1, announced.size(), "follower received exactly one EB announcement");
      assertArrayEquals(ebHash, announced.get(0));

      LeiosFetchClient fetch =
          new LeiosFetchClient(muxes.client.channel(MiniProtocolId.LEIOS_FETCH));
      List<LeiosFetch.Block> blocks = fetch.fetchBlocks(List.of(ebHash));
      fetch.done();
      assertTrue(served.await(20, TimeUnit.SECONDS), "both Leios servers terminated");
      assertEquals(1, blocks.size(), "follower fetched the EB");
      return blocks.get(0).eb();
    }
  }

  /** A connected mux pair over a loopback TCP socket pair (the real bearer). */
  private static final class Loopback implements AutoCloseable {
    final com.zw3rk.bean.network.mux.Mux client;
    final com.zw3rk.bean.network.mux.Mux server;
    private final ServerSocket listener;
    private final Socket clientSocket;
    private final Socket serverSocket;

    Loopback() throws IOException {
      listener = new ServerSocket(0, 1, InetAddress.getLoopbackAddress());
      clientSocket = new Socket(InetAddress.getLoopbackAddress(), listener.getLocalPort());
      serverSocket = listener.accept();
      clientSocket.setTcpNoDelay(true);
      serverSocket.setTcpNoDelay(true);
      client =
          new com.zw3rk.bean.network.mux.Mux(
              new com.zw3rk.bean.network.mux.StreamBearer(
                  clientSocket.getInputStream(), clientSocket.getOutputStream()));
      server =
          new com.zw3rk.bean.network.mux.Mux(
              new com.zw3rk.bean.network.mux.StreamBearer(
                  serverSocket.getInputStream(), serverSocket.getOutputStream()));
      client.start();
      server.start();
    }

    @Override
    public void close() {
      client.close();
      server.close();
      closeQuietly(clientSocket);
      closeQuietly(serverSocket);
      closeQuietly(listener);
    }

    private static void closeQuietly(java.io.Closeable c) {
      try {
        c.close();
      } catch (IOException ignored) {
        // best-effort teardown
      }
    }
  }
}
