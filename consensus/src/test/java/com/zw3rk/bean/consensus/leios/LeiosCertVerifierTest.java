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
package com.zw3rk.bean.consensus.leios;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.leios.LeiosCert;
import com.zw3rk.bean.network.protocols.leios.LeiosCertificate;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/** Tests for {@link LeiosCertVerifier} and {@link DijkstraBlock#extractLeiosCert}. */
final class LeiosCertVerifierTest {

  private static final long TAU_NUM = 3;
  private static final long TAU_DEN = 4;

  private static byte[] pid(int n) {
    byte[] b = new byte[28];
    for (int i = 0; i < 28; i++) {
      b[i] = (byte) (n * 17 + i);
    }
    return b;
  }

  private static byte[] rbHash(int seed) {
    byte[] b = new byte[32];
    for (int i = 0; i < 32; i++) {
      b[i] = (byte) (seed * 29 + i);
    }
    return b;
  }

  private static byte[] eid(int seed) {
    byte[] b = new byte[8];
    b[7] = (byte) seed;
    return b;
  }

  /** stakes 100, 200, 300 (total 600) — seats: 0→100, 1→200, 2→300. */
  private static LeiosCommittee committee() {
    return LeiosCommittee.select(
        List.of(new PoolStake(pid(1), 100), new PoolStake(pid(2), 200), new PoolStake(pid(3), 300)),
        1,
        1);
  }

  private static List<byte[]> keys(LeiosCommittee c) {
    List<byte[]> keys = new ArrayList<>();
    for (LeiosCommittee.Member m : c.members()) {
      keys.add(BlsVote.publicKey(BlsVote.demoVoteSecretKeyFromPoolId(m.poolId())));
    }
    return keys;
  }

  private static byte[] createRespinCert(
      LeiosCommittee c, List<Integer> signers, byte[] parentHash) {
    List<byte[]> sigs = new ArrayList<>();
    byte[] preimage = LeiosVoteTally.preimage(parentHash);
    for (int id : signers) {
      BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(c.member(id).orElseThrow().poolId());
      sigs.add(BlsVote.signDemoVote(sk, preimage));
    }
    byte[] agg = BlsVote.aggregateSignatures(sigs);
    byte[] bitfield = LeiosCert.bitfield(c.size(), signers);
    return new LeiosCert(bitfield, agg).encode();
  }

  private static byte[] createCip164Cert(
      LeiosCommittee c, List<Integer> signers, byte[] eid, byte[] parentHash) {
    List<byte[]> sigs = new ArrayList<>();
    for (int id : signers) {
      BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(c.member(id).orElseThrow().poolId());
      sigs.add(BlsVote.signVoteMessage(sk, eid, parentHash));
    }
    byte[] agg = BlsVote.aggregateSignatures(sigs);
    return new LeiosCertificate(eid, parentHash, signers, List.of(), agg).encode();
  }

  /** A 2-element certificate signed over the raw announcing hash (the W49 message). */
  private static byte[] createRawMessageCert(
      LeiosCommittee c, List<Integer> signers, byte[] parentHash) {
    List<byte[]> sigs = new ArrayList<>();
    for (int id : signers) {
      BigInteger sk = BlsVote.demoVoteSecretKeyFromPoolId(c.member(id).orElseThrow().poolId());
      sigs.add(BlsVote.signDemoVote(sk, parentHash));
    }
    byte[] agg = BlsVote.aggregateSignatures(sigs);
    byte[] bitfield = LeiosCert.bitfield(c.size(), signers);
    return new LeiosCert(bitfield, agg).encode();
  }

  @AfterEach
  void resetPrototype() {
    LeiosPrototype.resetForTesting();
  }

  @Test
  void w49RefusesTheArity5Certificate() {
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    byte[] parentHash = rbHash(30);
    byte[] cert = createCip164Cert(c, List.of(1, 2), eid(3), parentHash);
    // Off W49 the 5-element CIP-0164 form verifies (the pre-freeze behaviour).
    assertTrue(LeiosCertVerifier.verify(cert, parentHash, c, k, TAU_NUM, TAU_DEN));
    // Under W49 it is refused: leios-main carries the 2-element form only.
    LeiosPrototype.arm(LeiosPrototype.W49);
    assertFalse(LeiosCertVerifier.verify(cert, parentHash, c, k, TAU_NUM, TAU_DEN));
  }

  @Test
  void w49VerifiesTheRawMessageCertificate() {
    LeiosPrototype.arm(LeiosPrototype.W49);
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    byte[] parentHash = rbHash(31);
    // Seats {1, 2} = 500 >= 450, signed over the raw hash as upstream does.
    byte[] cert = createRawMessageCert(c, List.of(1, 2), parentHash);
    assertTrue(LeiosCertVerifier.verify(cert, parentHash, c, k, TAU_NUM, TAU_DEN));
  }

  @Test
  void rawMessageCertificateDoesNotVerifyOffW49() {
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    byte[] parentHash = rbHash(32);
    byte[] cert = createRawMessageCert(c, List.of(1, 2), parentHash);
    // Unarmed the verifier expects the 34-byte preimage signature.
    assertFalse(LeiosCertVerifier.verify(cert, parentHash, c, k, TAU_NUM, TAU_DEN));
  }

  @Test
  void verifyRespinCertValidQuorum() {
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    byte[] parentHash = rbHash(10);
    // Seats {1, 2} = 200 + 300 = 500 >= 3/4 * 600 = 450
    byte[] cert = createRespinCert(c, List.of(1, 2), parentHash);

    LeiosCertVerifier verifier = new LeiosCertVerifier(c, k, TAU_NUM, TAU_DEN);
    assertTrue(verifier.verify(cert, parentHash));
    assertTrue(LeiosCertVerifier.verify(cert, parentHash, c, k, TAU_NUM, TAU_DEN));
  }

  @Test
  void verifyRespinCertBelowQuorumFails() {
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    byte[] parentHash = rbHash(11);
    // Seats {0, 1} = 100 + 200 = 300 < 450
    byte[] cert = createRespinCert(c, List.of(0, 1), parentHash);

    LeiosCertVerifier verifier = new LeiosCertVerifier(c, k, TAU_NUM, TAU_DEN);
    assertFalse(verifier.verify(cert, parentHash));
  }

  @Test
  void verifyRespinCertTamperedSignatureFails() {
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    byte[] parentHash = rbHash(12);
    byte[] certBytes = createRespinCert(c, List.of(1, 2), parentHash);
    LeiosCert cert = LeiosCert.decode(certBytes);
    byte[] badSig = cert.aggregatedSignature().clone();
    badSig[0] ^= 0x01;
    byte[] tamperedCert = new LeiosCert(cert.signers(), badSig).encode();

    LeiosCertVerifier verifier = new LeiosCertVerifier(c, k, TAU_NUM, TAU_DEN);
    assertFalse(verifier.verify(tamperedCert, parentHash));
  }

  @Test
  void verifyRespinCertWrongParentHashFails() {
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    byte[] parentHashA = rbHash(13);
    byte[] parentHashB = rbHash(14);
    byte[] cert = createRespinCert(c, List.of(1, 2), parentHashA);

    LeiosCertVerifier verifier = new LeiosCertVerifier(c, k, TAU_NUM, TAU_DEN);
    assertFalse(verifier.verify(cert, parentHashB));
  }

  @Test
  void verifyCip164CertValidQuorum() {
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    byte[] parentHash = rbHash(20);
    byte[] eid = eid(1);
    // Seats {1, 2} = 500 >= 450
    byte[] cert = createCip164Cert(c, List.of(1, 2), eid, parentHash);

    LeiosCertVerifier verifier = new LeiosCertVerifier(c, k, TAU_NUM, TAU_DEN);
    assertTrue(verifier.verify(cert, parentHash));
  }

  @Test
  void verifyCip164CertBelowQuorumFails() {
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    byte[] parentHash = rbHash(21);
    byte[] eid = eid(2);
    // Seats {0, 1} = 300 < 450
    byte[] cert = createCip164Cert(c, List.of(0, 1), eid, parentHash);

    LeiosCertVerifier verifier = new LeiosCertVerifier(c, k, TAU_NUM, TAU_DEN);
    assertFalse(verifier.verify(cert, parentHash));
  }

  @Test
  void verifyCip164CertTamperedSignatureFails() {
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    byte[] parentHash = rbHash(22);
    byte[] eid = eid(3);
    byte[] certBytes = createCip164Cert(c, List.of(1, 2), eid, parentHash);
    LeiosCertificate cert = LeiosCertificate.decode(certBytes);
    byte[] badSig = cert.aggregatedVoteSig().clone();
    badSig[0] ^= 0x01;
    byte[] tamperedCert =
        new LeiosCertificate(
                cert.electionId(),
                cert.ebHash(),
                cert.persistentVoters(),
                cert.nonpersistentVoters(),
                badSig)
            .encode();

    LeiosCertVerifier verifier = new LeiosCertVerifier(c, k, TAU_NUM, TAU_DEN);
    assertFalse(verifier.verify(tamperedCert, parentHash));
  }

  @Test
  void verifyCip164CertWrongParentHashFails() {
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    byte[] parentHashA = rbHash(23);
    byte[] parentHashB = rbHash(24);
    byte[] eid = eid(4);
    byte[] cert = createCip164Cert(c, List.of(1, 2), eid, parentHashA);

    LeiosCertVerifier verifier = new LeiosCertVerifier(c, k, TAU_NUM, TAU_DEN);
    assertFalse(verifier.verify(cert, parentHashB));
  }

  @Test
  void verifyMalformedCertReturnsFalse() {
    LeiosCommittee c = committee();
    List<byte[]> k = keys(c);
    byte[] parentHash = rbHash(30);
    LeiosCertVerifier verifier = new LeiosCertVerifier(c, k, TAU_NUM, TAU_DEN);

    assertFalse(verifier.verify(null, parentHash));
    assertFalse(verifier.verify(new byte[0], parentHash));
    assertFalse(verifier.verify(new byte[] {0x01, 0x02, 0x03}, parentHash)); // not CBOR array
    assertFalse(
        verifier.verify(
            new CborWriter()
                .writeArrayHeader(3)
                .writeUInt(1)
                .writeUInt(2)
                .writeUInt(3)
                .toByteArray(),
            parentHash)); // invalid arity 3
  }

  private static byte[] dummyDijkstraHeader() {
    byte[] headerBody =
        BlockForge.headerBody(
            1L,
            100L,
            null,
            new byte[32],
            new byte[32],
            new BlockForge.VrfCert(new byte[64], new byte[80]),
            0,
            new byte[32],
            new OperationalCert(new byte[32], 0, 0, new byte[64]),
            12,
            0);
    return new CborWriter()
        .writeArrayHeader(2)
        .writeEncoded(headerBody)
        .writeBytes(new byte[448])
        .toByteArray();
  }

  @Test
  void extractLeiosCertNonSegregatedAndSegregated() {
    byte[] certBytes = new CborWriter().writeBytes(new byte[] {0x01, 0x02, 0x03}).toByteArray();
    byte[] header = dummyDijkstraHeader();

    // 1. Non-segregated body with cert
    byte[] nonSegBody =
        NonSegregatedBlockBody.assemble(
            Optional.empty(), List.of(), Optional.of(certBytes), Optional.empty());
    byte[] nonSegBlock =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(8) // Dijkstra arm
            .writeArrayHeader(2)
            .writeEncoded(header)
            .writeEncoded(nonSegBody)
            .toByteArray();

    BlockView nonSegView = BlockView.decode(nonSegBlock);
    Optional<byte[]> extracted1 = DijkstraBlock.extractLeiosCert(nonSegView);
    assertTrue(extracted1.isPresent());
    assertArrayEquals(certBytes, extracted1.get());

    // Overload on raw bytes
    Optional<byte[]> extractedRaw = DijkstraBlock.extractLeiosCert(nonSegBlock);
    assertTrue(extractedRaw.isPresent());
    assertArrayEquals(certBytes, extractedRaw.get());

    // 2. Non-segregated body with nil cert
    byte[] nonSegNilBody =
        NonSegregatedBlockBody.assemble(
            Optional.empty(), List.of(), Optional.empty(), Optional.empty());
    byte[] nonSegNilBlock =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(8)
            .writeArrayHeader(2)
            .writeEncoded(header)
            .writeEncoded(nonSegNilBody)
            .toByteArray();
    BlockView nonSegNilView = BlockView.decode(nonSegNilBlock);
    assertTrue(DijkstraBlock.extractLeiosCert(nonSegNilView).isEmpty());

    // 3. Segregated 6-segment block with cert
    byte[] segBlock =
        DijkstraBlock.encode(
            header,
            new byte[] {(byte) 0x80}, // txBodies
            new byte[] {(byte) 0x80}, // txWitnessSets
            new byte[] {(byte) 0x80}, // auxiliaryData
            new byte[] {(byte) 0x80}, // invalidTransactions
            certBytes,
            DijkstraBlock.absentPerasCertSegment());
    BlockView segView = BlockView.decode(segBlock);
    Optional<byte[]> extracted2 = DijkstraBlock.extractLeiosCert(segView);
    assertTrue(extracted2.isPresent());
    assertArrayEquals(certBytes, extracted2.get());

    // 4. Segregated 6-segment block with nil cert
    byte[] segNilBlock =
        DijkstraBlock.encode(
            header,
            new byte[] {(byte) 0x80},
            new byte[] {(byte) 0x80},
            new byte[] {(byte) 0x80},
            new byte[] {(byte) 0x80},
            DijkstraBlock.absentLeiosCertSegment(),
            DijkstraBlock.absentPerasCertSegment());
    BlockView segNilView = BlockView.decode(segNilBlock);
    assertTrue(DijkstraBlock.extractLeiosCert(segNilView).isEmpty());
  }
}
