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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.ledger.conway.Cert;
import com.zw3rk.bean.ledger.conway.Certificates;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.MultiAsset;
import com.zw3rk.bean.ledger.conway.ScriptContextBuilder;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import com.zw3rk.bean.ledger.conway.WitnessSet;
import java.lang.foreign.MemorySegment;
import java.util.List;
import java.util.Map;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Regression: the PlutusV1/V2 {@code txInfoDCert} field (and the {@code Certifying} {@code
 * ScriptPurpose}) used to be emitted EMPTY — {@code list([])} for the dcert list and a placeholder
 * {@code Constr 3 [Constr 0 []]} for the purpose. The node, however, translates the real Conway
 * certs into legacy {@code PlutusLedgerApi.V1.DCert}s ({@code transTxCertV1V2}), so any V1/V2
 * script tx carrying certificates saw a wrong context: a MINT/CERT validator that {@code
 * unConstrData}s / {@code headList}s the dcert list errored against bean's context while succeeding
 * against the node's.
 *
 * <p>Proven against preprod tx {@code
 * 645c8cf5945c6132700a71da784a8f431261a2b0bcd7b96e2e605a863761199f} (ImmutableDB chunk 3200) — a V2
 * multi-mint + delegation tx. Its two certificates are:
 *
 * <ol>
 *   <li>cert[0] (on-chain tag 0) — stake registration of the script credential {@code f968c7…d6d6c}
 *       → {@code DCertDelegRegKey (StakingHash (ScriptCredential f968c7…))} = {@code Constr 0
 *       [Constr 0 [Constr 1 [B]]]}.
 *   <li>cert[1] (on-chain tag 2) — stake delegation of that credential to pool {@code 99ebbc…f8cb}
 *       → {@code DCertDelegDelegate (StakingHash (ScriptCredential f968c7…)) (PubKeyHash 99ebbc…)}
 *       = {@code Constr 2 [Constr 0 [Constr 1 [B]], B]}.
 * </ol>
 *
 * The fifth redeemer is {@code tag=CERT index=1}, so its {@code Certifying} purpose carries the
 * cert[1] DCert (the delegation). The expected structure is read off the node oracle ({@code
 * ctxdump v2info}, captured in {@code /tmp/v2ctx-rca/node.shape}). The per-cert mapping is verified
 * against upstream cardano-ledger {@code transTxCertV1V2} / {@code Alonzo.transTxCertCommon}
 * (current master): a 1:1 translation, deposit/refund dropped, and Conway-only certs
 * (DRep/committee, vote-delegation, combined register+delegate) <b>unsupported</b> — the node
 * returns {@code Left CertificateNotSupported}, which bean mirrors by throwing.
 */
final class Regression_v1v2_txinfo_dcert {

  // The exact credential and pool from the target tx 645c8cf5… (preprod chunk 3200).
  private static final byte[] STAKE_SCRIPT =
      hex("f968c71f3ed887eb677529ab5eb2f2421c524a5af93b7004230d6d6c");
  private static final byte[] POOL_ID =
      hex("99ebbcff468e4f00be5246f21de5e2db0e8b38f8bc0a7801c658f8cb");
  private static final byte[] OWN_TXID = filled(32, 0x11);

  /** The target tx's two certs: stake registration, then delegation to a pool. */
  private static Certificates targetCerts() {
    Credential stake = Credential.scriptHash(STAKE_SCRIPT);
    return new Certificates(
        1,
        0,
        false,
        0,
        0,
        List.of(
            new Cert.RegStaking(stake, OptionalLong.empty()),
            new Cert.DelegStaking(stake, new Cert.Delegatee.Stake(POOL_ID))));
  }

  private static Transaction txWithCerts(Certificates certs) {
    return new Transaction(
        OWN_TXID,
        List.of(new Transaction.Input(OWN_TXID, 0)),
        List.of(),
        0,
        0,
        0,
        certs,
        Transaction.Collateral.NONE,
        List.of(),
        new Transaction.ValidityInterval(OptionalLong.empty(), OptionalLong.empty()),
        MultiAsset.EMPTY,
        List.of(),
        0,
        -1,
        List.of(),
        List.of());
  }

  private static WitnessSet wsWithCertRedeemer(int certIndex) {
    return new WitnessSet(
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        List.of(
            new WitnessSet.Redeemer(
                WitnessSet.Redeemer.Tag.CERT,
                certIndex,
                null,
                new byte[] {0x00},
                1_000_000,
                1_000_000)));
  }

  private static UtxoEntry ownInputEntry() {
    return new UtxoEntry(
        1000, Credential.keyHash(filled(28, 0x22)), null, MultiAsset.EMPTY, null, null, null, 0);
  }

  private static byte[] buildV2(Transaction tx, WitnessSet ws) {
    return ScriptContextBuilder.buildContext(
        WitnessSet.PlutusScript.Language.V2,
        ws.redeemers().getFirst(),
        tx,
        ws,
        Map.of(new Transaction.Input(OWN_TXID, 0), ownInputEntry()));
  }

  // ---- txInfoDCert (field 5 of the V2 TxInfo) ------------------------------

  /** Navigate ScriptContext → TxInfo (field 0) → dcert (field 5), as a decoded Plutus-Data tree. */
  private static Arr dcertList(byte[] ctx) {
    Constr scriptContext = (Constr) parse(ctx);
    Constr txInfo = (Constr) scriptContext.fields.get(0);
    return (Arr) txInfo.fields.get(5);
  }

  @Test
  void v2DcertListTranslatesRegThenDelegate() {
    Arr dcert = dcertList(buildV2(txWithCerts(targetCerts()), wsWithCertRedeemer(1)));
    assertEquals(2, dcert.elements.size(), "two on-chain certs → two legacy DCerts (1:1)");

    // dcert[0] = DCertDelegRegKey (StakingHash (ScriptCredential f968c7…)) = Constr 0 [Constr 0
    // [Constr 1 [B]]].
    Constr reg = assertInstanceOf(Constr.class, dcert.elements.get(0));
    assertEquals(0, reg.tag, "stake registration → DCertDelegRegKey (Constr 0)");
    Constr regStaking = (Constr) reg.fields.get(0); // StakingHash
    assertEquals(0, regStaking.tag, "StakingHash is Constr 0 [Credential]");
    Constr regCred = (Constr) regStaking.fields.get(0);
    assertEquals(1, regCred.tag, "the credential is a ScriptCredential (Constr 1)");

    // dcert[1] = DCertDelegDelegate (StakingHash (ScriptCredential f968c7…)) (PubKeyHash 99ebbc…)
    //          = Constr 2 [Constr 0 [Constr 1 [B]], B].
    Constr deleg = assertInstanceOf(Constr.class, dcert.elements.get(1));
    assertEquals(2, deleg.tag, "stake delegation → DCertDelegDelegate (Constr 2)");
    assertEquals(2, deleg.fields.size(), "DCertDelegDelegate carries [StakingCredential, pool]");
    Constr delegStaking = (Constr) deleg.fields.get(0);
    assertEquals(0, delegStaking.tag, "StakingHash is Constr 0 [Credential]");
    assertEquals(1, ((Constr) delegStaking.fields.get(0)).tag, "ScriptCredential (Constr 1)");
    assertInstanceOf(Bytes.class, deleg.fields.get(1), "pool id is a bare PubKeyHash (B)");
  }

  @Test
  void v2CertifyingPurposeCarriesIndexedDCert() {
    // The CERT redeemer at index 1 → its Certifying purpose (ScriptContext field 1) carries the
    // cert[1] DCert (DCertDelegDelegate, Constr 2) — like SPEND indexes an input.
    byte[] ctx = buildV2(txWithCerts(targetCerts()), wsWithCertRedeemer(1));
    Constr scriptContext = (Constr) parse(ctx);
    Constr purpose = (Constr) scriptContext.fields.get(1); // V1/V2 ScriptPurpose
    assertEquals(3, purpose.tag, "Certifying purpose is Constr 3 [DCert]");
    Constr dcert = (Constr) purpose.fields.get(0);
    assertEquals(2, dcert.tag, "the indexed cert (index 1) is the delegation → DCertDelegDelegate");
  }

  @Test
  void v2CertifyingPurposeAtIndexZeroIsTheRegistration() {
    // Index 0 picks the registration cert → DCertDelegRegKey (Constr 0).
    byte[] ctx = buildV2(txWithCerts(targetCerts()), wsWithCertRedeemer(0));
    Constr scriptContext = (Constr) parse(ctx);
    Constr purpose = (Constr) scriptContext.fields.get(1);
    assertEquals(3, purpose.tag, "Certifying purpose is Constr 3 [DCert]");
    assertEquals(0, ((Constr) purpose.fields.get(0)).tag, "index 0 → DCertDelegRegKey (Constr 0)");
  }

  // ---- Conway-only certs are unsupported (node: Left CertificateNotSupported) ----

  @Test
  void v2ThrowsOnDrepRegistration() {
    Certificates certs =
        new Certificates(
            0, 0, false, 0, 0, List.of(new Cert.RegDRep(Credential.keyHash(filled(28, 0x33)), 0)));
    assertThrows(
        IllegalStateException.class,
        () -> buildV2(txWithCerts(certs), wsWithCertRedeemer(0)),
        "a DRep registration has no legacy DCert — the node returns Left CertificateNotSupported");
  }

  @Test
  void v2ThrowsOnVoteDelegation() {
    Credential stake = Credential.keyHash(filled(28, 0x44));
    Certificates certs =
        new Certificates(
            0,
            0,
            false,
            0,
            0,
            List.of(
                new Cert.DelegStaking(
                    stake, new Cert.Delegatee.Vote(new Cert.DRep.AlwaysAbstain()))));
    assertThrows(
        IllegalStateException.class,
        () -> buildV2(txWithCerts(certs), wsWithCertRedeemer(0)),
        "vote-only delegation is not a legacy DCertDelegDelegate — the node errors");
  }

  @Test
  void v2ThrowsOnRegDeleg() {
    Credential stake = Credential.keyHash(filled(28, 0x55));
    Certificates certs =
        new Certificates(
            0,
            0,
            false,
            0,
            0,
            List.of(new Cert.RegDeleg(stake, new Cert.Delegatee.Stake(POOL_ID), 2_000_000)));
    assertThrows(
        IllegalStateException.class,
        () -> buildV2(txWithCerts(certs), wsWithCertRedeemer(0)),
        "combined register+delegate (RegDeleg) has no legacy DCert — the node errors");
  }

  // ---- PLT37-1: pre-Conway genesis-deleg and MIR map 1:1, in position ----

  @Test
  void v2DcertListHasGenesisAndMirAtPositions() {
    // [genesis-deleg, mir, registration] → [DCertGenesis (5), DCertMir (6), DCertDelegRegKey
    // (0)]: the 1:1 order Plutus V1/V2 Certifying purposes index into.
    Credential stake = Credential.scriptHash(STAKE_SCRIPT);
    Certificates certs =
        new Certificates(
            1,
            0,
            false,
            0,
            0,
            List.of(
                new Cert.GenesisDelegCert(),
                new Cert.MirCert(),
                new Cert.RegStaking(stake, OptionalLong.empty())));
    Arr dcert = dcertList(buildV2(txWithCerts(certs), wsWithCertRedeemer(0)));
    assertEquals(3, dcert.elements.size(), "three on-chain certs → three legacy DCerts (1:1)");
    Constr genesis = assertInstanceOf(Constr.class, dcert.elements.get(0));
    assertEquals(5, genesis.tag, "genesis_key_delegation → DCertGenesis (Constr 5)");
    assertEquals(0, genesis.fields.size(), "DCertGenesis carries no fields");
    Constr mir = assertInstanceOf(Constr.class, dcert.elements.get(1));
    assertEquals(6, mir.tag, "move_instantaneous_rewards → DCertMir (Constr 6)");
    assertEquals(0, mir.fields.size(), "DCertMir carries no fields");
    Constr reg = assertInstanceOf(Constr.class, dcert.elements.get(2));
    assertEquals(0, reg.tag, "the shifted registration is still DCertDelegRegKey (Constr 0)");
  }

  @Test
  void v2CertifyingPurposeAtIndexOneIsTheMir() {
    Credential stake = Credential.scriptHash(STAKE_SCRIPT);
    Certificates certs =
        new Certificates(
            1,
            0,
            false,
            0,
            0,
            List.of(
                new Cert.GenesisDelegCert(),
                new Cert.MirCert(),
                new Cert.RegStaking(stake, OptionalLong.empty())));
    byte[] ctx = buildV2(txWithCerts(certs), wsWithCertRedeemer(1));
    Constr scriptContext = (Constr) parse(ctx);
    Constr purpose = (Constr) scriptContext.fields.get(1);
    assertEquals(3, purpose.tag, "Certifying purpose is Constr 3 [DCert]");
    assertEquals(6, ((Constr) purpose.fields.get(0)).tag, "index 1 → DCertMir (Constr 6)");
  }

  // ---- supported pool certs map 1:1 ----------------------------------------

  @Test
  void v2PoolRegisterAndRetireMap() {
    byte[] vrf = filled(32, 0x66);
    Certificates certs =
        new Certificates(
            0,
            0,
            true,
            0,
            0,
            List.of(new Cert.PoolRegister(POOL_ID, vrf), new Cert.PoolRetire(POOL_ID, 350)));
    Arr dcert = dcertList(buildV2(txWithCerts(certs), wsWithCertRedeemer(0)));
    assertEquals(0 + 2, dcert.elements.size());
    Constr reg = (Constr) dcert.elements.get(0);
    assertEquals(3, reg.tag, "pool register → DCertPoolRegister (Constr 3)");
    assertEquals(2, reg.fields.size(), "[poolId, vrfKeyHash] as bare PubKeyHash");
    assertInstanceOf(Bytes.class, reg.fields.get(0));
    assertInstanceOf(Bytes.class, reg.fields.get(1));
    Constr retire = (Constr) dcert.elements.get(1);
    assertEquals(4, retire.tag, "pool retire → DCertPoolRetire (Constr 4)");
    assertInstanceOf(Bytes.class, retire.fields.get(0), "poolId is a bare PubKeyHash");
  }

  // ---- a minimal Plutus-Data CBOR walker (Constr / Arr / Bytes / Other) ----

  private record Constr(long tag, List<D> fields) implements D {}

  private record Arr(List<D> elements) implements D {}

  private record Bytes(int len) implements D {}

  private record Other() implements D {}

  private sealed interface D permits Constr, Arr, Bytes, Other {}

  private static D parse(byte[] cbor) {
    return parse(new CborReader(MemorySegment.ofArray(cbor)));
  }

  private static D parse(CborReader r) {
    int major = r.peekMajorType();
    if (major == 6) {
      long tag = r.readTag();
      if (tag == 2 || tag == 3) {
        r.readByteString();
        return new Other();
      }
      long ct = tag >= 1280 ? tag - 1280 + 7 : tag - 121;
      long n = r.readArrayHeader();
      var fields = new java.util.ArrayList<D>();
      if (n < 0) {
        while (!r.tryReadBreak()) {
          fields.add(parse(r));
        }
      } else {
        for (long i = 0; i < n; i++) {
          fields.add(parse(r));
        }
      }
      return new Constr(ct, fields);
    }
    if (major == 2) {
      return new Bytes(r.readByteString().byteSize() == 0 ? 0 : 1);
    }
    if (major == 4) {
      long n = r.readArrayHeader();
      var elems = new java.util.ArrayList<D>();
      if (n < 0) {
        while (!r.tryReadBreak()) {
          elems.add(parse(r));
        }
      } else {
        for (long i = 0; i < n; i++) {
          elems.add(parse(r));
        }
      }
      return new Arr(elems);
    }
    skip(r);
    return new Other();
  }

  private static void skip(CborReader r) {
    switch (r.peekMajorType()) {
      case 0, 1 -> r.readBigInteger();
      case 2 -> r.readByteString();
      case 4 -> {
        long n = r.readArrayHeader();
        if (n < 0) {
          while (!r.tryReadBreak()) {
            skip(r);
          }
        } else {
          for (long i = 0; i < n; i++) {
            skip(r);
          }
        }
      }
      case 5 -> {
        long n = r.readMapHeader();
        if (n < 0) {
          while (!r.tryReadBreak()) {
            skip(r);
            skip(r);
          }
        } else {
          for (long i = 0; i < n; i++) {
            skip(r);
            skip(r);
          }
        }
      }
      case 6 -> parse(r);
      default -> throw new IllegalStateException("unexpected CBOR major type " + r.peekMajorType());
    }
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    java.util.Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] hex(String s) {
    return java.util.HexFormat.of().parseHex(s);
  }
}
