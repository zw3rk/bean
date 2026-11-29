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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.consensus.runtime.EpochSchedule;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.LedgerState;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.SettledStore;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import com.zw3rk.bean.storage.UtxoRun;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * <b>N20</b> — the branch judge bounds a {@code pool_retirement} certificate's epoch, as the live
 * validator does.
 *
 * <p>The rule (cardano-ledger {@code a8202cd7f3}, {@code
 * eras/shelley/impl/src/Cardano/Ledger/Shelley/Rules/Pool.hs:307-324}; the relays' {@code
 * cardano-ledger-conway-1.22.1.0} has the same text at {@code :311-328}): for {@code RetirePool
 * sppId e}, {@code cEpoch < e && e <= addEpochInterval cEpoch (pp ^. ppEMaxL)}, else {@code
 * StakePoolRetirementWrongEpochPOOL}.
 *
 * <p>The live validator resolves {@code cEpoch} from the block's slot through the slot → epoch map
 * the boot wires. A competing branch is judged by a per-block fork of that validator ({@link
 * BlockValidator#forkForEpoch}), and the fork did not carry the map: the bound was inert on it. A
 * branch with a retirement outside the bound was therefore judged clean, and a node that switches
 * forks on that verdict took a chain every stock node refuses, with the pool reaped at the next
 * boundary.
 *
 * <p>The valid neighbours: both ends of the legal interval still judge clean, and a validator with
 * no map (an unnamed network) stays inert on the fork exactly as it is on the live path.
 */
final class Regression_n20_branch_judge_bounds_pool_retirement_epoch {

  /** Mainnet, preprod and preview all run eMax = 18. */
  private static final long E_MAX = 18;

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);
  private static final byte[] SEED = SyntheticConwayChain.filled(32, 0x33);
  private static final byte[] VKEY = Ed25519.derivePublicKey(SEED);

  /** The fixture key locks the settled output AND is the retiring pool's cold key. */
  private static final byte[] KEY_HASH = Blake2b.hash224(VKEY);

  private static final byte[] SETTLED_ID = SyntheticConwayChain.filled(32, 0x6A);

  /** Preview's schedule has 86 400-slot epochs from genesis: the candidate slot is in epoch 0. */
  private static final long CANDIDATE_SLOT = 301;

  private static final long CANDIDATE_EPOCH = 0;

  // ── Fixture: b0 ← b1 ← own2 is our chain; the candidate forks at b1 ──────────────────────────

  private final MemorySettled settled = new MemorySettled();
  private final MultiForkUtxoSink sink =
      new MultiForkUtxoSink(new MultiForkUtxo(settled, "main"), "main", null, null, 8, 8);

  private final BuiltBlock b0 = emptyBlock(0, 100, new byte[0], 1);
  private final BuiltBlock b1 = emptyBlock(1, 200, b0.hash(), 2);
  private final BuiltBlock own2 = emptyBlock(2, 300, b1.hash(), 3);

  /**
   * The certificate history the branch judge reads the snapshot at the anchor from: a pool
   * retirement names a pool, and since NDC-4 (eeb1c08dc) a branch that names a pool needs the
   * certificate state at its anchor, or it is STATE_UNAVAILABLE. The retirement-epoch bound under
   * test is unchanged; the fixture only has to supply the history it now requires.
   */
  private final LedgerStateTracker tracker =
      new LedgerStateTracker(new LedgerState(), EpochSchedule.forNetwork("preview"));

  {
    settled.put(SETTLED_ID, 0, keyTxOut(1_000), 0);
    for (BuiltBlock b : List.of(b0, b1, own2)) {
      sink.applyBlock(b.point(), b.raw());
      tracker.applyBlock(b.point(), b.raw());
    }
  }

  // ── (−) outside the bound: the branch judge must say so ──────────────────────────────────────

  @Test
  void aForkRetiringAPoolInTheCurrentEpochIsInvalidAndEnforceRefusesIt() {
    var verdict = judgeFork(MultiPeerBranchLedgerGate.Mode.ENFORCE, retiringAt(CANDIDATE_EPOCH));

    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID,
        verdict.decision(),
        "cEpoch < e is strict: " + verdict);
    assertTrue(verdict.refuse(), "ENFORCE must not switch onto a chain stock nodes refuse");
    assertTrue(verdict.detail().contains("StakePoolRetirementWrongEpochPOOL"), verdict.detail());
  }

  @Test
  void aForkRetiringAPoolBeyondEMaxIsInvalidAndEnforceRefusesIt() {
    var verdict =
        judgeFork(MultiPeerBranchLedgerGate.Mode.ENFORCE, retiringAt(CANDIDATE_EPOCH + E_MAX + 1));

    assertEquals(
        ChainDbReorgExecutor.BranchLedgerValidator.Decision.INVALID,
        verdict.decision(),
        "e <= cEpoch + eMax: " + verdict);
    assertTrue(verdict.refuse());
  }

  @Test
  void theForkValidatorTheSinglePeerWindowChecksWithRefusesTheSameBlock() {
    // SinglePeerValidationWindow.prepare calls check on the forkForEpoch validator and reads a
    // throw as INVALID; before the fix check returned true and the window reported VALID.
    BlockValidator fork = forkAtTheCandidateEpoch(enforcing(true));

    ValidationException refused =
        assertThrows(
            ValidationException.class,
            () -> fork.check(CANDIDATE_SLOT, bodyOf(retiringAt(CANDIDATE_EPOCH))));
    assertTrue(
        refused.getMessage().contains("StakePoolRetirementWrongEpochPOOL"), refused.getMessage());
  }

  // ── (+) the valid neighbours ─────────────────────────────────────────────────────────────────

  @Test
  void aForkRetiringAPoolAtEitherEndOfTheLegalIntervalStaysValid() {
    for (long epoch : List.of(CANDIDATE_EPOCH + 1, CANDIDATE_EPOCH + E_MAX)) {
      var verdict = judgeFork(MultiPeerBranchLedgerGate.Mode.ENFORCE, retiringAt(epoch));

      assertEquals(
          ChainDbReorgExecutor.BranchLedgerValidator.Decision.VALID,
          verdict.decision(),
          "retirement at epoch " + epoch + " is inside (cEpoch, cEpoch + eMax]: " + verdict);
      assertFalse(verdict.refuse());

      assertTrue(
          forkAtTheCandidateEpoch(enforcing(true)).check(CANDIDATE_SLOT, bodyOf(retiringAt(epoch))),
          "and the single-peer fork validator still takes it");
    }
  }

  @Test
  void aValidatorWithNoEpochMapLeavesTheBoundInertOnItsForkToo() {
    // An unnamed network: the live validator has no slot → epoch map and its own bound is inert
    // (the bound must accept when its context is unknown). The fork follows the live validator.
    BlockValidator fork = forkAtTheCandidateEpoch(enforcing(false));

    assertTrue(fork.check(CANDIDATE_SLOT, bodyOf(retiringAt(CANDIDATE_EPOCH))));
  }

  // ── harness ──────────────────────────────────────────────────────────────────────────────────

  /** An enforcing validator under eMax = 18, with or without the preview slot → epoch map. */
  private static BlockValidator enforcing(boolean wireEpochs) {
    BlockValidator v = new BlockValidator(new HashMap<>(), pparams(), 0, true);
    if (wireEpochs) {
      v.setEpochOfSlot(EpochSchedule.forNetwork("preview")::epochOf);
    }
    return v;
  }

  /** The per-block fork {@link AnchoredBranchLedger} builds, over a UTxO holding the output. */
  private static BlockValidator forkAtTheCandidateEpoch(BlockValidator live) {
    Map<Transaction.Input, UtxoEntry> candidate = new HashMap<>();
    candidate.put(
        new Transaction.Input(SETTLED_ID, 0),
        new UtxoEntry(1_000, Credential.keyHash(KEY_HASH), MultiAsset.EMPTY));
    return live.forkForEpoch(CANDIDATE_EPOCH, candidate, null, null, null).orElseThrow();
  }

  private ChainDbReorgExecutor.BranchLedgerValidator.Verdict judgeFork(
      MultiPeerBranchLedgerGate.Mode mode, BuiltBlock candidate) {
    BlockValidator v = enforcing(true);
    return MultiPeerBranchLedgerGate.configure(
            v, mode, false, new AnchoredBranchLedger(sink, v, tracker, null))
        .validate(b1.point(), /* forwardExtend= */ false, List.of(candidate.forkBlock()));
  }

  private static ConwayBlockBody bodyOf(BuiltBlock block) {
    return ConwayShapedBody.of(BlockView.decode(block.raw()));
  }

  /** A fork block at b1 whose one transaction retires the fixture pool at {@code epoch}. */
  private BuiltBlock retiringAt(long epoch) {
    byte[] txBody =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(SETTLED_ID)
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
    return signedBlock(2, CANDIDATE_SLOT, b1.hash(), 9, txBody);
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
