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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.BlockForge;
import com.zw3rk.bean.consensus.NonSegregatedBlockBody;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.storage.EbTxStore;
import com.zw3rk.bean.storage.ImmutableDb;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * CI self-test for {@link SettledSegmentReplay} (the M9.2 real-captured-segment loader, {@code
 * lode/plan/m9.2-authoritative-leios-eb-validation.md} §3.4). It constructs a <b>synthetic on-disk
 * settled segment</b> — a real {@link ImmutableDb} RB chain + a real {@link EbTxStore} closure store,
 * the exact on-disk artifacts a live magic-164 node persists — and drives the loader over it end-to-end
 * <b>with no live-producer / network dependency</b>. So the loader that will one day read a real
 * captured segment ({@code -Dcardano.bean.leios.settledSegment=<dir>}) is itself proven in CI: it
 * walks the RB
 * chain, resolves each certified EB's closure by announce slot, and validates it through the production
 * path.
 *
 * <p>Two shapes:
 *
 * <ul>
 *   <li><b>From-genesis</b> (block 0 present) — the announcer RB's body funds the UTxO the certified EB
 *       then spends, so the from-segment base is complete and the EB is <b>strictly validated</b> with
 *       zero false-reject and zero residue.
 *   <li><b>Mid-chain</b> (block chain starting above 0) — the certified EB spends a pre-segment input
 *       the from-segment base cannot supply, so the loader counts it as an <b>unresolved-base
 *       residue</b> (the owner-gated part needing a real ledger snapshot), never a false-reject.
 * </ul>
 */
final class SettledSegmentReplayIT {

  private static final byte[] SEED = filled(32, 0x42);
  private static final byte[] EB_HASH = filled(32, 0x0E);
  private static final long ANNOUNCE_SLOT = 100;
  private static final long CERT_SLOT = 111;
  private static final long FUND = 1_170_000;
  private static final long FEE = 170_000;

  @Test
  void loaderStrictlyValidatesAFromGenesisSegment(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] addr = enterprise(Blake2b.hash224(vkey));

    // A funding tx placed in the ANNOUNCER RB's body — folded (unvalidated) into the loader's base, it
    // creates the output the certified EB tx spends. Its canonical id keys that output.
    byte[] fundBody = conwayShapedBody(filled(32, 0xF0), 0, addr, FUND, 0);
    byte[] fundId = ConwayTx.txId(fundBody);
    byte[] fundingTx = standaloneTx(fundBody, vkeyWitnessSet(vkey, Blake2b.hash256(fundBody)));

    // The certified EB tx spends the funding output (FUND) for FUND-FEE — value conserved, so the
    // Dijkstra validator must accept it.
    byte[] ebTx = spendTx(vkey, addr, fundId, FUND - FEE, FEE);

    writeSegment(
        dir,
        /* firstBlockNo= */ 0,
        /* announcerBodyTxs= */ List.of(fundingTx),
        /* closure= */ List.of(ebTx));

    SettledSegmentReplay.Report report = SettledSegmentReplay.replay(dir);
    System.out.printf("[SettledSegmentReplayIT] from-genesis: %s%n", report);

    assertTrue(report.fromGenesis(), "the segment holds block 0");
    assertEquals(2, report.rankingBlocks(), "announcer + cert RB walked");
    assertEquals(1, report.certifiedEbs(), "one certified EB resolved from the closure store");
    assertEquals(1, report.validatedEbTxs(), "its one tx strictly validated through the production path");
    assertEquals(0, report.falseRejects(), "zero false-reject of settled certified history");
    assertEquals(0, report.unresolvedBaseInputTxs(), "from-genesis base is complete — no residue");
  }

  @Test
  void loaderReportsMidChainResidueWithoutFalseReject(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] addr = enterprise(Blake2b.hash224(vkey));

    // No funding tx: the certified EB spends a pre-segment input the from-segment base cannot supply.
    byte[] ebTx = spendTx(vkey, addr, filled(32, 0xAB), FUND - FEE, FEE);

    writeSegment(
        dir,
        /* firstBlockNo= */ 100, // starts above block 0 -> not from-genesis
        /* announcerBodyTxs= */ List.of(),
        /* closure= */ List.of(ebTx));

    SettledSegmentReplay.Report report = SettledSegmentReplay.replay(dir);
    System.out.printf("[SettledSegmentReplayIT] mid-chain: %s%n", report);

    assertFalse(report.fromGenesis(), "the segment starts above block 0");
    assertEquals(1, report.certifiedEbs(), "the certified EB is still resolved");
    assertEquals(0, report.validatedEbTxs(), "its pre-segment input is unresolvable — not strictly validated");
    assertEquals(1, report.unresolvedBaseInputTxs(), "counted as the owner-gated unresolved-base residue");
    assertEquals(0, report.falseRejects(), "a missing pre-segment base is NOT a bean false-reject");
  }

  /**
   * Exercises the <b>periodic-settle heap bound</b> (the OOM fix): a from-genesis segment of {@value
   * #ROUNDS} announcer→cert rounds forming a <em>dependent</em> EB chain (round r's EB spends round
   * r-1's EB output), replayed with a deliberately tiny settle budget so the walk folds its volatile
   * {@link com.zw3rk.bean.storage.LedgerHandle} chain into the durable LSM backing several
   * times mid-replay. Two things must hold:
   *
   * <ul>
   *   <li>a later window's certified EB resolves an input a <b>prior settle relocated to the durable
   *       runs</b> — so zero false-reject / zero residue proves the fold preserves resolvability
   *       across windows (this is the exact failure a broken settle would cause), and the settle ran
   *       more than once;
   *   <li>the same segment replayed with settling <b>disabled</b> (an unbounded chain) validates
   *       <b>identically</b> — the fold only bounds heap, it never alters the fold/validation outcome.
   * </ul>
   */
  @Test
  void settlesRepeatedlyOverAMultiWindowSegmentWithoutFalseReject(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] addr = enterprise(Blake2b.hash224(vkey));
    writeMultiRoundSegment(dir, ROUNDS, vkey, addr);

    // (1) Low settle budget → several folds; every chained EB still strictly validates.
    SettledSegmentReplay.Report settled = SettledSegmentReplay.replay(dir, 2);
    System.out.printf("[SettledSegmentReplayIT] multi-window (settled): %s%n", settled);
    assertTrue(settled.fromGenesis(), "block 0 present");
    assertEquals(ROUNDS, settled.certifiedEbs(), "one certified EB per round");
    assertEquals(ROUNDS, settled.validatedEbTxs(), "every chained EB strictly validated across settles");
    assertEquals(0, settled.falseRejects(), "no settled/certified EB false-rejected across a fold");
    assertEquals(0, settled.unresolvedBaseInputTxs(), "from-genesis chain is complete — no residue");
    assertTrue(settled.settlePasses() >= 2, "the periodic settle folded the volatile chain repeatedly: " + settled);

    // (2) Settling disabled (unbounded chain) → byte-for-byte the same fold/validation outcome.
    SettledSegmentReplay.Report unbounded = SettledSegmentReplay.replay(dir, Long.MAX_VALUE);
    System.out.printf("[SettledSegmentReplayIT] multi-window (unbounded): %s%n", unbounded);
    assertEquals(0, unbounded.settlePasses(), "no settle when the budget is never reached");
    assertEquals(settled.certifiedEbs(), unbounded.certifiedEbs(), "certifiedEbs invariant to settling");
    assertEquals(settled.validatedEbTxs(), unbounded.validatedEbTxs(), "validatedEbTxs invariant to settling");
    assertEquals(settled.falseRejects(), unbounded.falseRejects(), "falseRejects invariant to settling");
    assertEquals(
        settled.unresolvedBaseInputTxs(),
        unbounded.unresolvedBaseInputTxs(),
        "residue invariant to settling");
  }

  // ---- on-disk segment construction --------------------------------------------------------------

  /** Rounds in the multi-window settle segment — each an announcer RB + a cert RB (see below). */
  private static final int ROUNDS = 6;

  /**
   * Write a from-genesis segment of {@code rounds} announcer→cert pairs whose certified EBs form a
   * dependent spend chain: round 0's EB spends the announcer's funding output; round r's EB spends
   * round r-1's EB output. Each cert RB directly follows its announcer (so {@code prevHash} resolves
   * the announcement), and its EB closure is keyed by the announce slot — the exact layout {@code
   * EbFoldingBlockSink} persists. The chain forces a later EB to resolve an input an earlier settle
   * may have folded into the durable runs.
   */
  private static void writeMultiRoundSegment(Path dir, int rounds, byte[] vkey, byte[] addr)
      throws Exception {
    // The funding tx lives in the announcer_0 body; folded (unvalidated) it creates the first output.
    byte[] fundBody = conwayShapedBody(filled(32, 0xF0), 0, addr, FUND, 0);
    byte[] fundingTx = standaloneTx(fundBody, vkeyWitnessSet(vkey, Blake2b.hash256(fundBody)));

    try (ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
        EbTxStore ebTxs = new EbTxStore(dir.resolve("eb-txs"))) {
      byte[] prevHash = filled(32, 0x01); // announcer_0's parent (holdsGenesis keys on block 0, not prev)
      byte[] prevOutput = ConwayTx.txId(fundBody); // round 0 spends the funding output
      long coin = FUND;
      long slot = ANNOUNCE_SLOT;
      long blockNo = 0;
      for (int r = 0; r < rounds; r++) {
        long announceSlot = slot;
        Built announcer =
            v2Block(
                blockNo,
                announceSlot,
                prevHash,
                announcement(EB_HASH, 1082),
                false,
                null,
                r == 0 ? List.of(fundingTx) : List.of());
        immutable.append(
            blockNo, announceSlot, announcer.headerHash(), announcer.header(), announcer.block());
        blockNo++;
        slot += 5;

        // The EB tx spends the previous live output, paying it forward minus a fee — value conserved.
        coin -= FEE;
        byte[] ebBody = conwayShapedBody(prevOutput, 0, addr, coin, FEE);
        byte[] ebTx = standaloneTx(ebBody, vkeyWitnessSet(vkey, Blake2b.hash256(ebBody)));

        long certSlot = slot;
        Built cert =
            v2Block(
                blockNo,
                certSlot,
                announcer.headerHash(),
                null,
                true,
                wellFormedCertificate(),
                List.of());
        immutable.append(blockNo, certSlot, cert.headerHash(), cert.header(), cert.block());
        ebTxs.put(announceSlot, EB_HASH, List.of(ebTx));
        blockNo++;
        slot += 5;

        prevHash = cert.headerHash();
        prevOutput = ConwayTx.txId(ebBody);
      }
    }
  }

  /**
   * Write a two-block segment (an announcer RB then a cert RB) to {@code dir/immutable} and the EB
   * closure to {@code dir/eb-txs}, keyed by the announce slot — the exact layout a live node persists.
   */
  private static void writeSegment(
      Path dir, long firstBlockNo, List<byte[]> announcerBodyTxs, List<byte[]> closure)
      throws Exception {
    Built announcer =
        v2Block(
            firstBlockNo,
            ANNOUNCE_SLOT,
            filled(32, 0x01),
            announcement(EB_HASH, 1082),
            false,
            null,
            announcerBodyTxs);
    Built cert =
        v2Block(
            firstBlockNo + 1,
            CERT_SLOT,
            announcer.headerHash(),
            null,
            true,
            wellFormedCertificate(),
            List.of());

    try (ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
        EbTxStore ebTxs = new EbTxStore(dir.resolve("eb-txs"))) {
      immutable.append(firstBlockNo, ANNOUNCE_SLOT, announcer.headerHash(), announcer.header(), announcer.block());
      immutable.append(firstBlockNo + 1, CERT_SLOT, cert.headerHash(), cert.header(), cert.block());
      // Keyed by the EB's (announce slot, hash) — exactly how EbFoldingBlockSink resolves it.
      ebTxs.put(ANNOUNCE_SLOT, EB_HASH, closure);
    }
  }

  private record Built(byte[] block, byte[] header, byte[] headerHash) {}

  private static byte[] announcement(byte[] ebHash, long ebSize) {
    return new CborWriter().writeArrayHeader(2).writeBytes(ebHash).writeUInt(ebSize).toByteArray();
  }

  /**
   * A {@code leios_certificate} the block-body decoder admits — mirrors {@code
   * SyntheticLeiosBlocks.wellFormedCertificate}: {@code [signers, signature]} with a 4-byte signers
   * bitfield and the compressed point at infinity of BLS12-381 G1 as signature. One CBOR item, so
   * the block built around it is one block; fifty opaque {@code 0x77} bytes are not (two text
   * strings and two bytes over), and no node decodes a block with bytes after it.
   */
  private static byte[] wellFormedCertificate() {
    byte[] infinity = new byte[48];
    infinity[0] = (byte) 0xc0;
    return new CborWriter()
        .writeArrayHeader(2)
        .writeBytes(new byte[4])
        .writeBytes(infinity)
        .toByteArray();
  }

  /** A v2 Dijkstra block {@code [8,[header, body]]} — mirrors {@code SyntheticLeiosBlocks.v2Block}. */
  private static Built v2Block(
      long blockNo,
      long slot,
      byte[] prevHash,
      byte[] announcementCbor,
      boolean certified,
      byte[] leiosCert,
      List<byte[]> bodyTxs) {
    byte[] body =
        NonSegregatedBlockBody.assemble(
            Optional.empty(), bodyTxs, Optional.ofNullable(leiosCert), Optional.empty());
    byte[] headerBody =
        BlockForge.headerBodyV2(
            blockNo,
            slot,
            prevHash,
            filled(32, 0x21),
            filled(32, 0x22),
            new BlockForge.VrfCert(filled(64, 0x23), filled(80, 0x24)),
            body.length,
            Blake2b.hash256(body),
            new OperationalCert(filled(32, 0x25), 0, 0, filled(64, 0x26)),
            12,
            0,
            certified,
            Optional.ofNullable(announcementCbor));
    byte[] header =
        new CborWriter()
            .writeArrayHeader(2)
            .writeEncoded(headerBody)
            .writeBytes(filled(448, 0x27))
            .toByteArray();
    byte[] block =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(8)
            .writeArrayHeader(2)
            .writeEncoded(header)
            .writeEncoded(body)
            .toByteArray();
    return new Built(block, header, Blake2b.hash256(header));
  }

  // ---- tx builders (mirror LeiosEquivalenceGateTest) ---------------------------------------------

  private static byte[] spendTx(byte[] vkey, byte[] addr, byte[] inputTxId, long coin, long fee) {
    byte[] rawBody = conwayShapedBody(inputTxId, 0, addr, coin, fee);
    return standaloneTx(rawBody, vkeyWitnessSet(vkey, Blake2b.hash256(rawBody)));
  }

  private static byte[] conwayShapedBody(byte[] inputTxId, long index, byte[] address, long coin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(index)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  private static byte[] standaloneTx(byte[] rawBody, byte[] rawWits) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(rawBody)
        .writeEncoded(rawWits)
        .writeNull()
        .toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
  }

  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
