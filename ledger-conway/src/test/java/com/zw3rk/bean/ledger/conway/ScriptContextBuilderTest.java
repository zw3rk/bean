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
package com.zw3rk.bean.ledger.conway;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.plutus.uplc.Builtins;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Decode-back verification of {@link ScriptContextBuilder} against the byte-exact spec
 * (lode/research/plutus/scriptcontext-encoding.md): re-decode the emitted {@code ScriptContext}
 * {@code Data} CBOR with bean's own {@link CborReader} and assert the exact Constr tags, field
 * counts, field order, value ordering, and the V1/V2/V3 differences. This catches transcription
 * errors in the encoder (the structure); whether the structure matches the <em>network</em> is the
 * separate live differential.
 */
final class ScriptContextBuilderTest {

  // ---- a minimal Plutus Data tree decoded from CBOR -------------------------

  private sealed interface D permits Constr, MapD, ListD, IntD, BytesD {}

  private record Constr(long tag, List<D> fields) implements D {}

  private record MapD(List<D[]> pairs) implements D {}

  private record ListD(List<D> items) implements D {}

  private record IntD(BigInteger v) implements D {}

  private record BytesD(byte[] v) implements D {}

  private static D parse(byte[] cbor) {
    return parse(new CborReader(MemorySegment.ofArray(cbor)));
  }

  private static D parse(CborReader r) {
    int m = r.peekMajorType();
    switch (m) {
      case 6 -> {
        long tag = r.readTag();
        if (tag == 2) { // positive bignum
          return new IntD(new BigInteger(1, bytes(r)));
        }
        if (tag == 3) { // negative bignum
          return new IntD(BigInteger.valueOf(-1).subtract(new BigInteger(1, bytes(r))));
        }
        long ct;
        if (tag >= 121 && tag <= 127) {
          ct = tag - 121;
        } else if (tag >= 1280 && tag <= 1407) {
          ct = tag - 1280 + 7;
        } else {
          throw new IllegalStateException("unexpected Data tag " + tag);
        }
        long n = r.readArrayHeader(); // Constr fields = a DEFINITE array
        List<D> fields = new ArrayList<>();
        for (long i = 0; i < n; i++) {
          fields.add(parse(r));
        }
        return new Constr(ct, fields);
      }
      case 0, 1 -> {
        return new IntD(r.readBigInteger());
      }
      case 2 -> {
        return new BytesD(bytes(r));
      }
      case 4 -> { // Data List node (indefinite per the encoder) — or definite
        long n = r.readArrayHeader();
        List<D> items = new ArrayList<>();
        if (n < 0) {
          while (!r.tryReadBreak()) {
            items.add(parse(r));
          }
        } else {
          for (long i = 0; i < n; i++) {
            items.add(parse(r));
          }
        }
        return new ListD(items);
      }
      case 5 -> { // Data Map node (definite per the encoder)
        long n = r.readMapHeader();
        List<D[]> pairs = new ArrayList<>();
        if (n < 0) {
          while (!r.tryReadBreak()) {
            pairs.add(new D[] {parse(r), parse(r)});
          }
        } else {
          for (long i = 0; i < n; i++) {
            pairs.add(new D[] {parse(r), parse(r)});
          }
        }
        return new MapD(pairs);
      }
      default -> throw new IllegalStateException("unexpected CBOR major type " + m);
    }
  }

  private static byte[] bytes(CborReader r) {
    return r.readByteString().toArray(ValueLayout.JAVA_BYTE);
  }

  // ---- assertion helpers ----------------------------------------------------

  private static Constr constr(D d, long tag, int fieldCount) {
    Constr c = assertInstanceOf(Constr.class, d, "expected Constr");
    assertEquals(tag, c.tag(), "Constr tag");
    assertEquals(fieldCount, c.fields().size(), "Constr field count");
    return c;
  }

  private static void assertInt(D d, long v) {
    assertEquals(BigInteger.valueOf(v), assertInstanceOf(IntD.class, d).v());
  }

  private static void assertBytes(D d, byte[] v) {
    assertArrayEquals(v, assertInstanceOf(BytesD.class, d).v());
  }

  // ---- fixtures -------------------------------------------------------------

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  /** A base testnet address: header 0x00 (base, key payment, key stake) + 28 + 28. */
  private static byte[] baseAddress(byte[] payHash, byte[] stakeHash) {
    byte[] addr = new byte[57];
    addr[0] = 0x00;
    System.arraycopy(payHash, 0, addr, 1, 28);
    System.arraycopy(stakeHash, 0, addr, 29, 28);
    return addr;
  }

  private static final byte[] IN_TXID = filled(32, 0xAA);
  private static final byte[] PAY = filled(28, 0xCC);
  private static final byte[] STAKE = filled(28, 0xDD);
  private static final byte[] SIGNER = filled(28, 0xBB);
  private static final byte[] DATUM = Builtins.encodeCborInteger(BigInteger.valueOf(42));
  private static final byte[] REDEEMER = Builtins.encodeCborInteger(BigInteger.valueOf(7));

  /** tx: 1 input AA#0, 1 base-address output (1000 ada), fee 100, validity [10,20), 1 signer. */
  private static Transaction spendingTx() {
    return new Transaction(
        filled(32, 0x01), // txId
        List.of(new Transaction.Input(IN_TXID, 0)),
        List.of(new Transaction.Output(baseAddress(PAY, STAKE), Transaction.Value.ada(1000))),
        100, // fee
        0, // withdrawals
        0, // donation
        Certificates.NONE,
        Transaction.Collateral.NONE,
        List.of(SIGNER), // requiredSigners
        new Transaction.ValidityInterval(OptionalLong.of(10), OptionalLong.of(20)),
        MultiAsset.EMPTY);
  }

  private static WitnessSet spendWitness() {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(DATUM), // one witness datum
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], REDEEMER, 1000, 1000)));
  }

  private static Map<Transaction.Input, UtxoEntry> spendUtxo() {
    return Map.of(
        new Transaction.Input(IN_TXID, 0),
        new UtxoEntry(1000, Credential.scriptHash(filled(28, 0xEE)), MultiAsset.EMPTY));
  }

  private static WitnessSet.Redeemer spendRedeemer() {
    return spendWitness().redeemers().getFirst();
  }

  // ---- withdrawal fixtures --------------------------------------------------

  private static final byte[] WDRL_KEY_HASH = filled(28, 0x11);
  private static final byte[] WDRL_SCRIPT_HASH = filled(28, 0x22);

  /** A {@code reward_account} = header byte ‖ 28-byte stake credential hash. */
  private static byte[] rewardAccount(int header, byte[] hash) {
    byte[] a = new byte[29];
    a[0] = (byte) header;
    System.arraycopy(hash, 0, a, 1, 28);
    return a;
  }

  /**
   * The spending tx plus two withdrawals supplied in wire order [key-credential, script-credential]
   * — the builder must re-sort them into ledger {@code Ord}: script-hash before key-hash. Header
   * {@code 0xE0} = stake-key reward account, {@code 0xF0} = stake-script (testnet network nibble
   * 0).
   */
  private static Transaction withdrawalTx() {
    Transaction base = spendingTx();
    return new Transaction(
        filled(32, 0x01),
        base.inputs(),
        base.outputs(),
        base.fee(),
        333, // total withdrawals (111 + 222)
        0,
        Certificates.NONE,
        Transaction.Collateral.NONE,
        base.requiredSigners(),
        base.validityInterval(),
        MultiAsset.EMPTY,
        List.of(), // referenceInputs
        -1,
        -1,
        List.of(), // requiredKeyWitnesses
        List.of(
            new Transaction.Withdrawal(rewardAccount(0xE0, WDRL_KEY_HASH), 111),
            new Transaction.Withdrawal(rewardAccount(0xF0, WDRL_SCRIPT_HASH), 222)));
  }

  private static Constr txInfoOf(WitnessSet.PlutusScript.Language lang, int fieldCount) {
    byte[] ctx =
        ScriptContextBuilder.buildContext(
            lang, spendRedeemer(), withdrawalTx(), spendWitness(), spendUtxo());
    // V1/V2 ScriptContext = Constr 0 [TxInfo, Purpose]; V3 = Constr 0 [TxInfo, Redeemer,
    // ScriptInfo].
    Constr sc = assertInstanceOf(Constr.class, parse(ctx));
    return constr(sc.fields().get(0), 0, fieldCount);
  }

  // ---- certificate fixtures -------------------------------------------------

  private static final Credential CRED_KEY = Credential.keyHash(filled(28, 0x11));
  private static final Credential CRED_SCRIPT = Credential.scriptHash(filled(28, 0x22));
  private static final byte[] POOL_ID = filled(28, 0x33);
  private static final byte[] VRF_HASH = filled(32, 0x44);

  /** One certificate per Plutus {@code TxCert} constructor (indices 0..10), in this order. */
  private static List<Cert> sampleCerts() {
    return List.of(
        new Cert.RegStaking(CRED_KEY, OptionalLong.of(2_000_000)), // 0, Just deposit
        new Cert.UnRegStaking(CRED_KEY, OptionalLong.empty()), // 1, Nothing
        new Cert.DelegStaking(CRED_KEY, new Cert.Delegatee.Stake(POOL_ID)), // 2, DelegStake
        new Cert.DelegStaking(
            CRED_SCRIPT, new Cert.Delegatee.Vote(new Cert.DRep.AlwaysAbstain())), // 2, DelegVote
        new Cert.RegDeleg(
            CRED_KEY,
            new Cert.Delegatee.StakeVote(POOL_ID, new Cert.DRep.Cred(CRED_KEY)),
            3), // 3, DelegStakeVote
        new Cert.RegDRep(CRED_SCRIPT, 500), // 4
        new Cert.UpdateDRep(CRED_KEY), // 5
        new Cert.UnRegDRep(CRED_KEY, 500), // 6
        new Cert.PoolRegister(POOL_ID, VRF_HASH), // 7
        new Cert.PoolRetire(POOL_ID, 42), // 8
        new Cert.AuthHotCommittee(CRED_KEY, CRED_SCRIPT), // 9
        new Cert.ResignColdCommittee(CRED_KEY)); // 10
  }

  private static Transaction certTx() {
    Transaction base = spendingTx();
    return new Transaction(
        filled(32, 0x01),
        base.inputs(),
        base.outputs(),
        base.fee(),
        0,
        0,
        new Certificates(0, 0, false, 0, 0, sampleCerts()),
        Transaction.Collateral.NONE,
        base.requiredSigners(),
        base.validityInterval(),
        MultiAsset.EMPTY,
        List.of(),
        -1,
        -1,
        List.of(),
        List.of());
  }

  private static Constr scriptContextOf(
      WitnessSet.PlutusScript.Language lang,
      WitnessSet.Redeemer redeemer,
      Transaction tx,
      int scFields) {
    byte[] ctx = ScriptContextBuilder.buildContext(lang, redeemer, tx, spendWitness(), spendUtxo());
    return constr(parse(ctx), 0, scFields);
  }

  // ---- tests ----------------------------------------------------------------

  @Test
  void v1SpendingContextShape() {
    D ctx =
        parse(
            ScriptContextBuilder.buildContext(
                WitnessSet.PlutusScript.Language.V1,
                spendRedeemer(),
                spendingTx(),
                spendWitness(),
                spendUtxo()));
    // ScriptContext = Constr 0 [TxInfo, ScriptPurpose]
    Constr sc = constr(ctx, 0, 2);
    Constr txInfo = constr(sc.fields().get(0), 0, 10); // V1 TxInfo: 10 fields
    // field 2 = fee : Value = { "" : { "" : 100 } }
    MapD fee = assertInstanceOf(MapD.class, txInfo.fields().get(2));
    assertEquals(1, fee.pairs().size());
    assertBytes(fee.pairs().get(0)[0], new byte[0]);
    // field 8 = data : assoc LIST of (DatumHash, Datum) tuples
    ListD data = assertInstanceOf(ListD.class, txInfo.fields().get(8));
    assertEquals(1, data.items().size());
    Constr datumPair = constr(data.items().get(0), 0, 2); // (,) = Constr 0 [hash, datum]
    assertInt(datumPair.fields().get(1), 42); // the datum value
    // field 9 = id : V1 TxId = Constr 0 [B] (makeIsDataIndexed ''TxId). The V3 TxId newtype derives
    // ToData from its bytestring → BARE B (the V3 ledger-API redesign, CIP-0069 era); V1/V2 wrap
    // it.
    Constr id = constr(txInfo.fields().get(9), 0, 1);
    assertBytes(id.fields().get(0), filled(32, 0x01));
    // purpose = Spending = Constr 1 [TxOutRef]; TxOutRef = Constr 0 [TxId, idx]; V1 TxId = Constr 0
    // [B]
    Constr purpose = constr(sc.fields().get(1), 1, 1);
    Constr outRef = constr(purpose.fields().get(0), 0, 2);
    Constr txId = constr(outRef.fields().get(0), 0, 1);
    assertBytes(txId.fields().get(0), IN_TXID);
    assertInt(outRef.fields().get(1), 0);
  }

  @Test
  void v1ValidityIntervalAndSignatories() {
    Constr txInfo =
        constr(
            ((Constr)
                    parse(
                        ScriptContextBuilder.buildContext(
                            WitnessSet.PlutusScript.Language.V1,
                            spendRedeemer(),
                            spendingTx(),
                            spendWitness(),
                            spendUtxo())))
                .fields()
                .get(0),
            0,
            10);
    // field 6 = validRange : Interval = Constr 0 [lower, upper]
    Constr range = constr(txInfo.fields().get(6), 0, 2);
    // lower = Constr 0 [Finite(=Constr 1 [10]), Closure True(=Constr 1)]
    Constr lower = constr(range.fields().get(0), 0, 2);
    assertInt(constr(lower.fields().get(0), 1, 1).fields().get(0), 10);
    constr(lower.fields().get(1), 1, 0); // Bool True
    // upper = Constr 0 [Finite(=Constr 1 [20]), Closure False(=Constr 0)] — Conway upper exclusive
    Constr upper = constr(range.fields().get(1), 0, 2);
    assertInt(constr(upper.fields().get(0), 1, 1).fields().get(0), 20);
    constr(upper.fields().get(1), 0, 0); // Bool False
    // field 7 = signatories : [PubKeyHash bare]
    ListD sigs = assertInstanceOf(ListD.class, txInfo.fields().get(7));
    assertEquals(1, sigs.items().size());
    assertBytes(sigs.items().get(0), SIGNER);
  }

  @Test
  void v2ContextShapeAndReferenceInputs() {
    // Add a reference input to exercise V2 field 1.
    Transaction base = spendingTx();
    Transaction tx =
        new Transaction(
            filled(32, 0x01),
            base.inputs(),
            base.outputs(),
            base.fee(),
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            base.requiredSigners(),
            base.validityInterval(),
            MultiAsset.EMPTY,
            List.of(new Transaction.Input(filled(32, 0x55), 1)), // reference input
            -1,
            -1,
            List.of(),
            List.of());
    Map<Transaction.Input, UtxoEntry> utxo =
        Map.of(
            new Transaction.Input(IN_TXID, 0),
                new UtxoEntry(1000, Credential.scriptHash(filled(28, 0xEE)), MultiAsset.EMPTY),
            new Transaction.Input(filled(32, 0x55), 1),
                new UtxoEntry(500, Credential.keyHash(filled(28, 0x66)), MultiAsset.EMPTY));

    Constr sc =
        constr(
            parse(
                ScriptContextBuilder.buildContext(
                    WitnessSet.PlutusScript.Language.V2,
                    spendRedeemer(),
                    tx,
                    spendWitness(),
                    utxo)),
            0,
            2);
    Constr txInfo = constr(sc.fields().get(0), 0, 12); // V2 TxInfo: 12 fields
    // field 0 = inputs (1 TxInInfo), field 1 = referenceInputs (1 TxInInfo)
    assertEquals(1, assertInstanceOf(ListD.class, txInfo.fields().get(0)).items().size());
    ListD refs = assertInstanceOf(ListD.class, txInfo.fields().get(1));
    assertEquals(1, refs.items().size());
    // TxInInfo = Constr 0 [TxOutRef, TxOut]; TxOut V2 = Constr 0 [addr, value, datum, refScript]
    // (4)
    Constr refIn = constr(refs.items().get(0), 0, 2);
    constr(refIn.fields().get(1), 0, 4); // V2 TxOut has 4 fields
    // field 10 = data : MAP (V2); field 11 = id : V2 TxId = Constr 0 [B] (V3 made TxId bare — the
    // V3 ledger-API redesign, CIP-0069 era; V1/V2 wrap via makeIsDataIndexed ''TxId).
    assertInstanceOf(MapD.class, txInfo.fields().get(10));
    Constr id = constr(txInfo.fields().get(11), 0, 1);
    assertBytes(id.fields().get(0), filled(32, 0x01));
  }

  @Test
  void v3ContextShapeAndSingleArgScriptInfo() {
    Constr sc =
        constr(
            parse(
                ScriptContextBuilder.buildContext(
                    WitnessSet.PlutusScript.Language.V3,
                    spendRedeemer(),
                    spendingTx(),
                    spendWitness(),
                    spendUtxo())),
            0,
            3); // V3 ScriptContext = Constr 0 [TxInfo, Redeemer, ScriptInfo]
    Constr txInfo = constr(sc.fields().get(0), 0, 16); // V3 TxInfo: 16 fields
    assertInt(txInfo.fields().get(3), 100); // fee is bare Lovelace (Integer) in V3
    assertBytes(txInfo.fields().get(11), filled(32, 0x01)); // id bare
    // field 14/15 = Maybe currentTreasuryAmount / treasuryDonation = Nothing (Constr 1)
    constr(txInfo.fields().get(14), 1, 0);
    constr(txInfo.fields().get(15), 1, 0);
    // middle field = the redeemer Data (bare)
    assertInt(sc.fields().get(1), 7);
    // ScriptInfo = SpendingScript = Constr 1 [TxOutRef, Maybe Datum]
    Constr scriptInfo = constr(sc.fields().get(2), 1, 2);
    constr(scriptInfo.fields().get(0), 0, 2); // TxOutRef
    // spendUtxo's entry has NO datum, so the Maybe Datum is Nothing — matching cardano-ledger's
    // getBabbageSpendingDatum (inlineDatum <|> witnessByHash; Nothing only when the output carries
    // no datum at all). The earlier Just(42) came from bean's non-node-faithful single-datum
    // fallback (now removed). The Just-for-inline and Just-for-hash cases are covered by
    // Regression_phase2_v3_spending_inline_datum.
    constr(scriptInfo.fields().get(1), 1, 0); // Nothing
  }

  @Test
  void mintAdaQuirkDiffersV2VsV3() {
    // mint policy P, asset N, qty 5
    AssetId asset = new AssetId(filled(28, 0x77), new byte[] {0x4e});
    MultiAsset mint = new MultiAsset(Map.of(asset, BigInteger.valueOf(5)));
    Transaction base = spendingTx();
    Transaction tx =
        new Transaction(
            filled(32, 0x01),
            base.inputs(),
            base.outputs(),
            base.fee(),
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            base.requiredSigners(),
            base.validityInterval(),
            mint);
    WitnessSet.Redeemer mintRedeemer =
        new WitnessSet.Redeemer(WitnessSet.Redeemer.Tag.MINT, 0, new byte[0], REDEEMER, 1000, 1000);

    // V2 mint field (index 4) carries a leading "" -> { "" -> 0 } ada entry, then the asset.
    Constr v2 =
        constr(
            parse(
                ScriptContextBuilder.buildContext(
                    WitnessSet.PlutusScript.Language.V2,
                    mintRedeemer,
                    tx,
                    spendWitness(),
                    spendUtxo())),
            0,
            2);
    MapD v2mint = assertInstanceOf(MapD.class, constr(v2.fields().get(0), 0, 12).fields().get(4));
    assertEquals(2, v2mint.pairs().size(), "V2 mint = ada entry + asset");
    assertBytes(v2mint.pairs().get(0)[0], new byte[0]); // ada policy first

    // V3 mint has NO ada entry — just the asset.
    Constr v3 =
        constr(
            parse(
                ScriptContextBuilder.buildContext(
                    WitnessSet.PlutusScript.Language.V3,
                    mintRedeemer,
                    tx,
                    spendWitness(),
                    spendUtxo())),
            0,
            3);
    MapD v3mint = assertInstanceOf(MapD.class, constr(v3.fields().get(0), 0, 16).fields().get(4));
    assertEquals(1, v3mint.pairs().size(), "V3 mint = asset only, no ada entry");
    assertBytes(v3mint.pairs().get(0)[0], filled(28, 0x77)); // the policy id
  }

  @Test
  void v1WithdrawalsAreKeyBeforeScriptAssocList() {
    // V1 field 5 = txInfoWdrl :: [(StakingCredential, Integer)] (assoc LIST of Constr-0 tuples).
    ListD wdrl =
        assertInstanceOf(
            ListD.class, txInfoOf(WitnessSet.PlutusScript.Language.V1, 10).fields().get(5));
    assertEquals(2, wdrl.items().size());
    // entry 0 = the KEY credential — V1/V2 sort by the Plutus StakingCredential Ord
    // (PubKeyCredential before ScriptCredential), so key-hash before script-hash (verified vs the
    // cardano-ledger translation golden in TranslationGoldenTest).
    Constr t0 = constr(wdrl.items().get(0), 0, 2); // (StakingCredential, Integer)
    Constr cred0 =
        constr(constr(t0.fields().get(0), 0, 1).fields().get(0), 0, 1); // StakingHash[Key]
    assertBytes(cred0.fields().get(0), WDRL_KEY_HASH);
    assertInt(t0.fields().get(1), 111);
    // entry 1 = the SCRIPT credential.
    Constr t1 = constr(wdrl.items().get(1), 0, 2);
    Constr cred1 =
        constr(constr(t1.fields().get(0), 0, 1).fields().get(0), 1, 1); // StakingHash[Script]
    assertBytes(cred1.fields().get(0), WDRL_SCRIPT_HASH);
    assertInt(t1.fields().get(1), 222);
  }

  @Test
  void v2WithdrawalsAreStakingHashKeyedMap() {
    // V2 field 6 = txInfoWdrl :: Map StakingCredential Integer (key = StakingHash cred).
    MapD wdrl =
        assertInstanceOf(
            MapD.class, txInfoOf(WitnessSet.PlutusScript.Language.V2, 12).fields().get(6));
    assertEquals(2, wdrl.pairs().size());
    // pair 0 = key credential first (Plutus StakingCredential Ord — verified vs golden).
    assertBytes(
        constr(constr(wdrl.pairs().get(0)[0], 0, 1).fields().get(0), 0, 1).fields().get(0),
        WDRL_KEY_HASH);
    assertInt(wdrl.pairs().get(0)[1], 111);
    // pair 1 = script credential.
    assertBytes(
        constr(constr(wdrl.pairs().get(1)[0], 0, 1).fields().get(0), 1, 1).fields().get(0),
        WDRL_SCRIPT_HASH);
    assertInt(wdrl.pairs().get(1)[1], 222);
  }

  @Test
  void v3WithdrawalsAreBareCredentialKeyedMap() {
    // V3 field 6 = txInfoWdrl :: Map Credential Lovelace (key = bare Credential, no StakingHash).
    MapD wdrl =
        assertInstanceOf(
            MapD.class, txInfoOf(WitnessSet.PlutusScript.Language.V3, 16).fields().get(6));
    assertEquals(2, wdrl.pairs().size());
    // V3 wdrl preserves the ledger `Map RewardAccount` order = ledger `Credential` Ord
    // (ScriptHashObj < KeyHashObj, i.e. SCRIPT-first), unlike V1/V2 which re-sort to the Plutus
    // StakingCredential Ord (key-first). cardano-ledger master:
    // `transTxBodyWithdrawals = transMap … = unsafeFromList . map … . Map.toList` over the ledger
    // map. So pair 0 = script credential (Constr 1 [hash]).
    assertBytes(constr(wdrl.pairs().get(0)[0], 1, 1).fields().get(0), WDRL_SCRIPT_HASH);
    assertInt(wdrl.pairs().get(0)[1], 222);
    // pair 1 = key credential (Constr 0 [hash] directly — no StakingHash wrapper).
    assertBytes(constr(wdrl.pairs().get(1)[0], 0, 1).fields().get(0), WDRL_KEY_HASH);
    assertInt(wdrl.pairs().get(1)[1], 111);
  }

  @Test
  void v3TxCertsCoverEveryConstructorInOrder() {
    Constr txInfo =
        constr(
            scriptContextOf(WitnessSet.PlutusScript.Language.V3, spendRedeemer(), certTx(), 3)
                .fields()
                .get(0),
            0,
            16);
    ListD txCerts =
        assertInstanceOf(ListD.class, txInfo.fields().get(5)); // V3 field 5 = txInfoTxCerts
    assertEquals(12, txCerts.items().size());

    // 0: RegStaking key, Just 2_000_000
    Constr c0 = constr(txCerts.items().get(0), 0, 2);
    constr(c0.fields().get(0), 0, 1); // PubKeyCredential
    assertInt(constr(c0.fields().get(1), 0, 1).fields().get(0), 2_000_000); // Just deposit
    // 1: UnRegStaking key, Nothing
    Constr c1 = constr(txCerts.items().get(1), 1, 2);
    constr(c1.fields().get(1), 1, 0); // Nothing
    // 2: DelegStaking key, DelegStake(pool)
    Constr c2 = constr(txCerts.items().get(2), 2, 2);
    assertBytes(constr(c2.fields().get(1), 0, 1).fields().get(0), POOL_ID); // Delegatee.Stake
    // 3: DelegStaking script, DelegVote(AlwaysAbstain)
    Constr c3 = constr(txCerts.items().get(3), 2, 2);
    constr(c3.fields().get(0), 1, 1); // ScriptCredential
    constr(constr(c3.fields().get(1), 1, 1).fields().get(0), 1, 0); // Vote -> DRep.AlwaysAbstain
    // 4: RegDeleg key, DelegStakeVote(pool, DRep.Cred), deposit 3
    Constr c4 = constr(txCerts.items().get(4), 3, 3);
    Constr d4 = constr(c4.fields().get(1), 2, 2); // Delegatee.StakeVote
    assertBytes(d4.fields().get(0), POOL_ID);
    constr(constr(d4.fields().get(1), 0, 1).fields().get(0), 0, 1); // DRep.Cred -> PubKeyCredential
    assertInt(c4.fields().get(2), 3);
    // 5: RegDRep script, deposit 500
    Constr c5 = constr(txCerts.items().get(5), 4, 2);
    assertInt(c5.fields().get(1), 500);
    // 6: UpdateDRep key
    constr(txCerts.items().get(6), 5, 1);
    // 7: UnRegDRep key, refund 500
    assertInt(constr(txCerts.items().get(7), 6, 2).fields().get(1), 500);
    // 8: PoolRegister(poolId, vrf)
    Constr c8 = constr(txCerts.items().get(8), 7, 2);
    assertBytes(c8.fields().get(0), POOL_ID);
    assertBytes(c8.fields().get(1), VRF_HASH);
    // 9: PoolRetire(pool, epoch 42)
    Constr c9 = constr(txCerts.items().get(9), 8, 2);
    assertBytes(c9.fields().get(0), POOL_ID);
    assertInt(c9.fields().get(1), 42);
    // 10: AuthHotCommittee(cold, hot)
    constr(txCerts.items().get(10), 9, 2);
    // 11: ResignColdCommittee(cold)
    constr(txCerts.items().get(11), 10, 1);
  }

  @Test
  void v3CertifyingScriptInfoSelectsCertByIndex() {
    // A Certifying redeemer at index 4 must inject certs[4] (the RegDeleg = TxCert ctor 3).
    WitnessSet.Redeemer certRedeemer =
        new WitnessSet.Redeemer(WitnessSet.Redeemer.Tag.CERT, 4, new byte[0], REDEEMER, 1000, 1000);
    Constr sc = scriptContextOf(WitnessSet.PlutusScript.Language.V3, certRedeemer, certTx(), 3);
    // ScriptInfo (3rd field) = CertifyingScript = Constr 3 [Integer idx, TxCert].
    Constr scriptInfo = constr(sc.fields().get(2), 3, 2);
    assertInt(scriptInfo.fields().get(0), 4);
    constr(scriptInfo.fields().get(1), 3, 3); // certs[4] = RegDeleg (ctor 3, 3 fields)
  }

  @Test
  void redeemersMapOrdersByTagThenIndexV2AndV3() {
    // mint asset (policy 0x77) so the Minting purpose resolves to a real policy id.
    AssetId asset = new AssetId(filled(28, 0x77), new byte[] {0x4e});
    MultiAsset mint = new MultiAsset(Map.of(asset, BigInteger.valueOf(5)));
    Transaction base = spendingTx();
    Transaction tx =
        new Transaction(
            filled(32, 0x01),
            base.inputs(),
            base.outputs(),
            base.fee(),
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            base.requiredSigners(),
            base.validityInterval(),
            mint);
    byte[] mintRedeemerData = Builtins.encodeCborInteger(BigInteger.valueOf(9));
    // Supplied MINT-first; the builder must re-sort to SPEND (tag 0) before MINT (tag 1).
    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(DATUM),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.MINT, 0, new byte[0], mintRedeemerData, 1000, 1000),
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.SPEND, 0, new byte[0], REDEEMER, 1000, 1000)));
    WitnessSet.Redeemer spendR = ws.redeemers().get(1);

    // V3 field 9 = txInfoRedeemers (Map ScriptPurpose Redeemer).
    Constr v3 =
        constr(
            parse(
                ScriptContextBuilder.buildContext(
                    WitnessSet.PlutusScript.Language.V3, spendR, tx, ws, spendUtxo())),
            0,
            3);
    MapD r3 = assertInstanceOf(MapD.class, constr(v3.fields().get(0), 0, 16).fields().get(9));
    assertEquals(2, r3.pairs().size());
    constr(constr(r3.pairs().get(0)[0], 1, 1).fields().get(0), 0, 2); // Spending [TxOutRef] first
    assertInt(r3.pairs().get(0)[1], 7); // spend redeemer Data
    assertBytes(
        constr(r3.pairs().get(1)[0], 0, 1).fields().get(0), filled(28, 0x77)); // Minting [CS]
    assertInt(r3.pairs().get(1)[1], 9); // mint redeemer Data

    // V2 field 9 = txInfoRedeemers (same ordering; V1/V2 ScriptPurpose key).
    Constr v2 =
        constr(
            parse(
                ScriptContextBuilder.buildContext(
                    WitnessSet.PlutusScript.Language.V2, spendR, tx, ws, spendUtxo())),
            0,
            2);
    MapD r2 = assertInstanceOf(MapD.class, constr(v2.fields().get(0), 0, 12).fields().get(9));
    assertEquals(2, r2.pairs().size());
    constr(r2.pairs().get(0)[0], 1, 1); // Spending first
    constr(r2.pairs().get(1)[0], 0, 1); // Minting second
    assertInt(r2.pairs().get(1)[1], 9);
  }

  @Test
  void v3VotingAndProposingRedeemerPurposes() {
    byte[] drepHash = filled(28, 0x33);
    byte[] keyAcct = filled(29, 0xE1);
    Governance.Voter voter = new Governance.Voter(Governance.Role.DREP_KEY, drepHash);
    Map<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> votes =
        Map.of(voter, Map.of(new Governance.GovActionId(filled(32, 0xAA), 0), Governance.Vote.YES));
    Governance.ProposalProcedure proposal =
        new Governance.ProposalProcedure(500, keyAcct, new Governance.GovAction.InfoAction());
    Transaction base = spendingTx();
    Transaction tx =
        new Transaction(
            filled(32, 0x01),
            base.inputs(),
            base.outputs(),
            base.fee(),
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            base.requiredSigners(),
            base.validityInterval(),
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            true,
            new Governance.TxGovernance(List.of(proposal), votes));
    // A VOTE redeemer (index 0) and a PROPOSE redeemer (index 0); the builder re-sorts VOTE(4) <
    // PROPOSE(5).
    WitnessSet ws =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.PROPOSE, 0, new byte[0], REDEEMER, 1000, 1000),
                new WitnessSet.Redeemer(
                    WitnessSet.Redeemer.Tag.VOTE, 0, new byte[0], REDEEMER, 1000, 1000)));
    WitnessSet.Redeemer voteR = ws.redeemers().get(1);

    Constr scriptCtx =
        constr(
            parse(
                ScriptContextBuilder.buildContext(
                    WitnessSet.PlutusScript.Language.V3, voteR, tx, ws, spendUtxo())),
            0,
            3);
    Constr txInfo = constr(scriptCtx.fields().get(0), 0, 16);
    MapD r3 = assertInstanceOf(MapD.class, txInfo.fields().get(9)); // V3 redeemers
    assertEquals(2, r3.pairs().size());
    // VOTE (tag 4) sorts before PROPOSE (tag 5).
    Constr voting = constr(r3.pairs().get(0)[0], 4, 1); // Voting [Voter]
    Constr plutusVoter = constr(voting.fields().get(0), 1, 1); // DRepVoter
    assertBytes(constr(plutusVoter.fields().get(0), 0, 1).fields().get(0), drepHash); // PubKeyCred
    Constr proposing = constr(r3.pairs().get(1)[0], 5, 2); // Proposing [idx, ProposalProcedure]
    assertInt(proposing.fields().get(0), 0);
    Constr pp = constr(proposing.fields().get(1), 0, 3); // ProposalProcedure
    assertInt(pp.fields().get(0), 500); // deposit
    constr(pp.fields().get(2), 6, 0); // InfoAction
  }

  @Test
  void v3VotesMapOrdersByVoterThenGovActionId() {
    Governance.Voter ccKey = new Governance.Voter(Governance.Role.CC_HOT_KEY, filled(28, 0x11));
    Governance.Voter ccScript =
        new Governance.Voter(Governance.Role.CC_HOT_SCRIPT, filled(28, 0x22));
    Governance.Voter drepKey = new Governance.Voter(Governance.Role.DREP_KEY, filled(28, 0x33));
    Governance.Voter pool = new Governance.Voter(Governance.Role.POOL_KEY, filled(28, 0x44));
    Governance.GovActionId idA = new Governance.GovActionId(filled(32, 0xAA), 0);
    Governance.GovActionId idB = new Governance.GovActionId(filled(32, 0xBB), 1);

    // Map.of has no defined order; the encoder must impose Voter Ord (outer) + GovActionId Ord
    // (inner). Within CommitteeVoter, the SCRIPT credential sorts before the KEY credential.
    Map<Governance.Voter, Map<Governance.GovActionId, Governance.Vote>> votes =
        Map.of(
            pool, Map.of(idA, Governance.Vote.ABSTAIN),
            drepKey, Map.of(idB, Governance.Vote.YES, idA, Governance.Vote.NO),
            ccKey, Map.of(idA, Governance.Vote.YES),
            ccScript, Map.of(idA, Governance.Vote.NO));
    Governance.TxGovernance gov = new Governance.TxGovernance(List.of(), votes);
    Transaction base = spendingTx();
    Transaction tx =
        new Transaction(
            filled(32, 0x01),
            base.inputs(),
            base.outputs(),
            base.fee(),
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            base.requiredSigners(),
            base.validityInterval(),
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            false,
            gov);

    Constr txInfo =
        constr(
            scriptContextOf(WitnessSet.PlutusScript.Language.V3, spendRedeemer(), tx, 3)
                .fields()
                .get(0),
            0,
            16);
    MapD v = assertInstanceOf(MapD.class, txInfo.fields().get(12)); // V3 field 12 = txInfoVotes
    assertEquals(4, v.pairs().size());
    // outer order: Committee(script 0x22) < Committee(key 0x11) < DRep(key 0x33) < StakePool(0x44).
    assertBytes(
        constr(constr(v.pairs().get(0)[0], 0, 1).fields().get(0), 1, 1).fields().get(0),
        filled(28, 0x22)); // Committee, ScriptCredential
    assertBytes(
        constr(constr(v.pairs().get(1)[0], 0, 1).fields().get(0), 0, 1).fields().get(0),
        filled(28, 0x11)); // Committee, PubKeyCredential
    Constr drepVoter = constr(v.pairs().get(2)[0], 1, 1); // DRepVoter
    assertBytes(constr(drepVoter.fields().get(0), 0, 1).fields().get(0), filled(28, 0x33));
    assertBytes(constr(v.pairs().get(3)[0], 2, 1).fields().get(0), filled(28, 0x44)); // StakePool

    // DRep's inner map: idA (AA,0) sorts before idB (BB,1); votes NO then YES.
    MapD inner = assertInstanceOf(MapD.class, v.pairs().get(2)[1]);
    assertEquals(2, inner.pairs().size());
    Constr gaid0 = constr(inner.pairs().get(0)[0], 0, 2); // GovActionId [TxId, idx]
    assertBytes(gaid0.fields().get(0), filled(32, 0xAA));
    assertInt(gaid0.fields().get(1), 0);
    constr(inner.pairs().get(0)[1], 0, 0); // Vote NO
    assertBytes(constr(inner.pairs().get(1)[0], 0, 2).fields().get(0), filled(32, 0xBB));
    constr(inner.pairs().get(1)[1], 1, 0); // Vote YES

    // StakePool's inner map: idA -> Abstain.
    MapD poolInner = assertInstanceOf(MapD.class, v.pairs().get(3)[1]);
    constr(poolInner.pairs().get(0)[1], 2, 0); // Vote Abstain
  }

  @Test
  void v3ProposalProceduresCoverGovernanceActionArms() {
    byte[] keyAcct = filled(29, 0xE1); // key-credential reward account (header bit 4 clear)
    byte[] scriptHash = filled(28, 0x55);
    byte[] removedCold = filled(28, 0x66);
    byte[] addedCold = filled(28, 0x77);
    // protocol_param_update {0: 12345} (minFeeA = coin) — a one-scalar ChangedParameters.
    byte[] ppUpdate = new byte[] {(byte) 0xA1, 0x00, 0x19, 0x30, 0x39};

    List<Governance.ProposalProcedure> proposals =
        List.of(
            new Governance.ProposalProcedure(
                500_000_000,
                keyAcct,
                new Governance.GovAction.ParameterChange(
                    Optional.empty(), ppUpdate, Optional.empty())),
            new Governance.ProposalProcedure(
                111,
                keyAcct,
                new Governance.GovAction.TreasuryWithdrawals(
                    List.of(keyAcct), List.of(777L), 777, Optional.empty())),
            new Governance.ProposalProcedure(
                222,
                keyAcct,
                new Governance.GovAction.UpdateCommittee(
                    Optional.empty(),
                    List.of(Credential.scriptHash(removedCold)),
                    List.of(new Governance.CommitteeMember(Credential.keyHash(addedCold), 50)),
                    new Governance.UnitInterval(BigInteger.ONE, BigInteger.TWO))),
            new Governance.ProposalProcedure(
                333,
                keyAcct,
                new Governance.GovAction.NewConstitution(
                    Optional.empty(), Optional.of(scriptHash))),
            new Governance.ProposalProcedure(444, keyAcct, new Governance.GovAction.InfoAction()),
            new Governance.ProposalProcedure(
                555,
                keyAcct,
                new Governance.GovAction.HardForkInitiation(
                    Optional.empty(), new Governance.ProtocolVersion(11, 0))),
            new Governance.ProposalProcedure(
                666, keyAcct, new Governance.GovAction.NoConfidence(Optional.empty())));

    Transaction base = spendingTx();
    Transaction tx =
        new Transaction(
            filled(32, 0x01),
            base.inputs(),
            base.outputs(),
            base.fee(),
            0,
            0,
            Certificates.NONE,
            Transaction.Collateral.NONE,
            base.requiredSigners(),
            base.validityInterval(),
            MultiAsset.EMPTY,
            List.of(),
            -1,
            -1,
            List.of(),
            List.of(),
            List.of(),
            true,
            new Governance.TxGovernance(proposals, Map.of()));

    Constr txInfo =
        constr(
            scriptContextOf(WitnessSet.PlutusScript.Language.V3, spendRedeemer(), tx, 3)
                .fields()
                .get(0),
            0,
            16);
    ListD props = assertInstanceOf(ListD.class, txInfo.fields().get(13)); // V3 field 13
    assertEquals(7, props.items().size());

    // 0: ParameterChange = Constr 0 [Nothing, ChangedParameters(Map), Nothing]; ProposalProcedure
    //    = Constr 0 [deposit(I), returnAddr(PubKeyCredential), govAction].
    Constr pc = constr(props.items().get(0), 0, 3);
    assertInt(pc.fields().get(0), 500_000_000);
    assertBytes(
        constr(pc.fields().get(1), 0, 1).fields().get(0), filled(28, 0xE1)); // returnAddr key
    Constr paramChange = constr(pc.fields().get(2), 0, 3);
    constr(paramChange.fields().get(0), 1, 0); // prev: Maybe Nothing
    MapD changed = assertInstanceOf(MapD.class, paramChange.fields().get(1)); // bare param map
    assertEquals(1, changed.pairs().size());
    assertInt(changed.pairs().get(0)[0], 0); // tag 0
    assertInt(changed.pairs().get(0)[1], 12345); // minFeeA value
    constr(paramChange.fields().get(2), 1, 0); // guardrail: Maybe Nothing

    // 1: TreasuryWithdrawals = Constr 2 [Map Credential Lovelace, Nothing].
    Constr tw = constr(constr(props.items().get(1), 0, 3).fields().get(2), 2, 2);
    MapD wmap = assertInstanceOf(MapD.class, tw.fields().get(0));
    assertBytes(constr(wmap.pairs().get(0)[0], 0, 1).fields().get(0), filled(28, 0xE1));
    assertInt(wmap.pairs().get(0)[1], 777);
    constr(tw.fields().get(1), 1, 0); // guardrail Nothing

    // 2: UpdateCommittee = Constr 4 [Nothing, [removed cold], {added cold => epoch}, quorum].
    Constr uc = constr(constr(props.items().get(2), 0, 3).fields().get(2), 4, 4);
    constr(uc.fields().get(0), 1, 0); // prev Nothing
    ListD removed = assertInstanceOf(ListD.class, uc.fields().get(1));
    assertBytes(
        constr(removed.items().get(0), 1, 1).fields().get(0), removedCold); // ScriptCredential
    MapD added = assertInstanceOf(MapD.class, uc.fields().get(2));
    assertBytes(
        constr(added.pairs().get(0)[0], 0, 1).fields().get(0), addedCold); // PubKeyCredential
    assertInt(added.pairs().get(0)[1], 50); // epoch
    Constr quorum = constr(uc.fields().get(3), 0, 2); // Rational tuple Constr 0 [num, den]
    assertInt(quorum.fields().get(0), 1);
    assertInt(quorum.fields().get(1), 2);

    // 3: NewConstitution = Constr 5 [Nothing, Constitution(Constr 0 [Just scriptHash])].
    Constr nc = constr(constr(props.items().get(3), 0, 3).fields().get(2), 5, 2);
    Constr constitution = constr(nc.fields().get(1), 0, 1);
    assertBytes(
        constr(constitution.fields().get(0), 0, 1).fields().get(0), scriptHash); // Just hash

    // 4: InfoAction = Constr 6 [].
    constr(constr(props.items().get(4), 0, 3).fields().get(2), 6, 0);

    // 5: HardForkInitiation = Constr 1 [Nothing, ProtocolVersion(Constr 0 [I major, I minor])].
    Constr hf = constr(constr(props.items().get(5), 0, 3).fields().get(2), 1, 2);
    constr(hf.fields().get(0), 1, 0); // prev Nothing
    Constr pv = constr(hf.fields().get(1), 0, 2);
    assertInt(pv.fields().get(0), 11); // major
    assertInt(pv.fields().get(1), 0); // minor

    // 6: NoConfidence = Constr 3 [Nothing].
    Constr noConf = constr(constr(props.items().get(6), 0, 3).fields().get(2), 3, 1);
    constr(noConf.fields().get(0), 1, 0); // prev Nothing
  }

  @Test
  void callingConventionArgCounts() {
    UplcAst.Program prog =
        new UplcAst.Program(
            new UplcAst.Version(1, 0, 0), new UplcAst.Term.Constant(new UplcAst.Const.UnitValue()));

    // V1/V2 spending = 3 args: (((prog datum) redeemer) ctx)
    assertEquals(
        3,
        applyDepth(
            ScriptContextBuilder.apply(
                prog,
                WitnessSet.PlutusScript.Language.V1,
                spendRedeemer(),
                spendingTx(),
                spendWitness(),
                spendUtxo())));
    // V1/V2 minting = 2 args: ((prog redeemer) ctx)
    WitnessSet.Redeemer mintRedeemer =
        new WitnessSet.Redeemer(WitnessSet.Redeemer.Tag.MINT, 0, new byte[0], REDEEMER, 1000, 1000);
    Transaction base = spendingTx();
    Transaction mintTx =
        new Transaction(
            base.txId(),
            base.inputs(),
            base.outputs(),
            base.fee(),
            base.withdrawals(),
            base.donation(),
            base.certificates(),
            base.collateral(),
            base.requiredSigners(),
            base.validityInterval(),
            new MultiAsset(
                Map.of(new AssetId(filled(28, 0x77), new byte[] {0x01}), BigInteger.ONE)));
    WitnessSet mintWitness =
        new WitnessSet(
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(),
            List.of(DATUM),
            List.of(mintRedeemer));
    assertEquals(
        2,
        applyDepth(
            ScriptContextBuilder.apply(
                prog,
                WitnessSet.PlutusScript.Language.V2,
                mintRedeemer,
                mintTx,
                mintWitness,
                spendUtxo())));
    // V3 = 1 arg: (prog ctx)
    assertEquals(
        1,
        applyDepth(
            ScriptContextBuilder.apply(
                prog,
                WitnessSet.PlutusScript.Language.V3,
                spendRedeemer(),
                spendingTx(),
                spendWitness(),
                spendUtxo())));
  }

  /** Count the chain of {@code Apply} wrappers around the program term. */
  private static int applyDepth(UplcAst.Term t) {
    int depth = 0;
    while (t instanceof UplcAst.Term.Apply a) {
      depth++;
      t = a.function();
    }
    assertTrue(depth > 0, "expected at least one application");
    return depth;
  }
}
