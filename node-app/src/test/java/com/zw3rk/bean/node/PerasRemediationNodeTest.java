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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.consensus.SelectView;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.consensus.peras.PerasBoostedBlock;
import com.zw3rk.bean.consensus.peras.PerasCert;
import com.zw3rk.bean.consensus.peras.PerasCertStore;
import com.zw3rk.bean.consensus.peras.PerasCertVerifier;
import com.zw3rk.bean.consensus.peras.PerasCommittee;
import com.zw3rk.bean.consensus.peras.PerasEpochContextResolver;
import com.zw3rk.bean.consensus.peras.PerasOwnVoteWal;
import com.zw3rk.bean.consensus.peras.PerasParams;
import com.zw3rk.bean.consensus.peras.PerasRational;
import com.zw3rk.bean.consensus.peras.PerasRoundNo;
import com.zw3rk.bean.consensus.peras.PerasVote;
import com.zw3rk.bean.consensus.peras.PerasVoteEligibilityProof;
import com.zw3rk.bean.consensus.peras.PerasVoteVerifier;
import com.zw3rk.bean.consensus.peras.PerasWeight;
import com.zw3rk.bean.consensus.peras.PerasWfa;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.PraosNonces;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.blockfetch.DijkstraNonSegregatedBody;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Wave P5 neon#xhigh remediation regressions (node-app side): C-2 BlockValidator
 * future/expired/regressing cert gate, M-1 strict CBOR slot + instance-override null
 * semantics, C-3 ProducerWiring/ForgeLoop slot latch TOCTOU, H-5 openSession lock-leak,
 * M-3 atomic inclusion view (Origin pruning), C-4 RelativeTime arrival clock + settled-tip
 * GC + epoch provisioning surface, and H-7 attachBootFollower/closePerasSession lifecycle.
 */
class PerasRemediationNodeTest {

  private static final PerasParams PARAMS =
      new PerasParams(
          2, 3, 90, 487, 30, new PerasWeight(15), PerasRational.of(3, 4), PerasRational.of(2, 100), 5);
  private static final PerasParams LARGE_EXPIRY =
      new PerasParams(
          2, 3, 90, 100_000, 30, new PerasWeight(15), PerasRational.of(3, 4), PerasRational.of(2, 100), 5);
  private static final long[] STAKES = {400, 350, 150, 60, 40};
  private static final Path RB_67555 =
      Path.of("src/test/resources/leios/rb-67555-dijkstra-nonseg-330tx.cbor");

  @AfterEach
  void clearStatics() {
    BlockValidator.installPerasCertEnforcement(false, null, null);
    BlockValidator.installPerasLatestCertOnChainRoundSource(null);
    ProducerWiring.setPerasCertSupplierForForge(null);
    var session = PerasDiffusionWiring.bootSession();
    if (session != null) {
      session.close();
    }
    PerasDiffusionWiring.clearBootSession();
  }

  private static byte[] poolId(int i) {
    byte[] id = new byte[28];
    Arrays.fill(id, (byte) (i + 1));
    return id;
  }

  private static BigInteger secretKey(int i) {
    return BlsVote.secretKeyFromSeed(("peras-p5-key-" + i).getBytes(StandardCharsets.US_ASCII));
  }

  private static byte[] hash32(int fill) {
    byte[] h = new byte[32];
    Arrays.fill(h, (byte) fill);
    return h;
  }

  private static PerasCommittee committee() {
    Nonce nonce = new Nonce(hash32(0x5A));
    List<PerasWfa.Entry> entries = new ArrayList<>();
    for (int i = 0; i < STAKES.length; i++) {
      entries.add(
          new PerasWfa.Entry(poolId(i), BigInteger.valueOf(STAKES[i]), BlsVote.publicKey(secretKey(i))));
    }
    return PerasCommittee.of(0, nonce, entries, 5);
  }

  private static PerasEpochContextResolver resolver(PerasCommittee committee) {
    return new PerasEpochContextResolver(
        new PerasEpochContextResolver.BoundedContext(
            0, PerasRoundNo.ZERO, new PerasRoundNo(100_000), committee, 0L, 90L));
  }

  /** Cryptographically valid cert for {@code round} (seats 0,1,2 = 90% quorum, Origin boosted). */
  private static PerasCert validCert(PerasCommittee committee, long round) {
    List<PerasVote> votes = new ArrayList<>();
    for (int pool : new int[] {0, 1, 2}) {
      votes.add(
          PerasVoteVerifier.forgeVoteIfEligible(
                  committee, pool, secretKey(pool), new PerasRoundNo(round), PerasBoostedBlock.origin())
              .orElseThrow());
    }
    PerasCert cert = PerasCertVerifier.forgeCert(votes);
    assertTrue(new PerasCertVerifier(LARGE_EXPIRY).verify(committee, cert).valid());
    return cert;
  }

  private static BlockView genuine() throws Exception {
    BlockView view = BlockView.decode(BlockView.unwrapFetchedBlock(Files.readAllBytes(RB_67555)));
    assertTrue(view.isNonSegregatedDijkstra());
    return view;
  }

  private static byte[] byteStringSegment(PerasCert cert) {
    return new CborWriter().writeBytes(cert.encode()).toByteArray();
  }

  private static BlockView withPerasCertificate(BlockView view, byte[] certBytes) {
    NonSegregatedBlockBody body = NonSegregatedBlockBody.decode(view.bodySegments().get(0));
    byte[] withPeras =
        DijkstraNonSegregatedBody.serializeW36(
            body.transactions(), body.leiosCertificate(), Optional.of(certBytes));
    return new BlockView(
        view.eraIndex(), view.header(), view.headerCbor(), List.of(withPeras), view.raw());
  }

  private static BlockValidator enforcing(BlockView view) {
    BlockValidator validator = new BlockValidator(null, null, -1, true);
    validator.setLeiosPrototype(LeiosPrototype.W42);
    validator.setEnactedProtocolMajor(() -> (int) view.header().protocolMajor());
    return validator;
  }

  private static Point pointOf(BlockView view) {
    return Point.at(view.header().slot(), view.header().headerHash());
  }

  private static String refusal(BlockValidator validator, BlockView view) {
    ProtocolException e =
        assertThrows(ProtocolException.class, () -> validator.judgeBlockBodySize(view, pointOf(view)));
    return e.getMessage();
  }

  // ---- C-2: future / expired / regressing in-body certs fail closed ----------------------------

  @Test
  void c2FutureExpiredAndRegressingCertsFailClosed() throws Exception {
    var committee = committee();
    var resolver = resolver(committee);
    BlockView genuine = genuine();
    long blockRound = Long.divideUnsigned(genuine.header().slot(), 90L);

    // Future-round cert: its round starts strictly after the block slot.
    long futureRound = blockRound + 10;
    BlockView futureView = withPerasCertificate(genuine, byteStringSegment(validCert(committee, futureRound)));
    var futureValidator = enforcing(futureView);
    futureValidator.setPerasCertEnforcement(true, resolver, new PerasCertVerifier(LARGE_EXPIRY));
    String futureMsg = refusal(futureValidator, futureView);
    assertTrue(futureMsg.contains("future-round"), futureMsg);

    // Expired cert: round-0 cert in a block many rounds past certMaxRounds.
    var shortExpiry =
        new PerasParams(
            2, 3, 90, 10, 30, new PerasWeight(15), PerasRational.of(3, 4), PerasRational.of(2, 100), 5);
    BlockView expiredView = withPerasCertificate(genuine, byteStringSegment(validCert(committee, 0)));
    var expiredValidator = enforcing(expiredView);
    expiredValidator.setPerasCertEnforcement(true, resolver, new PerasCertVerifier(shortExpiry));
    String expiredMsg = refusal(expiredValidator, expiredView);
    assertTrue(expiredMsg.contains("expired"), expiredMsg);

    // Regressing cert: valid round-0 cert but latest on-chain is already at the block round.
    var regressingValidator = enforcing(expiredView);
    regressingValidator.setPerasCertEnforcement(true, resolver, new PerasCertVerifier(LARGE_EXPIRY));
    regressingValidator.setPerasLatestCertOnChainRoundSource(
        () -> Optional.of(new PerasRoundNo(blockRound)));
    String regressingMsg = refusal(regressingValidator, expiredView);
    assertTrue(regressingMsg.contains("regressing"), regressingMsg);

    // Control: same cert, nothing on chain yet, generous expiry — passes the gate.
    var okValidator = enforcing(expiredView);
    okValidator.setPerasCertEnforcement(true, resolver, new PerasCertVerifier(LARGE_EXPIRY));
    okValidator.setPerasLatestCertOnChainRoundSource(Optional::empty);
    okValidator.judgeBlockBodySize(expiredView, pointOf(expiredView)); // must not throw
  }

  // ---- M-1: strict byte-string slot, no trailing bytes, no silent boot fallback -----------------

  @Test
  void m1BareArrayTrailingBytesAndInstanceNullFailClosed() throws Exception {
    var committee = committee();
    var resolver = resolver(committee);
    BlockView genuine = genuine();
    PerasCert valid = validCert(committee, 0);

    // Bare CBOR array slot (Haskell refuses): the raw cert item, not byte-string wrapped.
    BlockView bareView = withPerasCertificate(genuine, valid.encode());
    var bareValidator = enforcing(bareView);
    bareValidator.setPerasCertEnforcement(true, resolver, new PerasCertVerifier(LARGE_EXPIRY));
    assertTrue(refusal(bareValidator, bareView).contains("PerasCertValidationFailed"));

    // Trailing garbage after the byte string inside the slot item. The non-segregated
    // extractor slices exactly one item, so trailing bytes are reachable on the legacy
    // segregated path (segment 5 verbatim via strictMaybe); judge it via judgeW41BlockBody
    // (package-private) to isolate the Peras verdict from declared-body-size accounting.
    byte[] trailing = Arrays.copyOf(byteStringSegment(valid), byteStringSegment(valid).length + 1);
    byte[] seg = {(byte) 0xF6};
    BlockView legacyView =
        new BlockView(
            genuine.eraIndex(),
            genuine.header(),
            genuine.headerCbor(),
            List.of(seg, seg, seg, seg, seg, trailing),
            genuine.raw());
    var trailingValidator = enforcing(legacyView);
    trailingValidator.setPerasCertEnforcement(true, resolver, new PerasCertVerifier(LARGE_EXPIRY));
    ProtocolException trailingRefusal =
        assertThrows(
            ProtocolException.class,
            () -> trailingValidator.judgeW41BlockBody(legacyView, pointOf(legacyView)));
    assertTrue(
        trailingRefusal.getMessage().contains("trailing bytes"), trailingRefusal.getMessage());

    // Instance override explicitly null: boot statics must NOT silently take over (M-1).
    BlockValidator.installPerasCertEnforcement(true, resolver, new PerasCertVerifier(LARGE_EXPIRY));
    BlockView okView = withPerasCertificate(genuine, byteStringSegment(valid));
    var instanceNull = enforcing(okView);
    instanceNull.setPerasCertEnforcement(true, null, null);
    String msg = refusal(instanceNull, okView);
    assertTrue(msg.contains("no"), msg);
    assertTrue(msg.contains("verifier/epoch-context wired"), msg);
  }

  // ---- C-3: slot-latched cert segment (pack budget == ForgeLoop bytes) --------------------------

  private static PerasCert syntheticCert(long round, boolean boosted) {
    Map<Integer, PerasVoteEligibilityProof> voters = new TreeMap<>();
    voters.put(0, PerasVoteEligibilityProof.persistent());
    byte[] sig = new byte[48];
    Arrays.fill(sig, (byte) 3);
    var block =
        boosted ? PerasBoostedBlock.ofPoint(0, hash32(9)) : PerasBoostedBlock.origin();
    return new PerasCert(new PerasRoundNo(round), block, new com.zw3rk.bean.consensus.peras.PerasCertVoters(voters), sig);
  }

  @Test
  void c3SlotLatchPinsSegmentAcrossPackAndForgeDespiteMutation() {
    PerasCert certA = syntheticCert(0, false);
    PerasCert certB = syntheticCert(1, true);
    assertFalse(Arrays.equals(certA.encode(), certB.encode()), "precondition: distinct certs");
    AtomicReference<PerasCert> holder = new AtomicReference<>(certA);
    Supplier<Optional<PerasCert>> supplier = () -> Optional.ofNullable(holder.get());
    ProducerWiring.setPerasCertSupplierForForge(supplier);
    long slot = 777L;
    // Call #1 (pack budget) pins certA for the slot.
    long reserved = ProducerWiring.extraBodyBytesForForge(12, null, slot, supplier);
    assertEquals(
        (long) DijkstraBlock.absentLeiosCertSegment().length
            + ProducerWiring.perasCertSegment(certA).length,
        reserved);
    // Cert-store/cooldown state mutates BETWEEN packing and ForgeLoop's body build.
    holder.set(certB);
    // Call #2 (ForgeLoop via perasCertForgeSource) must return the EXACT pinned bytes.
    var forgeSource = ProducerWiring.perasCertForgeSource();
    assertTrue(forgeSource != null);
    byte[] forgedSegment = forgeSource.apply(slot).orElseThrow();
    assertArrayEquals(
        ProducerWiring.perasCertSegment(certA),
        forgedSegment,
        "same slot => identical pinned segment (zero TOCTOU)");
    // The next slot resolves fresh (latch invalidated on advance).
    assertArrayEquals(ProducerWiring.perasCertSegment(certB), forgeSource.apply(slot + 1).orElseThrow());
    // A throwing supplier (closed store at shutdown) falls back to the absent length (C-3).
    Supplier<Optional<PerasCert>> throwing =
        () -> {
          throw new IllegalStateException("store closed");
        };
    long fallback = ProducerWiring.extraBodyBytesForForge(12, null, slot + 2, throwing);
    assertEquals(
        (long) DijkstraBlock.absentLeiosCertSegment().length
            + DijkstraBlock.absentPerasCertSegment().length,
        fallback,
        "RuntimeException in supplier must not crash body building");
  }

  // ---- H-5: openSession must not leak the cert-store lock on WAL lock contention ----------------

  @Test
  void h5OpenSessionFailureDoesNotLeakCertStoreLock(@TempDir Path dir) throws Exception {
    var resolver = resolver(committee());
    // Hold the own-votes lock first (the H-5 reproducer).
    var walHolder = PerasOwnVoteWal.open(dir.resolve("own-votes"));
    assertThrows(
        RuntimeException.class,
        () -> PerasDiffusionWiring.openSession(dir, resolver, PARAMS),
        "WAL lock contention must surface");
    walHolder.close();
    // Same JVM, same dir: must now succeed (cert-store lock was released on the failure path).
    var session = PerasDiffusionWiring.openSession(dir, resolver, PARAMS);
    assertTrue(session.certStore().inclusionView().latestCertSeen().isEmpty());
    session.close();
  }

  // ---- M-3: inclusionView keeps pruned Origin round knowledge ----------------------------------

  @Test
  void m3InclusionViewRetainsPrunedOriginRound(@TempDir Path dir) throws Exception {
    try (PerasCertStore certs = PerasCertStore.open(dir, PARAMS)) {
      certs.addCert(syntheticCert(0, false), 1L);
      assertTrue(certs.certIds().contains(PerasRoundNo.ZERO));
      // Settled-prune slot 1: the Origin round-0 cert leaves the live index (small-k case).
      certs.pruneStrictlyBefore(1L);
      assertFalse(certs.certIds().contains(PerasRoundNo.ZERO), "live index pruned");
      var view = certs.inclusionView();
      assertTrue(
          view.knownRoundIds().contains(PerasRoundNo.ZERO),
          "pruned summary keeps round 0 known — noCertsFromTwoRoundsAgo must not spuriously fire");
      assertEquals(
          PerasRoundNo.ZERO, view.latestCertSeen().orElseThrow().roundNo());
    }
  }

  // ---- C-4: RelativeTime arrival clock, settled GC ticks, epoch provisioning -------------------

  @Test
  void c4SessionArrivalClockSettledGcAndProvisioning(@TempDir Path dir) throws Exception {
    var resolver = resolver(committee());
    var session =
        PerasDiffusionWiring.openSession(dir, resolver, PARAMS, () -> 123_456_789L);
    try {
      assertEquals(123_456_789L, session.arrivalRelativeNanos().getAsLong());
      // Slot/round clock tick: slot 635 -> round 7 (90-slot rounds, genesis-anchored).
      session.advanceVoteRoundForSlot(635L);
      assertEquals(new PerasRoundNo(7), session.voteStore().currentRound());
      // Settled-tip GC wiring runs without throwing and is monotonic.
      session.pruneSettledBefore(635L);
      session.pruneSettledBefore(100L); // regression ignored by both stores
      // Epoch provisioning installs contexts and re-runs (empty) WAL restore.
      var committee = committee();
      var ctx =
          new PerasEpochContextResolver.BoundedContext(
              0, PerasRoundNo.ZERO, new PerasRoundNo(1000), committee, 0L, 90L);
      assertEquals(0, session.provisionEpochContexts(ctx, null));
      assertTrue(resolver.resolve(PerasRoundNo.ZERO).isFound());
    } finally {
      session.close();
    }
    assertNull(PerasDiffusionWiring.bootSession());
  }

  // ---- H-7: attachBootFollower + closePerasSession lifecycle -----------------------------------

  private static final class NoopSink implements BlockSink {
    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {}

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static byte[] filled(int n, int fill) {
    byte[] b = new byte[n];
    Arrays.fill(b, (byte) fill);
    return b;
  }

  @Test
  void h7AttachBootFollowerAndClosePerasSessionLifecycle(@TempDir Path dir) throws Exception {
    var resolver = resolver(committee());
    var session = PerasDiffusionWiring.openSession(dir.resolve("peras"), resolver, PARAMS);
    var registration = PerasDiffusionWiring.armBootSession(session);
    assertEquals(session, PerasDiffusionWiring.bootSession());
    // A real follower over an empty chain db: before attach, EMPTY boosts; after, live.
    var chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    var follower =
        new MultiPeerFollower(
            chainDb,
            new com.zw3rk.bean.node.ReorgCoordinator(chainDb, new NoopSink()),
            new com.zw3rk.bean.consensus.MultiPeerSelection(com.zw3rk.bean.consensus.ChainOrder.conway()),
            () ->
                new PeerHeaderValidator(
                    new PraosNonces(
                        new Nonce(filled(32, 1)),
                        new Nonce(filled(32, 2)),
                        new Nonce(filled(32, 3)),
                        new Nonce(filled(32, 4)),
                        new Nonce(filled(32, 5))),
                    0L,
                    new HashMap<>(),
                    -1L,
                    Map.of(),
                    EpochSchedule.forNetwork("preview"),
                    100L,
                    (raw, nonce, sigma, lead, vrfHash) -> true,
                    2160),
            8,
            address -> null,
            Point.ORIGIN,
            0L,
            MultiPeerConfig.defaults());
    assertEquals(
        com.zw3rk.bean.consensus.peras.PerasWeightSnapshot.EMPTY, follower.currentPerasSnapshot());
    // Boost a point in the cert store, then attach: the follower must see the live snapshot.
    // syntheticCert(0, true) boosts ofPoint(0, hash32(9)) with PARAMS weight 15.
    var boosted = PerasBoostedBlock.ofPoint(0, hash32(9));
    session.certStore().addCert(syntheticCert(0, true), 1L);
    PerasDiffusionWiring.attachBootFollower(follower);
    assertEquals(15L, follower.currentPerasSnapshot().weightOf(boosted));
    assertEquals(
        session.certStore().weightSnapshot(), follower.currentPerasSnapshot());
    // BootConfig.closePerasSession disarms statics, unregisters metrics, closes stores.
    ProducerWiring.setPerasCertSupplierForForge(session.forgeCertSupplier());
    var bootConfig =
        new BootConfigStage.BootConfig(
            null, null, null, List.of(), Optional.empty(), dir,
            false, false, false, false, java.util.OptionalLong.empty(), null,
            0, false, null, 0, null, null, null, null, 0, 0, "preview", null,
            List.of(), List.of(), null, false, 0, 0, Optional.empty(), null, null, null,
            null, false, null, null, null,
            true, true, Optional.of(session), Optional.of(registration));
    bootConfig.closePerasSession();
    assertNull(PerasDiffusionWiring.bootSession(), "boot session cleared on close (M-2)");
    assertNull(ProducerWiring.perasCertSupplierForForge(), "forge supplier disarmed");
    assertThrows(
        RuntimeException.class,
        () -> session.certStore().inclusionView(),
        "cert store closed by closePerasSession");
    chainDb.close();
  }

}
