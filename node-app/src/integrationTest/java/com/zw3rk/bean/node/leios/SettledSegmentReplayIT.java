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
 * <b>with no darwin-2 / network dependency</b>. So the loader that will one day read a real captured
 * segment ({@code -Dcardano.bean.leios.settledSegment=<dir>}) is itself proven in CI: it walks the RB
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

  // ---- on-disk segment construction --------------------------------------------------------------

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
            firstBlockNo + 1, CERT_SLOT, announcer.headerHash(), null, true, filled(50, 0x77), List.of());

    try (ImmutableDb immutable = new ImmutableDb(dir.resolve("immutable"));
        EbTxStore ebTxs = new EbTxStore(dir.resolve("eb-txs"))) {
      immutable.append(firstBlockNo, ANNOUNCE_SLOT, announcer.headerHash(), announcer.header(), announcer.block());
      immutable.append(firstBlockNo + 1, CERT_SLOT, cert.headerHash(), cert.header(), cert.block());
      ebTxs.put(ANNOUNCE_SLOT, closure); // keyed by ANNOUNCE slot, as EbFoldingBlockSink resolves it
    }
  }

  private record Built(byte[] block, byte[] header, byte[] headerHash) {}

  private static byte[] announcement(byte[] ebHash, long ebSize) {
    return new CborWriter().writeArrayHeader(2).writeBytes(ebHash).writeUInt(ebSize).toByteArray();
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
