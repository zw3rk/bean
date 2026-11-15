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
package com.zw3rk.bean.node.replay;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.consensus.utxo.UtxoBlockDiff;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerDiff;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.ledger.dijkstra.SubTransaction;
import com.zw3rk.bean.storage.UtxoKey;
import com.zw3rk.bean.storage.UtxoLookup;
import java.io.IOException;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * <b>The differential that pins the second ledger to the first</b> (Bean Hardening Plan T11,
 * finding F3).
 *
 * <p>{@code node-app}'s {@code .replay} package carries its own era-agnostic UTxO state transition
 * — {@link UtxoProjection}, and the same rule open-coded inside {@link MultiEraReplay}'s coin fold
 * — separate from the ledger's own. Its own class javadoc concedes it "is not (yet) a phase-1
 * <em>validator</em>". A second transition that has to track Conway/Dijkstra rule changes <b>by
 * hand</b>, in the one module with no ledger test depth, is a silent-divergence generator: nothing
 * in the tree previously asserted that the two folds agree on even one block.
 *
 * <p>This test asserts it, on real on-chain blocks, across three eras and both {@code is_valid}
 * branches. It replays the same chunk through:
 *
 * <ol>
 *   <li><b>the shadow fold</b> — {@link UtxoProjection#applyBlock}, {@code TxIn -> raw output CBOR};
 *   <li><b>the real ledger</b> — {@link LedgerValidator#beginBlock}/{@code applyBlockTransaction}/
 *       {@link LedgerValidator#endBlock}, whose {@link LedgerDiff} is the authoritative net
 *       {@code consumed}/{@code produced} of the block;
 *   <li><b>the production fold</b> — {@link UtxoBlockDiff#of}, the block→forward-diff the live
 *       follow ({@code SnapshotUtxoLsm}) and the boot-time resume ({@code ParallelSettledReplay} /
 *       {@code SettledSinkReplay}) actually apply.
 * </ol>
 *
 * and pins the delta between them at <b>zero</b>: identical consumed key sets, identical produced
 * key sets, and — decoding the projection's stored raw bytes independently — identical ada coin per
 * produced key. A key-set match alone would pass if the projection filed the right outputs under
 * the wrong indices, so the coin check is what makes the assertion about the <em>content</em> of the
 * fold and not only its shape.
 *
 * <p><b>Why a seeded UTxO, and why that is not a cheat.</b> {@link LedgerValidator} is a validator:
 * it refuses a block whose inputs it cannot resolve ({@code BadInputsUTxO}) and whose value does not
 * conserve. The fixtures are real blocks lifted off Preview without the UTxO they spend, so the seed
 * reconstructs the resolved values the chain had — per transaction, the resolved input coin is set to
 * exactly {@code Σ outputs + fee} and the resolved input assets to exactly {@code Σ output assets −
 * mint}, which is what conservation says they were. The seed never touches the transition under
 * test: it decides only whether the validator accepts the block, not which entries it then consumes
 * or produces.
 *
 * <p><b>Limits — what this does NOT prove.</b> (a) It is four blocks, not a chain: it pins the
 * per-block rule, not a long fold's accumulated state (that is {@code PreviewGenesisReplayIT}'s
 * job, and that IT open-codes the projection rule rather than calling it). (b) Witness signatures
 * are declared pre-verified ({@link LedgerValidator#setVkeyWitnessesPreVerified}) and bootstrap
 * witnesses are not enforced, because the seeded entries carry no payment credential — UTXOW is not
 * what is under test here, the state transition is. (c) It says nothing about the σ/staking folds in
 * {@link GenesisStakingReplay} / {@link MultiEraStakingReplay}, which are a separate shadow of a
 * separate part of the ledger (they have their own differential — {@code
 * DijkstraSubTransactionStakingFoldTest}). (d) The Dijkstra sub-transaction cases below pin both
 * {@link UtxoBlockDiff} and {@link UtxoProjection} as AGREEMENT: each folds every level, each under
 * its own TxId (surface #9 of {@code lode/plan/dijkstra-sub-transaction-fold.md}; the projection
 * was taught the levels by defect P29 and stays quarantined).
 *
 * <p><b>Teeth:</b> change {@link UtxoProjection}'s collateral-return index from {@code
 * outputs.size()} to anything else, or make it consume regular inputs on a phase-2-invalid
 * transaction, and the Babbage case fails.
 */
final class UtxoProjectionLedgerDifferentialTest {

  /**
   * The chunk: real Preview blocks, chosen so the differential covers the rules that actually
   * differ between the two folds — three eras, the pre-Conway body shapes the strict Conway codec
   * needs {@code preConway} for, and the phase-2-invalid {@code is_valid=false} collateral branch.
   */
  private static final List<String> CHUNK =
      List.of(
          "preview-conway-block-txs.cbor", // Conway (arm 7), the mainstream path
          "preview-alonzo-block-txs.cbor", // Alonzo (arm 5), pre-Conway value domain
          "preview-alonzo-block-update.cbor", // Alonzo carrying body key 6 (update), gone in Conway
          "preview-babbage-block-invalid.cbor"); // Babbage (arm 6), is_valid=false + collateral

  // ---------------------------------------------------------------------------------------------
  // (1) the shadow fold vs the real ledger
  // ---------------------------------------------------------------------------------------------

  @Test
  void theProjectionAndTheLedgerValidatorFoldRealBlocksIdentically() throws IOException {
    long totalConsumed = 0;
    long totalProduced = 0;
    for (String name : CHUNK) {
      SegwitBlock block = fixture(name);
      ConwayBlockBody body = decodeBody(block);
      Map<Transaction.Input, UtxoEntry> seed = conservingSeed(body);

      Delta projection = foldThroughProjection(block, seed.keySet());
      LedgerDiff ledger = foldThroughLedgerValidator(body, seed);

      assertEquals(
          ledger.consumed().keySet(),
          projection.consumed(),
          name + ": the projection consumed a different input set than the ledger");
      assertEquals(
          ledger.produced().keySet(),
          projection.produced().keySet(),
          name + ": the projection produced a different output set than the ledger");
      for (Map.Entry<Transaction.Input, UtxoEntry> e : ledger.produced().entrySet()) {
        assertEquals(
            e.getValue().coin(),
            coinOfRawOutput(projection.produced().get(e.getKey())),
            name + ": the projection filed a different coin at " + e.getKey());
      }
      totalConsumed += projection.consumed().size();
      totalProduced += projection.produced().size();
    }
    // Non-vacuity: a differential over four blocks that moved nothing would pass trivially.
    assertEquals(17, totalConsumed, "the chunk must actually consume entries");
    assertEquals(14, totalProduced, "the chunk must actually produce entries");
  }

  // ---------------------------------------------------------------------------------------------
  // (2) the shadow fold vs the fold production actually runs
  // ---------------------------------------------------------------------------------------------

  /**
   * The same chunk through {@link UtxoBlockDiff} — the fold the live follow and the boot-time
   * resume apply. {@link UtxoProjection} has no main-source caller today, but the rule it embodies
   * is open-coded a second time in {@link MultiEraReplay} (which the from-genesis {@code ChainStore}
   * and the {@code TurboResidueBoot} witness pass do drive), so the three implementations of one
   * rule must agree, byte for byte, on the outputs they file.
   */
  @Test
  void theProjectionAndTheProductionBlockDiffFoldRealBlocksIdentically() throws IOException {
    for (String name : CHUNK) {
      SegwitBlock block = fixture(name);
      ConwayBlockBody body = decodeBody(block);
      Map<Transaction.Input, UtxoEntry> seed = conservingSeed(body);

      Delta projection = foldThroughProjection(block, seed.keySet());

      Set<Transaction.Input> diffConsumed = new LinkedHashSet<>();
      Map<Transaction.Input, byte[]> diffProduced = new LinkedHashMap<>();
      for (Map.Entry<UtxoKey, UtxoLookup> e : UtxoBlockDiff.of(body).entrySet()) {
        Transaction.Input key = new Transaction.Input(e.getKey().txId(), (int) e.getKey().ix());
        if (e.getValue() instanceof UtxoLookup.Present present) {
          diffProduced.put(key, present.value());
        } else {
          diffConsumed.add(key);
        }
      }
      // UtxoBlockDiff tombstones every spent input, including ones the seed did not hold; the
      // projection can only remove what it holds. Compare on the seeded inputs, which is the whole
      // spend set of this block (conservingSeed seeds exactly those).
      diffConsumed.retainAll(seed.keySet());

      assertEquals(
          diffConsumed,
          projection.consumed(),
          name + ": the projection consumed a different input set than UtxoBlockDiff");
      assertEquals(
          diffProduced.keySet(),
          projection.produced().keySet(),
          name + ": the projection produced a different output set than UtxoBlockDiff");
      for (Map.Entry<Transaction.Input, byte[]> e : diffProduced.entrySet()) {
        assertTrue(
            Arrays.equals(e.getValue(), projection.produced().get(e.getKey())),
            name + ": the projection filed different raw output bytes at " + e.getKey());
      }
    }
  }

  // ---------------------------------------------------------------------------------------------
  // (3) the divergence the differential exists to catch
  // ---------------------------------------------------------------------------------------------

  /**
   * <b>PINNED AGREEMENT — the production fold applies every Dijkstra sub-transaction level, each
   * under its OWN TxId.</b>
   *
   * <p>A Dijkstra transaction body may carry {@code sub_transactions} (body key 23): a non-empty
   * ordered set of nested {@code [sub_transaction_body, witness_set, aux]} levels, each with its
   * own inputs (key 0) and outputs (key 1). This case used to be titled PINNED DIVERGENCE, because
   * no fold in the tree applied them. {@link UtxoBlockDiff} — the fold the live follow ({@code
   * SnapshotUtxoLsm}) and the boot-time resume actually apply — now does, through the {@code
   * TxLevelProjection} seam and {@code ledger-dijkstra}'s {@code DijkstraTxLevels}.
   *
   * <p><b>The assertion that matters is the identity, not the count.</b> cardano-ledger keys a sub
   * level's outputs under the <em>sub body's own</em> hash ({@code Rules/SubUtxo.hs:268} → {@code
   * Shelley/Rules/Utxo.hs:621} → {@code State/UTxO.hs:158} → {@code Core.hs:656}), never the
   * parent's. A fold that attributed them to the parent would produce a UTxO that is internally
   * consistent and wrong, and the error would only surface when somebody spent a sub output — by
   * which point the node has built on a divergent state for an unknown number of blocks. So:
   *
   * <ul>
   *   <li>{@code subBodyId} is computed <b>here</b>, as {@code Blake2b.hash256} of the fixture's own
   *       sub body bytes. Reading it back from {@code SubTransaction.body().txId()} would make this
   *       tautological — a fold and a decoder that agreed on a wrong id would both pass.
   *   <li>there is a <b>negative</b> on {@code (parentTxId, 1)}: the parent has one output, at index
   *       0, so a parent-keyed sub output would land at index 1. A size assertion cannot see that —
   *       it is 2 before the fix, 2 after it, and 2 for the wrong-id fold as well.
   * </ul>
   *
   * <p><b>Teeth, inverted:</b> delete the level loop from {@code UtxoBlockDiff.applyLevels} and the
   * sub level's spend and create both disappear; key the sub level's outputs under the parent id
   * and the negative fires.
   */
  @Test
  void theProductionBlockDiffAppliesEveryDijkstraSubTransactionLevel() {
    byte[] address = enterpriseAddress();
    byte[] parentInputTxId = filled(32, 0xA1);
    byte[] subInputTxId = filled(32, 0xB2);

    byte[] subBody = subTransactionBody(subInputTxId, address, 2_000_000);
    byte[] parentBody =
        parentBodyWithSubTransactions(
            parentInputTxId, address, 2_000_000, 200_000, List.of(subTransaction(subBody)));

    // The two ids, formed in this test from the fixture's own bytes.
    byte[] parentTxId = Blake2b.hash256(parentBody);
    byte[] subBodyId = Blake2b.hash256(subBody);
    assertFalse(Arrays.equals(parentTxId, subBodyId), "the fixture must distinguish the two ids");

    SegwitBlock block = SegwitBlock.decode(dijkstraBlock(List.of(parentBody)));
    // A Dijkstra ranking block, decoded as one (decoder version 12) under the Dijkstra era judge:
    // in a Conway block the body's key 23 refuses the block.
    ConwayBlockBody body =
        ConwayBlockBody.decode(block.segments(), false, 12, DijkstraTxLevels.INSTANCE);
    Map<UtxoKey, UtxoLookup> diff = UtxoBlockDiff.of(body, DijkstraTxLevels.INSTANCE);

    assertEquals(
        UtxoLookup.TOMBSTONE,
        diff.get(new UtxoKey(parentInputTxId, 0)),
        "the PARENT level's input is spent");
    assertEquals(
        UtxoLookup.TOMBSTONE,
        diff.get(new UtxoKey(subInputTxId, 0)),
        "the SUB level's input is spent — the spend the old fold never applied");
    assertInstanceOf(
        UtxoLookup.Present.class,
        diff.get(new UtxoKey(parentTxId, 0)),
        "the PARENT level's output is produced under the parent id");
    assertInstanceOf(
        UtxoLookup.Present.class,
        diff.get(new UtxoKey(subBodyId, 0)),
        "the SUB level's output is produced under the SUB BODY's own id (State/UTxO.hs:158)");
    assertFalse(
        diff.containsKey(new UtxoKey(parentTxId, 1)),
        "and NEVER under the parent's id — that is the silent-divergence answer this case exists"
            + " to rule out");
    assertEquals(4, diff.size(), "two spends and two creates — non-vacuity, not the assertion");

    // The decoder's own reading of the same bytes, as a cross-check that the fixture really is a
    // two-level hierarchy (and that the id above is the one ledger-dijkstra computes).
    List<SubTransaction> levels =
        DijkstraTx.decodeTransaction(
                transaction3(parentBody, vkeyWitnessSet(Blake2b.hash256(parentBody))))
            .body()
            .subTransactionsDecoded()
            .orElseThrow();
    assertEquals(1, levels.size(), "the parent carries exactly one sub-transaction");
    assertEquals(
        List.of(new Transaction.Input(subInputTxId, 0)),
        levels.get(0).body().inputs(),
        "the sub level spends its own input");
    assertArrayEquals(
        subBodyId, levels.get(0).body().txId(), "and the decoder agrees on its id");
  }

  /**
   * <b>{@link UtxoProjection} folds every Dijkstra sub-transaction level</b>, as the production
   * fold above does with the very same block (defect P29).
   *
   * <p>Surface #9 of {@code lode/plan/dijkstra-sub-transaction-fold.md} §3 was the one fold the
   * D-series increment did not teach, and this case pinned that blindness. The projection is still
   * marked "QUARANTINE — off the production path (T11/F3)" and nothing reachable from {@code
   * FullNodeMain} calls it; it now decodes a Dijkstra block under {@code DijkstraTxLevels} and
   * folds a hierarchy level by level (cardano-ledger {@code a8202cd7f3}, {@code
   * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/Rules/SubUtxo.hs:258-265}), so the two folds
   * agree.
   *
   * <p><b>Teeth:</b> delete the level loop from {@code UtxoProjection.applyDijkstraBlock} and the
   * sub level's spend and create both disappear.
   */
  @Test
  void theQuarantinedProjectionFoldsDijkstraSubTransactionLevels() {
    byte[] address = enterpriseAddress();
    byte[] parentInputTxId = filled(32, 0xA1);
    byte[] subInputTxId = filled(32, 0xB2);

    byte[] subBody = subTransactionBody(subInputTxId, address, 2_000_000);
    byte[] parentBody =
        parentBodyWithSubTransactions(
            parentInputTxId, address, 2_000_000, 200_000, List.of(subTransaction(subBody)));

    SegwitBlock block = SegwitBlock.decode(dijkstraBlock(List.of(parentBody)));
    assertEquals(8, block.blockArm(), "a Dijkstra (arm 8) ranking block");

    Map<Transaction.Input, byte[]> utxo = new LinkedHashMap<>();
    utxo.put(new Transaction.Input(parentInputTxId, 0), new byte[] {1});
    utxo.put(new Transaction.Input(subInputTxId, 0), new byte[] {1});
    UtxoProjection.applyBlock(utxo, block);

    byte[] parentTxId = ConwayTx.txId(parentBody);
    assertFalse(
        utxo.containsKey(new Transaction.Input(parentInputTxId, 0)),
        "the PARENT level's input is consumed — the projection does fold the top level");
    assertTrue(
        utxo.containsKey(new Transaction.Input(parentTxId, 0)),
        "the PARENT level's output is produced");
    assertFalse(
        utxo.containsKey(new Transaction.Input(subInputTxId, 0)),
        "the SUB level's input is consumed (P29)");
    assertTrue(
        utxo.containsKey(new Transaction.Input(Blake2b.hash256(subBody), 0)),
        "the SUB level's output is produced under the SUB body's own id (P29)");
    assertFalse(
        utxo.containsKey(new Transaction.Input(parentTxId, 1)),
        "and never under the parent's id");
  }

  // ---------------------------------------------------------------------------------------------
  // the two folds, behind one shape
  // ---------------------------------------------------------------------------------------------

  /** A block's net UTxO effect: the keys it removed, and the raw outputs it added. */
  private record Delta(Set<Transaction.Input> consumed, Map<Transaction.Input, byte[]> produced) {}

  /**
   * Fold {@code block} through the shadow transition and recover its net delta by differencing the
   * seeded map before and after — the same "net effect of the whole block" a {@link LedgerDiff} is.
   */
  private static Delta foldThroughProjection(SegwitBlock block, Set<Transaction.Input> seedKeys) {
    Map<Transaction.Input, byte[]> utxo = new LinkedHashMap<>();
    for (Transaction.Input key : seedKeys) {
      utxo.put(key, new byte[0]); // a sentinel pre-image: only presence/absence matters
    }
    Set<Transaction.Input> before = new LinkedHashSet<>(utxo.keySet());

    UtxoProjection.applyBlock(utxo, block);

    Set<Transaction.Input> consumed = new LinkedHashSet<>(before);
    consumed.removeAll(utxo.keySet());
    Map<Transaction.Input, byte[]> produced = new LinkedHashMap<>();
    for (Map.Entry<Transaction.Input, byte[]> e : utxo.entrySet()) {
      if (!before.contains(e.getKey())) {
        produced.put(e.getKey(), e.getValue());
      }
    }
    return new Delta(consumed, produced);
  }

  /** Fold the same block through the real ledger, returning its authoritative net diff. */
  private static LedgerDiff foldThroughLedgerValidator(
      ConwayBlockBody body, Map<Transaction.Input, UtxoEntry> seed) {
    LedgerValidator validator = new LedgerValidator(new LinkedHashMap<>(seed));
    // UTXOW is not what is under test; the seeded entries carry no payment credential, so there is
    // no key-hash for a witness to match. The state transition below is unaffected either way.
    validator.setVkeyWitnessesPreVerified(true);
    validator.beginBlock();
    for (ConwayBlockBody.BlockTransaction blockTx : body.transactions()) {
      validator.applyBlockTransaction(blockTx);
    }
    return validator.endBlock();
  }

  /**
   * The UTxO the block's transactions spend, with the resolved values conservation says they had:
   * per transaction, {@code Σ outputs + fee} in ada and {@code Σ output assets − mint} in native
   * assets, carried on its first input (the split across a transaction's own inputs is invisible to
   * both the conservation rule and the transition). Reference and collateral inputs are seeded too,
   * so {@code BadInputsUTxO} and the collateral rules resolve.
   */
  private static Map<Transaction.Input, UtxoEntry> conservingSeed(ConwayBlockBody body) {
    Map<Transaction.Input, UtxoEntry> seed = new LinkedHashMap<>();
    for (ConwayBlockBody.BlockTransaction blockTx : body.transactions()) {
      Transaction tx = blockTx.tx();

      long coin = tx.fee();
      Map<AssetId, BigInteger> assets = new HashMap<>();
      for (Transaction.Output output : tx.outputs()) {
        coin += output.value().coin();
        output.value().multiAsset().addInto(assets, +1);
      }
      tx.mint().addInto(assets, -1);
      assets.entrySet().removeIf(e -> e.getValue().signum() == 0);

      List<Transaction.Input> inputs = new ArrayList<>(tx.inputs());
      for (int i = 0; i < inputs.size(); i++) {
        seed.put(
            inputs.get(i),
            i == 0
                ? new UtxoEntry(coin, null, new MultiAsset(assets))
                : new UtxoEntry(0, null, MultiAsset.EMPTY));
      }
      for (Transaction.Input readInput : tx.readInputs()) {
        seed.putIfAbsent(readInput, new UtxoEntry(0, null, MultiAsset.EMPTY));
      }
      for (Transaction.Input collateral : tx.collateral().inputs()) {
        seed.putIfAbsent(collateral, new UtxoEntry(10_000_000L, null, MultiAsset.EMPTY));
      }
      // WS74: an input a SPEND redeemer points at is locked by the script that redeemer runs. The
      // chain's UTxO carries that payment credential, and UTXOW needs it: it is how the script is
      // found as needed (ExtraneousScriptWitnesses) and which language view script_data_hash binds.
      // Every fixture transaction with a redeemer supplies exactly one Plutus script.
      List<WitnessSet.PlutusScript> scripts = new ArrayList<>();
      scripts.addAll(blockTx.witnessSet().plutusV1Scripts());
      scripts.addAll(blockTx.witnessSet().plutusV2Scripts());
      scripts.addAll(blockTx.witnessSet().plutusV3Scripts());
      if (scripts.size() == 1) {
        Credential script = Credential.scriptHash(scripts.get(0).scriptHash());
        List<Transaction.Input> sorted = ScriptContextBuilder.sortedInputs(tx.inputs());
        for (WitnessSet.Redeemer redeemer : blockTx.witnessSet().redeemers()) {
          if (redeemer.tag() == WitnessSet.Redeemer.Tag.SPEND && redeemer.index() < sorted.size()) {
            Transaction.Input locked = sorted.get(redeemer.index());
            UtxoEntry entry = seed.get(locked);
            seed.put(locked, new UtxoEntry(entry.coin(), script, entry.assets()));
          }
        }
      }
    }
    return seed;
  }

  // ---------------------------------------------------------------------------------------------
  // an independent read of the projection's stored bytes
  // ---------------------------------------------------------------------------------------------

  /**
   * The ada coin of a raw Conway/Babbage {@code TxOut}, decoded here rather than through the ledger
   * codec — so comparing it against {@link UtxoEntry#coin()} is a real cross-check of what the
   * projection filed, not a restatement of the same decode.
   */
  private static long coinOfRawOutput(byte[] rawOutput) {
    CborReader r = new CborReader(MemorySegment.ofArray(rawOutput));
    if (r.peekMajorType() == 4) { // legacy [address, value, ...]
      r.readArrayHeader();
      r.readRawItem(); // address
      return coinOfValue(r);
    }
    long fields = r.readMapHeader(); // Babbage map form {0: address, 1: value, ...}
    for (long i = 0; i < fields; i++) {
      if (r.readUInt() == 1) {
        return coinOfValue(r);
      }
      r.readRawItem();
    }
    throw new IllegalStateException("TxOut carries no value (key 1)");
  }

  /** A {@code value} is a bare coin or {@code [coin, multiasset]}. */
  private static long coinOfValue(CborReader r) {
    if (r.peekMajorType() == 4) {
      r.readArrayHeader();
    }
    return r.readUInt();
  }

  // ---------------------------------------------------------------------------------------------
  // fixtures and synthetic Dijkstra wire
  // ---------------------------------------------------------------------------------------------

  private static SegwitBlock fixture(String name) throws IOException {
    try (InputStream in =
        UtxoProjectionLedgerDifferentialTest.class.getResourceAsStream("/block/" + name)) {
      if (in == null) {
        throw new IllegalStateException("fixture not found: " + name);
      }
      return SegwitBlock.decode(in.readAllBytes());
    }
  }

  /** Alonzo/Babbage bodies need the pre-Conway value domain; Conway and later do not. */
  private static ConwayBlockBody decodeBody(SegwitBlock block) {
    return ConwayBlockBody.decode(block.segments(), block.blockArm() < 7);
  }

  /** The Ed25519 seed the synthetic Dijkstra witnesses sign with (no real key material). */
  private static final byte[] SIGNING_SEED = filled(32, 0x42);

  /**
   * An era-tagged Dijkstra ranking block {@code [8, [header, tx_bodies, tx_witness_sets,
   * auxiliary_data, invalid_transactions, <leios>, <leios>]]} — seven elements, the six-segment
   * shape a real magic-164 ranking block decodes to (verified against {@code
   * /leios/rb-81117-dijkstra.cbor}). The header is not read by the UTxO fold.
   */
  private static byte[] dijkstraBlock(List<byte[]> txBodies) {
    CborWriter bodies = new CborWriter().writeArrayHeader(txBodies.size());
    CborWriter witnessSets = new CborWriter().writeArrayHeader(txBodies.size());
    for (byte[] body : txBodies) {
      bodies.writeEncoded(body);
      witnessSets.writeEncoded(new CborWriter().writeMapHeader(0).toByteArray());
    }
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(8) // the Dijkstra cardanoBlock arm
        .writeArrayHeader(7)
        .writeEncoded(new CborWriter().writeArrayHeader(0).toByteArray()) // header
        .writeEncoded(bodies.toByteArray())
        .writeEncoded(witnessSets.toByteArray())
        .writeMapHeader(0) // auxiliary_data_set
        .writeArrayHeader(0) // invalid_transactions
        .writeArrayHeader(0) // Leios segment
        .writeNull() // Leios segment
        .toByteArray();
  }

  /** A parent body {@code {0: inputs, 1: outputs, 2: fee, 23: sub_transactions}}. */
  private static byte[] parentBodyWithSubTransactions(
      byte[] inputTxId, byte[] address, long coin, long fee, List<byte[]> subTransactions) {
    CborWriter w =
        new CborWriter()
            .writeMapHeader(4)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(inputTxId)
            .writeUInt(0)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeEncoded(txOut(address, coin))
            .writeUInt(2)
            .writeUInt(fee)
            .writeUInt(23)
            .writeTag(258)
            .writeArrayHeader(subTransactions.size());
    for (byte[] subTransaction : subTransactions) {
      w.writeEncoded(subTransaction);
    }
    return w.toByteArray();
  }

  /** A {@code sub_transaction_body} {@code {0: inputs, 1: outputs}} — a sub-tx carries no fee. */
  private static byte[] subTransactionBody(byte[] inputTxId, byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(inputTxId)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(txOut(address, coin))
        .toByteArray();
  }

  private static byte[] subTransaction(byte[] body) {
    return transaction3(body, vkeyWitnessSet(Blake2b.hash256(body)));
  }

  private static byte[] transaction3(byte[] body, byte[] witnessSet) {
    return new CborWriter()
        .writeArrayHeader(3)
        .writeEncoded(body)
        .writeEncoded(witnessSet)
        .writeNull()
        .toByteArray();
  }

  private static byte[] vkeyWitnessSet(byte[] signedId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(Ed25519.derivePublicKey(SIGNING_SEED))
        .writeBytes(Ed25519.sign(SIGNING_SEED, signedId))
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

  /** A 29-byte CIP-19 enterprise payment address on the testnet. */
  private static byte[] enterpriseAddress() {
    byte[] a = com.zw3rk.bean.testkit.TestAddresses.enterprise(0x11);
    a[0] = (byte) 0x60;
    return a;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
