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
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.GovernanceTracker;
import com.zw3rk.bean.consensus.runtime.LedgerStateTracker;
import com.zw3rk.bean.consensus.utxo.MultiForkUtxoSink;
import com.zw3rk.bean.consensus.utxo.SnapshotUtxoLsm;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.NodeConfig;
import com.zw3rk.bean.node.StatefulValidationWiring;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.MultiForkUtxo;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Gate B — {@link LeiosEbValidatingGate} (M9.2 P2 §6.3). Pins the verdict routing that turns the
 * certified-EB fold from best-effort into authoritative:
 *
 * <ul>
 *   <li>(+) a certified EB whose txs all validate → {@code FOLD} (byte-identical fold downstream);
 *   <li>(-) an EB tx that fails phase-1 (a double-spend of a base-absent input) → {@code BODY_ONLY}
 *       in the shipped MONITOR default, {@code PARK} under the owner-gated ENFORCE flip;
 *   <li>(+) an undecodable / synthetic closure entry is skipped (best-effort) — never a
 *       false-reject;
 *   <li>the verdict is memoized by EB hash, so the two live fold sinks (UTxO + σ) route identically
 *       even though the σ sink consults the gate AFTER the UTxO fold advanced the live base.
 * </ul>
 *
 * <p>The wire builders mirror {@code LedgerHandleTxApplierTest} / {@code
 * SyntheticLeiosEbDivergenceIT} so the validation semantics are exactly those pinned at the ledger
 * layer.
 */
final class LeiosEbValidatingGateTest {

  private static final byte[] SEED = filled(32, 0x42);
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final long EB_SLOT = 81_117;
  private static final byte[] EB_HASH = filled(32, 0x0E);

  // ---- (+) all-valid closure folds -------------------------------------------

  @Test
  void allValidClosureFolds(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] inAddr = enterprise(Blake2b.hash224(vkey));
    byte[] seedInput = filled(32, 0xAB);
    byte[] tx = spend(vkey, seedInput, 0, inAddr, 1_000_000, 170_000);

    try (LsmUtxoStore store = settledWith(dir, seedInput, inAddr, 1_170_000)) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);

      EbFoldingBlockSink.Verdict v = gate.validate(EB_SLOT, EB_HASH, List.of(tx));
      assertEquals(EbFoldingBlockSink.Verdict.Decision.FOLD, v.decision(), "valid EB folds");
    }
  }

  // ---- (-) a double-spending EB tx: MONITOR ⇒ body-only, ENFORCE ⇒ park ------

  @Test
  void doubleSpendMonitorFallsToBodyOnly(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = settledWith(dir, filled(32, 0xAB), com.zw3rk.bean.testkit.TestAddresses.enterprise(0x20), 9)) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);

      EbFoldingBlockSink.Verdict v = gate.validate(EB_SLOT, EB_HASH, List.of(doubleSpendTx()));
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          v.decision(),
          "monitor: a divergent EB drops to body-only (never wedge)");
    }
  }

  @Test
  void doubleSpendEnforceParks(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = settledWith(dir, filled(32, 0xAB), com.zw3rk.bean.testkit.TestAddresses.enterprise(0x20), 9)) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.ENFORCE);

      EbFoldingBlockSink.Verdict v = gate.validate(EB_SLOT, EB_HASH, List.of(doubleSpendTx()));
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.PARK,
          v.decision(),
          "enforce: a divergent EB parks the CertRB");
    }
  }

  // ---- (+) an undecodable closure entry is skipped, never rejected -----------

  @Test
  void undecodableClosureEntryIsSkippedNotRejected(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = settledWith(dir, filled(32, 0xAB), com.zw3rk.bean.testkit.TestAddresses.enterprise(0x20), 9)) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.ENFORCE);

      // A synthetic magic-164-style payload that hash-verifies but is not a Conway/Dijkstra tx: it
      // must be SKIPPED (as the live fold does, #172-B), not rejected — else settled history that
      // carries such payloads would false-reject even in enforce mode.
      EbFoldingBlockSink.Verdict v =
          gate.validate(EB_SLOT, EB_HASH, List.of(new byte[] {(byte) 0xFF, 0x00, 0x01}));
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.FOLD,
          v.decision(),
          "an undecodable EB payload is skipped, not a false-reject");
    }
  }

  // ---- H-09: live ledger-bearing profile is complete and atomic ------------

  @Test
  void ledgerBearingValidTrafficRemainsLive(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] inAddr = enterprise(Blake2b.hash224(vkey));
    byte[] seedInput = filled(32, 0xAC);
    byte[] tx = spend(vkey, seedInput, 0, inAddr, 1_000_000, 170_000);
    try (LsmUtxoStore store = settledWith(dir, seedInput, inAddr, 1_170_000)) {
      LeiosEbValidatingGate gate =
          ledgerGate(() -> LedgerHandle.base(store), () -> new ProtocolParams(0, 0));
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.FOLD,
          gate.validate(EB_SLOT, EB_HASH, List.of(tx)).decision());
    }
  }

  // ---- consensus#2581 (rc-2026w50): EB closure entry exceeding maxTxSize ---------------------

  @Test
  void ledgerBearingClosureEntryExceedingMaxTxSizeNeverFolds(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] inAddr = enterprise(Blake2b.hash224(vkey));
    byte[] seedInput = filled(32, 0xAD);
    byte[] tx = spend(vkey, seedInput, 0, inAddr, 1_000_000, 170_000);
    long maxTxSize = 10L; // every decodable closure entry exceeds this
    assertTrue(tx.length > maxTxSize, "fixture: the spend is larger than the governed cap");
    try (LsmUtxoStore store = settledWith(dir, seedInput, inAddr, 1_170_000)) {
      // (-) a governed maxTxSize below the entry's serialized size (#2581): never FOLD.
      EbFoldingBlockSink.Verdict refused =
          ledgerGate(
                  () -> LedgerHandle.base(store),
                  () -> new ProtocolParams(0, 0, 0, 0, maxTxSize, 0, Ratio.ZERO, 0))
              .validate(EB_SLOT, filled(32, 0x0D), List.of(tx));
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          refused.decision(),
          "an EB referencing a tx over maxTxSize must not fold (MONITOR body-only)");
      assertTrue(
          refused.reason() != null && refused.reason().contains("maxTxSize"),
          "the refusal names maxTxSize: " + refused.reason());
      // (+) the same entry under a cap it fits still folds.
      EbFoldingBlockSink.Verdict folded =
          ledgerGate(
                  () -> LedgerHandle.base(store),
                  () -> new ProtocolParams(0, 0, 0, 0, 16_384, 0, Ratio.ZERO, 0))
              .validate(EB_SLOT, filled(32, 0x0E), List.of(tx));
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.FOLD,
          folded.decision(),
          "the same tx under a fitting maxTxSize still folds");
    }
  }

  @Test
  void ledgerBearingUndecodableEntryAndMissingStateNeverFold(@TempDir Path dir) throws Exception {
    try (LsmUtxoStore store = settledWith(dir, filled(32, 0xAB), com.zw3rk.bean.testkit.TestAddresses.enterprise(0x20), 9)) {
      byte[] malformed = {(byte) 0xFF, 0x00, 0x01};
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          ledgerGate(() -> LedgerHandle.base(store), () -> new ProtocolParams(0, 0))
              .validate(EB_SLOT, EB_HASH, List.of(malformed))
              .decision(),
          "ledger-bearing closures are all-or-nothing; synthetic skip is a distinct profile");
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          ledgerGate(() -> LedgerHandle.base(store), () -> null)
              .validate(EB_SLOT, filled(32, 0x0F), List.of())
              .decision(),
          "missing live pparams fails the closure before a bare validator can run");
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          ledgerGate(() -> null, () -> new ProtocolParams(0, 0))
              .validate(EB_SLOT, filled(32, 0x10), List.of())
              .decision(),
          "missing live UTxO never falls through to FOLD in ledger-bearing mode");
    }
  }

  @Test
  void ledgerBearingProfileEnforcesLiveFeesAndNetwork(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] address = enterprise(Blake2b.hash224(vkey));
    byte[] input = filled(32, 0xAD);
    byte[] tx = spend(vkey, input, 0, address, 1_000_000, 170_000);
    try (LsmUtxoStore store = settledWith(dir, input, address, 1_170_000)) {
      java.util.function.Supplier<LedgerHandle> base = () -> LedgerHandle.base(store);
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          ledgerGate(base, () -> new ProtocolParams(0, 200_000))
              .validate(EB_SLOT, filled(32, 0x11), List.of(tx))
              .decision(),
          "live pparams reject a fee below minFeeB; the old bare applier accepted it");
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          ledgerGate(base, () -> new ProtocolParams(0, 0), 1)
              .validate(EB_SLOT, filled(32, 0x12), List.of(tx))
              .decision(),
          "a testnet output cannot fold on a mainnet ledger-bearing profile");
    }
  }

  /**
   * The production construction, driven: {@link StatefulValidationWiring#buildEbValidatingGate} is
   * the step the boot runs. Each ledger-bearing dependency it wires is shown to be live — the
   * multi-fork sink's selected handle, the live protocol parameters, the network id, the ledger
   * tracker (rewards and targeted certificate state) and the governance tracker — by a closure that
   * folds with it and does not fold without it.
   */
  @Test
  void fullNodeConstructionPinsEveryLedgerBearingDependency(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] address = enterprise(Blake2b.hash224(vkey));
    byte[] input = filled(32, 0xAE);
    byte[] tx = spend(vkey, input, 0, address, 1_000_000, 170_000);
    try (LsmUtxoStore store = settledWith(dir, input, address, 1_170_000)) {
      MultiForkUtxoSink forkSink = forkSink(store);
      LedgerStateTracker ledger = new LedgerStateTracker();
      GovernanceTracker governance = new GovernanceTracker();

      EbFoldingBlockSink.Verdict live =
          productionGate(forkSink, 0, ledger, governance)
              .validate(EB_SLOT, filled(32, 0x20), List.of(tx));
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.FOLD,
          live.decision(),
          "every ledger-bearing dependency is wired and live: " + live.reason());

      EbFoldingBlockSink.Verdict noSink =
          productionGate(null, 0, ledger, governance)
              .validate(EB_SLOT, filled(32, 0x21), List.of(tx));
      assertEquals(EbFoldingBlockSink.Verdict.Decision.BODY_ONLY, noSink.decision());
      assertTrue(
          noSink.reason().contains("no live UTxO base"),
          "liveForkSink::selectedHandle is the live UTxO base: " + noSink.reason());

      byte[] underpaid = spend(vkey, input, 0, address, 1_169_900, 100);
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          productionGate(forkSink, 0, ledger, governance)
              .validate(EB_SLOT, filled(32, 0x22), List.of(underpaid))
              .decision(),
          "liveEbProtocolParams are the genesis parameters: a fee below minFeeA·size+minFeeB"
              + " fails");

      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          productionGate(forkSink, 1, ledger, governance)
              .validate(EB_SLOT, filled(32, 0x23), List.of(tx))
              .decision(),
          "networkId is threaded: a testnet output cannot fold on network 1");

      EbFoldingBlockSink.Verdict noGovernance =
          productionGate(forkSink, 0, ledger, null)
              .validate(EB_SLOT, filled(32, 0x24), List.of(tx));
      assertEquals(EbFoldingBlockSink.Verdict.Decision.BODY_ONLY, noGovernance.decision());
      assertTrue(
          noGovernance.reason().contains("governance=false")
              && noGovernance.reason().contains("rewards=true")
              && noGovernance.reason().contains("cert=true"),
          "governanceTracker::govState is the governance source, and the ledger tracker supplies"
              + " both the rewards and the targeted certificate state: "
              + noGovernance.reason());
    }
  }

  // ---- the verdict is memoized: the two fold sinks route identically ---------

  @Test
  void verdictMemoizedAcrossTheTwoFoldSinks(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] inAddr = enterprise(Blake2b.hash224(vkey));
    byte[] seedInput = filled(32, 0xAB);
    byte[] tx = spend(vkey, seedInput, 0, inAddr, 1_000_000, 170_000);

    try (LsmUtxoStore withInput = settledWith(dir, seedInput, inAddr, 1_170_000)) {
      LedgerHandle preFold = LedgerHandle.base(withInput);
      // The base the σ sink would see AFTER the UTxO fold: the EB's input has been spent
      // (tombstoned).
      LedgerHandle postFold =
          preFold.apply(Map.of(new UtxoKey(seedInput, 0), UtxoLookup.TOMBSTONE), EB_SLOT);
      AtomicReference<LedgerHandle> live = new AtomicReference<>(preFold);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(live::get, LeiosEbValidatingGate.Mode.MONITOR);

      // First consultation (the UTxO sink) validates against the pre-fold base: FOLD.
      EbFoldingBlockSink.Verdict first = gate.validate(EB_SLOT, EB_HASH, List.of(tx));
      assertEquals(EbFoldingBlockSink.Verdict.Decision.FOLD, first.decision());

      // Now the live base advances (the UTxO fold spent the input). A NAIVE re-validation would
      // false-reject (input gone → BODY_ONLY); the memo returns the cached FOLD instead.
      live.set(postFold);
      EbFoldingBlockSink.Verdict second = gate.validate(EB_SLOT, EB_HASH, List.of(tx));
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.FOLD,
          second.decision(),
          "the σ sink reads the cached verdict, not a re-validation against the advanced base");
    }
  }

  // ---- validateForVote: the vote-time entry point never touches the memo ----

  @Test
  void validateForVoteFoldsAValidClosureAndLeavesTheMemoEmpty(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] inAddr = enterprise(Blake2b.hash224(vkey));
    byte[] seedInput = filled(32, 0xAB);
    byte[] tx = spend(vkey, seedInput, 0, inAddr, 1_000_000, 170_000);

    try (LsmUtxoStore store = settledWith(dir, seedInput, inAddr, 1_170_000)) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);

      EbFoldingBlockSink.Verdict v = gate.validateForVote(EB_SLOT, EB_HASH, List.of(tx));
      assertEquals(EbFoldingBlockSink.Verdict.Decision.FOLD, v.decision(), "valid closure folds");
      assertEquals(
          0,
          gate.memoSizeForTest(),
          "validateForVote is fold-routing state's competitor, not its writer: it must never"
              + " populate the memo");
    }
  }

  @Test
  void validateForVoteRecomputesRatherThanTrustingAStaleMemoEntry(@TempDir Path dir)
      throws Exception {
    try (LsmUtxoStore store = settledWith(dir, filled(32, 0xAB), com.zw3rk.bean.testkit.TestAddresses.enterprise(0x20), 9)) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate =
          new LeiosEbValidatingGate(() -> base, LeiosEbValidatingGate.Mode.MONITOR);

      // Plant a FOLD verdict for this exact EB hash, as the sibling sigma sink's consultation
      // would. validateForVote must not consult the fold-routing memo for ANY reason (AR-18's
      // rollback window, AR-32's park-bypass) — it recomputes fresh every time.
      gate.memoiseForTest(HexFormat.of().formatHex(EB_HASH), EB_SLOT);

      EbFoldingBlockSink.Verdict v =
          gate.validateForVote(EB_SLOT, EB_HASH, List.of(doubleSpendTx()));
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          v.decision(),
          "an invalid closure recomputes to BODY_ONLY even with a memoised FOLD present for the"
              + " same EB hash");
    }
  }

  // ---- LEI35-1 (pinned announcer views) --------------------------------------------
  //
  // The delayed MONITOR closure check must judge the closure under the announcing RB's rules:
  // capturing the handle through liveBaseForVote pins the announcer's protocol parameters (and
  // governance state) beside it, so a tip that moves before the check cannot flip the verdict.
  // A handle the gate never pinned (synthetic test handles) falls back to the live suppliers.

  private static ProtocolParams cheapParams() {
    return new ProtocolParams(0, 0, 0, 0, 0, 0, Ratio.ZERO, 0);
  }

  private static ProtocolParams expensiveParams() {
    return new ProtocolParams(1_000_000_000L, 0, 0, 0, 0, 0, Ratio.ZERO, 0);
  }

  @Test
  void delayedCheckJudgesUnderPinnedAnnouncerParams(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] inAddr = enterprise(Blake2b.hash224(vkey));
    byte[] seedInput = filled(32, 0xAB);
    byte[] tx = spend(vkey, seedInput, 0, inAddr, 1_000_000, 170_000);
    AtomicReference<ProtocolParams> livePparams = new AtomicReference<>(cheapParams());

    try (LsmUtxoStore store = settledWith(dir, seedInput, inAddr, 1_170_000)) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate = ledgerGate(() -> base, livePparams::get);

      // Announce time: the capture pins the cheap params beside the handle.
      LedgerHandle pinned = gate.liveBaseForVote();
      // The tip moves before the delayed check: fees rise beyond the closure's fee.
      livePparams.set(expensiveParams());

      // (-) the delayed check still judges under the announcing RB's params: FOLD.
      EbFoldingBlockSink.Verdict v = gate.validateForVote(EB_SLOT, EB_HASH, List.of(tx), pinned);
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.FOLD,
          v.decision(),
          "the delayed check judges under the pinned announcer params, not the moved tip's");
    }
  }

  @Test
  void syntheticHandleFallsBackToLiveParams(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] inAddr = enterprise(Blake2b.hash224(vkey));
    byte[] seedInput = filled(32, 0xAB);
    byte[] tx = spend(vkey, seedInput, 0, inAddr, 1_000_000, 170_000);

    try (LsmUtxoStore store = settledWith(dir, seedInput, inAddr, 1_170_000)) {
      LedgerHandle base = LedgerHandle.base(store);
      // The live tip already prices beyond the closure's fee; this handle was never pinned.
      LeiosEbValidatingGate gate =
          ledgerGate(() -> base, LeiosEbValidatingGateTest::expensiveParams);
      LedgerHandle synthetic = LedgerHandle.base(store);

      // (+) an unpinned handle falls back to the live suppliers: the fee fails.
      EbFoldingBlockSink.Verdict v = gate.validateForVote(EB_SLOT, EB_HASH, List.of(tx), synthetic);
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          v.decision(),
          "a handle the gate never pinned judges under the live suppliers");
    }
  }

  @Test
  void pinnedHandleWithUnmovedTipStillFolds(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] inAddr = enterprise(Blake2b.hash224(vkey));
    byte[] seedInput = filled(32, 0xAB);
    byte[] tx = spend(vkey, seedInput, 0, inAddr, 1_000_000, 170_000);
    AtomicReference<ProtocolParams> livePparams = new AtomicReference<>(cheapParams());

    try (LsmUtxoStore store = settledWith(dir, seedInput, inAddr, 1_170_000)) {
      LedgerHandle base = LedgerHandle.base(store);
      LeiosEbValidatingGate gate = ledgerGate(() -> base, livePparams::get);

      LedgerHandle pinned = gate.liveBaseForVote();
      EbFoldingBlockSink.Verdict v = gate.validateForVote(EB_SLOT, EB_HASH, List.of(tx), pinned);
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.FOLD,
          v.decision(),
          "pinning is behaviour-preserving when the tip has not moved");
    }
  }

  // ---- wire builders ---------------------------------------------------------

  /**
   * A valid standalone Dijkstra tx spending {@code (inputTxId, index)} — signed by {@code SEED}.
   */
  private static byte[] spend(
      byte[] vkey, byte[] inputTxId, long index, byte[] outAddr, long coin, long fee) {
    byte[] rawBody = conwayShapedBody(inputTxId, index, outAddr, coin, fee);
    return standaloneTx(rawBody, vkeyWitnessSet(vkey, Blake2b.hash256(rawBody)));
  }

  /**
   * A tx spending an input that is NOT in the base handle → BadInputsUTxO (a double-spend proxy).
   */
  private static byte[] doubleSpendTx() {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] missingInput = filled(32, 0x09); // never seeded → resolves absent → phase-1 reject
    byte[] rawBody = conwayShapedBody(missingInput, 0, com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11), 1_000_000, 170_000);
    return standaloneTx(rawBody, vkeyWitnessSet(vkey, Blake2b.hash256(rawBody)));
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] conwayShapedBody(
      byte[] inputTxId, long index, byte[] address, long coin, long fee) {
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

  private static byte[] txOut(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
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

  private static LsmUtxoStore settledWith(Path dir, byte[] inputTxId, byte[] address, long coin)
      throws IOException {
    LsmUtxoStore s = LsmUtxoStore.create(dir, BPK);
    s.put(inputTxId, 0, txOut(address, coin), 5);
    s.flush(5);
    return s;
  }

  private static byte[] enterprise(byte[] paymentKeyHash) {
    byte[] addr = new byte[29];
    addr[0] = 0x60;
    System.arraycopy(paymentKeyHash, 0, addr, 1, 28);
    return addr;
  }

  /** The live multi-fork UTxO sink over {@code store}, the way the boot builds it. */
  private static MultiForkUtxoSink forkSink(LsmUtxoStore store) {
    SnapshotUtxoLsm lsm = new SnapshotUtxoLsm(null, 0, null, store);
    MultiForkUtxo forks = new MultiForkUtxo(lsm.settledBacking(), "main");
    return new MultiForkUtxoSink(forks, "main", lsm, new LedgerPoint(5, new byte[32]));
  }

  /** Gate B as the boot constructs it on the CIP wire, over the leios-164 genesis parameters. */
  private static LeiosEbValidatingGate productionGate(
      MultiForkUtxoSink forkSink,
      int networkId,
      LedgerStateTracker ledger,
      GovernanceTracker governance)
      throws IOException {
    try (InputStream in =
        LeiosEbValidatingGateTest.class.getResourceAsStream(
            "/genesis/leios-164-shelley-genesis.json")) {
      ShelleyGenesis genesis =
          ShelleyGenesis.parse(new String(in.readAllBytes(), StandardCharsets.UTF_8));
      return StatefulValidationWiring.buildEbValidatingGate(
          NodeConfig.LeiosWire.CIP,
          forkSink,
          LeiosEbValidatingGate.Mode.MONITOR,
          null,
          Optional.of(genesis),
          networkId,
          ledger,
          governance);
    }
  }

  private static LeiosEbValidatingGate ledgerGate(
      java.util.function.Supplier<LedgerHandle> base,
      java.util.function.Supplier<ProtocolParams> pparams) {
    return ledgerGate(base, pparams, 0);
  }

  private static LeiosEbValidatingGate ledgerGate(
      java.util.function.Supplier<LedgerHandle> base,
      java.util.function.Supplier<ProtocolParams> pparams,
      int networkId) {
    RewardAccountView accounts =
        new RewardAccountView() {
          @Override
          public Accounts lookup(
              java.util.Collection<com.zw3rk.bean.ledger.conway.Credential> credentials) {
            return new Accounts(new java.util.LinkedHashSet<>(credentials), Map.of(), 1);
          }

          @Override
          public long accountsVersion() {
            return 1;
          }
        };
    return new LeiosEbValidatingGate(
        base,
        LeiosEbValidatingGate.Mode.MONITOR,
        pparams,
        networkId,
        accounts,
        (credentials, pools) -> CertState.EMPTY,
        () -> GovState.EMPTY);
  }
}
