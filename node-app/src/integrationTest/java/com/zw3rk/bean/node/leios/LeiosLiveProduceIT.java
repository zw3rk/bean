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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.ForgeLoop;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.consensus.PraosHeader;
import com.zw3rk.bean.consensus.leios.LeiosBlsStake;
import com.zw3rk.bean.consensus.leios.LeiosBlsStakeDistribution;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.consensus.leios.LeiosParams;
import com.zw3rk.bean.consensus.leios.LeiosVoteTally;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.network.protocols.leios.LeiosProducerStore;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

/**
 * The <b>respin live-wiring gate</b> — proves the {@link LeiosProducerService} composition that
 * {@link FullNodeMain}'s {@code --leios-produce} path runs end to end on the respin rules: the
 * adoption path registers an announcing RB ({@link LeiosProducerService#onRbAnnouncement}), each
 * committee bean votes on its producer tick <em>only</em> when its selected tip IS the announcing
 * RB inside the {@code [announce+3, announce+7]} window with the EB closure held, the votes ({@code
 * [rbHash, voterId, sig48]}) tally to the real {@code [signers_bitfield, 48B aggregate]}
 * certificate at τ=3/4, and a real {@link ForgeLoop} (v2, 12-field header) embeds it under the
 * one-shot rule — parent-is-announcer ∧ gap > 10 ∧ EMPTY tx list ∧ header {@code
 * leios_certified=true} — in the non-segwit body a peer then verifies.
 */
final class LeiosLiveProduceIT {

  private static final long SLOTS_PER_KES_PERIOD = 129_600;

  /**
   * The devnet slot→epoch mapping this gate runs under: 86 400-slot epochs from genesis (the
   * magic-164 shape), supplied explicitly rather than derived from a network name — the same {@link
   * EpochSchedule#fromGenesis} the from-genesis follow and forge paths use.
   *
   * <p>A committee is only valid for the epoch its distribution was read for, so a producer refuses
   * to vote or certify for a slot in any other epoch. This gate's slots are around 100, all inside
   * epoch 0, and it builds its beans for {@link #BOOT_EPOCH} — so the invariant holds throughout
   * and certification stays enabled with no committee refresh at all.
   */
  private static final java.util.function.LongUnaryOperator DEVNET_EPOCHS =
      EpochSchedule.fromGenesis(86_400)::epochOf;

  /** The epoch this gate's committee is derived for; every slot it exercises is inside it. */
  private static final long BOOT_EPOCH = 0L;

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

  /**
   * A 29-byte testnet enterprise key address (header {@code 0x60}) whose key hash is {@code b}
   * repeated: an output address the decoder can read (HC2 refuses one upstream cannot).
   */
  private static byte[] enterpriseAddress(int b) {
    byte[] address = filled(29, b);
    address[0] = 0x60;
    return address;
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
    // Full validation armed (non-null ProtocolParams): a relaxed mempool forges no EB bodies
    // (the 89d778c8c gate), which would leave this gate voting on nothing.
    Mempool mempool =
        new Mempool(tip, new com.zw3rk.bean.ledger.conway.ProtocolParams(0, 0), -1, 1 << 20);
    for (byte[] in : inputs) {
      mempool.add(Mempool.Tx.decode(standaloneTx(in)));
    }
    return mempool;
  }

  /** A v2 (12-field-header, non-segwit-body) Dijkstra forge loop with deterministic keys. */
  private static ForgeLoop dijkstraLoop(Path dir) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    ForgeLoop loop =
        new ForgeLoop(
            chainDb,
            vrf,
            coldVkey,
            opcert,
            kes,
            SLOTS_PER_KES_PERIOD,
            Era.DIJKSTRA.protocolMajorLow(),
            0);
    loop.setLeiosHeaderMode(com.zw3rk.bean.consensus.LeiosHeaderMode.V2);
    return loop;
  }

  /**
   * The operator BLS scalar for a pool id — the private half of the key this test registers for it.
   * Deterministic so one process can hold both sides; the key is usable only because it is
   * REGISTERED in the distribution, which is what w32 requires.
   */
  private static BigInteger operatorSecret(byte[] poolId) {
    byte[] ikm = new byte[32];
    System.arraycopy(poolId, 0, ikm, 0, Math.min(poolId.length, ikm.length));
    return BlsVote.secretKeyFromIetfKeygen(ikm);
  }

  @Test
  @Timeout(60)
  void respinVotesTallyAndTheOneShotCertifyForgeEmbedsTheCert(@TempDir Path dir)
      throws IOException {
    // Three equal-stake beans = the whole committee (σ_c = 1/1, everyone votes; τ = 3/4 needs
    // ALL THREE equal-stake votes: 2/3 < 3/4).
    // NB: pool ids start at 1 — an all-zero pool id derives the zero scalar, which the demo key
    // derivation rejects (as cardano-base does).
    // Under w32 a seat is votable only if the pool's leios_key is REGISTERED in the distribution,
    // so each pool carries its public key + possession proof. Equal stakes ⇒ σ = 100/300 each;
    // descending-σ ties break on ascending pool id, so pid(1..3) take seats 0..2.
    long totalStake = 300L;
    List<LeiosBlsStake> entries = new ArrayList<>();
    for (int i = 1; i <= 3; i++) {
      BigInteger sk = operatorSecret(pid(i));
      entries.add(
          new LeiosBlsStake(
              pid(i),
              100,
              100,
              totalStake,
              BlsVote.publicKey(sk),
              BlsVote.possessionProof(sk, BlsVote.PopDst.SIGNING_SUITE)));
    }
    // The quorum denominator is the ledger's own total, carried alongside the entries — here every
    // pool is listed, so it coincides with Σ(listed stake).
    LeiosBlsStakeDistribution dist = new LeiosBlsStakeDistribution(entries, totalStake);
    LeiosParams params = devnetParams();

    List<LeiosProducerService> beans = new ArrayList<>();
    Mempool svcAMempool = producerMempool(filled(32, 0x0A));
    for (int i = 0; i < 3; i++) {
      Mempool mempool = i == 0 ? svcAMempool : producerMempool();
      beans.add(
          LeiosProducerService.build(
                  BOOT_EPOCH,
                  DEVNET_EPOCHS,
                  dist,
                  // d479294ce widened this to the multi-BLS ROTATION PAIR, so the value is a
                  // list. This IT needs one live key, so it is a one-element list — not a pair.
                  Map.of(
                      HexFormat.of().formatHex(pid(i + 1)),
                      List.of(operatorSecret(pid(i + 1)))),
                  List.of(pid(i + 1)),
                  params,
                  mempool,
                  new LeiosProducerStore())
              .orElseThrow());
    }
    LeiosProducerService svcA = beans.get(0);

    // ---- the ANNOUNCING RB: a real v2 Dijkstra forge with the WP6 announce arm — bean A's
    //      mempool overflow becomes the EB, persisted BEFORE the header diffuses, and header
    //      field 11 carries [announced_eb, announced_eb_size]. Votes bind this RB's header hash.
    long announceSlot = 100;
    ForgeLoop forge = dijkstraLoop(dir);
    Mempool mempoolA = svcAMempool;
    // The demo wire is enabled at node start-up (FullNodeMain), BEFORE any forge — the announce
    // arm mirrors the forged EB + closure into it.
    var demoA = svcA.enableDemoWire();
    forge.setLeiosAnnounceSource(slot -> svcA.announceOverflow(slot, mempoolA.snapshot()));
    ForgeLoop.Forged announcer =
        forge.forgeSlot(announceSlot, bytes(4, 32), Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();
    byte[] rbHash = announcer.hash();

    // The announcing header genuinely announces: field 11 = [announced_eb, announced_eb_size].
    com.zw3rk.bean.consensus.PraosHeader announcerHeader =
        com.zw3rk.bean.consensus.PraosHeader.decode(announcer.header());
    byte[] announcementCbor = announcerHeader.leiosAnnouncement().orElseThrow();
    com.zw3rk.bean.cbor.CborReader annR =
        new com.zw3rk.bean.cbor.CborReader(
            java.lang.foreign.MemorySegment.ofArray(announcementCbor));
    assertEquals(2, annR.readArrayHeader());
    byte[] ebHash = annR.readByteString().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
    long announcedSize = annR.readUInt();
    assertTrue(announcedSize > 0, "the announced size rides the header");
    // The EB + closure were persisted (demo store) BEFORE the header diffused — the serve side.
    var pointA =
        new com.zw3rk.bean.network.protocols.leios.demo.DemoPoint(announceSlot, ebHash);
    var servedDemoEb = demoA.block(pointA).orElseThrow();
    List<byte[]> closure = demoA.txsFor(announceSlot, ebHash).orElseThrow();
    assertTrue(demoA.hasTxs(pointA), "the closure is stored + offerable before diffusion");

    // ---- adoption: every bean observes the header announcement (the LeiosAnnouncementBlockSink
    //      seam), pulls the closure into ITS demo store (the WP4 pull), and selects the announcing
    //      RB as its tip. ----
    for (LeiosProducerService bean : beans) {
      bean.onRbAnnouncement(rbHash, announceSlot, ebHash);
      if (bean != svcA) {
        var ds = bean.enableDemoWire();
        ds.putEb(pointA, servedDemoEb);
        ds.putTxs(pointA, closure);
      }
      bean.setSelectedTipSupplier(() -> Optional.of(rbHash));
    }

    // ---- votes: each bean's producer tick inside the [announce+3, announce+7] window casts its
    //      [rbHash, voterId, sig48] vote; the demo store's vote observer cross-feeds them (the
    //      exact live wiring: putVotes → observer → every bean's onDemoVotes). ----
    for (LeiosProducerService bean : beans) {
      bean.enableDemoWire().setVoteObserver(votes -> beans.forEach(b -> b.onDemoVotes(votes)));
    }
    long voteSlot = announceSlot + 3; // the window opens at announce+3 (lHdrWaitSlots)
    for (LeiosProducerService bean : beans) {
      bean.onForgeTick(voteSlot);
    }

    // ---- the one-shot certify: gap 11 > minCertificationGap 10, parent IS the announcer. ----
    long certSlot = announceSlot + 11;
    assertTrue(
        svcA.certifyFor(certSlot, rbHash, announceSlot).isPresent(),
        "3/3 equal-stake votes = 100% ≥ τ=3/4 — the cert is assembled and eligible");
    assertTrue(
        svcA.certifyFor(announceSlot + 10, rbHash, announceSlot).isEmpty(),
        "gap ≤ 10 must NOT certify (the gap must EXCEED minCertificationGap)");

    forge.setLeiosCertifySource(svcA::certifyFor); // THE live wiring: ProducerService → ForgeLoop
    ForgeLoop.Forged certRb =
        forge.forgeSlot(certSlot, bytes(4, 32), Ratio.of(1, 1), Ratio.of(1, 1)).orElseThrow();

    // ---- the CertRB: non-segwit body, EMPTY tx list, cert in element 3, header flag set. ----
    BlockView view = BlockView.decode(certRb.block());
    assertTrue(view.isNonSegregatedDijkstra(), "the v2 forge emits the respin non-segwit body");
    NonSegregatedBlockBody body = NonSegregatedBlockBody.decode(view.bodySegments().get(0));
    assertEquals(0, body.transactions().size(), "a certifying RB carries an EMPTY tx list");
    assertTrue(body.leiosCertificate().isPresent(), "the cert rides body element 3");
    PraosHeader header = PraosHeader.decode(certRb.header());
    assertTrue(header.leiosCertified(), "header field 10 leios_certified = true");
    assertArrayEquals(view.computedBodyHash(), header.blockBodyHash(), "body hash binds the cert");

    // ---- a peer validates the on-chain [bitfield, aggregate] cert under the derived keys. ----
    LeiosCert onChain = LeiosCert.decode(body.leiosCertificate().orElseThrow());
    // The peer's view of the committee comes from the same construction the producers used, so the
    // seat table and the registered keys cannot drift from what actually signed.
    LeiosProducerService.CommitteeState peerView =
        LeiosProducerService.buildCommitteeState(BOOT_EPOCH, dist, Map.of(), List.of())
            .orElseThrow();
    LeiosCommittee committee = peerView.committee();
    List<byte[]> committeeKeys = peerView.committeeKeys();
    assertEquals(List.of(0, 1, 2), onChain.voterIds(committee.size()), "all three seats signed");
    assertTrue(
        LeiosVoteTally.verify(committee, committeeKeys, rbHash, onChain, 3, 4),
        "a peer verifies the on-chain cert: aggregate keys + one pairing + τ weight");

    System.out.printf(
        "[LeiosLiveProduceIT] respin live wiring: RB %s announced, 3 beans voted in-window, "
            + "quorum cert embedded one-shot in CertRB blockNo=%d slot=%d (empty txs), "
            + "peer-verified%n",
        java.util.HexFormat.of().formatHex(rbHash).substring(0, 12),
        certRb.blockNo(),
        certRb.slot());
  }

  /** The same respin Leios params the node's --leios-produce path uses (FullNodeMain). */
  private static LeiosParams devnetParams() {
    return new LeiosParams(1, 4, 40, 90_000, 65_536, 12_000_000, 1, 1, 3, 4);
  }

  private static List<Integer> allIndices(EndorserBlock eb) {
    List<Integer> idx = new ArrayList<>();
    for (int i = 0; i < eb.referenceCount(); i++) {
      idx.add(i);
    }
    return idx;
  }
}
