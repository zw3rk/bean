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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.consensus.SegwitBlock;
import com.zw3rk.bean.diagnostics.phase2.EpochCostModelTable;
import com.zw3rk.bean.ledger.conway.AssetId;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LedgerDiff;
import com.zw3rk.bean.ledger.conway.LedgerValidator;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.Phase2Validator;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.ValidationException;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.protocols.chainsync.BlockHeader;
import java.io.IOException;
import java.io.InputStream;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * WS74 (WS65 finding 1): why {@code UtxoProjectionLedgerDifferentialTest} fails since L-SDH is
 * enforced on the block path — proven, and it is NOT the protocol major.
 *
 * <p>WS65 attributed the failure to the harness judging pre-Conway blocks at the compiled-in major
 * 11, which would pick Conway's empty-redeemer default. The rejected transaction ({@value
 * #REJECTED_TX}, in {@code preview-babbage-block-invalid.cbor}) carries a redeemer, so that default
 * never enters its preimage, and its {@code script_data_hash} verdict is the same under every major
 * from 5 to 12. What it binds is the PlutusV2 language view. The differential's seed resolves each
 * spent input to an entry with no payment credential (it seeds only the values conservation
 * implies), so {@link Phase2Validator#plutusLanguagesUsed} cannot find the script the SPEND
 * redeemer runs, the language set is empty, and the computed hash lacks the V2 view. With the
 * script credential the chain's UTxO actually carries on that input, the declared hash matches
 * under every major, and the differential's own fold passes at 11.
 *
 * <p>So the differential needs a harness fix, and wiring the major per block is not it: its seed
 * must carry the spent output's script credential (or a real UTxO). That is an edit to an existing
 * test, which is the owner's to approve; this class leaves it untouched.
 */
final class Regression_ws74_differential_lsdh_is_a_seed_gap {

  private static final HexFormat HEX = HexFormat.of();

  /** The differential test's chunk, unchanged. */
  private static final List<String> CHUNK =
      List.of(
          "preview-conway-block-txs.cbor",
          "preview-alonzo-block-txs.cbor",
          "preview-alonzo-block-update.cbor",
          "preview-babbage-block-invalid.cbor");

  private static final String BABBAGE_BLOCK = "preview-babbage-block-invalid.cbor";

  /** The transaction the differential rejects (is_valid=false, one SPEND redeemer, PlutusV2). */
  private static final String REJECTED_TX =
      "842a18e8b3280cf769f7a50551525b60820ea74ac8d3223e78939bd36e8185cc";

  private static final int[] EVERY_MAJOR = {5, 6, 7, 8, 9, 10, 11, 12};

  /**
   * (−) With the differential's seed, the L-SDH verdict is a mismatch under EVERY major — so no
   * major the harness could wire would make it pass.
   */
  @Test
  void withTheDifferentialsSeedItIsAMismatchUnderEveryMajor() throws IOException {
    SegwitBlock block = fixture(BABBAGE_BLOCK);
    ConwayBlockBody body = decodeBody(block);
    ConwayBlockBody.BlockTransaction tx = transaction(body, REJECTED_TX);
    ProtocolParams params = costModelsAt(block);
    Map<Transaction.Input, UtxoEntry> seed = conservingSeed(body);

    for (int major : EVERY_MAJOR) {
      LedgerValidator.ScriptIntegrityJudgement j =
          LedgerValidator.judgeScriptIntegrity(tx, seed, params, major, null);
      assertTrue(j.judged(), "judged at " + major);
      assertTrue(j.mismatch().isPresent(), "mismatch at " + major);
    }
    // And the differential's own fold rejects it at the Babbage majors as well as at 11.
    for (int major : new int[] {7, 8, Phase2Validator.DEFAULT_PROTOCOL_MAJOR}) {
      ValidationException rejected =
          assertThrows(ValidationException.class, () -> fold(body, seed, major));
      assertTrue(rejected.getMessage().contains("script_data_hash mismatch"));
      assertTrue(rejected.getMessage().contains(REJECTED_TX));
    }
  }

  /**
   * (+) With the script credential on the redeemer's spent input, as on chain, the declared hash
   * matches under every major: the transaction carries a redeemer, so the version-dependent
   * empty-redeemer default is not part of its preimage.
   */
  @Test
  void withTheSpentOutputsScriptCredentialItMatchesUnderEveryMajor() throws IOException {
    SegwitBlock block = fixture(BABBAGE_BLOCK);
    ConwayBlockBody body = decodeBody(block);
    ConwayBlockBody.BlockTransaction tx = transaction(body, REJECTED_TX);
    assertEquals(1, tx.witnessSet().redeemers().size(), "one redeemer");
    assertFalse(tx.valid(), "the is_valid=false branch");
    ProtocolParams params = costModelsAt(block);
    Map<Transaction.Input, UtxoEntry> seed = withScriptCredential(conservingSeed(body), tx);

    assertEquals(
        java.util.Set.of(WitnessSet.PlutusScript.Language.V2),
        Phase2Validator.plutusLanguagesUsed(tx.tx(), tx.witnessSet(), seed, null));
    for (int major : EVERY_MAJOR) {
      LedgerValidator.ScriptIntegrityJudgement j =
          LedgerValidator.judgeScriptIntegrity(tx, seed, params, major, null);
      assertTrue(j.judged(), "judged at " + major);
      assertTrue(j.mismatch().isEmpty(), "match at " + major);
    }
  }

  /**
   * (+) The differential's fold, unchanged except for that one credential, passes at the
   * compiled-in major with the differential's own totals (17 consumed, 14 produced).
   */
  @Test
  void theDifferentialsFoldPassesOnceTheSeedCarriesTheScriptCredential() throws IOException {
    long consumed = 0;
    long produced = 0;
    for (String name : CHUNK) {
      ConwayBlockBody body = decodeBody(fixture(name));
      Map<Transaction.Input, UtxoEntry> seed = conservingSeed(body);
      for (ConwayBlockBody.BlockTransaction bt : body.transactions()) {
        if (!bt.witnessSet().redeemers().isEmpty()) {
          seed = withScriptCredential(seed, bt);
        }
      }
      Map<Transaction.Input, UtxoEntry> finalSeed = seed;
      LedgerDiff diff =
          assertDoesNotThrow(
              () -> fold(body, finalSeed, Phase2Validator.DEFAULT_PROTOCOL_MAJOR), name);
      consumed += diff.consumed().size();
      produced += diff.produced().size();
    }
    assertEquals(17, consumed);
    assertEquals(14, produced);
  }

  // ---- helpers -------------------------------------------------------------------------------

  /** The cost models in force at the block's slot (the vendored koios preview table). */
  private static ProtocolParams costModelsAt(SegwitBlock block) {
    long slot = BlockHeader.decodeConway(block.header()).slot();
    EpochCostModelTable table = EpochCostModelTable.forNetwork("preview");
    assertNotNull(table, "vendored preview cost-model table");
    return table.forSlot(slot);
  }

  /**
   * {@code seed} with the input each of {@code tx}'s SPEND redeemers points at locked by the
   * witness-set script — the chain's UTxO carries that payment credential (it is how the ledger
   * finds the script); the differential's seed does not.
   */
  private static Map<Transaction.Input, UtxoEntry> withScriptCredential(
      Map<Transaction.Input, UtxoEntry> seed, ConwayBlockBody.BlockTransaction tx) {
    List<WitnessSet.PlutusScript> scripts = new ArrayList<>();
    scripts.addAll(tx.witnessSet().plutusV1Scripts());
    scripts.addAll(tx.witnessSet().plutusV2Scripts());
    scripts.addAll(tx.witnessSet().plutusV3Scripts());
    assertEquals(1, scripts.size(), "one witness script");
    Map<Transaction.Input, UtxoEntry> out = new LinkedHashMap<>(seed);
    List<Transaction.Input> sorted = ScriptContextBuilder.sortedInputs(tx.tx().inputs());
    for (WitnessSet.Redeemer r : tx.witnessSet().redeemers()) {
      assertEquals(WitnessSet.Redeemer.Tag.SPEND, r.tag());
      Transaction.Input spent = sorted.get(r.index());
      UtxoEntry e = out.get(spent);
      out.put(
          spent,
          new UtxoEntry(e.coin(), Credential.scriptHash(scripts.get(0).scriptHash()), e.assets()));
    }
    return out;
  }

  /** The differential test's fold, verbatim, at an explicit major. */
  private static LedgerDiff fold(
      ConwayBlockBody body, Map<Transaction.Input, UtxoEntry> seed, int major) {
    LedgerValidator validator = new LedgerValidator(new LinkedHashMap<>(seed));
    validator.setVkeyWitnessesPreVerified(true);
    validator.setProtocolMajor(major);
    validator.beginBlock();
    for (ConwayBlockBody.BlockTransaction blockTx : body.transactions()) {
      validator.applyBlockTransaction(blockTx);
    }
    return validator.endBlock();
  }

  /** The differential test's conservation seed, the same rule. */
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
    }
    return seed;
  }

  private static SegwitBlock fixture(String name) throws IOException {
    try (InputStream in =
        Regression_ws74_differential_lsdh_is_a_seed_gap.class.getResourceAsStream(
            "/block/" + name)) {
      assertNotNull(in, "fixture " + name);
      return SegwitBlock.decode(in.readAllBytes());
    }
  }

  private static ConwayBlockBody decodeBody(SegwitBlock block) {
    return ConwayBlockBody.decode(block.segments(), block.blockArm() < 7);
  }

  private static ConwayBlockBody.BlockTransaction transaction(ConwayBlockBody body, String txId) {
    return body.transactions().stream()
        .filter(bt -> HEX.formatHex(bt.tx().txId()).equals(txId))
        .findFirst()
        .orElseThrow();
  }
}
