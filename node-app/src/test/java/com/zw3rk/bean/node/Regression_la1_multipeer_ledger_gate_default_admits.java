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
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.BlockSink;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import com.zw3rk.bean.storage.ChainDb;
import com.zw3rk.bean.storage.ImmutableDb;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for <b>L-A1</b> of the 2026-09-18 adversarial review: the multi-peer branch ledger
 * gate exists and works, but its shipped posture is MONITOR, so an invalid branch still becomes
 * canonical on every {@code --peers} follower.
 *
 * <p><b>These are characterization tests first.</b> The negative cases below pin what the shipped
 * default actually does — a real {@link ChainDbReorgExecutor}, over a real {@link ChainDb}, judged
 * by a gate built through the <em>production</em> decision ({@link
 * MultiPeerBranchLedgerGate#configure}), fed real era-tagged Conway blocks whose transactions break
 * a ledger rule. Until C5 that default (MONITOR) <b>adopted them</b>. C5 (DEFECTS.md, owner
 * decision of 2026-11-14 "fix and flip everything") was the deliberate act these tests were
 * waiting for: the default is ENFORCE, and the same branches are now refused before adoption.
 * The adoption characterization is kept, under an explicit {@code monitor}, the escape hatch.
 *
 * <p>Each negative fixture is first shown to be <em>genuinely</em> invalid (the validator reports
 * divergences for it) so that "adopted" can never pass for the vacuous reason that nothing was
 * wrong with the branch.
 *
 * <p><b>Scope note (a real residual, not an omission here).</b> The branch judgement is {@link
 * BlockValidator#branchDivergencesFromLiveTip}, which runs <em>phase-1</em> only: {@code
 * phase2Divergences} is never consulted on this path. A branch whose Plutus script fails is
 * therefore not caught by this gate in any mode. The script coverage below is consequently the
 * phase-1 script rule (a script-locked input spent with no script witness), which is what this seam
 * can actually decide.
 *
 * <p>Sibling regressions, deliberately not duplicated: {@link
 * Regression_a1_multipeer_branch_ledger_gate} (a refused branch mutates nothing), {@link
 * Regression_a1_branch_ledger_threading} (the branch is threaded block by block), {@link
 * Regression_a1_branch_gate_policy} (monitor vs enforce, and "cannot judge" is not "valid").
 */
final class Regression_la1_multipeer_ledger_gate_default_admits {

  /**
   * The shipped default, without touching the JVM's system properties (another test in the same
   * JVM must not be able to make this one lie). {@link
   * Regression_a1_branch_gate_policy#modeDefaultsToEnforceAndParsesTheThreeSettings} pins that this
   * IS what an unset {@code -Dcardano.bean.multipeer.ledgerGate} resolves to.
   */
  private static final MultiPeerBranchLedgerGate.Mode SHIPPED_DEFAULT =
      MultiPeerBranchLedgerGate.Mode.parse(null);

  // ── Fixture: real Conway blocks carrying real transactions ───────────────────────────────────

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A 29-byte enterprise address; {@code header} selects key-locked (0x60) or script (0x70). */
  private static byte[] enterpriseAddress(int header, int hashByte) {
    byte[] a = new byte[29];
    a[0] = (byte) header;
    Arrays.fill(a, 1, 29, (byte) hashByte);
    return a;
  }

  private static final byte[] KEY_ADDR = enterpriseAddress(0x60, 0x0B);
  private static final byte[] SCRIPT_ADDR = enterpriseAddress(0x70, 0x0C);
  private static final Credential KEY_CRED = Credential.keyHash(filled(28, 0x0B));
  private static final Credential SCRIPT_CRED = Credential.scriptHash(filled(28, 0x0C));

  /** {@code tx_body = {0: set[[txid, ix]], 1: [post-alonzo output], 2: fee}}. */
  private static byte[] txBody(
      byte[] inputTxId, long inputIx, byte[] outAddr, long outCoin, long fee) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(inputIx)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(outAddr)
        .writeUInt(1)
        .writeUInt(outCoin)
        .writeUInt(2)
        .writeUInt(fee)
        .toByteArray();
  }

  /** The four segregated Conway body segments for exactly one transaction, witnesses empty. */
  private static List<byte[]> bodySegments(byte[] body) {
    return List.of(
        new CborWriter().writeArrayHeader(1).writeEncoded(body).toByteArray(),
        new CborWriter().writeArrayHeader(1).writeMapHeader(0).toByteArray(),
        new CborWriter().writeMapHeader(0).toByteArray(),
        new CborWriter().writeArrayHeader(0).toByteArray());
  }

  /** An era-tagged Conway block at {@code slot} whose header commits to the body it carries. */
  private static byte[] conwayBlockWith(long slot, byte[] body) {
    List<byte[]> segments = bodySegments(body);
    byte[] header =
        BlockFixtures.conwayHeader(slot, body.length, BlockFixtures.bodyHashOf(segments));
    return BlockFixtures.conwayBlock(header, segments);
  }

  // ── Fixture: the chain, the executor, and the production gate ────────────────────────────────

  /** Records what the reorg actually applied, so "adopted" is checked on the sinks too. */
  private static final class RecordingSink implements BlockSink {
    final List<Long> applied = new ArrayList<>();

    @Override
    public void applyBlock(LedgerPoint point, byte[] rawBlock) {
      applied.add(point.slot());
    }

    @Override
    public void rollbackTo(LedgerPoint point) {}
  }

  private static byte[] hash(int n) {
    byte[] h = new byte[32];
    h[31] = (byte) n;
    return h;
  }

  private static BlockHeader header(int n, byte[] prev) {
    return new BlockHeader(
        BlockHeader.CONWAY_ERA, n, n, prev, new byte[28], new byte[64], 1L, new byte[32], 0L, 9L,
        1L, hash(n));
  }

  /**
   * A chain store and sink seeded with blocks 0..2, plus the executor under test. The raw bodies of
   * the seeded blocks are irrelevant — only the candidate suffix is judged.
   */
  private static final class Harness implements AutoCloseable {
    final ChainDb db;
    final RecordingSink sink = new RecordingSink();
    final List<BlockHeader> chain = new ArrayList<>();
    /** slot → the era-tagged Conway block the branch builder hands the gate for that header. */
    final Map<Long, byte[]> rawBySlot = new LinkedHashMap<>();

    Harness(java.nio.file.Path dir) {
      this.db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160);
      byte[] prev = new byte[0];
      for (int n = 0; n <= 2; n++) {
        BlockHeader h = header(n, prev);
        chain.add(h);
        db.addBlock(
            new ChainDb.Block(
                h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), h.rawHeader(), new byte[] {1}));
        sink.applyBlock(new LedgerPoint(h.slot(), h.headerHash()), new byte[0]);
        prev = h.headerHash();
      }
    }

    /** Our chain plus one new block per supplied raw Conway block — a forward extension. */
    List<BlockHeader> forwardExtensionCarrying(List<byte[]> rawBlocks) {
      List<BlockHeader> extended = new ArrayList<>(chain);
      byte[] prev = chain.get(chain.size() - 1).headerHash();
      int n = chain.size();
      for (byte[] raw : rawBlocks) {
        BlockHeader h = header(n, prev);
        extended.add(h);
        rawBySlot.put((long) n, raw);
        prev = h.headerHash();
        n++;
      }
      return extended;
    }

    ChainDbReorgExecutor executorWith(ChainDbReorgExecutor.BranchLedgerValidator gate) {
      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(
              db,
              new ReorgCoordinator(db, sink),
              headers -> {
                List<ReorgCoordinator.ForkBlock> out = new ArrayList<>();
                for (BlockHeader h : headers) {
                  byte[] raw = rawBySlot.getOrDefault(h.slot(), new byte[] {1});
                  out.add(
                      new ReorgCoordinator.ForkBlock(
                          new ChainDb.Block(
                              h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), h.rawHeader(),
                              raw),
                          new LedgerPoint(h.slot(), h.headerHash()),
                          raw));
                }
                return Optional.of(out);
              });
      if (gate != null) {
        executor.setBranchLedgerValidator(gate);
      }
      return executor;
    }

    long tipBlockNo() {
      return db.tip().orElseThrow().blockNo();
    }

    /** The point of our tip: the parent every forward-extension fixture here extends. */
    LedgerPoint tipPoint() {
      BlockHeader tip = chain.get(chain.size() - 1);
      return new LedgerPoint(tip.slot(), tip.headerHash());
    }

    @Override
    public void close() {
      db.close();
    }
  }

  /**
   * The live UTxO the branch is judged against: one entry. A {@code null} credential is the
   * unlocked seed — nothing to witness — so a fixture can isolate a rule other than witnessing.
   */
  private static Map<Transaction.Input, UtxoEntry> liveView(
      Transaction.Input seed, Credential credential, long coin) {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(
        seed,
        credential == null
            ? UtxoEntry.ofCoin(coin)
            : new UtxoEntry(coin, credential, MultiAsset.EMPTY));
    return live;
  }

  private static final byte[] SEED_TXID = filled(32, 0x0A);
  private static final Transaction.Input SEED = new Transaction.Input(SEED_TXID, 0);

  /**
   * Builds the gate exactly as the node does, and proves the fixture is genuinely invalid /
   * genuinely valid before the adoption question is asked — so neither verdict can pass vacuously.
   */
  private static MultiPeerBranchLedgerGate productionGate(
      LedgerPoint parent,
      Map<Transaction.Input, UtxoEntry> live,
      MultiPeerBranchLedgerGate.Mode mode,
      List<byte[]> rawBranch,
      String expectedRule) {
    BlockValidator validator = new BlockValidator(live, null, -1);
    List<BlockValidator.BranchBlock> blocks = new ArrayList<>();
    long slot = 3;
    for (byte[] raw : rawBranch) {
      var view = com.zw3rk.bean.network.protocols.blockfetch.BlockView.decode(raw);
      blocks.add(
          new BlockValidator.BranchBlock(
              slot++, com.zw3rk.bean.consensus.runtime.ConwayShapedBody.of(view, false)));
    }
    List<String> divergences = validator.branchDivergencesFromLiveTip(blocks);
    if (expectedRule == null) {
      assertEquals(List.of(), divergences, "the positive control must be a clean branch");
    } else {
      assertFalse(
          divergences.isEmpty(),
          "fixture must really break a ledger rule, else 'adopted' proves nothing");
      assertTrue(
          divergences.stream().anyMatch(d -> d.contains(expectedRule)),
          "and it must break THE rule this case is meant to cover (" + expectedRule + "): "
              + divergences);
    }
    // The SAME call FullNodeMain makes; a re-implementation here would not characterize the node.
    // B3 (S6-3): an enforcing gate judges a forward chunk only against a derived ledger that has
    // applied the chunk's parent, as the node wires it; the harness chain's tip is that parent.
    BlockValidator gateValidator = new BlockValidator(live, null, -1);
    MultiPeerBranchLedgerGate gate =
        MultiPeerBranchLedgerGate.configure(
            gateValidator, mode, false, DerivedLedgerSeat.appliedAt(gateValidator, parent));
    assertNotNull(gate, "the production decision installs a gate whenever a validator exists");
    return gate;
  }

  // ── The invalid fixtures ─────────────────────────────────────────────────────────────────────

  /** A key-locked input spent with an empty witness set — MissingVKeyWitness. */
  private static List<byte[]> missingWitnessBranch() {
    return List.of(conwayBlockWith(3, txBody(SEED_TXID, 0, KEY_ADDR, 1_900_000, 100_000)));
  }

  /**
   * Outputs plus fee exceed the consumed value — ValueNotConservedUTxO. Spent from the UNLOCKED
   * seed so that value conservation is the only rule this fixture can trip.
   */
  private static List<byte[]> unconservedValueBranch() {
    return List.of(conwayBlockWith(3, txBody(SEED_TXID, 0, SCRIPT_ADDR, 9_000_000, 100_000)));
  }

  /** A script-locked input spent with no script witness at all. */
  private static List<byte[]> missingScriptWitnessBranch() {
    return List.of(conwayBlockWith(3, txBody(SEED_TXID, 0, SCRIPT_ADDR, 1_900_000, 100_000)));
  }

  /** Block 3 is fine; block 4 spends an input that exists nowhere — valid prefix, bad suffix. */
  private static List<byte[]> validPrefixInvalidSuffixBranch() {
    return List.of(
        conwayBlockWith(3, txBody(SEED_TXID, 0, SCRIPT_ADDR, 1_900_000, 100_000)),
        conwayBlockWith(4, txBody(filled(32, 0xDD), 0, SCRIPT_ADDR, 1_000_000, 100_000)));
  }

  /** The rule each fixture is meant to trip, asserted so the coverage claim is not decorative. */
  private static final String MISSING_VKEY = "missing required vkey witness";

  private static final String UNCONSERVED = "value not conserved";

  private static final String MISSING_SCRIPT = "MissingScriptWitnessesUTXOW";

  private static final String SUFFIX_ONLY = "slot 4:"; // the prefix (slot 3) must be clean

  /** Drain the MONITOR worker. The expected counter values are unchanged. */
  private static void awaitMonitor(MultiPeerBranchLedgerGate gate) {
    try {
      assertTrue(gate.awaitMonitor(Duration.ofSeconds(5)), "monitor worker drained");
    } catch (InterruptedException interrupted) {
      Thread.currentThread().interrupt();
      throw new AssertionError("interrupted while waiting for the monitor worker", interrupted);
    }
  }

  // ── (−) Characterization: the shipped default ADOPTS an invalid forward branch ────────────────

  private void invalidBranchIsAdoptedUnderAnExplicitMonitor(
      java.nio.file.Path dir, Credential seedCredential, List<byte[]> rawBranch, String rule) {
    try (Harness h = new Harness(dir)) {
      List<BlockHeader> candidate = h.forwardExtensionCarrying(rawBranch);
      MultiPeerBranchLedgerGate gate =
          productionGate(
              h.tipPoint(),
              liveView(SEED, seedCredential, 2_000_000),
              MultiPeerBranchLedgerGate.Mode.parse("monitor"),
              rawBranch,
              rule);

      ChainDbReorgExecutor.ExecReport report =
          h.executorWith(gate).executeReport(h.chain.get(0).headerHash(), candidate);

      assertEquals(
          ChainSelection.Outcome.SWITCHED,
          report.outcome(),
          "-D…ledgerGate=monitor: the gate judged the branch, found it divergent, and adopted it");
      assertEquals(2 + rawBranch.size(), h.tipBlockNo(), "the invalid branch is now canonical");
      assertEquals(
          MultiPeerBranchLedgerGate.Mode.MONITOR,
          gate.mode(),
          "and it is MONITOR that made that happen, not an absent gate");
      // The count moved off the follow thread. The expected value is the same. This wait is the
      // drain, not a loosened timeout: these assertions had none.
      awaitMonitor(gate);
      assertEquals(1, gate.divergentBranches(), "the divergence WAS seen");
      assertEquals(0, gate.refusedBranches(), "it was simply not acted on");
      gate.close();
    }
  }

  @Test
  void explicitMonitorAdoptsABranchWithAMissingVkeyWitness(@TempDir java.nio.file.Path dir) {
    invalidBranchIsAdoptedUnderAnExplicitMonitor(
        dir, KEY_CRED, missingWitnessBranch(), MISSING_VKEY);
  }

  @Test
  void explicitMonitorAdoptsABranchThatDoesNotConserveValue(@TempDir java.nio.file.Path dir) {
    invalidBranchIsAdoptedUnderAnExplicitMonitor(dir, null, unconservedValueBranch(), UNCONSERVED);
  }

  @Test
  void explicitMonitorAdoptsABranchWithAMissingScriptWitness(@TempDir java.nio.file.Path dir) {
    invalidBranchIsAdoptedUnderAnExplicitMonitor(
        dir, SCRIPT_CRED, missingScriptWitnessBranch(), MISSING_SCRIPT);
  }

  @Test
  void explicitMonitorAdoptsAValidPrefixWithAnInvalidSuffix(@TempDir java.nio.file.Path dir) {
    invalidBranchIsAdoptedUnderAnExplicitMonitor(
        dir, null, validPrefixInvalidSuffixBranch(), SUFFIX_ONLY);
  }

  // ── (−) C5: the SHIPPED DEFAULT, and an explicit enforce, leave ChainDb untouched ─────────────

  private void invalidBranchIsRefusedUnder(
      MultiPeerBranchLedgerGate.Mode mode,
      java.nio.file.Path dir,
      Credential seedCredential,
      List<byte[]> rawBranch,
      String rule) {
    try (Harness h = new Harness(dir)) {
      List<BlockHeader> candidate = h.forwardExtensionCarrying(rawBranch);
      long tipBefore = h.tipBlockNo();
      int appliedBefore = h.sink.applied.size();
      MultiPeerBranchLedgerGate gate =
          productionGate(
              h.tipPoint(), liveView(SEED, seedCredential, 2_000_000), mode, rawBranch, rule);

      ChainDbReorgExecutor.ExecReport report =
          h.executorWith(gate).executeReport(h.chain.get(0).headerHash(), candidate);

      assertEquals(ChainSelection.Outcome.REJECTED_INVALID, report.outcome());
      assertEquals(tipBefore, h.tipBlockNo(), "ChainDb is exactly where it was");
      assertEquals(appliedBefore, h.sink.applied.size(), "and no derived sink saw the branch");
      assertEquals(MultiPeerBranchLedgerGate.Mode.ENFORCE, gate.mode());
      assertEquals(1, gate.divergentBranches(), "judged before adoption, on this thread");
      assertEquals(1, gate.refusedBranches());
    }
  }

  private void invalidBranchIsRefusedUnderEnforce(
      java.nio.file.Path dir, Credential seedCredential, List<byte[]> rawBranch, String rule) {
    invalidBranchIsRefusedUnder(
        MultiPeerBranchLedgerGate.Mode.ENFORCE, dir, seedCredential, rawBranch, rule);
  }

  /**
   * C5: before the flip each of these was SWITCHED by {@code Mode.parse(null)} (the {@code
   * defaultMonitorAdopts…} characterizations); now the shipped default refuses them.
   */
  private void invalidBranchIsRefusedAtTheShippedDefault(
      java.nio.file.Path dir, Credential seedCredential, List<byte[]> rawBranch, String rule) {
    invalidBranchIsRefusedUnder(SHIPPED_DEFAULT, dir, seedCredential, rawBranch, rule);
  }

  @Test
  void theShippedDefaultRefusesABranchWithAMissingVkeyWitness(@TempDir java.nio.file.Path dir) {
    invalidBranchIsRefusedAtTheShippedDefault(
        dir, KEY_CRED, missingWitnessBranch(), MISSING_VKEY);
  }

  @Test
  void theShippedDefaultRefusesABranchThatDoesNotConserveValue(@TempDir java.nio.file.Path dir) {
    invalidBranchIsRefusedAtTheShippedDefault(dir, null, unconservedValueBranch(), UNCONSERVED);
  }

  @Test
  void theShippedDefaultRefusesABranchWithAMissingScriptWitness(@TempDir java.nio.file.Path dir) {
    invalidBranchIsRefusedAtTheShippedDefault(
        dir, SCRIPT_CRED, missingScriptWitnessBranch(), MISSING_SCRIPT);
  }

  @Test
  void theShippedDefaultRefusesAValidPrefixWithAnInvalidSuffix(@TempDir java.nio.file.Path dir) {
    invalidBranchIsRefusedAtTheShippedDefault(
        dir, null, validPrefixInvalidSuffixBranch(), SUFFIX_ONLY);
  }

  @Test
  void enforceRefusesTheMissingVkeyWitnessBranch(@TempDir java.nio.file.Path dir) {
    invalidBranchIsRefusedUnderEnforce(dir, KEY_CRED, missingWitnessBranch(), MISSING_VKEY);
  }

  @Test
  void enforceRefusesTheUnconservedValueBranch(@TempDir java.nio.file.Path dir) {
    invalidBranchIsRefusedUnderEnforce(dir, null, unconservedValueBranch(), UNCONSERVED);
  }

  @Test
  void enforceRefusesTheMissingScriptWitnessBranch(@TempDir java.nio.file.Path dir) {
    invalidBranchIsRefusedUnderEnforce(
        dir, SCRIPT_CRED, missingScriptWitnessBranch(), MISSING_SCRIPT);
  }

  @Test
  void enforceRefusesTheValidPrefixInvalidSuffixBranch(@TempDir java.nio.file.Path dir) {
    invalidBranchIsRefusedUnderEnforce(dir, null, validPrefixInvalidSuffixBranch(), SUFFIX_ONLY);
  }

  // ── (+) A valid forward branch adopts under BOTH postures ────────────────────────────────────

  /** Conserving, spending the UNLOCKED seed: nothing for phase-1 to object to. */
  private static List<byte[]> validBranch() {
    return List.of(conwayBlockWith(3, txBody(SEED_TXID, 0, SCRIPT_ADDR, 1_900_000, 100_000)));
  }

  private void validBranchAdopts(java.nio.file.Path dir, MultiPeerBranchLedgerGate.Mode mode) {
    try (Harness h = new Harness(dir)) {
      List<byte[]> raw = validBranch();
      List<BlockHeader> candidate = h.forwardExtensionCarrying(raw);
      // The seed carries no payment credential, so the spend needs no witness and conserves value.
      MultiPeerBranchLedgerGate gate =
          productionGate(h.tipPoint(), liveView(SEED, null, 2_000_000), mode, raw, null);

      ChainDbReorgExecutor.ExecReport report =
          h.executorWith(gate).executeReport(h.chain.get(0).headerHash(), candidate);

      assertEquals(ChainSelection.Outcome.SWITCHED, report.outcome(), "a clean branch adopts");
      assertEquals(3, h.tipBlockNo());
      if (mode == MultiPeerBranchLedgerGate.Mode.MONITOR) {
        // Same drain as the divergent case. ENFORCE still counts before executeReport returns.
        awaitMonitor(gate);
      }
      assertEquals(1, gate.validatedBranches());
      assertEquals(0, gate.divergentBranches());
      assertEquals(0, gate.refusedBranches());
      gate.close();
    }
  }

  @Test
  void aValidForwardBranchAdoptsUnderTheShippedDefault(@TempDir java.nio.file.Path dir) {
    validBranchAdopts(dir, SHIPPED_DEFAULT);
  }

  @Test
  void aValidForwardBranchAdoptsUnderEnforce(@TempDir java.nio.file.Path dir) {
    validBranchAdopts(dir, MultiPeerBranchLedgerGate.Mode.ENFORCE);
  }

  // ── Without ancestor reconstruction, ENFORCE holds what it cannot judge ──────────────────────
  //
  // These two pin the gate WITHOUT the L-A1 reconstruction (the 3-arg configure). They were the
  // reason the default could not be flipped before L-A1. Production wires the reconstruction
  // whenever a BlockValidator exists (FollowStage: the LSM is the only live UTxO, so the
  // multi-fork sink and AnchoredBranchLedger exist with it), and C5 judges the origin bootstrap as
  // a forward extension: Regression_la1_gate_reconstructs_ancestor_state and
  // Regression_c5_default_gate_judges_before_adopt pin that the production shape adopts both.
  // Since C5 the outcome is HELD_UNJUDGED (a hold, retried next round), not REJECTED_INVALID.

  @Test
  void enforceRefusesTheVeryFirstBranchOnAnEmptyChainStore(@TempDir java.nio.file.Path dir) {
    // ChainDbReorgExecutor asks validate(!bootstrap && rollbackDepth == 0, …), so a fresh chain
    // store presents its FIRST branch as a non-forward-extension. With no reconstruction wired
    // that is STATE_UNAVAILABLE, and enforce does not adopt what it cannot judge.
    try (ChainDb db = new ChainDb(new ImmutableDb(dir.resolve("immutable")), 2160)) {
      RecordingSink sink = new RecordingSink();
      List<byte[]> raw = validBranch();
      List<BlockHeader> first = List.of(header(0, new byte[0]));
      Map<Long, byte[]> bySlot = Map.of(0L, raw.get(0));

      MultiPeerBranchLedgerGate gate =
          MultiPeerBranchLedgerGate.configure(
              new BlockValidator(liveView(SEED, null, 2_000_000), null, -1),
              MultiPeerBranchLedgerGate.Mode.ENFORCE,
              false);

      ChainDbReorgExecutor executor =
          new ChainDbReorgExecutor(
              db,
              new ReorgCoordinator(db, sink),
              headers -> {
                List<ReorgCoordinator.ForkBlock> out = new ArrayList<>();
                for (BlockHeader h : headers) {
                  byte[] r = bySlot.getOrDefault(h.slot(), new byte[] {1});
                  out.add(
                      new ReorgCoordinator.ForkBlock(
                          new ChainDb.Block(
                              h.blockNo(), h.slot(), h.headerHash(), h.prevHash(), h.rawHeader(), r),
                          new LedgerPoint(h.slot(), h.headerHash()),
                          r));
                }
                return Optional.of(out);
              });
      executor.setBranchLedgerValidator(gate);

      ChainDbReorgExecutor.ExecReport report = executor.executeReport(new byte[32], first);

      assertEquals(
          ChainSelection.Outcome.HELD_UNJUDGED,
          report.outcome(),
          "without reconstruction an enforcing gate holds the bootstrap branch, unjudged");
      assertTrue(db.tip().isEmpty(), "and the chain store stays empty");
      assertEquals(1, gate.unavailableBranches(), "refused as UNJUDGEABLE, not as invalid");
    }
  }

  @Test
  void enforceRefusesEveryGenuineReorgBecauseItCannotReconstructTheAncestorState(
      @TempDir java.nio.file.Path dir) {
    // The second half: with no reconstruction a branch forking BELOW our tip is also
    // STATE_UNAVAILABLE, so it is held too. Pinned here on the real executor (the policy test pins
    // the gate's verdict in isolation).
    try (Harness h = new Harness(dir)) {
      List<BlockHeader> competing = new ArrayList<>(h.chain.subList(0, 2));
      byte[] prev = h.chain.get(1).headerHash();
      for (int n = 2; n <= 5; n++) {
        byte[] hh = new byte[32];
        hh[31] = (byte) n;
        hh[30] = 1;
        BlockHeader f =
            new BlockHeader(
                BlockHeader.CONWAY_ERA, n, n, prev, new byte[28], new byte[64], 1L, new byte[32],
                0L, 9L, 1L, hh);
        competing.add(f);
        prev = hh;
      }
      long tipBefore = h.tipBlockNo();
      MultiPeerBranchLedgerGate gate =
          MultiPeerBranchLedgerGate.configure(
              new BlockValidator(liveView(SEED, null, 2_000_000), null, -1),
              MultiPeerBranchLedgerGate.Mode.ENFORCE,
              false);

      ChainDbReorgExecutor.ExecReport report =
          h.executorWith(gate).executeReport(h.chain.get(0).headerHash(), competing);

      assertEquals(ChainSelection.Outcome.HELD_UNJUDGED, report.outcome());
      assertEquals(tipBefore, h.tipBlockNo(), "the node stays on its own branch while held");
      assertEquals(1, gate.unavailableBranches());
    }
  }

  // ── The install decision: a skipped gate is never silent ─────────────────────────────────────

  @Test
  void aNullValidatorInstallsNoGateAndSaysSo() {
    // (−) THE DEFECT: `if (branchBlockValidator != null) { … }` produced no log line at all, so a
    // node running with no ledger stage on its adoption path looked exactly like one running with
    // a monitoring gate.
    assertNull(
        MultiPeerBranchLedgerGate.configure(null, SHIPPED_DEFAULT, false),
        "no validator ⇒ no gate (unchanged behaviour)");
    String report = MultiPeerBranchLedgerGate.installReport(SHIPPED_DEFAULT, false);
    assertTrue(report.contains("NOT INSTALLED"), report);
    assertTrue(report.contains("NO ledger stage at all"), report);
  }

  @Test
  void offInstallsNoGateAndAlsoSaysSo() {
    assertNull(
        MultiPeerBranchLedgerGate.configure(
            new BlockValidator(new HashMap<>(), null, -1),
            MultiPeerBranchLedgerGate.Mode.OFF,
            false));
    String report =
        MultiPeerBranchLedgerGate.installReport(MultiPeerBranchLedgerGate.Mode.OFF, true);
    assertTrue(report.contains("OFF by -D"), report);
    assertTrue(report.contains("no ledger stage"), report);
  }

  @Test
  void monitorSaysItAdoptsAnywayAndEnforceSaysWhatElseItRefuses() {
    String monitor =
        MultiPeerBranchLedgerGate.installReport(MultiPeerBranchLedgerGate.Mode.MONITOR, true);
    assertTrue(monitor.contains("MONITOR"), monitor);
    assertTrue(monitor.contains("ADOPTS it anyway"), monitor);
    assertTrue(monitor.contains("not a claim"), monitor);

    String enforce =
        MultiPeerBranchLedgerGate.installReport(MultiPeerBranchLedgerGate.Mode.ENFORCE, true);
    assertTrue(enforce.contains("ENFORCE"), enforce);
    assertTrue(
        enforce.contains("bootstrap"),
        "an operator arming enforce must be told it also refuses what it cannot judge: " + enforce);
  }

  @Test
  void anExplicitEnforceRequestThatCannotBeInstalledRefusesToBoot() {
    // (−) THE DEFECT, other half: `-Dcardano.bean.multipeer.ledgerGate=enforce` on a node whose
    // BlockValidator is null (the magic-164 posture) was silently ignored — the operator asked for
    // enforcement and got no gate at all, with nothing in the log. C5: enforce is now also the
    // default, so the boot sites hold the operator's REQUEST (requestedMode) to this, not the
    // resolved mode; configure itself just installs nothing without a validator.
    IllegalStateException fatal =
        assertThrows(
            IllegalStateException.class,
            () ->
                MultiPeerBranchLedgerGate.requireValidatorUnderEnforce(
                    MultiPeerBranchLedgerGate.requestedMode("enforce"), false));
    assertTrue(fatal.getMessage().contains("refusing to boot"), fatal.getMessage());
    assertTrue(fatal.getMessage().contains("cardano.bean.multipeer.ledgerGate"), fatal.getMessage());
  }

  @Test
  void monitorAndOffStillBootWithoutAValidator() {
    // (+) the control: degrading is allowed, it just may not be silent.
    MultiPeerBranchLedgerGate.requireValidatorUnderEnforce(
        MultiPeerBranchLedgerGate.Mode.MONITOR, false);
    MultiPeerBranchLedgerGate.requireValidatorUnderEnforce(
        MultiPeerBranchLedgerGate.Mode.OFF, false);
    MultiPeerBranchLedgerGate.requireValidatorUnderEnforce(
        MultiPeerBranchLedgerGate.Mode.ENFORCE, true);
  }
}
