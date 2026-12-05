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

import com.zw3rk.bean.cbor.CborWriter;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;

/**
 * A fully <b>synthesized</b> snapshot directory ({@code state} + {@code tables}) that boots {@link
 * FullNodeMain#run}'s {@code --snapshot} path all the way to the follow seam — no Mithril download,
 * no real chain data. Every section mirrors a shape a GREEN test already pins against the real
 * decoders, so the fixture tracks the production walks rather than guessing at them:
 *
 * <ul>
 *   <li><b>ledgerState telescope + NewEpochState nesting</b> — the {@code
 *       [1, [ledgerState, headerState]]} envelope, the 1-arm HFC telescope {@code [[bound,
 *       [2, [tip, NES]]]]}, and the NES/EpochState/LedgerState/UTxOState/GovState nesting mirror
 *       ledger-conway's {@code SnapshotLoaderTest.walksToProtocolParams} (the proven {@code
 *       SnapshotLoader.walkToNewEpochState}/{@code walkToPParams} shape), widened with the extra
 *       NES fields the full snapshot seed reads ({@code SnapshotLedgerStateFactory.build}): {@code
 *       nesEL} (a real epoch), {@code nesBprev}/{@code nesBcur} (empty BlocksMade maps), the
 *       Snapshots quadruple {@code [mark, set, go, fee]} (each SnapShot {@code
 *       [stakeAndDelegation{}, poolParams{}]} — {@code loadStakeSnapshot}/{@code loadPots}), a
 *       skippable {@code nesRu} placeholder (never read at boot), and {@code nesPd = [{}, 0]}
 *       ({@code loadPoolDistr}).
 *   <li><b>CertState</b> — {@code [VState, PState, DState]} with {@code VState = [{},{},0]}
 *       ({@code rawVState} captures it verbatim), {@code PState = [{},{},{},{}]} ({@code
 *       loadStakePoolVrfKeys}/{@code loadStakePoolParams} skip index 0 and read the index-1 map),
 *       and {@code DState = [{}]} ({@code loadAccounts}/{@code loadVoteDelegations} read the
 *       index-0 accounts map).
 *   <li><b>PParams</b> — the PROVEN 31-field Conway positional array, copied verbatim from {@code
 *       SnapshotLoaderTest.decodesExecutionUnitPricesAtIndex16}: tag-30 rationals at indices 9-11
 *       (a0/rho/tau — {@code loadRewardParams} reads them, so the outer-try snapshot seed cannot
 *       throw), {@code [major, minor]} at 12, empty costModels map at 15, the ex-unit price pair
 *       at 16, and a tag-30 rational at 30.
 *   <li><b>headerState tip</b> — the {@code At} AnnTip {@code [[6, [slot, hash32, blockNo]]]}
 *       from node-app's {@code FullNodeVolatileRecoveryValidationTest.headerState()} (MUST be At,
 *       not Origin: {@code loadChainTip} anchors the ChainDb bootstrap parent from it, and {@code
 *       SnapshotBundleLoader} derives the base point).
 *   <li><b>headerState chainDep</b> — the 1-arm telescope {@code [[bound, [0, [lastSlot, {},
 *       N,N,N,N,N,N]]]]} with each nonce {@code N = [1, bstr32]}, mirroring ledger-conway's {@code
 *       Regression_37_past_freeze_nonce_resumption.snapshotState()} — it satisfies {@code
 *       SnapshotLoader.loadNonces} (8-field PraosState, field 6 previousEpochNonce skipped) and
 *       {@code loadOcertCounters} (the field-2 empty map), which the HeaderMonitor construction
 *       consumes under the default enforce posture.
 *   <li><b>tables</b> — {@code array(1)[ map{} ]}: an empty MemPack TxIn→TxOut map; {@code
 *       RawUtxoBootstrap.fromTables} handles 0 entries (a lazy iterator over the mmap'd map).
 * </ul>
 *
 * <p>The tip slot ({@value #SLOT}) and epoch ({@value #EPOCH}) are chosen consistent with the
 * Preview epoch schedule ({@code epochOf(slot) = slot / 86400 = 5}), so decoders that self-check
 * slot↔epoch agreement see a coherent snapshot.
 */
final class SnapshotBootFixture {

  /** The snapshot epoch ({@code nesEL}). */
  static final long EPOCH = 5;

  /** The tip slot — inside epoch {@link #EPOCH} on the Preview schedule (86,400-slot epochs). */
  static final long SLOT = EPOCH * 86_400 + 100;

  /** The tip block number. */
  static final long BLOCK_NO = 4_242;

  private SnapshotBootFixture() {}

  /**
   * Write the complete snapshot directory {@code dir/snap} ({@code state} + {@code tables}) and
   * return it — the path handed to {@code --snapshot}.
   */
  static Path writeSnapshotDir(Path dir) throws IOException {
    Path snap = Files.createDirectories(dir.resolve("snap"));
    writeState(snap.resolve("state"));
    writeTables(snap.resolve("tables"));
    return snap;
  }

  /** Write the snapshot {@code state} blob: {@code [1, [ledgerState, headerState]]}. */
  static void writeState(Path file) throws IOException {
    writeStateWithPrev(file, null);
  }

  /**
   * DEBUG-EPOCHSTATE gate 10 (R1): as {@link #writeState}, but the snapshot's {@code
   * ConwayGovState} carries {@code prevPParams} as a 5th field (verbatim {@code prevPParams}, or
   * the 4-field form when null). Existing callers keep the 4-field form, byte-identical.
   */
  static void writeStateWithPrev(Path file, byte[] prevPParams) throws IOException {
    CborWriter w = new CborWriter();
    w.writeArrayHeader(2)
        .writeUInt(1) // snapshot encoding version
        .writeArrayHeader(2); // [ledgerState, headerState]
    writeLedgerState(w, prevPParams);
    writeHeaderState(w);
    Files.write(file, w.toByteArray());
  }

  /** Write the {@code tables} file: {@code array(1)[ map{} ]} (an empty MemPack UTxO map). */
  static void writeTables(Path file) throws IOException {
    Files.write(file, new CborWriter().writeArrayHeader(1).writeMapHeader(0).toByteArray());
  }

  /**
   * The ledgerState HFC telescope: {@code [[bound, [2, [tip, NES]]]]} — 1 arm (Conway current),
   * mirroring SnapshotLoaderTest.walksToProtocolParams. The bound triple and inner tip are
   * placeholders the walk only skips.
   */
  private static void writeLedgerState(CborWriter w, byte[] prevPParams) {
    w.writeArrayHeader(1) // telescope = [conwayCurrentEra]
        .writeArrayHeader(2) // current era = [bound, versioned]
        .writeArrayHeader(3)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0) // bound (skipped)
        .writeArrayHeader(2)
        .writeUInt(2) // versioned = [2, shelleyLedgerState]
        .writeArrayHeader(2)
        .writeUInt(0); // shelleyLedgerState = [tip (skipped), NewEpochState]
    writeNewEpochState(w, prevPParams);
  }

  /** {@code NES = [nesEL, nesBprev, nesBcur, EpochState, nesRu, nesPd]}. */
  private static void writeNewEpochState(CborWriter w, byte[] prevPParams) {
    w.writeArrayHeader(6)
        .writeUInt(EPOCH) // [0] nesEL
        .writeMapHeader(0) // [1] nesBprev (BlocksMade)
        .writeMapHeader(0); // [2] nesBcur (BlocksMade)
    writeEpochState(w, prevPParams); // [3] EpochState
    w.writeArrayHeader(1).writeUInt(0); // [4] nesRu — skippable placeholder (never read at boot)
    w.writeArrayHeader(2).writeMapHeader(0).writeUInt(0); // [5] nesPd = PoolDistr [{}, 0]
  }

  /** {@code EpochState = [AccountState, LedgerState, Snapshots]}. */
  private static void writeEpochState(CborWriter w, byte[] prevPParams) {
    w.writeArrayHeader(3)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(0); // AccountState = [treasury, reserves] (loadPots)
    writeLedgerStateInner(w, prevPParams); // LedgerState = [CertState, UTxOState]
    // Snapshots = [mark, set, go, fee]; each SnapShot = [stakeAndDelegation{}, poolParams{}]
    // (loadStakeSnapshot reads both maps; loadPots reads the trailing ssFee).
    w.writeArrayHeader(4);
    for (int i = 0; i < 3; i++) {
      w.writeArrayHeader(2).writeMapHeader(0).writeMapHeader(0);
    }
    w.writeUInt(0); // ssFee
  }

  /** {@code LedgerState = [CertState, UTxOState]}. */
  private static void writeLedgerStateInner(CborWriter w, byte[] prevPParams) {
    w.writeArrayHeader(2);
    // CertState = [VState, PState, DState]
    w.writeArrayHeader(3)
        .writeArrayHeader(3)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeUInt(0) // VState = [{},{},0] (rawVState raw-captures it)
        .writeArrayHeader(4)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeMapHeader(0) // PState = [psVRFKeyHashes{}, psStakePools{}, ...]
        .writeArrayHeader(1)
        .writeMapHeader(0); // DState = [accounts{}]
    // UTxOState = [utxo{}, deposited, fees, ConwayGovState]; GovState = [0,0,0, PParams]
    // (+ PParams as field 4 when the fixture carries previous parameters).
    w.writeArrayHeader(4)
        .writeMapHeader(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(prevPParams == null ? 4 : 5)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0);
    writePParams(w);
    if (prevPParams != null) {
      w.writeEncoded(prevPParams);
    }
  }

  /** Append a tag-30 nonnegative_interval {@code 30([num, den])} — the pparams rational form. */
  private static CborWriter writeRational(CborWriter w, long num, long den) {
    return w.writeTag(30).writeArrayHeader(2).writeUInt(num).writeUInt(den);
  }

  /**
   * The PROVEN 31-field Conway PParams positional array, copied verbatim from ledger-conway's
   * {@code SnapshotLoaderTest.decodesExecutionUnitPricesAtIndex16} (package-private there, so the
   * builder is mirrored rather than referenced). The tag-30 rationals at 9-11 are what let {@code
   * SnapshotLoader.loadRewardParams} — a non-fail-soft read inside the outer snapshot-seed try —
   * succeed.
   */
  private static void writePParams(CborWriter w) {
    w.writeArrayHeader(31);
    w.writeUInt(44); // 0  minFeeA
    w.writeUInt(155_381); // 1  minFeeB
    w.writeUInt(90_112); // 2  maxBlockBodySize
    w.writeUInt(16_384); // 3  maxTxSize
    w.writeUInt(1_100); // 4  maxBlockHeaderSize
    w.writeUInt(2_000_000); // 5  keyDeposit
    w.writeUInt(500_000_000); // 6  poolDeposit
    w.writeUInt(18); // 7  eMax
    w.writeUInt(500); // 8  nOpt
    writeRational(w, 3, 10); // 9  a0
    writeRational(w, 3, 1000); // 10 rho
    writeRational(w, 2, 10); // 11 tau
    w.writeArrayHeader(2).writeUInt(10).writeUInt(0); // 12 protocolVersion = [major, minor]
    w.writeUInt(170); // 13 minPoolCost
    w.writeUInt(4_310); // 14 coinsPerUTxOByte
    w.writeMapHeader(0); // 15 costModels (empty)
    w.writeArrayHeader(2); // 16 prices = [mem_price, step_price]
    writeRational(w, 577, 10_000); // priceMem
    writeRational(w, 721, 10_000_000); // priceSteps
    w.writeArrayHeader(2).writeUInt(14_000_000).writeUInt(10_000_000_000L); // 17 maxTxExUnits
    w.writeArrayHeader(2).writeUInt(62_000_000).writeUInt(20_000_000_000L); // 18 maxBlockExUnits
    w.writeUInt(5_000); // 19 maxValSize
    w.writeUInt(150); // 20 collateralPercentage
    w.writeUInt(3); // 21 maxCollateralInputs
    for (int i = 22; i <= 26; i++) {
      w.writeUInt(0); // 22 poolVotingThresholds .. 26 govActionLifetime (skippable uints)
    }
    w.writeUInt(100_000_000_000L); // 27 govActionDeposit
    w.writeUInt(500_000_000); // 28 dRepDeposit
    w.writeUInt(20); // 29 dRepActivity
    writeRational(w, 15, 1); // 30 minFeeRefScriptCostPerByte
  }

  /**
   * {@code headerState = [tip, chainDep]}: the At AnnTip (recovery-test shape) + the 1-arm
   * chainDep telescope carrying an 8-field PraosState (Regression_37 shape).
   */
  private static void writeHeaderState(CborWriter w) {
    w.writeArrayHeader(2);
    // tip = WithOrigin At: [[eraIndex=6 (Conway), [slot, hash32, blockNo]]]
    w.writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(6)
        .writeArrayHeader(3)
        .writeUInt(SLOT)
        .writeBytes(filled(0xAB))
        .writeUInt(BLOCK_NO);
    // chainDep telescope: 1 arm (Current) = [bound (skipped), praosState]
    w.writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeUInt(0xF00D) // bound (skipped)
        .writeArrayHeader(2)
        .writeUInt(0) // PraosState encoding version
        .writeArrayHeader(8); // enforceSize "PraosState" 8
    w.writeUInt(SLOT); // 1 lastSlot
    w.writeMapHeader(0); // 2 ocertCounters
    writeNonce(w, filled(0x33)); // 3 evolving
    writeNonce(w, filled(0x44)); // 4 candidate
    writeNonce(w, filled(0x55)); // 5 epoch
    writeNonce(w, filled(0x66)); // 6 previousEpochNonce (skipped by loadNonces)
    writeNonce(w, filled(0x77)); // 7 lab
    writeNonce(w, filled(0x88)); // 8 lastEpochBlock
  }

  /** Append a value-nonce {@code [1, bstr32]} (cardano-ledger {@code ToCBOR Nonce}). */
  private static void writeNonce(CborWriter w, byte[] value) {
    w.writeArrayHeader(2).writeUInt(1).writeBytes(value);
  }

  private static byte[] filled(int b) {
    byte[] a = new byte[32];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
