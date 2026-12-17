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
package com.zw3rk.bean.node.pq;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.leios.EbCertVerifier;
import com.zw3rk.bean.consensus.leios.LeiosCommittee;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.pq.LavVrf;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.crypto.pq.PqConfig;
import com.zw3rk.bean.crypto.pq.PqSum6Kes;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.PqGenesis;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.PqVoteListCertificate;
import com.zw3rk.bean.network.protocols.chainsync.PqHeaderCodec;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import com.zw3rk.bean.network.protocols.leios.PqLeiosVotes;
import com.zw3rk.bean.network.protocols.leios.demo.DemoLeiosNotify;
import com.zw3rk.bean.node.leios.PqLeiosVoteCaster;
import com.zw3rk.bean.node.leios.PqVoteListAssembler;
import com.zw3rk.bean.node.wallet.PqWalletKeys;
import java.lang.foreign.MemorySegment;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

/**
 * Stage-3 end-to-end PQ integration over the node-app stack: Shelley genesis {@code pqCrypto} gate
 * → {@code PqWalletKeys} keyset on disk → parallel LaV leader schedule with proof cache → PQ block
 * forging with persisted Sum6KES evolution and OpCert reuse → {@code PqHeaderCodec} + {@code
 * PqHeaderValidator} acceptance → PQ-witness transaction validation under {@code LedgerValidator}
 * (and classical rejection in both directions) → FN-DSA-512 Leios votes and a vote-list certificate
 * verifying under {@code EbCertVerifier.verifyPqVoteList}.
 *
 * <p>Deterministic: every seed is a fixed fill byte; {@code f = 1} makes every scheduled slot a
 * leader slot. The one randomized element is LaV proof randomness, which never changes verdicts.
 */
final class PqNodeEndToEndTest {

  private static byte[] seed32(byte fill) {
    byte[] s = new byte[32];
    Arrays.fill(s, fill);
    return s;
  }

  private static final byte[] VRF_PARAMS_SEED = seed32((byte) 0x51);
  private static final byte[] EPOCH_NONCE = seed32((byte) 0x07);
  private static final long SLOTS_PER_KES_PERIOD = 3;
  private static final Ratio SIGMA = Ratio.of(1, 2);

  private static String genesisJson() {
    return "{\"networkMagic\": 4242, \"pqCrypto\": {\"enabled\": true, \"vrfParamsSeed\": \""
        + HexFormat.of().formatHex(VRF_PARAMS_SEED)
        + "\", \"kes\": \"sum6-fn-dsa-512\", \"opcertReuse\": true,"
        + " \"leiosVotes\": \"fn-dsa-512\"}}";
  }

  // ---- shared fixture: a full PQ pool + user keyset written as bursa envelopes ----
  private static Path root;
  private static Path poolDir;
  private static PqConfig config;
  private static PqGenesis genesis;
  private static PqWalletKeys.SigSkey paymentKey; // ML-DSA-44
  private static PqWalletKeys.SigSkey stakeKey; // SLH-DSA-SHA2-128s
  private static PqWalletKeys.SigSkey coldKey; // ML-DSA-65
  private static PqWalletKeys.SigSkey voteKey; // FN-DSA-512
  private static byte[] lavSeed;
  private static byte[] originalKesSkey;

  @BeforeAll
  static void fixture() throws Exception {
    genesis = PqGenesis.parse(genesisJson());
    config = genesis.config();
    PqNodeGate.install(genesis);
    root = Files.createTempDirectory("pq-e2e-");
    poolDir = Files.createDirectories(root.resolve("pool"));

    paymentKey =
        PqWalletKeys.sigKey(PqAlgId.ML_DSA_44, PqWalletKeys.KIND_PAYMENT, seed32((byte) 0x11));
    byte[] slhSeed = new byte[48];
    Arrays.fill(slhSeed, (byte) 0x12);
    stakeKey = PqWalletKeys.sigKey(PqAlgId.SLH_DSA_SHA2_128S, PqWalletKeys.KIND_STAKE, slhSeed);
    coldKey = PqWalletKeys.sigKey(PqAlgId.ML_DSA_65, PqWalletKeys.KIND_COLD, seed32((byte) 0x13));
    voteKey = PqWalletKeys.sigKey(PqAlgId.FN_DSA_512, PqWalletKeys.KIND_VOTE, seed32((byte) 0x14));

    // The remaining signature schemes' key files round-trip through the envelope layer
    // (ML-DSA-87 here; ML-DSA-44/65, SLH-DSA and FN-DSA-512 are exercised by signing below).
    PqWalletKeys.SigSkey mldsa87 =
        PqWalletKeys.sigKey(PqAlgId.ML_DSA_87, PqWalletKeys.KIND_PAYMENT, seed32((byte) 0x15));
    PqWalletKeys.writeSigKeyFiles(
        root.resolve("mldsa87.skey"), root.resolve("mldsa87.vkey"), mldsa87);
    assertEquals(
        PqAlgId.ML_DSA_87, PqWalletKeys.parseSigSkeyFile(root.resolve("mldsa87.skey")).alg());
    PqWalletKeys.writeSigKeyFiles(
        root.resolve("payment.skey"), root.resolve("payment.vkey"), paymentKey);
    PqWalletKeys.writeSigKeyFiles(root.resolve("stake.skey"), root.resolve("stake.vkey"), stakeKey);
    PqWalletKeys.writeSigKeyFiles(root.resolve("cold.skey"), root.resolve("cold.vkey"), coldKey);

    // Pool keys in the node directory layout PqPoolKeys loads.
    lavSeed = seed32((byte) 0x33);
    PqWalletKeys.writeLavKeyFiles(
        poolDir.resolve("vrf.skey"), poolDir.resolve("vrf.vkey"), lavSeed, VRF_PARAMS_SEED);
    PqSum6Kes kes = PqWalletKeys.kesKey(PqAlgId.SUM6_KES_FN_DSA_512, seed32((byte) 0x22));
    PqWalletKeys.writeKesKeyFiles(
        poolDir.resolve(PqPoolKeys.KES_SKEY), poolDir.resolve(PqPoolKeys.KES_VKEY), kes);
    PqWalletKeys.writeSigKeyFiles(
        poolDir.resolve(PqPoolKeys.VOTE_SKEY), root.resolve("vote.vkey"), voteKey);
    PqWalletKeys.OpCertIssued opcert = PqWalletKeys.issueOpCert(coldKey, kes.publicKey(), 0, 0);
    originalKesSkey = Files.readAllBytes(poolDir.resolve(PqPoolKeys.KES_SKEY));
    PqWalletKeys.writeEnvelope(
        poolDir.resolve(PqPoolKeys.OPCERT),
        "NodeOperationalCertificate",
        "Node Operational Certificate",
        opcert.certCbor());
  }

  @AfterAll
  static void resetGate() {
    PqNodeGate.reset();
    PqLeiosVoteCaster.clearRegistrations();
    PqProducerRegistry.clear();
  }

  private static PqHeaderCodec.Header decode(byte[] headerBytes) {
    return PqHeaderCodec.read(new CborReader(MemorySegment.ofArray(headerBytes)));
  }

  private static PqHeaderPipeline.Context pipelineCtx(PqOpCertTracker tracker, PqPoolKeys keys) {
    return new PqHeaderPipeline.Context(
        EPOCH_NONCE,
        SLOTS_PER_KES_PERIOD,
        62,
        SIGMA,
        Ratio.ONE,
        Blake2b.hash256(keys.lavVkeyObject()),
        tracker);
  }

  @Test
  void genesisGateParsesAndPropagates() {
    assertTrue(genesis.config().enabled);
    assertEquals(PqAlgId.SUM6_KES_FN_DSA_512, genesis.config().kesAlgorithm());
    assertTrue(genesis.config().opCertReuse);
    assertEquals(PqAlgId.FN_DSA_512, genesis.leiosVoteAlg());
    assertTrue(PqNodeGate.enabled());
    assertTrue(PqNodeGate.pqLeiosVotesEnabled());
    assertArrayEquals(VRF_PARAMS_SEED, genesis.config().vrfSeed);

    // Absent pqCrypto reads disabled — the classical networks' byte-identical default.
    PqGenesis off = PqGenesis.parse("{\"networkMagic\": 1}");
    assertFalse(off.config().enabled);
    assertEquals(null, off.leiosVoteAlg());
    PqGenesis offExplicit = PqGenesis.parse("{\"pqCrypto\": {\"enabled\": false}}");
    assertFalse(offExplicit.config().enabled);
  }

  @Test
  void parallelLeaderScheduleCachesProofs() throws Exception {
    PqPoolKeys keys = PqPoolKeys.loadFrom(poolDir, config);
    assertEquals(PqSum6Kes.Variant.PLAIN, keys.kes().variant());
    PqLeaderSchedule schedule =
        new PqLeaderSchedule(config, keys.lavSigningSeed(), keys.lavVkeyObject());

    List<PqLeaderSchedule.Proven> leaders = schedule.compute(0, 6, EPOCH_NONCE, SIGMA, Ratio.ONE);
    assertEquals(6, leaders.size()); // f = 1: every slot leads
    assertEquals(6, schedule.provesAttempted());
    for (int i = 0; i < 6; i++) {
      assertEquals(i, leaders.get(i).slot());
      assertEquals(LavVrf.OUTPUT_SIZE, leaders.get(i).output().length);
      assertTrue(schedule.leads(i, EPOCH_NONCE));
    }
    // Re-query / reload within the epoch: cache hits, nothing re-proved.
    List<PqLeaderSchedule.Proven> again = schedule.compute(0, 6, EPOCH_NONCE, SIGMA, Ratio.ONE);
    assertEquals(6, again.size());
    assertEquals(6, schedule.provesAttempted(), "cached slots must not be re-proved");
    assertEquals(6, schedule.cachedSlots());

    // σ = 0 under f < 1 never leads, and the forger refuses a non-leader slot.
    PqLeaderSchedule never =
        new PqLeaderSchedule(config, keys.lavSigningSeed(), keys.lavVkeyObject());
    assertTrue(never.compute(0, 3, EPOCH_NONCE, Ratio.ZERO, Ratio.of(1, 20)).isEmpty());
    PqBlockForger forger =
        new PqBlockForger(config, keys, never, new PqOpCertTracker(), SLOTS_PER_KES_PERIOD);
    assertThrows(
        IllegalStateException.class,
        () -> forger.forge(0, 1, null, 0, Blake2b.hash256(new byte[] {9}), 10, 0, EPOCH_NONCE));
  }

  @Test
  void forgingAcrossKesPeriodsWithOpCertReuse() throws Exception {
    // The persisted-evolution assertions rewrite kes.skey; restore the period-0 fixture first.
    Files.write(poolDir.resolve(PqPoolKeys.KES_SKEY), originalKesSkey);
    PqPoolKeys keys = PqPoolKeys.loadFrom(poolDir, config);
    PqLeaderSchedule schedule =
        new PqLeaderSchedule(config, keys.lavSigningSeed(), keys.lavVkeyObject());
    schedule.compute(0, 6, EPOCH_NONCE, SIGMA, Ratio.ONE);
    PqOpCertTracker tracker = new PqOpCertTracker();
    PqBlockForger forger = new PqBlockForger(config, keys, schedule, tracker, SLOTS_PER_KES_PERIOD);
    PqHeaderPipeline.Context ctx = pipelineCtx(tracker, keys);
    byte[] bodyHash = Blake2b.hash256("body".getBytes(java.nio.charset.StandardCharsets.UTF_8));

    // Block 1 (slot 0, KES period 0): full OpCert introduction, compact reuse form.
    PqBlockForger.Forged b1 = forger.forge(0, 1, null, 100, bodyHash, 10, 0, EPOCH_NONCE);
    assertTrue(b1.compact());
    assertTrue(b1.reuseIntroduced());
    PqHeaderCodec.Header h1 = decode(b1.headerBytes());
    assertTrue(h1.compact());
    assertArrayEquals(keys.coldVkeyObject(), h1.coldVkey());
    assertArrayEquals(keys.poolId(), h1.poolKeyHash());
    assertTrue(PqHeaderPipeline.check(b1.headerBytes(), ctx, config).accepted());

    // Block 2 (slot 1, same KES period): OpCert-reuse compact header, empty auth.
    PqBlockForger.Forged b2 =
        forger.forge(1, 2, Blake2b.hash256(b1.headerBytes()), 100, bodyHash, 10, 0, EPOCH_NONCE);
    assertFalse(b2.reuseIntroduced());
    PqHeaderCodec.Header h2 = decode(b2.headerBytes());
    assertTrue(h2.compact());
    assertEquals(null, h2.coldVkey());
    assertEquals(null, h2.ocertSigma());
    var r2 = PqHeaderPipeline.check(b2.headerBytes(), ctx, config);
    assertTrue(r2.accepted(), r2.detail());

    // Block 3 (slot 3, KES period 1): evolution persisted atomically to kes.skey.
    PqBlockForger.Forged b3 =
        forger.forge(3, 3, Blake2b.hash256(b2.headerBytes()), 100, bodyHash, 10, 0, EPOCH_NONCE);
    assertEquals(1, b3.kesPeriod());
    var r3 = PqHeaderPipeline.check(b3.headerBytes(), ctx, config);
    assertTrue(r3.accepted(), r3.detail());
    long[] periodOut = {0};
    byte[][] dataOut = {null};
    PqKesStore.readKesPayload(poolDir.resolve(PqPoolKeys.KES_SKEY), periodOut, dataOut);
    assertEquals(1, periodOut[0], "evolved KES period must be persisted in kes.skey");
    // SIGHUP-style reload picks the evolved period up cleanly.
    assertEquals(1, PqPoolKeys.loadFrom(poolDir, config).kes().period());

    // Rollback past the introduction: the next forge re-introduces the certificate.
    tracker.rollbackPast(-1);
    assertEquals(0, tracker.size());
    PqBlockForger.Forged b4 =
        forger.forge(4, 4, Blake2b.hash256(b3.headerBytes()), 100, bodyHash, 10, 0, EPOCH_NONCE);
    assertTrue(b4.reuseIntroduced());
    assertArrayEquals(keys.coldVkeyObject(), decode(b4.headerBytes()).coldVkey());
    var r4 = PqHeaderPipeline.check(b4.headerBytes(), ctx, config);
    assertTrue(r4.accepted(), r4.detail());
  }

  @Test
  void hashedCompactKesKeyLoadsAndSigns() throws Exception {
    Path dir2 = Files.createDirectories(root.resolve("pool-hashed"));
    Files.copy(poolDir.resolve("vrf.skey"), dir2.resolve("vrf.skey"));
    Files.copy(poolDir.resolve("vrf.vkey"), dir2.resolve("vrf.vkey"));
    PqSum6Kes hashed =
        PqWalletKeys.kesKey(PqAlgId.HASHED_COMPACT_SUM6_KES_FN_DSA_512, seed32((byte) 0x23));
    PqWalletKeys.writeKesKeyFiles(
        dir2.resolve(PqPoolKeys.KES_SKEY), dir2.resolve(PqPoolKeys.KES_VKEY), hashed);
    // The bursa modem type spelling for the hashed-compact variant must also load: rewrite the
    // envelope type in place (same payload) and confirm the loader accepts it.
    String json = Files.readString(dir2.resolve(PqPoolKeys.KES_SKEY));
    json =
        json.replace(
            PqWalletKeys.KES_SIGNING_TYPE, "KesSigningKeyPQ_fndsa512_hashed_compact_EXPERIMENTAL");
    Files.writeString(dir2.resolve(PqPoolKeys.KES_SKEY), json);
    PqWalletKeys.OpCertIssued opcert = PqWalletKeys.issueOpCert(coldKey, hashed.publicKey(), 1, 0);
    PqWalletKeys.writeEnvelope(
        dir2.resolve(PqPoolKeys.OPCERT),
        "NodeOperationalCertificate",
        "Node Operational Certificate",
        opcert.certCbor());

    PqConfig hashedConfig =
        new PqConfig(true, VRF_PARAMS_SEED, PqAlgId.HASHED_COMPACT_SUM6_KES_FN_DSA_512, false);
    PqPoolKeys keys = PqPoolKeys.loadFrom(dir2, hashedConfig);
    assertEquals(PqSum6Kes.Variant.HASHED_COMPACT, keys.kes().variant());
    byte[] body = new byte[64];
    byte[] sig = keys.kes().signObject(0, body);
    assertTrue(PqSum6Kes.verifyObject(keys.hotVkey(), 0, body, sig));

    // The plain-variant config refuses the hashed-compact key set at load.
    assertThrows(java.io.IOException.class, () -> PqPoolKeys.loadFrom(dir2, config));
  }

  /**
   * A bursa/dingo-generated pool carries its operational certificate under the {@code
   * NodeOperationalCertificatePQ_EXPERIMENTAL} envelope type (the spelling pqnet writes and the
   * Dingo PQ loader requires). The same pool must load here: the payload is identical, only the
   * type label differs.
   */
  @Test
  void bursaSpelledOpCertLoads() throws Exception {
    Path dir = Files.createDirectories(root.resolve("pool-bursa-opcert"));
    Files.copy(poolDir.resolve("vrf.skey"), dir.resolve("vrf.skey"));
    Files.write(poolDir.resolve(PqPoolKeys.KES_SKEY), originalKesSkey);
    Files.copy(poolDir.resolve(PqPoolKeys.KES_SKEY), dir.resolve(PqPoolKeys.KES_SKEY));
    String json = Files.readString(poolDir.resolve(PqPoolKeys.OPCERT));
    json =
        json.replace(
            "\"NodeOperationalCertificate\"", "\"NodeOperationalCertificatePQ_EXPERIMENTAL\"");
    Files.writeString(dir.resolve(PqPoolKeys.OPCERT), json);

    PqPoolKeys keys = PqPoolKeys.loadFrom(dir, config);
    PqPoolKeys reference = PqPoolKeys.loadFrom(poolDir, config);
    assertArrayEquals(reference.poolId(), keys.poolId());
    assertArrayEquals(reference.hotVkey(), keys.hotVkey());
  }

  /**
   * A pool dir carrying a classical BLS Leios vote key beside its PQ keys (what pqnet writes on a
   * BLS-votes network) must still load: the BLS file is skipped, not parsed as a PQ key.
   */
  @Test
  void blsVoteKeyBesidePqKeysIsSkipped() throws Exception {
    Path dir = Files.createDirectories(root.resolve("pool-bls-vote"));
    Files.copy(poolDir.resolve("vrf.skey"), dir.resolve("vrf.skey"));
    Files.write(poolDir.resolve(PqPoolKeys.KES_SKEY), originalKesSkey);
    Files.copy(poolDir.resolve(PqPoolKeys.KES_SKEY), dir.resolve(PqPoolKeys.KES_SKEY));
    Files.copy(poolDir.resolve(PqPoolKeys.OPCERT), dir.resolve(PqPoolKeys.OPCERT));
    PqWalletKeys.writeEnvelope(
        dir.resolve(PqPoolKeys.VOTE_SKEY),
        "BLS12-381 Signing Key",
        "BLS Signing Key",
        new byte[] {1, 2, 3});
    PqPoolKeys keys = PqPoolKeys.loadFrom(dir, config);
    assertEquals(null, keys.voteKey(), "a BLS vote key is not a PQ vote key; pool still loads");
  }

  @Test
  void pqWitnessTxAcceptedAndClassicalRejectedBothWays() {
    byte[] paymentHash = PqWalletKeys.credentialHash(paymentKey.verificationKeyObject());
    byte[] addr = new byte[29];
    addr[0] = 0x60; // enterprise, testnet
    System.arraycopy(paymentHash, 0, addr, 1, 28);
    Transaction.Input spent = new Transaction.Input(seed32((byte) 0x01), 0);
    byte[] txId = Blake2b.hash256(new byte[] {7});
    Transaction tx =
        new Transaction(
            txId,
            List.of(spent),
            List.of(new Transaction.Output(addr, Transaction.Value.ada(1_000_000))),
            170_000);
    java.util.function.Supplier<java.util.Map<Transaction.Input, UtxoEntry>> utxo =
        () -> {
          Map<Transaction.Input, UtxoEntry> m = new HashMap<>();
          m.put(spent, new UtxoEntry(1_170_000, Credential.keyHash(paymentHash), MultiAsset.EMPTY));
          return m;
        };

    // PQ witnesses (ML-DSA-44 + SLH-DSA-SHA2-128s) under the gate-propagated validator: accepted.
    byte[][] w44 = PqWalletKeys.signTxHash(paymentKey, txId);
    byte[][] wSlh = PqWalletKeys.signTxHash(stakeKey, txId);
    WitnessSet pqWitnesses =
        new WitnessSet(
            List.of(
                new WitnessSet.VkeyWitness(w44[0], w44[1]),
                new WitnessSet.VkeyWitness(wSlh[0], wSlh[1])));
    LedgerValidator pqValidator = new LedgerValidator(utxo.get());
    PqNodeGate.applyTo(pqValidator);
    pqValidator.applyTransaction(tx, pqWitnesses);
    assertFalse(pqValidator.contains(spent), "PQ-witnessed tx must apply");

    // Classical Ed25519 witness under the PQ-enabled validator: legacy-rejected.
    byte[] edSeed = seed32((byte) 0x42);
    WitnessSet classical =
        new WitnessSet(
            List.of(
                new WitnessSet.VkeyWitness(
                    Ed25519.derivePublicKey(edSeed), Ed25519.sign(edSeed, txId))));
    LedgerValidator pqValidator2 = new LedgerValidator(utxo.get());
    PqNodeGate.applyTo(pqValidator2);
    ValidationException legacy =
        assertThrows(ValidationException.class, () -> pqValidator2.applyTransaction(tx, classical));
    assertTrue(
        legacy.getMessage().contains(PqConfig.ERR_LEGACY_REJECTED.getMessage()),
        legacy.getMessage());

    // PQ witnesses under a classical (PQ-disabled) validator: not-enabled rejected.
    LedgerValidator classicalValidator = new LedgerValidator(utxo.get());
    ValidationException notEnabled =
        assertThrows(
            ValidationException.class, () -> classicalValidator.applyTransaction(tx, pqWitnesses));
    assertTrue(
        notEnabled.getMessage().contains(PqConfig.ERR_NOT_ENABLED.getMessage()),
        notEnabled.getMessage());
  }

  /**
   * The relaxed (witness-only) mempool admission branch must run the PQ witness gate, not the
   * Ed25519-only check: with the gate installed a PQ-signed tx is admitted; without it the same
   * tx is refused. Regression cover for pool2 rejecting every pqload submission live ("invalid
   * vkey witness") while Dingo accepted and forged the same txs.
   */
  @Test
  void relaxedMempoolAdmitsPqWitnessedTxWhenGateInstalled() {
    byte[] paymentHash = PqWalletKeys.credentialHash(paymentKey.verificationKeyObject());
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentHash, 0, addr, 1, 28);
    Transaction.Input spent = new Transaction.Input(seed32((byte) 0x01), 0);
    byte[] rawBody =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(spent.txId())
            .writeUInt(spent.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(addr)
            .writeUInt(1)
            .writeUInt(1_000_000)
            .writeUInt(2)
            .writeUInt(170_000)
            .toByteArray();
    byte[] txId = Blake2b.hash256(rawBody);
    byte[][] w = PqWalletKeys.signTxHash(paymentKey, txId);
    byte[] rawWits =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(w[0])
            .writeBytes(w[1])
            .toByteArray();
    byte[] txCbor =
        new com.zw3rk.bean.cbor.CborWriter()
            .writeArrayHeader(4)
            .writeEncoded(rawBody)
            .writeEncoded(rawWits)
            .writeBool(true)
            .writeNull()
            .toByteArray();

    com.zw3rk.bean.ledger.conway.Mempool gated = com.zw3rk.bean.ledger.conway.Mempool.witnessesValid(1 << 20);
    gated.setPqConfig(config);
    assertTrue(
        gated.admit(txCbor) instanceof com.zw3rk.bean.ledger.conway.Mempool.Accepted,
        "PQ-signed tx must be admitted on a PQ network");

    com.zw3rk.bean.ledger.conway.Mempool ungated =
        com.zw3rk.bean.ledger.conway.Mempool.witnessesValid(1 << 20);
    assertTrue(
        ungated.admit(txCbor) instanceof com.zw3rk.bean.ledger.conway.Mempool.Rejected,
        "same tx refused without the PQ gate");
    assertEquals(0, ungated.size());
  }

  @Test
  void leiosFnDsaVotesAndVoteListCertificate() throws Exception {
    PqPoolKeys keys = PqPoolKeys.loadFrom(poolDir, config);
    assertTrue(keys.voteKey() != null, "pool fixture carries an FN-DSA-512 vote key");
    PqLeiosVoteCaster.register(keys.poolId(), keys.voteKey());

    // Demo vote over the announcing RB hash, verified through the gate.
    byte[] rbHash = seed32((byte) 0x41);
    DemoLeiosNotify.Vote vote = PqLeiosVoteCaster.castFor(keys.poolId(), 0, rbHash).orElseThrow();
    assertTrue(
        PqLeiosVoteCaster.verifyVote(
            keys.voteKey().verificationKeyObject(), rbHash, vote.signature()));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            PqLeiosVotes.verifyVote(
                keys.voteKey().verificationKeyObject(),
                rbHash,
                vote.signature(),
                PqConfig.disabled()));

    // Committee of three; seat 0 is this pool (its registered FN-DSA-512 vote key).
    LeiosCommittee committee =
        LeiosCommittee.ofSeats(
            List.of(
                new LeiosCommittee.Member(seed32((byte) 0x31), 100, 0),
                new LeiosCommittee.Member(seed32((byte) 0x32), 100, 1),
                new LeiosCommittee.Member(seed32((byte) 0x33), 100, 2)),
            300,
            300);
    PqWalletKeys.SigSkey seat1 =
        PqWalletKeys.sigKey(PqAlgId.FN_DSA_512, PqWalletKeys.KIND_VOTE, seed32((byte) 0x21));
    PqWalletKeys.SigSkey seat2 =
        PqWalletKeys.sigKey(PqAlgId.FN_DSA_512, PqWalletKeys.KIND_VOTE, seed32((byte) 0x22));
    List<byte[]> committeePks =
        List.of(
            keys.voteKey().verificationKeyObject(),
            seat1.verificationKeyObject(),
            seat2.verificationKeyObject());

    byte[] electionId = new byte[8];
    electionId[0] = 5;
    byte[] ebHash = seed32((byte) 0x55);
    PqVoteListAssembler assembler = new PqVoteListAssembler(electionId, ebHash);
    assertTrue(assembler.offer(0, keys.voteKey()));
    assertTrue(assembler.offer(1, seat1));
    assertTrue(assembler.offer(2, seat2));
    assertFalse(assembler.offer(1, seat1), "duplicate signer refused");

    LeiosCertificate cert = assembler.certificate();
    assertTrue(cert.isPqVoteList());
    EbCertVerifier.Result result = assembler.verify(committee, committeePks, 3, 4);
    assertTrue(result.valid(), result.reason());

    // The same body verifies through the ledger-dijkstra vote-list certificate codec.
    assertTrue(
        PqVoteListCertificate.verify(
            cert.aggregatedVoteSig(), committeePks, assembler.signedMessage(), config));
    // And is refused as not-enabled while PQ is off (the Musashi posture).
    EbCertVerifier.Result off =
        EbCertVerifier.verifyPqVoteList(
            committee, committeePks, cert, electionId, ebHash, 3, 4, PqConfig.disabled());
    assertFalse(off.valid());
    assertTrue(off.reason().contains("not enabled"), off.reason());
  }
}
