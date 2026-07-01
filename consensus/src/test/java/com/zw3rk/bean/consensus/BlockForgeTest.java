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
package com.zw3rk.bean.consensus;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.sodium.SodiumVrf;
import com.zw3rk.bean.ledger.conway.BlockBody;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RawTx;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Forging a Conway header end-to-end from the M3 crypto: a VRF cert for the slot, an operational
 * cert authorizing the hot KES key, and the KES signature over the assembled header_body — all of
 * which verify, so the forged header is internally consistent (byte-exact node acceptance is the
 * M3.5 devnet check).
 */
final class BlockForgeTest {

  private static byte[] bytes(int b, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (b + i);
    }
    return a;
  }

  @Test
  void sanityVrfRoundTripInThisModule() {
    SodiumVrf.KeyPair k = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    byte[] msg = "praos vrf input".getBytes();
    byte[] proof = SodiumVrf.prove(k.secretKey(), msg);
    assertTrue(
        SodiumVrf.verify(k.verificationKey(), msg, proof).isPresent(),
        "a basic VRF round-trip must work in ledger-conway too");

    // The exact 32-byte VRF input the forge uses, round-tripped directly.
    byte[] input = LeaderElection.vrfInput(1000, bytes(4, 32));
    assertEquals(32, input.length);
    byte[] proof32 = SodiumVrf.prove(k.secretKey(), input);
    assertTrue(
        SodiumVrf.verify(k.verificationKey(), input, proof32).isPresent(),
        "the 32-byte VRF-input round-trip must verify");
  }

  @Test
  void forgesASelfConsistentSignedHeader() {
    // Pool keys: a hot KES key, an offline cold key, and a VRF key.
    Sum6Kes.SignKey kesKey = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kesKey);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));

    // The cold key authorizes the hot KES key from period 0.
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);

    // Evaluate this slot's VRF and assemble the header_body.
    long slot = 1000;
    byte[] nonce = bytes(4, 32);
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, nonce, vrf.secretKey());
    byte[] bodyHash = bytes(5, 32);
    byte[] headerBody =
        BlockForge.headerBody(
            7, slot, null, coldVkey, vrf.verificationKey(), cert, 1234, bodyHash, opcert, 10, 0);

    byte[] header = BlockForge.forgeHeader(headerBody, kesKey, 0);

    // header = [header_body, kes_signature]
    CborReader r = new CborReader(MemorySegment.ofArray(header));
    assertEquals(2, r.readArrayHeader());
    byte[] decodedBody = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    byte[] kesSignature = r.readByteString().toArray(ValueLayout.JAVA_BYTE);

    assertArrayEquals(headerBody, decodedBody, "header_body spliced in verbatim");
    assertEquals(Sum6Kes.SIGNATURE_SIZE, kesSignature.length);
    assertTrue(
        Sum6Kes.verify(kesVkey, 0, decodedBody, kesSignature),
        "the KES signature over the header_body verifies");
    assertTrue(opcert.verify(coldVkey), "the operational cert authorizes the hot KES key");

    // The VRF cert is valid for the slot's input and its output matches.
    byte[] input = LeaderElection.vrfInput(slot, nonce);
    assertArrayEquals(
        cert.output(),
        SodiumVrf.verify(vrf.verificationKey(), input, cert.proof()).orElseThrow(),
        "the VRF cert verifies and yields its output");
  }

  @Test
  void stampsBeanProtocolMinorIntoForgedHeaders() {
    // bean tags every block it forges with a distinctive protocol_version minor (a
    // producer-software
    // fingerprint, like Dingo's 69). The minor is consensus-irrelevant — only the major is
    // validated
    // — so it identifies the implementation without affecting acceptance or era selection.
    assertEquals(67, BlockForge.BEAN_PROTOCOL_MINOR, "bean's forged-block fingerprint minor");

    // A header_body built through the forge must carry [major, 67] at protocol_version (field idx
    // 9),
    // with the major preserved (here a stand-in for the chain's enacted major). No crypto needed:
    // the
    // header_body is a pure CBOR encoding, so dummy keys/cert of the right shape suffice.
    int major = 11;
    byte[] headerBody =
        BlockForge.headerBody(
            42L,
            1000L,
            null,
            bytes(5, 32), // issuer_vkey
            bytes(6, 32), // vrf_vkey
            new BlockForge.VrfCert(bytes(1, 64), bytes(2, 80)),
            999L,
            bytes(7, 32), // block_body_hash
            new OperationalCert(bytes(3, 32), 0L, 0L, bytes(4, 64)),
            major,
            BlockForge.BEAN_PROTOCOL_MINOR);

    CborReader r = new CborReader(MemorySegment.ofArray(headerBody));
    assertEquals(10, r.readArrayHeader(), "header_body is a 10-field array");
    for (int i = 0; i < 9; i++) {
      r.readRawItem(); // skip block_number .. operational_cert (fields 0..8)
    }
    assertEquals(2, r.readArrayHeader(), "protocol_version = [major, minor]");
    assertEquals(major, r.readUInt(), "major preserved (the enacted major, not the fingerprint)");
    assertEquals(67, r.readUInt(), "minor is bean's producer fingerprint");
  }

  @Test
  void forgesACompleteSelfConsistentBlock() {
    Sum6Kes.SignKey kesKey = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kesKey);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(3, SodiumVrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);

    long slot = 2000;
    BlockForge.VrfCert cert = BlockForge.evaluateVrf(slot, bytes(4, 32), vrf.secretKey());

    // An empty block body: tx_bodies [], tx_wits [], auxiliary {}, invalid [].
    byte[] bodies = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] wits = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] aux = new CborWriter().writeMapHeader(0).toByteArray();
    byte[] invalid = new CborWriter().writeArrayHeader(0).toByteArray();
    byte[] bodyHash = BlockForge.bodyHash(bodies, wits, aux, invalid);
    int bodySize = bodies.length + wits.length + aux.length + invalid.length;

    byte[] headerBody =
        BlockForge.headerBody(
            7,
            slot,
            null,
            coldVkey,
            vrf.verificationKey(),
            cert,
            bodySize,
            bodyHash,
            opcert,
            10,
            0);
    byte[] header = BlockForge.forgeHeader(headerBody, kesKey, 0);
    byte[] block = BlockForge.assembleBlock(header, bodies, wits, aux, invalid);

    // block = [header, tx_bodies, tx_witness_sets, auxiliary_data_set, invalid_transactions]
    CborReader r = new CborReader(MemorySegment.ofArray(block));
    assertEquals(5, r.readArrayHeader());
    byte[] dHeader = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    byte[] dBodies = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    byte[] dWits = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    byte[] dAux = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    byte[] dInvalid = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);

    // The body hash recomputes from the block's own body segments...
    assertArrayEquals(
        bodyHash,
        BlockForge.bodyHash(dBodies, dWits, dAux, dInvalid),
        "block body hash recomputes");
    // ...and the header's KES signature verifies over its header_body.
    CborReader hr = new CborReader(MemorySegment.ofArray(dHeader));
    assertEquals(2, hr.readArrayHeader());
    byte[] hb = hr.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    byte[] kesSig = hr.readByteString().toArray(ValueLayout.JAVA_BYTE);
    assertTrue(Sum6Kes.verify(kesVkey, 0, hb, kesSig), "the block header's KES signature verifies");
  }

  @Test
  void assemblesABlockBodyFromTransactions() {
    // Opaque stand-in segments — body assembly splices bytes, it never decodes them.
    byte[] b0 = new CborWriter().writeUInt(100).toByteArray();
    byte[] w0 = new CborWriter().writeUInt(101).toByteArray();
    byte[] a0 = new CborWriter().writeUInt(102).toByteArray(); // tx0's auxiliary data
    byte[] b1 = new CborWriter().writeUInt(200).toByteArray();
    byte[] w1 = new CborWriter().writeUInt(201).toByteArray();

    List<RawTx> txs =
        List.of(
            new RawTx(b0, w0, a0, true), // valid, carries aux
            new RawTx(b1, w1, null, false)); // phase-2 invalid, no aux
    BlockBody body = BlockForge.body(txs);

    // transaction_bodies = [b0, b1] (parallel, in order)
    CborReader rb = new CborReader(MemorySegment.ofArray(body.transactionBodies()));
    assertEquals(2, rb.readArrayHeader());
    assertArrayEquals(b0, rb.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    assertArrayEquals(b1, rb.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    // transaction_witness_sets = [w0, w1]
    CborReader rw = new CborReader(MemorySegment.ofArray(body.transactionWitnessSets()));
    assertEquals(2, rw.readArrayHeader());
    assertArrayEquals(w0, rw.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    assertArrayEquals(w1, rw.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    // auxiliary_data_set = {0: a0} — a map keyed by tx index, only for txs with aux
    CborReader ra = new CborReader(MemorySegment.ofArray(body.auxiliaryDataSet()));
    assertEquals(1, ra.readMapHeader());
    assertEquals(0, ra.readUInt());
    assertArrayEquals(a0, ra.readRawItem().toArray(ValueLayout.JAVA_BYTE));
    // invalid_transactions = [1] — the indices flagged phase-2 invalid
    CborReader ri = new CborReader(MemorySegment.ofArray(body.invalidTransactions()));
    assertEquals(1, ri.readArrayHeader());
    assertEquals(1, ri.readUInt());

    // The convenience hash/assemble overloads agree with the segment-wise ones.
    assertArrayEquals(
        BlockForge.bodyHash(
            body.transactionBodies(),
            body.transactionWitnessSets(),
            body.auxiliaryDataSet(),
            body.invalidTransactions()),
        BlockForge.bodyHash(body));
  }

  @Test
  void anEmptyBlockBodyMatchesTheStubbedEmptyForm() {
    BlockBody empty = BlockForge.body(List.of());
    assertArrayEquals(
        new CborWriter().writeArrayHeader(0).toByteArray(), empty.transactionBodies());
    assertArrayEquals(
        new CborWriter().writeArrayHeader(0).toByteArray(), empty.transactionWitnessSets());
    assertArrayEquals(new CborWriter().writeMapHeader(0).toByteArray(), empty.auxiliaryDataSet());
    assertArrayEquals(
        new CborWriter().writeArrayHeader(0).toByteArray(), empty.invalidTransactions());
  }

  @Test
  void slotVrfIsDeterministicAndLeadershipDecides() {
    byte[] nonce = bytes(8, 32);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(9, SodiumVrf.SEED_SIZE));
    BlockForge.VrfCert a = BlockForge.evaluateVrf(55, nonce, vrf.secretKey());
    BlockForge.VrfCert b = BlockForge.evaluateVrf(55, nonce, vrf.secretKey());
    assertArrayEquals(a.output(), b.output(), "the slot VRF is deterministic");
    // A pool with the whole stake at f=1 always leads; with zero stake, never.
    assertTrue(BlockForge.isLeader(a, Ratio.of(1, 1), Ratio.ONE));
    assertTrue(!BlockForge.isLeader(a, Ratio.ZERO, Ratio.of(1, 20)));
  }

  /**
   * The precomputed-schedule leadership predicate ({@link BlockForge#leadsSlot}) must be the
   * <em>exact</em> decision {@link ForgeLoop#forgeSlot} makes: {@code isLeader(evaluateVrf(...))}.
   * This is what lets a per-epoch schedule replace the per-slot VRF batch without ever diverging
   * from the live verdict (#75/#104). Swept across many slots, both f&lt;1 (sparse leadership) and
   * f=1 (every slot leads), and σ=0 (never leads).
   */
  @Test
  void leadsSlotIsExactlyTheForgeSlotLeadershipDecision() {
    byte[] nonce = bytes(11, 32);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(12, SodiumVrf.SEED_SIZE));
    byte[] sk = vrf.secretKey();
    Ratio f = Ratio.of(1, 20); // realistic active-slot coefficient (sparse leadership)
    Ratio sigma = Ratio.of(1, 3); // moderate stake ⇒ a mix of led and non-led slots
    int led = 0;
    for (long slot = 0; slot < 400; slot++) {
      boolean viaLeadsSlot = BlockForge.leadsSlot(slot, nonce, sk, sigma, f);
      // The raw two-call decision forgeSlot performs, recomputed independently.
      boolean viaForgePath = BlockForge.isLeader(BlockForge.evaluateVrf(slot, nonce, sk), sigma, f);
      assertEquals(
          viaForgePath,
          viaLeadsSlot,
          "leadsSlot must equal the raw isLeader(evaluateVrf(...)) decision at slot " + slot);
      if (viaLeadsSlot) {
        led++;
      }
      // σ=0 never leads; f=1 (positive stake) always leads — the boundary cases.
      assertTrue(!BlockForge.leadsSlot(slot, nonce, sk, Ratio.ZERO, f), "σ=0 never leads");
      assertTrue(BlockForge.leadsSlot(slot, nonce, sk, sigma, Ratio.ONE), "f=1 always leads");
    }
    assertTrue(led > 0 && led < 400, "the sweep must exercise BOTH led and non-led slots");
  }

  /**
   * {@link BlockForge#evaluateLeadership} must return the <em>same verdict</em> as {@link
   * BlockForge#leadsSlot} <b>and</b> carry the slot's {@link BlockForge.VrfCert} — the exact cert a
   * fresh {@link BlockForge#evaluateVrf} yields, which the forge needs verbatim for the header.
   * This is what lets the #75 schedule keep the cert it already proved (deciding leadership) so the
   * forge reuses it instead of re-proving the identical VRF on the announce path.
   */
  @Test
  void evaluateLeadershipReturnsTheSameVerdictPlusTheProvedCert() {
    byte[] nonce = bytes(13, 32);
    SodiumVrf.KeyPair vrf = SodiumVrf.keypairFromSeed(bytes(14, SodiumVrf.SEED_SIZE));
    byte[] sk = vrf.secretKey();
    Ratio f = Ratio.of(1, 20);
    Ratio sigma = Ratio.of(1, 3);
    int led = 0;
    for (long slot = 0; slot < 300; slot++) {
      BlockForge.LeaderCheck lc = BlockForge.evaluateLeadership(slot, nonce, sk, sigma, f);
      assertEquals(
          BlockForge.leadsSlot(slot, nonce, sk, sigma, f),
          lc.led(),
          "evaluateLeadership.led must equal leadsSlot at slot " + slot);
      BlockForge.VrfCert fresh = BlockForge.evaluateVrf(slot, nonce, sk);
      assertArrayEquals(fresh.output(), lc.cert().output(), "cert output == a fresh prove");
      assertArrayEquals(fresh.proof(), lc.cert().proof(), "cert proof == a fresh prove");
      if (lc.led()) {
        led++;
      }
    }
    assertTrue(led > 0 && led < 300, "the sweep must exercise BOTH led and non-led slots");
  }
}
