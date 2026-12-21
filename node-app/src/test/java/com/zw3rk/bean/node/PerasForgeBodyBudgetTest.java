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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockPacker;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.consensus.peras.PerasBoostedBlock;
import com.zw3rk.bean.consensus.peras.PerasCert;
import com.zw3rk.bean.consensus.peras.PerasCertVerifier;
import com.zw3rk.bean.consensus.peras.PerasCommittee;
import com.zw3rk.bean.consensus.peras.PerasEpochContextResolver;
import com.zw3rk.bean.consensus.peras.PerasParams;
import com.zw3rk.bean.consensus.peras.PerasRational;
import com.zw3rk.bean.consensus.peras.PerasRoundNo;
import com.zw3rk.bean.consensus.peras.PerasVote;
import com.zw3rk.bean.consensus.peras.PerasVoteEligibilityProof;
import com.zw3rk.bean.consensus.peras.PerasVoteVerifier;
import com.zw3rk.bean.consensus.peras.PerasWeight;
import com.zw3rk.bean.consensus.peras.PerasWfa;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Nonce;
import com.zw3rk.bean.ledger.conway.RawTx;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.blockfetch.DijkstraNonSegregatedBody;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.network.protocols.ProtocolException;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TreeMap;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * Wave P5 combined Leios+Peras forge gates: the real body-size budget (a Dijkstra W36+ block
 * carrying BOTH a Leios cert and a large cooldown Peras cert never exceeds {@code
 * maxBlockBodySize}), ConwayBlockBody round-trip of both certs, and the BlockValidator in-body
 * cert gate (fail-closed with enforcement off — the W41 regression posture — verifying when the
 * devnet-only {@code --peras + cert.enforce} opt-in is on, rejecting tampered certs).
 */
class PerasForgeBodyBudgetTest {

  private static final PerasParams PARAMS =
      new PerasParams(
          2, 3, 90, 487, 30, new PerasWeight(15), PerasRational.of(3, 4), PerasRational.of(2, 100), 5);
  private static final long[] STAKES = {400, 350, 150, 60, 40};
  private static final Path RB_67555 =
      Path.of("src/test/resources/leios/rb-67555-dijkstra-nonseg-330tx.cbor");

  @AfterEach
  void clearStatics() {
    BlockValidator.installPerasCertEnforcement(false, null, null);
    ProducerWiring.setPerasCertSupplierForForge(null);
  }

  private static byte[] poolId(int i) {
    byte[] id = new byte[28];
    Arrays.fill(id, (byte) (i + 1));
    return id;
  }

  private static BigInteger secretKey(int i) {
    return BlsVote.secretKeyFromSeed(("peras-p5-key-" + i).getBytes(StandardCharsets.US_ASCII));
  }

  private static PerasCommittee committee() {
    Nonce nonce = new Nonce(new byte[32]);
    Arrays.fill(nonce.value(), (byte) 0x5A);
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
            0, PerasRoundNo.ZERO, new PerasRoundNo(1000), committee, 0L, 90L));
  }

  /** A cryptographically valid round-0 Origin cert (seats 0,1,2 = 90% >= 77% quorum). */
  private static PerasCert validCert0(PerasCommittee committee) {
    List<PerasVote> votes = new ArrayList<>();
    for (int pool : new int[] {0, 1, 2}) {
      votes.add(
          PerasVoteVerifier.forgeVoteIfEligible(
                  committee, pool, secretKey(pool), PerasRoundNo.ZERO, PerasBoostedBlock.origin())
              .orElseThrow());
    }
    PerasCert cert = PerasCertVerifier.forgeCert(votes);
    assertTrue(new PerasCertVerifier(PARAMS).verify(committee, cert).valid());
    return cert;
  }

  /** A ~17 KB cert-shaped record: 350 non-persistent VRF outputs (body-budget bulk only). */
  private static PerasCert largeCert() {
    Map<Integer, PerasVoteEligibilityProof> voters = new TreeMap<>();
    for (int seat = 0; seat < 350; seat++) {
      byte[] sig = new byte[48];
      Arrays.fill(sig, (byte) (seat + 1));
      voters.put(seat, PerasVoteEligibilityProof.nonPersistent(sig));
    }
    byte[] hash = new byte[32];
    Arrays.fill(hash, (byte) 7);
    return new PerasCert(
        new PerasRoundNo(3),
        PerasBoostedBlock.ofPoint(270, hash),
        new com.zw3rk.bean.consensus.peras.PerasCertVoters(voters),
        new byte[48]);
  }

  private static byte[] leiosCertBytes(int fill) {
    byte[] bitfield = new byte[16];
    Arrays.fill(bitfield, (byte) fill);
    byte[] sig = new byte[48];
    Arrays.fill(sig, (byte) (fill + 1));
    return new CborWriter().writeArrayHeader(2).writeBytes(bitfield).writeBytes(sig).toByteArray();
  }

  private static List<RawTx> candidates(int count, int bodyBytes) {
    List<RawTx> txs = new ArrayList<>();
    for (int i = 0; i < count; i++) {
      // The packer decodes the witness set (declared ex-units), so parts must be real CBOR:
      // a tx body map carrying the bulk bytes under key 2, and an empty witness-set map.
      byte[] bulk = new byte[bodyBytes];
      Arrays.fill(bulk, (byte) i);
      byte[] body =
          new CborWriter(bodyBytes + 16).writeMapHeader(1).writeUInt(2).writeBytes(bulk).toByteArray();
      byte[] witness = {(byte) 0xA0};
      txs.add(new RawTx(body, witness, null, true));
    }
    return txs;
  }

  private static byte[] assembleActual(
      List<RawTx> selected, byte[] leios, Optional<byte[]> peras) {
    List<byte[]> whole = new ArrayList<>();
    for (RawTx tx : selected) {
      whole.add(
          NonSegregatedBlockBody.blockTransaction(
              tx.body(), tx.witnessSet(), tx.auxiliaryData(), tx.valid()));
    }
    return NonSegregatedBlockBody.assembleW36(whole, Optional.ofNullable(leios), peras);
  }

  @Test
  void combinedLeiosAndPerasCertsFitMaxBlockBodySizeWithRealReservation() throws Exception {
    PerasCert peras = largeCert();
    byte[] perasBytes = peras.encode();
    assertTrue(perasBytes.length > 15_000 && perasBytes.length < 20_000, perasBytes.length + "B");
    // The ledger peras_certificate slot is a byte string wrapping the cert CBOR.
    byte[] perasSegment = new CborWriter().writeBytes(perasBytes).toByteArray();
    byte[] leios = leiosCertBytes(0x11);
    long maxBody = 90_000;

    // The real reservation: leiosCertSegment.length + perasCertSegment.length.
    long reserved =
        ProducerWiring.extraBodyBytesForForge(
            12, slot -> Optional.of(leios), 100L, () -> Optional.of(peras));
    assertEquals((long) leios.length + perasSegment.length, reserved);
    // Steady state (no cert): the absent 1-byte segment, identical to the pre-Peras budget.
    assertEquals(
        (long) leios.length + DijkstraBlock.absentPerasCertSegment().length,
        ProducerWiring.extraBodyBytesForForge(12, slot -> Optional.of(leios), 100L, Optional::empty));
    assertEquals(
        1L + DijkstraBlock.absentPerasCertSegment().length,
        ProducerWiring.extraBodyBytesForForge(12, null, 100L, null));

    var limits = new BlockPacker.Limits(maxBody);
    var packed =
        BlockPacker.pack(
            candidates(300, 1000),
            tx -> tx,
            limits,
            reserved,
            BlockPacker.BodyFormat.NON_SEGREGATED_W42);
    assertTrue(packed.bodySize() <= maxBody, "packed bodySize " + packed.bodySize());
    byte[] actual = assembleActual(packed.selected(), leios, Optional.of(perasSegment));
    assertTrue(
        actual.length <= maxBody,
        "actual W36 body with BOTH certs is " + actual.length + "B > maxBlockBodySize " + maxBody);

    // The pre-P5 budget (absent-segment reservation) would have overfilled the block: the
    // same packer selects strictly more bytes and the assembled body busts the limit — the
    // WrongBlockBodySizeBBODY this wave exists to prevent.
    long naiveReserved =
        (long) leios.length + DijkstraBlock.absentPerasCertSegment().length;
    var naivePacked =
        BlockPacker.pack(
            candidates(300, 1000),
            tx -> tx,
            limits,
            naiveReserved,
            BlockPacker.BodyFormat.NON_SEGREGATED_W42);
    byte[] naiveActual = assembleActual(naivePacked.selected(), leios, Optional.of(perasSegment));
    assertTrue(
        naiveActual.length > maxBody,
        "without the real reservation the body would exceed maxBlockBodySize: " + naiveActual.length);

    // Round-trip on the budget body: both cert slots extract verbatim (raw observer skips txs).
    org.junit.jupiter.api.Assertions.assertArrayEquals(
        leios, NonSegregatedBlockBody.leiosCertificate(actual).orElseThrow());
    org.junit.jupiter.api.Assertions.assertArrayEquals(
        perasSegment, NonSegregatedBlockBody.perasCertificate(actual).orElseThrow());
    org.junit.jupiter.api.Assertions.assertArrayEquals(
        perasSegment, ConwayBlockBody.extractPerasCert(actual).orElseThrow());
    assertEquals(peras, PerasCert.decode(perasBytes));

    // Ledger round-trip with genuine transactions: ConwayBlockBody decodes the combined body
    // (both certs present) and keeps every transaction. The genuine block is W35-shaped
    // (3-element transactions), so re-emit each as a W36 block_transaction (4th element valid).
    BlockView genuineView = genuine();
    NonSegregatedBlockBody genuineBody =
        NonSegregatedBlockBody.decode(genuineView.bodySegments().get(0));
    List<byte[]> w36Txs = new ArrayList<>();
    for (byte[] item : genuineBody.transactions()) {
      var r = new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(item));
      assertEquals(3L, r.readArrayHeader());
      byte[] txBody = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
      byte[] txWitness = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
      byte[] txAux = r.readRawItem().toArray(java.lang.foreign.ValueLayout.JAVA_BYTE);
      w36Txs.add(
          NonSegregatedBlockBody.blockTransaction(
              txBody, txWitness, txAux.length == 1 && txAux[0] == (byte) 0xF6 ? null : txAux, true));
    }
    byte[] combined =
        NonSegregatedBlockBody.assembleW36(w36Txs, Optional.of(leios), Optional.of(perasSegment));
    ConwayBlockBody decoded = ConwayBlockBody.decodeNonSegregated(combined);
    assertEquals(genuineBody.transactions().size(), decoded.transactions().size());
    org.junit.jupiter.api.Assertions.assertArrayEquals(
        perasSegment, ConwayBlockBody.extractPerasCert(combined).orElseThrow());
  }

  // ---- BlockValidator in-body cert gate -------------------------------------------------------

  private static BlockView genuine() throws Exception {
    BlockView view = BlockView.decode(BlockView.unwrapFetchedBlock(Files.readAllBytes(RB_67555)));
    assertTrue(view.isNonSegregatedDijkstra());
    return view;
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

  @Test
  void inBodyPerasCertGateFailsClosedWhenEnforcementOffAndVerifiesWhenOn() throws Exception {
    var committee = committee();
    var resolver = resolver(committee);
    PerasCert valid = validCert0(committee);
    BlockView view = withPerasCertificate(genuine(), new CborWriter().writeBytes(valid.encode()).toByteArray());

    // Enforcement OFF (default posture): even a VALID cert is refused — the rc-2026w41
    // fail-closed verdict Regression_lf4_w41_bbody_rules pins, unchanged by Wave P5.
    var off = enforcing(view);
    off.setPerasCertEnforcement(false, resolver, new PerasCertVerifier(PARAMS));
    ProtocolException refusedOff =
        assertThrows(ProtocolException.class, () -> off.judgeBlockBodySize(view, pointOf(view)));
    assertTrue(refusedOff.getMessage().contains("PerasCertValidationFailed"), refusedOff.getMessage());

    // Enforcement ON (devnet opt-in): the valid cert passes the BBODY gate. C-2 expiry now
    // also applies, so the verifier carries a large certMaxRounds: the genuine fixture block
    // sits far past round 0 + 487 rounds of the test context (slot-derived block round).
    var on = enforcing(view);
    var largeExpiryParams =
        new PerasParams(
            2, 3, 90, 100_000, 30, new PerasWeight(15), PerasRational.of(3, 4), PerasRational.of(2, 100), 5);
    on.setPerasCertEnforcement(true, resolver, new PerasCertVerifier(largeExpiryParams));
    on.judgeBlockBodySize(view, pointOf(view)); // must not throw

    // Enforcement ON + tampered aggregate signature: refused fail-closed.
    byte[] tamperedSig = valid.signature();
    tamperedSig[0] ^= 0x01;
    PerasCert tampered =
        new PerasCert(valid.roundNo(), valid.boostedBlock(), valid.voters(), tamperedSig);
    // (A flipped first byte may also break the point encoding; either way it must refuse.)
    BlockView tamperedView = withPerasCertificate(genuine(), new CborWriter().writeBytes(tampered.encode()).toByteArray());
    ProtocolException refusedTampered =
        assertThrows(
            ProtocolException.class, () -> on.judgeBlockBodySize(tamperedView, pointOf(tamperedView)));
    assertTrue(
        refusedTampered.getMessage().contains("PerasCertValidationFailed"),
        refusedTampered.getMessage());

    // H-7 bodySize honesty: withPerasCertificate splices a cert WITHOUT updating
    // header.bodySize, so the declared size no longer matches the actual body. Monitor-only
    // (the default) the mismatch is logged; with blockBodySizeEnforce=true the validator must
    // refuse WrongBlockBodySizeBBODY instead of passing silently — proving the fixture cannot
    // hide a size lie (real ForgeLoop stamps the honest size, see ForgeLoopTest).
    long actualBodySize =
        view.bodySegments().stream().mapToLong(s -> (long) s.length).sum();
    assertTrue(
        actualBodySize != view.header().bodySize(),
        "fixture header.bodySize is stale after splicing (precondition): declared "
            + view.header().bodySize()
            + " actual "
            + actualBodySize);
    var sizeEnforcing = enforcing(view);
    sizeEnforcing.setPerasCertEnforcement(true, resolver, new PerasCertVerifier(largeExpiryParams));
    sizeEnforcing.setBlockBodySizeEnforce(true);
    ProtocolException refusedSize =
        assertThrows(ProtocolException.class, () -> sizeEnforcing.judgeBlockBodySize(view, pointOf(view)));
    assertTrue(
        refusedSize.getMessage().contains("WrongBlockBodySize")
            || refusedSize.getMessage().contains("body size")
            || refusedSize.getMessage().contains("declared"),
        refusedSize.getMessage());

    // Enforcement ON but nothing wired to verify against: still fail-closed.
    var unwired = enforcing(view);
    unwired.setPerasCertEnforcement(true, null, null);
    ProtocolException refusedUnwired =
        assertThrows(ProtocolException.class, () -> unwired.judgeBlockBodySize(view, pointOf(view)));
    assertTrue(
        refusedUnwired.getMessage().contains("PerasCertValidationFailed"),
        refusedUnwired.getMessage());
  }
}
