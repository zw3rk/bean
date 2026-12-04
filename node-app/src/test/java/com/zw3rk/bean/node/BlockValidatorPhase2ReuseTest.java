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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.consensus.runtime.ConwayShapedBody;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.ConwayBlockBody;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.Mempool;
import com.zw3rk.bean.ledger.conway.Phase2ReuseCache;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.ScriptIntegrity;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * The fail-closed mempool Phase-2 reuse on peer block adoption, at the {@link BlockValidator}
 * level: a block whose Plutus transaction the mempool already validated reuses the cached verdict
 * instead of re-running UPLC evaluation; any drift falls back to full evaluation with the
 * identical verdict. The block bytes below are built exactly like {@link MultiPeerGateTimingTest}'s
 * (same trivial V3 script), except the transaction is {@code is_valid = true} and carries a
 * script integrity hash, so it also admits to a real mempool.
 */
final class BlockValidatorPhase2ReuseTest {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0x41);
  private static final byte[] TRIVIAL_V3 = HexFormat.of().parseHex("450101002499");
  private static final byte[] COLLATERAL_SEED = SyntheticConwayChain.filled(32, 0x3C);
  private static final byte[] COLLATERAL_VKEY = Ed25519.derivePublicKey(COLLATERAL_SEED);
  private static final Transaction.Input SCRIPT_INPUT =
      new Transaction.Input(SyntheticConwayChain.filled(32, 0x5C), 0);
  private static final Transaction.Input COLLATERAL_INPUT =
      new Transaction.Input(SyntheticConwayChain.filled(32, 0x5D), 0);

  private static final int MAJOR = 11;
  private static final long SLOT = 300L;
  private static final long EX_UNITS = 100_000_000L;

  private static ProtocolParams pparams() {
    Map<Integer, long[]> models = new HashMap<>();
    models.put(
        CostModels.PLUTUS_V1,
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V1, CostModelFromFlat.CostModelTemplate.VARIANT_D));
    models.put(
        CostModels.PLUTUS_V2,
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V2, CostModelFromFlat.CostModelTemplate.VARIANT_D));
    models.put(
        CostModels.PLUTUS_V3,
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_E));
    return new ProtocolParams(
        0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, new CostModels(models));
  }

  private static Map<Transaction.Input, UtxoEntry> liveView() {
    Map<Transaction.Input, UtxoEntry> live = new HashMap<>();
    live.put(SCRIPT_INPUT, entry(scriptAddress(), 2_000_000));
    live.put(COLLATERAL_INPUT, entry(keyAddress(COLLATERAL_VKEY), 5_000_000));
    return live;
  }

  private static UtxoEntry entry(byte[] address, long coin) {
    return com.zw3rk.bean.ledger.conway.LedgerValidator.entryOf(
        new Transaction.Output(address, Transaction.Value.ada(coin)));
  }

  private static byte[] scriptAddress() {
    byte[] address = new byte[29];
    address[0] = 0x71;
    byte[] hash =
        new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V3, TRIVIAL_V3).scriptHash();
    System.arraycopy(hash, 0, address, 1, 28);
    return address;
  }

  private static byte[] keyAddress(byte[] vkey) {
    byte[] address = new byte[29];
    address[0] = 0x61;
    System.arraycopy(Blake2b.hash224(vkey), 0, address, 1, 28);
    return address;
  }

  private static byte[] scriptDataHash(byte[] witnessBytes) {
    return ScriptIntegrity.scriptDataHash(
            witnessBytes,
            Set.of(WitnessSet.PlutusScript.Language.V3),
            pparams().costModels(),
            MAJOR)
        .orElseThrow(() -> new IllegalStateException("script data hash must compute"));
  }

  private static byte[] txBody(byte[] sdh) {
    CborWriter body =
        new CborWriter()
            .writeMapHeader(sdh == null ? 4 : 5)
            .writeUInt(0)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(SCRIPT_INPUT.txId())
            .writeUInt(SCRIPT_INPUT.index())
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeMapHeader(2)
            .writeUInt(0)
            .writeBytes(keyAddress(COLLATERAL_VKEY))
            .writeUInt(1)
            .writeUInt(2_000_000)
            .writeUInt(2)
            .writeUInt(0)
            .writeUInt(13)
            .writeTag(258)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(COLLATERAL_INPUT.txId())
            .writeUInt(COLLATERAL_INPUT.index());
    if (sdh != null) {
      body.writeUInt(11).writeBytes(sdh);
    }
    return body.toByteArray();
  }

  /** The redeemer + script witness entries (no signatures): the script integrity preimage. */
  private static void writeScriptWitnesses(CborWriter writer) {
    writer
        .writeUInt(5)
        .writeArrayHeader(1)
        .writeArrayHeader(4)
        .writeUInt(0)
        .writeUInt(0)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeUInt(EX_UNITS)
        .writeUInt(EX_UNITS)
        .writeUInt(7)
        .writeArrayHeader(1)
        .writeBytes(TRIVIAL_V3);
  }

  /**
   * The witness set without signatures: the script integrity hash covers the scripts but never
   * the signatures over the body that commits to that hash.
   */
  private static byte[] witnessCore() {
    CborWriter writer = new CborWriter().writeMapHeader(2);
    writeScriptWitnesses(writer);
    return writer.toByteArray();
  }

  private static byte[] witnessSet(byte[] body) {
    CborWriter writer =
        new CborWriter()
            .writeMapHeader(3)
            .writeUInt(0)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeBytes(COLLATERAL_VKEY)
            .writeBytes(Ed25519.sign(COLLATERAL_SEED, ConwayTx.txId(body)));
    writeScriptWitnesses(writer);
    return writer.toByteArray();
  }

  /** A standalone transaction: {@code [body, witness, isValid, aux]}. */
  private static byte[] standaloneTx(byte[] body, byte[] witness) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeEncoded(body)
        .writeEncoded(witness)
        .writeBool(true)
        .writeNull()
        .toByteArray();
  }

  /** A block segment set carrying one {@code is_valid = true} Plutus transaction. */
  private static byte[] block(long slot, byte[] prev, byte[] body, byte[] witness) {
    byte[] header = SyntheticConwayChain.header(3, slot, prev, 7, ISSUER, 0);
    return new CborWriter()
        .writeArrayHeader(2)
        .writeUInt(BlockView.CONWAY_BLOCK)
        .writeArrayHeader(5)
        .writeEncoded(header)
        .writeArrayHeader(1)
        .writeEncoded(body)
        .writeArrayHeader(1)
        .writeEncoded(witness)
        .writeMapHeader(0)
        .writeEncoded(new CborWriter().writeArrayHeader(0).toByteArray())
        .toByteArray();
  }

  private record ValidBlock(ConwayBlockBody body, byte[] txBytes) {}

  private static ValidBlock validBlock() {
    // The integrity hash covers the script witnesses alone (never the signatures over the body
    // that commits to the hash), so it is computed before the body is signed.
    byte[] sdh = scriptDataHash(witnessCore());
    byte[] body = txBody(sdh);
    byte[] witness = witnessSet(body);
    BlockView view =
        BlockView.decode(block(SLOT, SyntheticConwayChain.filled(32, 0x01), body, witness));
    return new ValidBlock(ConwayShapedBody.of(view, false), standaloneTx(body, witness));
  }

  @Test
  void reuseCacheWiresThroughValidatorAndForks() {
    BlockValidator validator = new BlockValidator(new HashMap<>(), pparams(), 0);
    assertNull(validator.phase2ReuseCache(), "unwired validator evaluates from scratch");
    Phase2ReuseCache cache = new Phase2ReuseCache();
    validator.setPhase2ReuseCache(cache);
    assertEquals(cache, validator.phase2ReuseCache());
    BlockValidator fork =
        validator.forkFor(new HashMap<>(), null, null, null, pparams());
    assertEquals(cache, fork.phase2ReuseCache(), "forks inherit the shared cache");
  }

  @Test
  void peerBlockAdoptionReusesTheMempoolVerdict() {
    ValidBlock valid = validBlock();
    ConwayBlockBody.BlockTransaction bt = valid.body().transactions().get(0);
    assertTrue(bt.decoded(), "block transaction must decode");
    assertTrue(bt.valid(), "block transaction must be is_valid = true");

    Mempool mempool = new Mempool(liveView(), pparams(), 1, 1 << 20);
    assertTrue(mempool.isFullValidationEnabled());
    assertInstanceOf(
        Mempool.Accepted.class, mempool.admit(valid.txBytes()), "plutus spend must admit");
    assertEquals(1, mempool.phase2ReuseCache().size(), "admission must publish the verdict");

    BlockValidator validator = new BlockValidator(liveView(), pparams(), 0, true);
    validator.setEnactedProtocolMajor(() -> MAJOR);
    validator.setPhase2ReuseCache(mempool.phase2ReuseCache());
    List<String> divergences =
        validator.phase2DivergencesOver(
            new HashMap<>(liveView()), SLOT, valid.body());
    assertTrue(divergences.isEmpty(), "reuse must agree with evaluation: " + divergences);
    assertEquals(1, mempool.phase2ReuseCache().hitCount(), "peer adoption must reuse, not re-run");
  }

  @Test
  void peerBlockAdoptionFallsBackOnDriftWithTheSameVerdict() {
    ValidBlock valid = validBlock();
    Mempool mempool = new Mempool(liveView(), pparams(), 1, 1 << 20);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(valid.txBytes()));

    // The peer's view spent one more coin from the script input: the cached verdict no longer
    // describes this state, so the block path evaluates from scratch and still agrees.
    Map<Transaction.Input, UtxoEntry> drifted = new HashMap<>(liveView());
    UtxoEntry before = drifted.get(SCRIPT_INPUT);
    drifted.put(
        SCRIPT_INPUT,
        new UtxoEntry(
            before.coin() - 1,
            before.paymentCredential(),
            before.stakingCredential(),
            before.assets(),
            before.referenceScript(),
            before.referenceNativeScript(),
            before.referenceScriptHash(),
            before.datum(),
            before.refScriptSize(),
            before.paymentAddress()));
    BlockValidator validator = new BlockValidator(drifted, pparams(), 0, true);
    validator.setEnactedProtocolMajor(() -> MAJOR);
    validator.setPhase2ReuseCache(mempool.phase2ReuseCache());
    List<String> divergences =
        validator.phase2DivergencesOver(new HashMap<>(drifted), SLOT, valid.body());
    assertTrue(divergences.isEmpty(), "fallback evaluation must agree: " + divergences);
    assertEquals(0, mempool.phase2ReuseCache().hitCount(), "drifted state must not reuse");
    assertEquals(1, mempool.phase2ReuseCache().missCount(), "drift must fall back transparently");
  }

  @Test
  void unwiredValidatorEvaluatesFromScratch() {
    ValidBlock valid = validBlock();
    Mempool mempool = new Mempool(liveView(), pparams(), 1, 1 << 20);
    assertInstanceOf(Mempool.Accepted.class, mempool.admit(valid.txBytes()));

    BlockValidator validator = new BlockValidator(liveView(), pparams(), 0, true);
    validator.setEnactedProtocolMajor(() -> MAJOR);
    assertNull(validator.phase2ReuseCache());
    List<String> divergences =
        validator.phase2DivergencesOver(new HashMap<>(liveView()), SLOT, valid.body());
    assertTrue(divergences.isEmpty(), divergences.toString());
    assertEquals(0, mempool.phase2ReuseCache().hitCount(), "nothing wired, nothing reused");
  }
}
