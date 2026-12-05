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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.ConsensusConstants;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.genesis.ShelleyGenesisInjection;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * NDC-B15: the ledger-state tracker's undo depth is at least the governance tracker's (2160 on
 * every network), so a candidate branch carrying pool retirements or pool votes is judged on its
 * certificate history instead of reading {@code STATE_UNAVAILABLE} at a depth the UTxO and
 * governance history still cover. On preview (k = 432) a retirement-only branch anchored more than
 * 432 blocks back lost its certificate history while governance (2160) retained it.
 *
 * <p>Fixture: a 500-block chain (all epoch 0) is folded into the UTxO sink, the governance tracker
 * and two certificate histories. The candidate forks block 5 — 494 blocks behind the tip, inside
 * (432, 2160] — with one transaction retiring the fixture pool in epoch 1 (inside {@code (0,
 * eMax]}). The (+) test judges it on a tracker built by {@link
 * FullNodeMain#buildLedgerStateTracker} with preview's k: {@code VALID}. The (−) test judges the
 * same fork on a 5-deep tracker: {@code STATE_UNAVAILABLE}, proving the (+) test is sensitive to
 * the depth.
 */
final class Regression_ndc_b15_retirement_branch_beyond_preview_k {

  private static final EpochSchedule EPOCHS = EpochSchedule.forNetwork("preview");

  /** Preview's Ouroboros k — the undo depth the builder must floor up from. */
  private static final int PREVIEW_K = SecurityParam.PREVIEW_SECURITY_PARAM_K;

  /** Chain length: past preview's k, far short of the 2160 the builder guarantees. */
  private static final int BLOCKS = 500;

  /** Anchor index: 494 blocks behind the tip — inside (432, 2160]. */
  private static final int ANCHOR = 5;

  /** Mainnet, preprod and preview all run eMax = 18. */
  private static final long E_MAX = 18;

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);
  private static final byte[] SEED = SyntheticConwayChain.filled(32, 0x33);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SEED);

  /** The fixture key locks the settled output AND is the retiring pool's cold key. */
  private static final byte[] KEY_HASH = Blake2b.hash224(VKEY);

  /** A key-locked output of 1000 lovelace in the settled base. */
  private static final byte[] INPUT = SyntheticConwayChain.filled(32, 0x6A);

  private static final long CANDIDATE_SLOT = 700;
  private static final long RETIRE_EPOCH = 1;

  // ---- (+) the built tracker judges a deep retirement branch
  // --------------------------------------

  @Test
  void aDeepRetirementOnlyBranchIsJudgedNotUnavailable() throws Exception {
    Harness harness = Harness.fold();
    AnchoredBranchLedger.Outcome outcome = harness.judge(harness.built);
    assertEquals(
        AnchoredBranchLedger.Outcome.VALID,
        outcome,
        "a retirement-only branch 494 blocks back must judge on retained history");
  }

  // ---- (−) genuinely evicted history is still unavailable
  // ------------------------------------------

  @Test
  void anEvictedAnchorIsStillUnavailable() throws Exception {
    Harness harness = Harness.fold();
    AnchoredBranchLedger.Outcome outcome = harness.judge(harness.shallow);
    assertEquals(
        AnchoredBranchLedger.Outcome.STATE_UNAVAILABLE,
        outcome,
        "a 5-deep journal cannot see 494 blocks back: the (+) test is sensitive to the depth");
  }

  // ---- harness
  // -------------------------------------------------------------------------------------

  private static final class Harness {
    final MultiForkUtxoSink sink;
    final BlockValidator validator;
    final GovernanceTracker governance;
    final LedgerStateTracker built;
    final LedgerStateTracker shallow;
    final List<BuiltBlock> chain;
    final BuiltBlock candidate;

    private Harness(
        MultiForkUtxoSink sink,
        BlockValidator validator,
        GovernanceTracker governance,
        LedgerStateTracker built,
        LedgerStateTracker shallow,
        List<BuiltBlock> chain,
        BuiltBlock candidate) {
      this.sink = sink;
      this.validator = validator;
      this.governance = governance;
      this.built = built;
      this.shallow = shallow;
      this.chain = chain;
      this.candidate = candidate;
    }

    AnchoredBranchLedger.Outcome judge(LedgerStateTracker certificateHistory) {
      List<BlockValidator.BranchBlock> blocks =
          List.of(
              new BlockValidator.BranchBlock(
                  candidate.point().slot(),
                  ConwayShapedBody.of(BlockView.decode(candidate.raw()))));
      return new AnchoredBranchLedger(sink, validator, certificateHistory, governance)
          .judge(
              chain.get(ANCHOR).point(),
              blocks,
              EPOCHS::epochOf,
              (fork, branchBlock) -> {
                try {
                  return fork.check(branchBlock.slot(), branchBlock.body());
                } catch (ValidationException refused) {
                  return false;
                }
              });
    }

    static Harness fold() throws Exception {
      assertEquals(432, PREVIEW_K, "this test pins the preview-k premise of NDC-B15");
      assertTrue(
          ConsensusConstants.MAINNET_SECURITY_PARAM_K > PREVIEW_K,
          "the 2160 floor must exceed preview's k for this test to discriminate");
      ShelleyGenesis genesis;
      String genesisJson;
      try (var in =
          Regression_ndc_b15_retirement_branch_beyond_preview_k.class.getResourceAsStream(
              "/genesis/preview-shelley-genesis.json")) {
        assertNotNull(in, "vendored preview shelley-genesis resource present");
        genesisJson = new String(in.readAllBytes(), StandardCharsets.UTF_8);
        genesis = ShelleyGenesis.parse(genesisJson);
      }
      // The production builder with preview's k: NDC-B15 floors the undo depth at 2160.
      LedgerStateTracker built =
          FullNodeMain.buildLedgerStateTracker(
              null,
              null,
              "preview",
              2L,
              Optional.of(genesis),
              ShelleyGenesisInjection.parse(genesisJson),
              Optional.empty(),
              java.util.OptionalLong.empty(),
              PREVIEW_K);
      assertNotNull(built, "the from-genesis builder must seed a tracker");
      LedgerStateTracker shallow = new LedgerStateTracker(new LedgerState(), EPOCHS, 0, 0, 0, 5);
      GovernanceTracker governance = new GovernanceTracker();

      MemorySettled settled = new MemorySettled();
      settled.put(INPUT, 0, keyTxOut(1_000), 0);
      MultiForkUtxoSink sink =
          new MultiForkUtxoSink(new MultiForkUtxo(settled, "main"), "main", null, null, 8, 8);
      BlockValidator validator = enforcing();

      List<BuiltBlock> chain = new ArrayList<>(BLOCKS);
      byte[] prevHash = new byte[0];
      for (int i = 0; i < BLOCKS; i++) {
        BuiltBlock b = emptyBlock(i, 100 + i, prevHash, i);
        chain.add(b);
        sink.applyBlock(b.point(), b.raw());
        built.applyBlock(b.point(), b.raw());
        shallow.applyBlock(b.point(), b.raw());
        governance.applyBlock(b.point(), b.raw());
        prevHash = b.hash();
      }
      BuiltBlock candidate =
          signedBlock(
              BLOCKS, CANDIDATE_SLOT, chain.get(ANCHOR).hash(), 9, retirementTxBody(RETIRE_EPOCH));
      return new Harness(sink, validator, governance, built, shallow, chain, candidate);
    }
  }

  /** An enforcing validator under eMax = 18, with the preview slot → epoch map. */
  private static BlockValidator enforcing() {
    BlockValidator v = new BlockValidator(new HashMap<>(), pparams(), 0, true);
    v.setEpochOfSlot(EPOCHS::epochOf);
    return v;
  }

  /** A transaction body retiring the fixture pool at {@code epoch}, spending the settled output. */
  private static byte[] retirementTxBody(long epoch) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(INPUT)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(keyTxOut(1_000))
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(4) // certificates
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(4) // pool_retirement
        .writeBytes(KEY_HASH)
        .writeUInt(epoch)
        .toByteArray();
  }

  private static ProtocolParams pparams() {
    return new ProtocolParams(
        0, // minFeeA
        0, // minFeeB
        0, // keyDeposit
        0, // poolDeposit
        0, // maxTxSize
        0, // coinsPerUtxoByte
        Ratio.ZERO, // minFeeRefScriptCostPerByte
        0, // collateralPercentage
        0, // maxValSize
        0, // maxCollateralInputs
        0, // maxTxExUnitsMem
        0, // maxTxExUnitsSteps
        0, // govActionDeposit
        null, // costModels
        Ratio.ZERO, // priceMem
        Ratio.ZERO, // priceSteps
        0, // maxBlockBodySize
        0, // maxBlockExUnitsMem
        0, // maxBlockExUnitsSteps
        0, // drepDeposit
        E_MAX);
  }

  private static BuiltBlock emptyBlock(long blockNo, long slot, byte[] prevHash, int vrfByte) {
    byte[] header = SyntheticConwayChain.header(blockNo, slot, prevHash, vrfByte, ISSUER, 0);
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header)
            .writeArrayHeader(0)
            .writeArrayHeader(0)
            .writeMapHeader(0)
            .writeArrayHeader(0) // invalid_transactions
            .toByteArray();
    return built(raw);
  }

  /** A block carrying {@code txBody}, witnessed by the fixture key. */
  private static BuiltBlock signedBlock(
      long blockNo, long slot, byte[] prevHash, int vrfByte, byte[] txBody) {
    byte[] header = SyntheticConwayChain.header(blockNo, slot, prevHash, vrfByte, ISSUER, 0);
    byte[] witnesses =
        new CborWriter()
            .writeMapHeader(1)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(VKEY)
            .writeBytes(Ed25519.sign(SEED, ConwayTx.txId(txBody)))
            .toByteArray();
    byte[] raw =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(header)
            .writeArrayHeader(1)
            .writeEncoded(txBody)
            .writeArrayHeader(1)
            .writeEncoded(witnesses)
            .writeMapHeader(0)
            .writeArrayHeader(0)
            .toByteArray();
    return built(raw);
  }

  /** An output locked by the fixture key. */
  private static byte[] keyTxOut(long coin) {
    byte[] address = new byte[29];
    address[0] = 0x60; // testnet enterprise key address
    System.arraycopy(KEY_HASH, 0, address, 1, 28);
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }

  private static BuiltBlock built(byte[] rawBlock) {
    BlockHeader header = BlockView.decode(rawBlock).header();
    byte[] storedHeader =
        SyntheticConwayChain.ns8Header(
            header.blockNo(),
            header.slot(),
            header.prevHash(),
            (int) header.vrfOutput()[0],
            ISSUER,
            header.opcertCounter());
    ChainDb.Block stored =
        new ChainDb.Block(
            header.blockNo(),
            header.slot(),
            header.headerHash(),
            header.prevHash(),
            storedHeader,
            rawBlock);
    LedgerPoint point = new LedgerPoint(header.slot(), header.headerHash());
    return new BuiltBlock(
        rawBlock, header, point, new ReorgCoordinator.ForkBlock(stored, point, rawBlock));
  }

  private record BuiltBlock(
      byte[] raw, BlockHeader header, LedgerPoint point, ReorgCoordinator.ForkBlock forkBlock) {
    byte[] hash() {
      return header.headerHash();
    }
  }

  private static final class MemorySettled implements SettledStore {
    private final Map<UtxoKey, UtxoLookup> values = new HashMap<>();
    private long slot = Long.MIN_VALUE;

    @Override
    public UtxoLookup lookup(byte[] txId, long ix) {
      return values.getOrDefault(new UtxoKey(txId, ix), UtxoLookup.ABSENT);
    }

    @Override
    public void put(byte[] txId, long ix, byte[] value, long slot) {
      values.put(new UtxoKey(txId, ix), new UtxoLookup.Present(value));
    }

    @Override
    public void delete(byte[] txId, long ix, long slot) {
      values.put(new UtxoKey(txId, ix), UtxoLookup.TOMBSTONE);
    }

    @Override
    public UtxoRun flush(long slot) {
      this.slot = slot;
      return null;
    }

    @Override
    public long highestFlushedSlot() {
      return slot;
    }
  }
}
