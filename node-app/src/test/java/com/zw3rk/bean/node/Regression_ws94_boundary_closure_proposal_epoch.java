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

import static com.zw3rk.bean.node.Ws58ChainFixtures.ENACTED_LIFETIME;
import static com.zw3rk.bean.node.Ws58ChainFixtures.ENACTING_BLOCK;
import static com.zw3rk.bean.node.Ws58ChainFixtures.GENESIS_LIFETIME;
import static com.zw3rk.bean.node.Ws58ChainFixtures.INFO;
import static com.zw3rk.bean.node.Ws58ChainFixtures.PX;
import static com.zw3rk.bean.node.Ws58ChainFixtures.PX_BLOCK;
import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * WS94 (a) — the governance twin of WS92 A. A ranking block that opens epoch E and certifies an
 * Endorser Block announced in E-1: upstream applies the EB closure onto the parent's UNTICKED
 * ledger state, then {@code tickThenApply}s the CertRB (ouroboros-consensus {@code 27fa649} {@code
 * Storage/LedgerDB/Forker.hs:651-662}). The closure goes through the LEDGER rule with {@code
 * mkMempoolEnv nes (tip slot of the parent)} ({@code Shelley/Ledger/Leios.hs:160-197}); that env
 * has {@code ledgerEpochNo = Nothing} and the unticked {@code curPParams} (cardano-ledger {@code
 * d93c6546} {@code Shelley/API/Mempool.hs:363-376}), so LEDGER takes the epoch from the parent's
 * slot ({@code Dijkstra/Rules/Ledger.hs:416}) and GOV stamps {@code gasProposedIn = E-1}, {@code
 * gasExpiresAfter = E-1 + lifetime(E-1)} ({@code Conway/Rules/Gov.hs:401-417,561-563}). The
 * proposal is in the proposals the boundary's EPOCH rule starts the new DRep pulser from.
 *
 * <p>The chain is {@link Ws58ChainFixtures}' production from-genesis wiring: P1 enacts {@code
 * govActionLifetime = 3} entering epoch 2. Here the InfoAction PX arrives as the closure of the
 * block that crosses into epoch 2 ({@link Ws58ChainFixtures#ENACTING_BLOCK}).
 */
final class Regression_ws94_boundary_closure_proposal_epoch {

  /** Ws58ChainFixtures' bodies with PX taken out of the RB bodies. */
  private static byte[][][] bodiesWithoutPx() {
    byte[][][] b = Ws58ChainFixtures.bodies();
    b[PX_BLOCK] = new byte[][] {};
    return b;
  }

  private static void applyThrough(Ws56GenesisChainFixtures.Node node, byte[][][] b, int last) {
    for (int i = 0; i <= last; i++) {
      node.sink().applyBlock(Ws58ChainFixtures.point(i), Ws58ChainFixtures.block(b[i]));
    }
  }

  private static boolean inPulser(Ws56GenesisChainFixtures.Node node, long epoch) {
    return node.monitor()
        .pulserProposals(epoch)
        .map(GovState::tabledProposals)
        .map(t -> t.containsKey(PX))
        .orElse(false);
  }

  /**
   * (+) A closure certified by the crossing block belongs to the epoch that ends. Red before the
   * fix: governance stamped PX with epoch 2 and the lifetime epoch 2 put in force ({@code 2 + 3}),
   * and the pulser frozen entering 2 did not hold it.
   */
  @Test
  void aProposalInABoundaryClosureBelongsToTheEpochThatEnds(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node = Ws58ChainFixtures.boot(dir);
    GovernanceTracker gov = node.wiring().governanceTracker();
    LedgerState sigma = node.sigma().ledgerState();
    byte[][][] b = bodiesWithoutPx();
    applyThrough(node, b, ENACTING_BLOCK - 1);

    node.sink()
        .applyBlock(
            Ws58ChainFixtures.point(ENACTING_BLOCK),
            Ws58ChainFixtures.block(b[ENACTING_BLOCK]),
            List.of(INFO));

    assertEquals(
        1 + GENESIS_LIFETIME,
        sigma.proposalDeposits().get(PX).expiresAfter(),
        "fixture: σ folds the closure before its tick (WS92 A)");
    GovState.ProposalMeta meta = gov.govState().proposalMeta(PX).orElseThrow();
    assertAll(
        () -> assertEquals(1, meta.proposedIn(), "gasProposedIn = the parent's epoch"),
        () ->
            assertEquals(
                1 + GENESIS_LIFETIME,
                meta.expiresAfter(),
                "gasExpiresAfter = the parent's epoch + the parent's lifetime"),
        () ->
            assertTrue(
                inPulser(node, 2), "the pulser started entering epoch 2 holds the closure's PX"));
  }

  /** (−) The same closure certified inside epoch 2 belongs to epoch 2. */
  @Test
  void aClosureInsideAnEpochBelongsToThatEpoch(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node = Ws58ChainFixtures.boot(dir);
    GovernanceTracker gov = node.wiring().governanceTracker();
    byte[][][] b = bodiesWithoutPx();
    applyThrough(node, b, PX_BLOCK - 1);

    node.sink()
        .applyBlock(
            Ws58ChainFixtures.point(PX_BLOCK), Ws58ChainFixtures.block(b[PX_BLOCK]), List.of(INFO));

    GovState.ProposalMeta meta = gov.govState().proposalMeta(PX).orElseThrow();
    assertEquals(2, meta.proposedIn());
    assertEquals(2 + ENACTED_LIFETIME, meta.expiresAfter());
    assertEquals(
        2 + ENACTED_LIFETIME,
        node.sigma().ledgerState().proposalDeposits().get(PX).expiresAfter(),
        "σ agrees");
    assertFalse(inPulser(node, 2), "tabled after the boundary: not in the pulser entering 2");
  }

  /** (−) The crossing block's OWN transaction is applied to the ticked state, as before. */
  @Test
  void theCrossingBlocksOwnProposalStaysInTheNewEpoch(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node = Ws58ChainFixtures.boot(dir);
    GovernanceTracker gov = node.wiring().governanceTracker();
    byte[][][] b = bodiesWithoutPx();
    b[ENACTING_BLOCK] = new byte[][] {INFO};
    applyThrough(node, b, ENACTING_BLOCK);

    GovState.ProposalMeta meta = gov.govState().proposalMeta(PX).orElseThrow();
    assertEquals(2, meta.proposedIn());
    assertEquals(2 + ENACTED_LIFETIME, meta.expiresAfter());
    assertFalse(inPulser(node, 2), "TICK runs before BBODY: not in the pulser entering 2");
  }

  /**
   * (+) The production shape: governance and σ behind the certified-EB decorator, which resolves
   * the closure itself at the CertRB. Epoch 1's block announces the EB; the block that crosses into
   * epoch 2 certifies it.
   */
  @Test
  void throughTheCertifiedEbDecoratorTheClosureBelongsToTheEpochThatEnds(@TempDir Path dir) {
    Ws56GenesisChainFixtures.Node node = Ws58ChainFixtures.boot(dir);
    GovernanceTracker gov = node.wiring().governanceTracker();
    byte[] ebHash = Ws39SettledFixtures.filled(32, 0x0E);
    long announceSlot = Ws58ChainFixtures.point(ENACTING_BLOCK - 1).slot();
    List<byte[]> closure = List.of(standaloneTx(INFO));
    EbFoldingBlockSink.ClosureResolver resolver =
        (slot, hash) ->
            slot == announceSlot && java.util.Arrays.equals(hash, ebHash)
                ? java.util.Optional.of(closure)
                : java.util.Optional.empty();
    BlockSink sink =
        NodeBootstrap.composeFollowSink(
            new Ws56GenesisChainFixtures.InertUtxo(),
            null,
            new EbFoldingBlockSink(gov, resolver),
            null,
            null,
            new EbFoldingBlockSink(node.sigma(), resolver),
            null,
            node.monitor(),
            null,
            null);
    byte[][][] b = bodiesWithoutPx();
    for (int i = 0; i < ENACTING_BLOCK - 1; i++) {
      sink.applyBlock(Ws58ChainFixtures.point(i), Ws58ChainFixtures.block(b[i]));
    }
    SyntheticLeiosBlocks.Built announce =
        SyntheticLeiosBlocks.v2Block(
            ENACTING_BLOCK - 1,
            announceSlot,
            Ws39SettledFixtures.hashFor(ENACTING_BLOCK - 1),
            SyntheticLeiosBlocks.announcement(ebHash, 1082),
            false,
            null,
            List.of());
    sink.applyBlock(new LedgerPoint(announceSlot, announce.headerHash()), announce.block());
    long certSlot = Ws58ChainFixtures.point(ENACTING_BLOCK).slot();
    SyntheticLeiosBlocks.Built cert =
        SyntheticLeiosBlocks.v2Block(
            ENACTING_BLOCK,
            certSlot,
            announce.headerHash(),
            null,
            true,
            SyntheticLeiosBlocks.wellFormedCertificate(),
            List.of());
    sink.applyBlock(new LedgerPoint(certSlot, cert.headerHash()), cert.block());

    assertEquals(
        1 + GENESIS_LIFETIME,
        node.sigma().ledgerState().proposalDeposits().get(PX).expiresAfter(),
        "fixture: σ folds the resolved closure before its tick (WS92 A)");
    GovState.ProposalMeta meta = gov.govState().proposalMeta(PX).orElseThrow();
    assertAll(
        () -> assertEquals(1, meta.proposedIn(), "gasProposedIn = the parent's epoch"),
        () -> assertEquals(1 + GENESIS_LIFETIME, meta.expiresAfter()),
        () -> assertTrue(inPulser(node, 2), "in the pulser started entering epoch 2"));
  }

  /** The EB wire form: a standalone transaction {@code [body, wits, is_valid, aux]}. */
  private static byte[] standaloneTx(byte[] body) {
    return new com.zw3rk.bean.cbor.CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(new com.zw3rk.bean.cbor.CborWriter().writeMapHeader(0).toByteArray())
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }
}
