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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.consensus.leios.EbCertVerifier;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.PoolStake;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.network.protocols.leios.LeiosVote;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The <b>M9 T2 live-wiring gate</b> — proves the {@link LeiosProducerService} composition that
 * {@link FullNodeMain}'s {@code --leios-produce} path runs end to end: one bean's
 * <em>live-wired</em> forge tick produces a quorum certificate that another bean validates and that
 * a real {@link ForgeLoop} embeds on-chain. Where {@link LeiosT2ProductionIT} exercises the raw
 * collaborators directly, this drives them <b>through {@code LeiosProducerService}</b> exactly as
 * the node does — {@link LeiosProducerService#build}, {@link LeiosProducerService#onForgeTick}, the
 * {@link com.zw3rk.bean.node.leios.LeiosFollowSink} returned by {@link
 * LeiosProducerService#sink}, the votes diffused through each store, and {@link
 * LeiosProducerService#certForSlot} fed to {@link ForgeLoop#setLeiosCertSource}.
 *
 * <p>The peer-to-peer exchange the N2N mux performs live (announce → fetch → vote diffuse) is
 * driven here directly through the producer services' public API — the same method calls {@code
 * LeiosFollow} (consumer) and the {@code Leios*Server} responders (producer) make over a real mux,
 * which {@link LeiosT2ProductionIT} and {@code LeiosFollowLoopbackTest} already prove
 * byte-identical over a real loopback bearer. This gate's job is the <em>wiring</em>: that the live
 * composition forges, votes, aggregates, finalizes, and embeds a verifiable cert.
 *
 * <p>The live magic-42 {@code db/dev2bean-run.sh --leios-produce} run is the residual operational
 * confirmation (it additionally needs transaction flow into the mempool for an EB to be forged — an
 * empty mempool yields no EB), and is owner-gated.
 */
final class LeiosLiveProduceIT {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;

  /** Three equal-stake beans — the whole committee (σ_c=1). */
  private record Bean(byte[] poolId, long stake) {}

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

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  /** A self-contained standalone Conway tx spending {@code inputId} — a forgeable mempool entry. */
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
            .writeBytes(filled(29, 0x10))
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
    Mempool mempool = new Mempool(tip, null, -1, 1 << 20);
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
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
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
  void liveWiredForgeEmbedsAQuorumCertAPeerValidates(@TempDir Path dir) throws IOException {
    // Three equal-stake beans = the whole committee. Bean A is the EB forger; B and C are peers.
    List<Bean> beans = List.of(new Bean(pid(0), 100), new Bean(pid(1), 100), new Bean(pid(2), 100));
    List<PoolStake> dist = new ArrayList<>();
    for (Bean b : beans) {
      dist.add(new PoolStake(b.poolId(), b.stake()));
    }
    LeiosParams params = devnetParams();

    long announceSlot = 100;

    // ---- T2.2 + T2.1: bean A is built via the LIVE wiring (LeiosProducerService.build) and forges
    //      its EB through onForgeTick — the exact call the node makes in onForged. ----
    Mempool mempoolA = producerMempool(filled(32, 0x0A), filled(32, 0x0B));
    LeiosProducerService svcA =
        LeiosProducerService.build(
                dist, List.of(beans.get(0).poolId()), params, mempoolA, new LeiosProducerStore())
            .orElseThrow();
    Optional<EndorserBlock> forged = svcA.onForgeTick(announceSlot);
    assertTrue(forged.isPresent(), "bean A's live forge tick produced an EB from its mempool");
    EndorserBlock eb = forged.get();
    byte[] ebHash = eb.id();

    // The store announced it (LeiosBlockNotify) and serves its body (LeiosFetch) — what a peer
    // pulls.
    LeiosProducerStore storeA = svcA.store();
    assertTrue(
        storeA.poll(8).stream()
            .anyMatch(
                o ->
                    o
                            instanceof
                            com.zw3rk.bean.network.protocols.leios.LeiosBlockNotify.BlockOffer
                                bo
                        && java.util.Arrays.equals(bo.ebHash(), ebHash)),
        "the producer store announced the EB over LeiosBlockNotify");
    EndorserBlock servedBody = storeA.block(ebHash).orElseThrow().eb();
    assertArrayEquals(
        eb.encode(), servedBody.encode(), "store serves the EB body byte-identically");

    // ---- T2.3 + T2.4: each peer (B, C) is also a live-wired LeiosProducerService. Its sink
    // receives
    //      A's announcement + EB (the LeiosFollow consumer's exact callbacks), and its forge tick
    // at
    //      a slot past the equivocation window casts + diffuses its committee vote. ----
    List<LeiosProducerService> peers = new ArrayList<>();
    for (int i = 1; i < beans.size(); i++) {
      peers.add(
          LeiosProducerService.build(
                  dist,
                  List.of(beans.get(i).poolId()),
                  params,
                  producerMempool(),
                  new LeiosProducerStore())
              .orElseThrow());
    }

    // A also votes for its own EB. Drive every bean's vote at a slot past the window. Feed each
    // diffused vote into A's aggregator (the store is where votes land for diffusion; A's sink is
    // where a received vote is offered to the aggregator).
    long voteSlot = announceSlot + params.equivocationWindow() + 1;

    // A votes for its own EB on a later forge tick (empty mempool now ⇒ no new EB, just the vote).
    svcA.onForgeTick(voteSlot);

    // Each peer learns the EB (announce + fetch via its sink) then votes on its forge tick.
    for (LeiosProducerService peer : peers) {
      peer.sink()
          .announced(
              new com.zw3rk.bean.network.protocols.leios.LeiosAnnounce.BlockAnnouncement(
                  announceSlot, ebHash, 0));
      peer.sink().ebFetched(servedBody, storeA.txs(ebHash, allIndices(eb)));
      peer.onForgeTick(voteSlot); // casts the peer's committee vote (window now open)
      // Diffuse the peer's vote(s) to A: drain the peer's store and offer each to A's sink (the
      // LeiosVotes path). This is exactly what the mux LeiosVotes server→client delivers live.
      for (LeiosVote v : peer.store().pollVotes(16)) {
        svcA.sink().voteReceived(v);
      }
    }

    // ---- T2.5 + T2.6: A now holds a quorum certificate (its own vote + the two peers'). The live
    //      cert source returns it within the inclusion deadline; a real ForgeLoop embeds it. ----
    long forgeSlot = voteSlot + 1; // within the 66-slot inclusion window
    Optional<byte[]> certBytes = svcA.certForSlot(forgeSlot);
    assertTrue(certBytes.isPresent(), "bean A's live cert source has a ready quorum cert to embed");

    ForgeLoop forge = dijkstraLoop(dir);
    forge.setLeiosCertSource(svcA::certForSlot); // THE live wiring: ProducerService → ForgeLoop
    ForgeLoop.Forged rb =
        forge.forgeSlot(forgeSlot, bytes(4, 32), Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();

    DijkstraBlock block = DijkstraBlock.decode(rb.block());
    assertTrue(block.bodyHashValid(), "the RB body hash binds the embedded leios_cert");
    assertTrue(block.carriesLeiosCert(), "the forged Dijkstra RB carries a leios_cert");
    assertFalse(block.carriesPerasCert(), "no peras_cert");

    // ---- the peer validates the on-chain cert under the same committee + derived keys ----
    LeiosCertificate onChain = LeiosCertificate.decode(block.leiosCert().orElseThrow());
    LeiosCommittee committee = LeiosCommittee.select(dist, params.sigmaCNum(), params.sigmaCDen());
    List<byte[]> committeeKeys = new ArrayList<>();
    for (LeiosCommittee.Member m : committee.members()) {
      committeeKeys.add(BlsVote.publicKey(BlsVote.secretKeyFromSeed(m.poolId())));
    }
    byte[] electionId = LeiosProducerService.electionId(announceSlot); // the live derivation
    EbCertVerifier.Result verdict =
        EbCertVerifier.verify(
            committee,
            committeeKeys,
            onChain,
            ebHash,
            electionId,
            params.tauNum(),
            params.tauDen());
    assertTrue(verdict.valid(), "a peer validates the on-chain Leios cert: " + verdict.reason());
    assertArrayEquals(ebHash, onChain.ebHash());

    System.out.printf(
        "[LeiosLiveProduceIT] live-wired bean A forged EB %s, 3 beans voted via"
            + " LeiosProducerService, quorum cert embedded in Dijkstra RB blockNo=%d slot=%d,"
            + " peer-verified%n",
        java.util.HexFormat.of().formatHex(ebHash).substring(0, 12), rb.blockNo(), rb.slot());
  }

  /** The same Linear Leios params the node's --leios-produce devnet path uses (FullNodeMain). */
  private static LeiosParams devnetParams() {
    return new LeiosParams(2, 20, 40, 90_000, 65_536, 10_000_000, 1, 1, 3, 4);
  }

  private static List<Integer> allIndices(EndorserBlock eb) {
    List<Integer> idx = new ArrayList<>();
    for (int i = 0; i < eb.referenceCount(); i++) {
      idx.add(i);
    }
    return idx;
  }
}
