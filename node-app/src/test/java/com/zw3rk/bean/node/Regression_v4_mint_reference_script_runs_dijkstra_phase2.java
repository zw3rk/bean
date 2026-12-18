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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.SlotTime;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.TxLevelProjection;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.ledger.dijkstra.DijkstraPhase2;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxAdmission;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTxLevels;
import com.zw3rk.bean.node.genesis.DijkstraGenesis;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * Magic 164, 2026-12-18T04:02Z: tx {@code 6d9361fd…} (block {@code 90becbee…}, slot 1310571, tx 0)
 * mints under a PlutusV4 policy ({@code 35541a21…}) whose script is a <b>reference script</b> on
 * the reference input {@code a0c1d40a…#0}. Its witness set holds only vkey witnesses and one MINT
 * redeemer: no witness-set key 8, no guard, no sub-transaction. So the Conway decoder reads it, the
 * Dijkstra projection does not claim its raw parts (it claims V4 <em>witness</em> scripts only),
 * and the block path evaluated it with the Conway {@code Phase2Validator}, whose {@code
 * ScriptContextBuilder} has no PlutusV4 context: {@code bean phase-2 INVALID but is_valid=true —
 * redeemer 0 (V4 MINT): the PlutusV4 ScriptContext is not built by this builder}. The producer
 * refused the block the Haskell node adopted and stalled.
 *
 * <p>Upstream runs every script of a Dijkstra transaction under the Dijkstra {@code
 * EraPlutusContext}; where the script comes from (witness set or reference input) does not matter.
 * So a decoded transaction that runs a PlutusV4 script is judged by {@link DijkstraPhase2}, on the
 * block path's phase-2 pass and in phase 1's inline evaluation alike.
 *
 * <p>Fixtures ({@code /leios/v4mint-6d9361fd/}, public chain data, read from the Haskell reference
 * node on darwin-5): the transaction in its block form, and the three transactions that produced
 * its input ({@code 8df8ec39…#0}), its reference input ({@code a0c1d40a…#0}, the V4 script) and its
 * collateral ({@code 4c9349b8…#0}), each in its EB form.
 */
final class Regression_v4_mint_reference_script_runs_dijkstra_phase2 {

  private static final HexFormat HEX = HexFormat.of();
  private static final String DIR = "/leios/v4mint-6d9361fd/";
  private static final String TX_ID =
      "6d9361fd18d12ab5cf3a0cfe1f0d6874bdef2fe90e46b789d3ffd4bd74c26aa1";
  private static final long SLOT = 1_310_571L;

  /** The transaction whose output 0 carries the PlutusV4 policy as a reference script. */
  private static final String REFERENCE_SCRIPT_TX =
      "a0c1d40a370fc92948e1f23acb7feec6a31ccbf5c7b8bf02f5bd0d79db7dcdc9";

  /** The MINT redeemer's declared budget. */
  private static final long DECLARED_MEM = 15_675_000L;

  private static final long DECLARED_STEPS = 9_500_000_000L;

  /** As a {@code --leios} node on magic 164 arms itself. */
  @BeforeEach
  void arm() {
    LeiosPrototype.arm(LeiosPrototype.W49);
    TxLevelProjection.resetForTesting();
    TxLevelProjection.arm(DijkstraTxLevels.of(LeiosPrototype.W49));
  }

  @AfterEach
  void restore() {
    TxLevelProjection.resetForTesting();
    LeiosPrototype.resetForTesting();
  }

  /** The oracle: Dijkstra phase 2 passes the MINT within its declared budget. */
  @Test
  void dijkstraPhase2PassesTheMintWithinItsDeclaredBudget() throws Exception {
    ConwayBlockBody.BlockTransaction bt = theTx(true);
    assertTrue(bt.decoded(), "the Conway decoder reads it: no raw-parts claim");
    DijkstraTx.DecodedTransaction decoded = BlockHierarchyJudge.decode(bt, LeiosPrototype.W49);
    DijkstraPhase2.Result r = DijkstraPhase2.evaluate(decoded, view(), pparams(), slotTime(), 12);
    assertTrue(r.collected(), r.collectErrors().toString());
    assertEquals(1, r.runs().size(), r.runs().toString());
    DijkstraPhase2.ScriptRun run = r.runs().getFirst();
    assertEquals(WitnessSet.Redeemer.Tag.MINT, run.tag());
    assertEquals(WitnessSet.PlutusScript.Language.V4, run.language());
    assertTrue(run.passed(), String.valueOf(run.error()));
    assertTrue(r.valid());
    System.out.println("6d9361fd MINT#0 PlutusV4 budget used: " + run.budget());
    assertTrue(
        run.budget().memory() <= DECLARED_MEM && run.budget().cpu() <= DECLARED_STEPS,
        "budget "
            + run.budget()
            + " within the declared ("
            + DECLARED_MEM
            + ", "
            + DECLARED_STEPS
            + ")");
  }

  /** The block path's phase-2 pass agrees with is_valid = true. Red before the fix. */
  @Test
  void theBlockPathPhase2PassAcceptsTheMint() throws Exception {
    List<String> divergences = validator().phase2Divergences(body(txBytes(true)));
    assertEquals(List.of(), divergences);
  }

  /**
   * The same transaction flagged is_valid = false: the V4 script is really run, passes, and the
   * flag is {@code PassedUnexpectedly}. Before the fix the Conway builder's throw made the script
   * "fail", which agreed with the false flag, so a wrongly flagged block went unseen.
   */
  @Test
  void theBlockPathRunsTheV4ScriptAndFlagsAFalseIsValid() throws Exception {
    List<String> divergences = validator().phase2Divergences(body(txBytes(false)));
    assertEquals(1, divergences.size(), divergences.toString());
    assertTrue(divergences.getFirst().startsWith(TX_ID), divergences.getFirst());
    assertTrue(
        divergences.getFirst().contains("bean phase-2 VALID but is_valid=false"),
        divergences.getFirst());
  }

  /** The routing predicate: from W42, a decoded transaction with a V4 reference script. */
  @Test
  void theRoutingPredicateHoldsForTheMintFromW42Only() throws Exception {
    ConwayBlockBody.BlockTransaction bt = theTx(true);
    Map<Transaction.Input, UtxoEntry> utxo = view();
    assertTrue(BlockValidator.runsOnDijkstraPhase2(bt, utxo, LeiosPrototype.W49));
    assertTrue(BlockValidator.runsOnDijkstraPhase2(bt, utxo, LeiosPrototype.W42));
    assertFalse(BlockValidator.runsOnDijkstraPhase2(bt, utxo, LeiosPrototype.NONE));
    Map<Transaction.Input, UtxoEntry> noReference = new HashMap<>(utxo);
    noReference.remove(new Transaction.Input(HEX.parseHex(REFERENCE_SCRIPT_TX), 0));
    assertFalse(BlockValidator.runsOnDijkstraPhase2(bt, noReference, LeiosPrototype.W49));
  }

  /**
   * Phase 1's per-transaction pass evaluates the scripts inline (the script-purpose plan binds the
   * verdict to is_valid): it too takes the Dijkstra verdict, so the block has no divergence at all.
   */
  @Test
  void theWholeBlockJudgeAcceptsTheMint() throws Exception {
    List<String> divergences = validator(true).divergences(SLOT, body(txBytes(true)));
    assertEquals(List.of(), divergences);
  }

  /** And a phase-1 pass on the flipped flag refuses it, with the Dijkstra verdict. */
  @Test
  void theWholeBlockJudgeRefusesTheFlippedFlag() throws Exception {
    List<String> divergences = validator(true).divergences(SLOT, body(txBytes(false)));
    System.out.println("6d9361fd flagged is_valid=false: " + divergences);
    assertFalse(divergences.isEmpty());
    for (String d : divergences) {
      assertFalse(d.contains("not built by this builder"), d);
    }
  }

  /**
   * The mempool judges the same transaction's scripts with the Dijkstra seam: before the fix the
   * Conway evaluator refused it ({@code ValidationTagMismatch}), so this producer never forged it.
   */
  @Test
  void theMempoolAdmitsTheMint() throws Exception {
    Map<Transaction.Input, UtxoEntry> utxo = view();
    Mempool pool = new Mempool(new HashMap<>(utxo), pparams(), -1, 1_000_000);
    pool.setDijkstraTip(() -> true);
    pool.setTxAdmissionSeam(DijkstraTxAdmission.of(LeiosPrototype.W49));
    pool.setFullValidation(new HashMap<>(utxo), pparams(), -1, slotTime());
    pool.setPhase2Enforce(true);
    Mempool.Result result = pool.admit(standalone());
    assertInstanceOf(Mempool.Accepted.class, result, () -> "admitted: " + result);
  }

  // ---- fixtures -------------------------------------------------------------------------------

  /** The submission form {@code [body, wits, nil]} of the block-form transaction. */
  private static byte[] standalone() throws Exception {
    byte[] tx = txBytes(true);
    CborReader r = new CborReader(MemorySegment.ofArray(tx));
    r.readArrayHeader();
    long start = r.position();
    r.skipValue();
    r.skipValue();
    byte[] bodyAndWits = Arrays.copyOfRange(tx, (int) start, (int) r.position());
    return new CborWriter().writeArrayHeader(3).writeEncoded(bodyAndWits).writeNull().toByteArray();
  }

  private static BlockValidator validator() throws Exception {
    return validator(false);
  }

  /** With {@code enforce}, the leg enforces the script-purpose plan, which binds is_valid. */
  private static BlockValidator validator(boolean enforce) throws Exception {
    BlockValidator validator = new BlockValidator(view(), pparams(), -1, enforce);
    validator.setLeiosPrototype(LeiosPrototype.W49);
    validator.setEnactedProtocolMajor(() -> 12);
    validator.setSlotTime(slotTime());
    return validator;
  }

  private static SlotTime slotTime() {
    return SlotTime.of(1_782_864_000_000L, 0);
  }

  /**
   * The live magic-164 parameters this transaction meets (cardano-cli on darwin-5, 2026-12-18): the
   * PlutusV4 cost model is the W49 dijkstra genesis's (the live vector equals it), maxTxExUnits (16
   * 500 000, 10 000 000 000), fees 44/155 381, 15 per reference-script byte, collateral 150 %.
   */
  private static ProtocolParams pparams() throws Exception {
    long[] v4 =
        DijkstraGenesis.parse(text("/genesis/musashi-w49/dijkstra-genesis.json"))
            .w41()
            .orElseThrow()
            .plutusV4CostModel()
            .stream()
            .mapToLong(Long::longValue)
            .toArray();
    assertEquals(369, v4.length);
    return new ProtocolParams(
        44,
        155_381,
        2_000_000,
        500_000_000,
        16_384,
        4_310,
        Ratio.ofLong(15),
        150,
        5_000,
        3,
        16_500_000,
        10_000_000_000L,
        100_000_000_000L,
        new CostModels(Map.of(CostModels.PLUTUS_V4, v4)));
  }

  /** The three outputs the transaction resolves, from their producing transactions. */
  private static Map<Transaction.Input, UtxoEntry> view() throws Exception {
    Map<Transaction.Input, UtxoEntry> view = new HashMap<>();
    List<ConwayBlockBody.BlockTransaction> producers =
        body(
                fixture("tx-8df8ec39-eb-form.cbor"),
                fixture("tx-a0c1d40a-eb-form.cbor"),
                fixture("tx-4c9349b8-eb-form.cbor"))
            .transactions();
    for (ConwayBlockBody.BlockTransaction p : producers) {
      assertTrue(p.decoded(), "a producing transaction decodes");
      view.put(
          new Transaction.Input(p.tx().txId(), 0),
          LedgerValidator.entryOf(p.tx().outputs().getFirst()));
    }
    UtxoEntry script = view.get(new Transaction.Input(HEX.parseHex(REFERENCE_SCRIPT_TX), 0));
    assertEquals(WitnessSet.PlutusScript.Language.V4, script.referenceScript().language());
    return view;
  }

  /** The transaction in its block form {@code [body, wits, nil, is_valid]}, is_valid as given. */
  private static byte[] txBytes(boolean valid) throws Exception {
    byte[] tx = fixture("tx-6d9361fd-block-form.cbor");
    assertEquals((byte) 0xf5, tx[tx.length - 1], "is_valid true is the last byte");
    if (!valid) {
      tx = Arrays.copyOf(tx, tx.length);
      tx[tx.length - 1] = (byte) 0xf4;
    }
    return tx;
  }

  private static ConwayBlockBody.BlockTransaction theTx(boolean valid) throws Exception {
    ConwayBlockBody.BlockTransaction bt = body(txBytes(valid)).transactions().getFirst();
    assertEquals(TX_ID, HEX.formatHex(bt.tx().txId()));
    assertEquals(valid, bt.valid());
    return bt;
  }

  /** The live W49 ranking-block body {@code [[* transaction], nil, nil]}. */
  private static ConwayBlockBody body(byte[]... transactions) {
    CborWriter txs = new CborWriter().writeArrayHeader(transactions.length);
    for (byte[] tx : transactions) {
      new CborReader(MemorySegment.ofArray(tx)).skipValue(); // one whole item each
      txs.writeEncoded(tx);
    }
    byte[] bytes =
        new CborWriter()
            .writeArrayHeader(3)
            .writeEncoded(txs.toByteArray())
            .writeNull()
            .writeNull()
            .toByteArray();
    return ConwayBlockBody.decodeNonSegregated(bytes, 12, DijkstraTxLevels.of(LeiosPrototype.W49));
  }

  private static byte[] fixture(String name) throws Exception {
    try (var in =
        Regression_v4_mint_reference_script_runs_dijkstra_phase2.class.getResourceAsStream(
            DIR + name)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + DIR + name);
      }
      return in.readAllBytes();
    }
  }

  private static String text(String resource) throws Exception {
    try (var in =
        Regression_v4_mint_reference_script_runs_dijkstra_phase2.class.getResourceAsStream(
            resource)) {
      if (in == null) {
        throw new IllegalStateException("missing fixture " + resource);
      }
      return new String(in.readAllBytes(), StandardCharsets.UTF_8);
    }
  }
}
