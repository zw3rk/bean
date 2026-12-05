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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.consensus.leios.DijkstraBlock;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.crypto.Vrf;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Forge-shape GUARD (the first step of {@code lode/plan/leios-full-node-roadmap.md}) — pins the
 * exact mapping {@code --protocol-major → (era arm, header protocol-version major, leios/peras cert
 * shape)} so it can never silently drift. This is the mechanical guard for the roadmap's §0 root
 * cause: the live leios producer ran {@code --protocol-major 11} and forged Conway (pv 11) arm-7
 * blocks onto a Dijkstra (pv 12) arm-8 network, so every block was the wrong era by construction
 * (100% orphan).
 *
 * <p>Two forges through the real {@link ForgeLoop#forgeSlot} path (the same harness the existing
 * Dijkstra forge tests use — {@link BeanAdoptsForgedDijkstraRbTest}, {@link
 * DijkstraRbAdoptionProxyTest}, {@code ForgeLoopTest}, {@code
 * Regression_125_dijkstra_leios_cert_definite_list}). The mapping below is the unscheduled rule
 * (the stamp alone decides). On a fork-scheduled boot the birth era always wins the shape instead —
 * WB-11 tests below pin stamp-12 and stamp-8 on a Conway birth forging Conway arm-7, and an unknown
 * stamp refusing:
 *
 * <ul>
 *   <li><b>{@code --protocol-major 11}</b> forges the <b>Conway</b> era arm ({@code [7,
 *       conway_block]}), the header stamps protocol-version major <b>11</b>, and the block carries
 *       <b>no</b> {@code leios_cert}/{@code peras_cert} segment (the {@code conway_block} is
 *       exactly the five elements {@code [header, tx_bodies, tx_witness_sets, aux, invalid_txs]} —
 *       the arm-8 Dijkstra decoder rejects it). This is the pv-11 RCA baseline; guarding it fixes
 *       the comparison the #172 forge-RCA holds constant.
 *   <li><b>{@code --protocol-major 12}</b> forges the <b>Dijkstra</b> era arm ({@code [8, [header,
 *       6 segments]]}), the header stamps protocol-version major <b>12</b>, {@code leios_cert} is
 *       the canonical no-cert {@code nil} ({@code 0xf6}, #158) and {@code peras_cert} is {@code
 *       nil} ({@code 0xf6}), and the forged header's {@code block_body_hash} binds to the
 *       serialized body ({@link DijkstraBlock#bodyHashValid()}).
 * </ul>
 *
 * <p>Purely offline (real KES/VRF), no network/snapshot. Test-only: exercises production code, does
 * not change it.
 */
final class ForgeLoopProtocolMajorArmTest {

  private static final long SLOTS_PER_KES_PERIOD = 129_600; // Preview
  private static final long SLOT =
      12_345L; // KES period 0 ⇒ in the opcert's [0, maxEvolutions) window

  private static byte[] bytes(int seed, int n) {
    byte[] a = new byte[n];
    for (int i = 0; i < n; i++) {
      a[i] = (byte) (seed + i);
    }
    return a;
  }

  /**
   * A fresh forge loop over an empty ChainDB at the given protocol major (which selects the era).
   */
  private static ForgeLoop freshLoop(Path dir, int protocolMajor) throws IOException {
    Sum6Kes.SignKey kes = Sum6Kes.genKey(bytes(1, Sum6Kes.SEED_SIZE));
    byte[] kesVkey = Sum6Kes.verificationKey(kes);
    byte[] coldSecret = bytes(2, Ed25519.SECRET_KEY_SIZE);
    byte[] coldVkey = Ed25519.derivePublicKey(coldSecret);
    Vrf.KeyPair vrf = Vrf.keypairFromSeed(bytes(3, Vrf.SEED_SIZE));
    OperationalCert opcert = OperationalCert.issue(coldSecret, kesVkey, 0, 0);
    ChainDb chainDb = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
    return new ForgeLoop(
        chainDb, vrf, coldVkey, opcert, kes, SLOTS_PER_KES_PERIOD, protocolMajor, 0);
  }

  /**
   * The era-union arm of a {@code cardanoBlock} ({@code [arm, era_block]}) — Conway 7, Dijkstra 8.
   */
  private static int blockUnionArm(byte[] cardanoBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(cardanoBlock));
    r.readArrayHeader();
    return (int) r.readUInt();
  }

  /**
   * The element count of the inner {@code conway_block} of a {@code [7, conway_block]} union arm.
   */
  private static int conwayBlockElementCount(byte[] cardanoBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(cardanoBlock));
    r.readArrayHeader(); // [arm, conway_block]
    r.readUInt(); // arm 7
    return (int) r.readArrayHeader(); // conway_block = [header, tx_bodies, tx_wits, aux, invalid]
  }

  /** The arm-8 ranking block's body segments: {@code [8, [header, seg0..seg5]]} → seg0..seg5. */
  private static List<byte[]> dijkstraBodySegments(byte[] cardanoBlock) {
    CborReader r = new CborReader(MemorySegment.ofArray(cardanoBlock));
    r.readArrayHeader(); // [arm, block]
    r.readUInt(); // arm 8
    long n = r.readArrayHeader(); // [header, seg0..seg5]
    r.readRawItem(); // skip header
    byte[][] segs = new byte[(int) n - 1][];
    for (int i = 0; i < n - 1; i++) {
      segs[i] = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    }
    return List.of(segs);
  }

  /**
   * The protocol-version <b>major</b> stamped in a forged {@code [header_body, kes_signature]} —
   * the 10th field of the {@code header_body} is {@code [protocol_major, protocol_minor]} (see
   * {@code BlockForge.headerBody}). It is the value a following peer compares against the network's
   * enacted major, so a pv-11 header on a pv-12 network is rejected before fork-choice.
   */
  private static int headerProtocolMajor(byte[] header) {
    CborReader r = new CborReader(MemorySegment.ofArray(header));
    r.readArrayHeader(); // [header_body, kes_signature]
    byte[] hb = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    CborReader h = new CborReader(MemorySegment.ofArray(hb));
    h.readArrayHeader(); // 10-field header_body
    h.readUInt(); // 1 block_number
    h.readUInt(); // 2 slot
    h.readRawItem(); // 3 prev_hash (bytes / null at genesis)
    h.readRawItem(); // 4 issuer_vkey
    h.readRawItem(); // 5 vrf_vkey
    h.readRawItem(); // 6 vrf_cert [output, proof]
    h.readUInt(); // 7 block_body_size
    h.readRawItem(); // 8 block_body_hash
    h.readRawItem(); // 9 operational_cert
    h.readArrayHeader(); // 10 [protocol_version] = [major, minor]
    return (int) h.readUInt(); // protocol-version major
  }

  @Test
  void protocolMajor11ForgesConwayArmWithNoLeiosOrPerasCert(@TempDir Path dir) throws IOException {
    // --protocol-major 11: Era.forProtocolMajor(11) == CONWAY ⇒ the unchanged arm-7 forge path.
    ForgeLoop loop = freshLoop(dir, 11);
    Ratio one = Ratio.of(1, 1); // σ = f = 1 ⇒ leads every slot
    ForgeLoop.Forged forged = loop.forgeSlot(SLOT, bytes(4, 32), one, one).orElseThrow();

    // The on-wire cardanoBlock union arm the relay re-serves is Conway arm 7 ([7, conway_block]).
    byte[] cardanoBlock = loop.chainDb().tip().orElseThrow().body();
    assertEquals(7, blockUnionArm(cardanoBlock), "protocol-major 11 forges the Conway arm-7 block");
    assertEquals(
        Era.CONWAY.blockArm(), blockUnionArm(cardanoBlock), "arm matches the Era registry");

    // The header stamps protocol-version major 11 — the pv-11 RCA baseline (roadmap §0).
    assertEquals(11, headerProtocolMajor(forged.header()), "the header stamps protocol-major 11");

    // No leios_cert / peras_cert: a conway_block is exactly the five elements
    // [header, tx_bodies, tx_witness_sets, aux, invalid_txs] — there is NO 5th/6th cert segment.
    assertEquals(
        5,
        conwayBlockElementCount(cardanoBlock),
        "conway_block has 5 elements — no leios_cert / peras_cert segment");
    // And the arm-8 Dijkstra decoder must reject it: a Conway arm-7 block is not a Leios ranking
    // block, so it carries no leios/peras certificate structure at all.
    assertThrows(
        IllegalArgumentException.class,
        () -> DijkstraBlock.decode(cardanoBlock),
        "the Conway arm-7 block is not a Dijkstra ranking block (no leios/peras cert)");
  }

  /**
   * WB-11: a Conway-born chain stamps its ledger major 8 (the version upstream keeps across its
   * epoch-0 transitions) while forging Conway arm-7 blocks — the schedule, not the stamp, decides
   * the shape.
   */
  @Test
  void stampedMajor8WithConwayBirthForgesConwayArmStamping8(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir, 8);
    loop.setBirthEra(() -> java.util.Optional.of(Era.CONWAY));
    Ratio one = Ratio.of(1, 1); // σ = f = 1 ⇒ leads every slot
    ForgeLoop.Forged forged =
        loop.forgeSlot(SLOT, bytes(4, 32), one, one)
            .orElseThrow(
                () -> new AssertionError("a Conway-born chain must forge with stamped major 8"));

    byte[] cardanoBlock = loop.chainDb().tip().orElseThrow().body();
    assertEquals(7, blockUnionArm(cardanoBlock), "Conway birth forges the Conway arm-7 block");
    assertEquals(8, headerProtocolMajor(forged.header()), "the header stamps ledger major 8");
    assertEquals(
        5, conwayBlockElementCount(cardanoBlock), "conway_block has 5 elements, as on mainnet");
  }

  /** WB-11 regression: without a birth era the legacy rule still refuses a major-8 stamp. */
  @Test
  void stampedMajor8WithoutBirthRefuses(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir, 8);
    Ratio one = Ratio.of(1, 1); // σ = f = 1 ⇒ leads every slot
    assertTrue(
        loop.forgeSlot(SLOT, bytes(4, 32), one, one).isEmpty(),
        "major 8 with no birth era refuses (Babbage replays are not modelled)");
  }

  /**
   * WB-11: on a scheduled boot the forged era is always the birth era and an override never moves
   * it — but the stamp follows the resolved major. Birth Conway with an explicit major-12 stamp
   * forges Conway arm-7 blocks stamped 12: exactly what cardano-node emits on these chains
   * (reference headers: wire era tag 7, header version [12, 0]), accepted by peers (bodies validate
   * by era) and by bean's follow path (CONS-10 observes higher header versions). Forging a Dijkstra
   * arm instead would hand peers undecodable blocks.
   */
  @Test
  void stampedMajor12WithConwayBirthForgesConwayArm(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir, 12);
    loop.setBirthEra(() -> java.util.Optional.of(Era.CONWAY));
    Ratio one = Ratio.of(1, 1); // σ = f = 1 ⇒ leads every slot
    ForgeLoop.Forged forged =
        loop.forgeSlot(SLOT, bytes(4, 32), one, one)
            .orElseThrow(() -> new AssertionError("the birth era must forge under a newer stamp"));
    byte[] cardanoBlock = loop.chainDb().tip().orElseThrow().body();
    assertEquals(
        7, blockUnionArm(cardanoBlock), "birth Conway with stamp 12 forges the Conway arm-7");
    assertEquals(12, headerProtocolMajor(forged.header()), "the header stamps protocol-major 12");
  }

  @Test
  void stampedUnknownMajorWithConwayBirthRefuses(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir, 13);
    loop.setBirthEra(() -> java.util.Optional.of(Era.CONWAY));
    Ratio one = Ratio.of(1, 1); // σ = f = 1 ⇒ leads every slot
    assertTrue(
        loop.forgeSlot(SLOT, bytes(4, 32), one, one).isEmpty(),
        "birth Conway with a stamp no era covers refuses (A-ERA-FORGE stays closed)");
  }

  @Test
  void stampedMajor12WithConwayBirthForgesWithoutLeios(@TempDir Path dir) throws IOException {
    // No Dijkstra era is forged, so --leios is irrelevant: the birth shape forges either way.
    boolean was = Era.dijkstraEnabled();
    Era.enableDijkstra(false);
    try {
      ForgeLoop loop = freshLoop(dir, 12);
      loop.setBirthEra(() -> java.util.Optional.of(Era.CONWAY));
      Ratio one = Ratio.of(1, 1); // σ = f = 1 ⇒ leads every slot
      loop.forgeSlot(SLOT, bytes(4, 32), one, one)
          .orElseThrow(() -> new AssertionError("the birth era forges without --leios"));
      byte[] cardanoBlock = loop.chainDb().tip().orElseThrow().body();
      assertEquals(
          7,
          blockUnionArm(cardanoBlock),
          "birth Conway with stamp 12 forges the Conway arm-7 without --leios");
    } finally {
      Era.enableDijkstra(was);
    }
  }

  /**
   * WB-11: a stamp at or below the scheduled birth keeps the birth shape — the workbench case
   * (birth Conway, enacted/stamped major 8) forges Conway arm-7 blocks stamping 8.
   */
  @Test
  void stampedMajor8WithConwayBirthForgesConwayArm(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir, 8);
    loop.setBirthEra(() -> java.util.Optional.of(Era.CONWAY));
    Ratio one = Ratio.of(1, 1); // σ = f = 1 ⇒ leads every slot
    loop.forgeSlot(SLOT, bytes(4, 32), one, one)
        .orElseThrow(() -> new AssertionError("the birth era must forge under an older stamp"));
    byte[] cardanoBlock = loop.chainDb().tip().orElseThrow().body();
    assertEquals(
        7, blockUnionArm(cardanoBlock), "birth Conway with stamp 8 forges the Conway arm-7");
  }

  @Test
  void protocolMajor12ForgesDijkstraArmWithEmptyLeiosCertAndNilPerasCert(@TempDir Path dir)
      throws IOException {
    // --protocol-major 12: Era.forProtocolMajor(12) == DIJKSTRA ⇒ the arm-8 Leios ranking-block
    // path.
    ForgeLoop loop = freshLoop(dir, 12);
    Ratio one = Ratio.of(1, 1); // σ = f = 1 ⇒ leads every slot
    ForgeLoop.Forged forged = loop.forgeSlot(SLOT, bytes(4, 32), one, one).orElseThrow();

    // The on-wire cardanoBlock union arm is Dijkstra arm 8 ([8, [header, 6 segments]]).
    byte[] cardanoBlock = loop.chainDb().tip().orElseThrow().body();
    assertEquals(8, blockUnionArm(cardanoBlock), "protocol-major 12 forges the Dijkstra arm-8 RB");
    assertEquals(
        Era.DIJKSTRA.blockArm(), blockUnionArm(cardanoBlock), "arm matches the Era registry");

    // The header stamps protocol-version major 12 — the enacted Dijkstra major.
    assertEquals(12, headerProtocolMajor(forged.header()), "the header stamps protocol-major 12");

    // leios_cert (body segment 4) = the canonical testnet `leios_certificate/ nil` no-cert form:
    // CBOR null (0xf6, #158 — the form every real SPO emits; the [] empty-array was #125's
    // superseded play.dev prototype); peras_cert (body segment 5) = nil (0xf6).
    List<byte[]> segs = dijkstraBodySegments(cardanoBlock);
    byte[] leiosCert = segs.get(4);
    byte[] perasCert = segs.get(5);
    assertEquals(1, leiosCert.length, "leios_cert is the single-byte 0xf6 nil");
    assertEquals(0xF6, leiosCert[0] & 0xFF, "leios_cert = canonical nil (0xf6), not the [] form");
    assertEquals(1, perasCert.length, "peras_cert is the single-byte 0xf6 nil");
    assertEquals(0xF6, perasCert[0] & 0xFF, "peras_cert = null (0xf6)");

    // Self-consistent body hash: the forged header's block_body_hash binds to the serialized body.
    assertTrue(
        DijkstraBlock.decode(cardanoBlock).bodyHashValid(),
        "the forged header's body hash matches the serialized 6-segment body");
  }

  /**
   * Regression (w49 forge era 2): the live Musashi config schedules Conway at epoch 0 with NO
   * Dijkstra trigger, the supervisor passes {@code --protocol-major 12}, and the ledger enacted PV
   * 12 by governance. The scheduled birth era used to pin Conway regardless, so every forged block
   * was rejected with HardForkEnvelopeErrWrongEra. The ledger's major lifts the era to Dijkstra.
   */
  @Test
  void conwayBirthWithLedgerMajor12AfterGovernanceHardForkForgesDijkstraArm(@TempDir Path dir)
      throws IOException {
    ForgeLoop loop = freshLoop(dir, 12); // the --protocol-major 12 stamp
    loop.setBirthEra(() -> java.util.Optional.of(Era.CONWAY));
    loop.setLedgerMajorSupplier(() -> 12);
    Ratio one = Ratio.of(1, 1);
    ForgeLoop.Forged forged = loop.forgeSlot(SLOT, bytes(4, 32), one, one).orElseThrow();
    byte[] cardanoBlock = loop.chainDb().tip().orElseThrow().body();
    assertEquals(8, blockUnionArm(cardanoBlock), "ledger PV12 forges the Dijkstra arm-8 block");
    assertEquals(12, headerProtocolMajor(forged.header()));
    assertTrue(DijkstraBlock.decode(cardanoBlock).bodyHashValid());
  }

  /** Same chain, epoch before the hard fork: ledger still at 11 keeps the Conway arm. */
  @Test
  void conwayBirthWithLedgerMajor11StaysConway(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir, 11);
    loop.setBirthEra(() -> java.util.Optional.of(Era.CONWAY));
    loop.setLedgerMajorSupplier(() -> 11);
    Ratio one = Ratio.of(1, 1);
    loop.forgeSlot(SLOT, bytes(4, 32), one, one).orElseThrow();
    assertEquals(7, blockUnionArm(loop.chainDb().tip().orElseThrow().body()));
  }

  /** A Conway-born workbench chain at ledger major 8 with a stamp of 12 is unchanged (Conway). */
  @Test
  void conwayBirthWithLedgerMajor8AndStamp12StaysConway(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir, 12);
    loop.setBirthEra(() -> java.util.Optional.of(Era.CONWAY));
    loop.setLedgerMajorSupplier(() -> 8);
    Ratio one = Ratio.of(1, 1);
    loop.forgeSlot(SLOT, bytes(4, 32), one, one).orElseThrow();
    assertEquals(7, blockUnionArm(loop.chainDb().tip().orElseThrow().body()));
  }

  /** An unreadable/unknown ledger major (0) lifts nothing. */
  @Test
  void unknownLedgerMajorLeavesBirthEra(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir, 12);
    loop.setBirthEra(() -> java.util.Optional.of(Era.CONWAY));
    loop.setLedgerMajorSupplier(() -> 0);
    Ratio one = Ratio.of(1, 1);
    loop.forgeSlot(SLOT, bytes(4, 32), one, one).orElseThrow();
    assertEquals(7, blockUnionArm(loop.chainDb().tip().orElseThrow().body()));
  }

  /**
   * Boot window (w49 forge era 2): a node resumed from a Dijkstra-era state has a Dijkstra tip but
   * its ledger-major source is not populated yet (unknown). With a Conway birth schedule the FIRST
   * forge must already be Dijkstra: the tip block proves the chain era.
   */
  @Test
  void firstForgeAfterRestartOnADijkstraTipIsDijkstraDespiteConwayBirthAndUnknownLedger(
      @TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir, 12);
    Ratio one = Ratio.of(1, 1);
    loop.forgeSlot(SLOT, bytes(4, 32), one, one).orElseThrow(); // the resumed Dijkstra tip
    assertEquals(8, blockUnionArm(loop.chainDb().tip().orElseThrow().body()));
    loop.setBirthEra(() -> java.util.Optional.of(Era.CONWAY));
    loop.setLedgerMajorSupplier(() -> 0); // not populated yet
    loop.forgeSlot(SLOT + 1, bytes(4, 32), one, one).orElseThrow();
    assertEquals(8, blockUnionArm(loop.chainDb().tip().orElseThrow().body()));
  }

  /** A ledger major no era covers (13) with a birth era set refuses, fail closed. */
  @Test
  void unmappedLedgerMajorWithBirthEraRefuses(@TempDir Path dir) throws IOException {
    ForgeLoop loop = freshLoop(dir, 12);
    loop.setBirthEra(() -> java.util.Optional.of(Era.CONWAY));
    loop.setLedgerMajorSupplier(() -> 13);
    Ratio one = Ratio.of(1, 1);
    assertTrue(loop.forgeSlot(SLOT, bytes(4, 32), one, one).isEmpty());
  }
}
