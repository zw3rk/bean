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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.cbor.TxEnvelope;
import com.zw3rk.bean.consensus.leios.LeiosEbTx;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.CertState;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.CostModels;
import com.zw3rk.bean.ledger.conway.GovState;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.Ratio;
import com.zw3rk.bean.ledger.conway.RewardAccountView;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import com.zw3rk.bean.node.EbFoldingBlockSink;
import com.zw3rk.bean.node.localclient.LedgerHandleTxApplier;
import com.zw3rk.bean.plutus.uplc.CostModelFromFlat;
import com.zw3rk.bean.plutus.uplc.CostModelParamOrder.PlutusLanguage;
import com.zw3rk.bean.plutus.uplc.UplcFlatEncoder;
import com.zw3rk.bean.plutus.uplc.UplcParser;
import com.zw3rk.bean.storage.BloomFilter;
import com.zw3rk.bean.storage.LedgerHandle;
import com.zw3rk.bean.storage.LsmUtxoStore;
import com.zw3rk.bean.storage.UtxoLookup;
import java.io.IOException;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * W42-DEV-6. A W42 closure entry is a 4-element {@code block_transaction}. Gate B and the vote-time
 * check must fold one valid entry and one {@code is_valid=false} entry whose Plutus guard fails
 * phase 2. The false entry moves collateral only. A scriptless {@code is_valid=false} entry is a
 * tag mismatch and is refused. Below W42 a 3-element mempool envelope still folds, and the block
 * form does not.
 *
 * <p>On {@code db5c6e21f} both W42 assertions fail: that tree decodes the closure with {@code
 * DijkstraTx.decodeTransaction} and skips every 4-element entry.
 */
final class W42Dev6ClosureGateTest {

  private static final byte[] SEED = filled(32, 0x42);
  private static final int BPK = BloomFilter.DEFAULT_BITS_PER_KEY;
  private static final long EB_SLOT = 81_117;
  private static final byte[] EB_HASH = filled(32, 0x0E);
  /** Sorts before {@link #REGULAR}, so its spend redeemer is index 0. */
  private static final byte[] SCRIPT = filled(32, 0x10);

  private static final byte[] REGULAR = filled(32, 0x11);
  private static final byte[] COLLATERAL = filled(32, 0x22);

  /**
   * {@code (program 1.0.0 (lam ctx (error)))}, the always-fails Plutus V3 validator {@code
   * ScriptValidityTagTest} and {@code MempoolTest} already evaluate. Wrapped the same way, so the
   * witness byte string and the script hash agree.
   */
  private static final WitnessSet.PlutusScript FAILING_V3 = failingV3();

  private static final byte[] REDEEMER = {0x00}; // I 0
  private static final long MEM = 14_000_000L;
  private static final long STEPS = 10_000_000_000L;

  @BeforeEach
  void unarmed() {
    LeiosPrototype.resetForTesting();
  }

  @AfterEach
  void disarm() {
    LeiosPrototype.resetForTesting();
  }

  @Test
  void w42ClosureFoldsAValidEntryAndACollateralEntry(@TempDir Path dir) throws Exception {
    armW42();
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] keyHash = Blake2b.hash224(vkey);
    byte[] address = enterprise(keyHash);
    byte[] change = txOut(address, 50_000);
    byte[] invalidBody = failingCollateralBody(address, change);
    byte[] invalid =
        TxEnvelope.blockInclusion(
            invalidBody, failingWitnessSet(vkey, Blake2b.hash256(invalidBody)), null, false);
    byte[] validBody = conwayShapedBody(REGULAR, 0, address, 1_000_000, 170_000);
    byte[] valid =
        TxEnvelope.blockInclusion(
            validBody, vkeyWitnessSet(vkey, Blake2b.hash256(validBody)), null, true);
    List<byte[]> closure = List.of(invalid, valid);

    LeiosEbTx.Info invalidInfo = LeiosEbTx.inspect(invalid);
    LeiosEbTx.Info validInfo = LeiosEbTx.inspect(valid);
    assertTrue(!invalidInfo.valid());
    assertEquals(1, invalidInfo.inputs());
    assertEquals(1, invalidInfo.outputs());
    assertTrue(validInfo.valid());
    assertEquals(1, validInfo.inputs());

    try (LsmUtxoStore store = seeded(dir, address)) {
      store.put(SCRIPT, 0, txOut(scriptEnterprise(FAILING_V3.scriptHash()), 500_000), 6);
      store.flush(6);
      LedgerHandle base = LedgerHandle.base(store);
      ProtocolParams params = scriptParams();
      LeiosEbValidatingGate gate = ledgerGate(() -> base, params);
      LeiosVoteClosureCheck vote = enforcingVote(gate);
      assertEquals(
          LeiosVoteClosureCheck.Status.VALID,
          vote.check(EB_SLOT, EB_HASH, closure).status(),
          "the vote-time check accepts a W42 closure that mixes a valid entry with collateral");
      EbFoldingBlockSink.Verdict folded = gate.validate(EB_SLOT, EB_HASH, closure);
      assertEquals(EbFoldingBlockSink.Verdict.Decision.FOLD, folded.decision(), folded.reason());
      assertEquals(0, gate.undecodableSkips());

      LedgerHandleTxApplier applier =
          new LedgerHandleTxApplier(EB_SLOT, params, 0, CertState.EMPTY, GovState.EMPTY, true);
      applier.setRewardAccounts(accounts());
      applier.beginAccountsPass(closure);
      try {
        LedgerHandle afterInvalid = applier.apply(base, invalid);
        assertInstancePresent(afterInvalid, REGULAR, 0);
        assertSame(UtxoLookup.TOMBSTONE, afterInvalid.lookup(COLLATERAL, 0));
        byte[] invalidId = ConwayTx.txId(invalidBody);
        assertTrue(
            afterInvalid.get(invalidId, 0).isEmpty(), "a false entry does not create its output");
        assertArrayEquals(change, afterInvalid.get(invalidId, 1).orElseThrow());
        LedgerHandle afterValid = applier.apply(afterInvalid, valid);
        assertSame(UtxoLookup.TOMBSTONE, afterValid.lookup(REGULAR, 0));
        assertArrayEquals(
            txOut(address, 1_000_000), afterValid.get(ConwayTx.txId(validBody), 0).orElseThrow());
      } finally {
        applier.endAccountsPass();
      }
    }
  }

  /**
   * A scriptless {@code is_valid=false} entry passes phase 2, so the flag is {@code
   * PassedUnexpectedly} and the vote-time check refuses the closure.
   */
  @Test
  void scriptlessFalseFlagIsRefusedAtVoteTime(@TempDir Path dir) throws Exception {
    armW42();
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] address = enterprise(Blake2b.hash224(vkey));
    byte[] body = collateralBody(address, txOut(address, 50_000));
    byte[] scriptless =
        TxEnvelope.blockInclusion(body, vkeyWitnessSet(vkey, Blake2b.hash256(body)), null, false);
    try (LsmUtxoStore store = seeded(dir, address)) {
      LeiosVoteClosureCheck.Outcome outcome =
          enforcingVote(ledgerGate(() -> LedgerHandle.base(store)))
              .check(EB_SLOT, EB_HASH, List.of(scriptless));
      assertEquals(
          LeiosVoteClosureCheck.Status.INVALID,
          outcome.status(),
          () -> "a scriptless is_valid=false entry must be refused, got: " + outcome);
      assertTrue(
          outcome.reason().contains("is_valid=false"),
          () -> "the refusal must be the phase-2 tag mismatch, got: " + outcome.reason());
    }
  }

  @Test
  void belowW42TheMempoolEnvelopeIsUnchanged(@TempDir Path dir) throws Exception {
    byte[] vkey = Ed25519.derivePublicKey(SEED);
    byte[] address = enterprise(Blake2b.hash224(vkey));
    byte[] body = conwayShapedBody(REGULAR, 0, address, 1_000_000, 170_000);
    byte[] wits = vkeyWitnessSet(vkey, Blake2b.hash256(body));
    byte[] mempool = TxEnvelope.dijkstra(body, wits, null);
    byte[] block = TxEnvelope.blockInclusion(body, wits, null, true);
    try (LsmUtxoStore store = seeded(dir, address)) {
      LeiosEbValidatingGate gate = ledgerGate(() -> LedgerHandle.base(store));
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.FOLD,
          gate.validate(EB_SLOT, EB_HASH, List.of(mempool)).decision());
      assertEquals(
          EbFoldingBlockSink.Verdict.Decision.BODY_ONLY,
          gate.validate(EB_SLOT, filled(32, 0x0F), List.of(block)).decision());
    }
  }

  private static void armW42() {
    LeiosPrototype.arm(LeiosPrototype.W42);
  }

  private static LsmUtxoStore seeded(Path dir, byte[] address) throws IOException {
    LsmUtxoStore store = LsmUtxoStore.create(dir, BPK);
    store.put(REGULAR, 0, txOut(address, 1_170_000), 5);
    store.put(COLLATERAL, 0, txOut(address, 80_000), 5);
    store.flush(5);
    return store;
  }

  private static void assertInstancePresent(LedgerHandle handle, byte[] txId, long index) {
    assertTrue(handle.lookup(txId, index) instanceof UtxoLookup.Present);
  }

  private static LeiosVoteClosureCheck enforcingVote(LeiosEbValidatingGate gate) {
    return new LeiosVoteClosureCheck() {
      @Override
      public Mode mode() {
        return Mode.ENFORCE;
      }

      @Override
      public Outcome check(long announceSlot, byte[] ebHash, List<byte[]> entries) {
        EbFoldingBlockSink.Verdict verdict = gate.validateForVote(announceSlot, ebHash, entries);
        return verdict.decision() == EbFoldingBlockSink.Verdict.Decision.FOLD
            ? Outcome.VALID_OUTCOME
            : Outcome.invalid(verdict.reason(), verdict.detail());
      }
    };
  }

  private static LeiosEbValidatingGate ledgerGate(java.util.function.Supplier<LedgerHandle> base) {
    return ledgerGate(base, new ProtocolParams(0, 0));
  }

  private static LeiosEbValidatingGate ledgerGate(
      java.util.function.Supplier<LedgerHandle> base, ProtocolParams params) {
    return new LeiosEbValidatingGate(
        base,
        LeiosEbValidatingGate.Mode.MONITOR,
        () -> params,
        0,
        accounts(),
        (credentials, pools) -> CertState.EMPTY,
        () -> GovState.EMPTY);
  }

  /** V3 and V4 cost models, so the failing guard is evaluated instead of refused as uncosted. */
  private static ProtocolParams scriptParams() {
    long[] v3 =
        CostModelFromFlat.flatten(
            PlutusLanguage.PLUTUS_V3, CostModelFromFlat.CostModelTemplate.VARIANT_E);
    Map<Integer, long[]> models = new HashMap<>();
    models.put(CostModels.PLUTUS_V3, v3);
    models.put(CostModels.PLUTUS_V4, v3.clone());
    return new ProtocolParams(
        0, 0, 0, 0, 0, 0, Ratio.ZERO, 0, 0, 0, 0, 0, 0, new CostModels(models));
  }

  private static RewardAccountView accounts() {
    return new RewardAccountView() {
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
  }

  private static byte[] collateralBody(byte[] address, byte[] change) {
    return new CborWriter()
        .writeMapHeader(5)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(REGULAR)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(txOut(address, 900_000))
        .writeUInt(2)
        .writeUInt(170_000)
        .writeUInt(13)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(COLLATERAL)
        .writeUInt(0)
        .writeUInt(16)
        .writeEncoded(change)
        .toByteArray();
  }

  /**
   * The collateral body, plus a spend of {@link #SCRIPT}. That output is locked by {@link
   * #FAILING_V3}, so phase 2 runs the script, it fails, and {@code is_valid=false} matches. {@link
   * #REGULAR} stays a key-locked input the valid entry can still spend.
   */
  private static byte[] failingCollateralBody(byte[] address, byte[] change) {
    return new CborWriter()
        .writeMapHeader(5)
        .writeUInt(0)
        .writeTag(258)
        .writeArrayHeader(2)
        .writeArrayHeader(2)
        .writeBytes(SCRIPT)
        .writeUInt(0)
        .writeArrayHeader(2)
        .writeBytes(REGULAR)
        .writeUInt(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeEncoded(txOut(address, 900_000))
        .writeUInt(2)
        .writeUInt(170_000)
        .writeUInt(13)
        .writeTag(258)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(COLLATERAL)
        .writeUInt(0)
        .writeUInt(16)
        .writeEncoded(change)
        .toByteArray();
  }

  /** Vkey witness, the spend redeemer for {@link #SCRIPT} (tag 0, index 0), and the failing V3. */
  private static byte[] failingWitnessSet(byte[] vkey, byte[] bodyId) {
    byte[] redeemers =
        new CborWriter()
            .writeMapHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(0)
            .writeArrayHeader(2)
            .writeEncoded(REDEEMER)
            .writeArrayHeader(2)
            .writeUInt(MEM)
            .writeUInt(STEPS)
            .toByteArray();
    byte[] scripts =
        new CborWriter().writeArrayHeader(1).writeBytes(FAILING_V3.cbor()).toByteArray();
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeEncoded(vkeyWitnesses(vkey, bodyId))
        .writeUInt(5)
        .writeEncoded(redeemers)
        .writeUInt(7)
        .writeEncoded(scripts)
        .toByteArray();
  }

  /** {@code (program 1.0.0 (lam ctx (error)))} as a Plutus V3 script. */
  private static WitnessSet.PlutusScript failingV3() {
    return new WitnessSet.PlutusScript(
        WitnessSet.PlutusScript.Language.V3,
        new CborWriter()
            .writeBytes(
                UplcFlatEncoder.encode(
                    UplcParser.toDeBruijn(UplcParser.parse("(program 1.0.0 (lam ctx (error)))"))))
            .toByteArray());
  }

  private static byte[] vkeyWitnesses(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(vkey)
        .writeBytes(Ed25519.sign(SEED, bodyId))
        .toByteArray();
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
        .writeEncoded(txOut(address, coin))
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

  private static byte[] vkeyWitnessSet(byte[] vkey, byte[] bodyId) {
    return new CborWriter()
        .writeMapHeader(1)
        .writeUInt(0)
        .writeEncoded(vkeyWitnesses(vkey, bodyId))
        .toByteArray();
  }

  private static byte[] enterprise(byte[] paymentKeyHash) {
    return enterprise(0x60, paymentKeyHash);
  }

  private static byte[] scriptEnterprise(byte[] scriptHash) {
    return enterprise(0x70, scriptHash);
  }

  private static byte[] enterprise(int header, byte[] hash) {
    byte[] addr = new byte[29];
    addr[0] = (byte) header;
    System.arraycopy(hash, 0, addr, 1, 28);
    return addr;
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
