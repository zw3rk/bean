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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.*;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.ConwayTx.DecodedTransaction;
import com.zw3rk.bean.testkit.cbordataset.CborNormalizer;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * The production encoders ({@link ConwayEncoders}) on hand-built bytes, no dataset byte. Positive:
 * a typed value, or a sample the production wire decoder accepts, comes out as the canonical bytes
 * written here by hand. Negative: a changed field changes the bytes; a non-canonical sample
 * (indefinite containers, non-minimal heads) comes out in the canonical form and not as the input,
 * so the encoder does not echo what it was given; an object that holds contradictory fields is
 * refused and not silently guessed.
 *
 * <p>Each sample is put in the smallest wrapper that reaches its decoder (the dataset wrappers of
 * {@link ConwayCborDatasetWrappers}), decoded by the production wire entry, and the typed object is
 * handed to the encoder; the dataset mapping table is not involved.
 */
class ConwayEncodersTest {

  private static final int PV = 11;
  private static final HexFormat HEX = HexFormat.of();

  private static byte[] fill(int b, int n) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] h28(int b) {
    return fill(b, 28);
  }

  private static byte[] h32(int b) {
    return fill(b, 32);
  }

  private static String hexOf(byte[] b) {
    return HEX.formatHex(b);
  }

  /** A definite array of {@code n} elements, whose bytes follow. */
  private static byte[] arr(int n, byte[]... parts) {
    return cat(new byte[] {(byte) (0x80 | n)}, cat(parts));
  }

  /** A credential {@code [kind, h28]}. */
  private static byte[] cred(int kind, int b) {
    return cat(hex("820" + kind), bstr(h28(b)));
  }

  private static DecodedTransaction decode(byte[] tx) {
    return ConwayTx.decodeTransaction(tx, PV);
  }

  private static <T> T only(List<T> items, String what) {
    assertEquals(1, items.size(), "expected one " + what);
    return items.get(0);
  }

  // ---- the wrappers of the dataset, decoded by the production wire entry ---------------------

  private static byte[] reencodeInput(byte[] sample) {
    DecodedTransaction t = decode(txWithBody(bodyWithInput(sample)));
    return ConwayEncoders.transactionInput(only(t.body().inputs(), "input"));
  }

  private static byte[] reencodeDRep(byte[] sample) {
    DecodedTransaction t =
        decode(
            txWithBody(bodyWith(4, list1(cat(hex("830982"), hex("00581c"), zeros(28), sample)))));
    Cert.DelegStaking d = (Cert.DelegStaking) only(t.body().certificates().certs(), "certificate");
    return ConwayEncoders.drep(((Cert.Delegatee.Vote) d.delegatee()).drep());
  }

  private static byte[] reencodeVote(byte[] sample) {
    DecodedTransaction t =
        decode(
            txWithBody(
                bodyWith(
                    19,
                    cat(
                        hex("a1"),
                        keyCredential(),
                        hex("a1"),
                        cat(hex("825820"), zeros(32), hex("00")),
                        sample))));
    Governance.TxGovernance gov = t.body().governance();
    Governance.Voter voter = only(List.copyOf(gov.votes().keySet()), "voter");
    Map<Governance.GovActionId, Governance.Vote> votes = gov.votes().get(voter);
    Governance.GovActionId action = only(List.copyOf(votes.keySet()), "action");
    Cert.Anchor anchor = gov.voteAnchors().getOrDefault(voter, Map.of()).get(action);
    return ConwayEncoders.votingProcedure(votes.get(action), anchor);
  }

  private static byte[] reencodeDatum(byte[] sample) {
    DecodedTransaction t = decode(txWithBody(bodyWithOutput(cat(hex("a300581d60"), h28(0), hex("010002"), sample))));
    return ConwayEncoders.datumOption(only(t.body().outputs(), "output").datum());
  }

  private static byte[] reencodeRedeemer(byte[] sample) {
    DecodedTransaction t = decode(tx(MIN_BODY, cat(hex("a10581"), sample), hex("f6")));
    return ConwayEncoders.redeemer(only(t.witnessSet().redeemers(), "redeemer"));
  }

  private static byte[] reencodeScript(byte[] sample) {
    DecodedTransaction t =
        decode(txWithBody(bodyWithOutput(cat(hex("a300581d60"), h28(0), hex("010003"), cborInCbor(sample)))));
    return ConwayEncoders.referenceScript(only(t.body().outputs(), "output"));
  }

  private static byte[] reencodeCert(byte[] sample) {
    DecodedTransaction t = decode(txWithBody(bodyWith(4, list1(sample))));
    return ConwayEncoders.certificate(only(t.body().certificates().certs(), "certificate"));
  }

  // ---- transaction_input --------------------------------------------------------------------

  @Test
  void aTransactionInputIsWrittenFromItsFields() {
    byte[] got = ConwayEncoders.transactionInput(new Transaction.Input(h32(0x11), 300));
    assertEquals("82" + "5820" + hexOf(h32(0x11)) + "19012c", hexOf(got));
  }

  @Test
  void aChangedInputFieldChangesTheBytes() {
    byte[] a = ConwayEncoders.transactionInput(new Transaction.Input(h32(0x11), 3));
    byte[] otherIndex = ConwayEncoders.transactionInput(new Transaction.Input(h32(0x11), 4));
    byte[] otherId = ConwayEncoders.transactionInput(new Transaction.Input(h32(0x12), 3));
    assertFalse(Arrays.equals(a, otherIndex));
    assertFalse(Arrays.equals(a, otherId));
  }

  @Test
  void anIndefiniteInputComesOutDefiniteNotAsTheInput() {
    byte[] indefinite = cat(hex("9f"), bstr(h32(0x11)), hex("1903e8"), hex("ff"));
    byte[] got = reencodeInput(indefinite);
    assertEquals("82" + "5820" + hexOf(h32(0x11)) + "1903e8", hexOf(got));
    assertFalse(Arrays.equals(indefinite, got), "the sample's bytes must not be echoed");
  }

  @Test
  void aShortTransactionIdIsTheDecodersRefusalNotSomethingToEncode() {
    assertThrows(
        RuntimeException.class,
        () -> reencodeInput(cat(hex("8258"), hex("1f"), fill(0x39, 31), hex("03"))));
  }

  // ---- drep ---------------------------------------------------------------------------------

  @Test
  void aDRepIsWrittenFromItsConstructor() {
    assertEquals("8102", hexOf(ConwayEncoders.drep(new Cert.DRep.AlwaysAbstain())));
    assertEquals("8103", hexOf(ConwayEncoders.drep(new Cert.DRep.AlwaysNoConfidence())));
    assertEquals(
        "8200581c" + hexOf(h28(0x21)),
        hexOf(ConwayEncoders.drep(new Cert.DRep.Cred(Credential.keyHash(h28(0x21))))));
    assertEquals(
        "8201581c" + hexOf(h28(0x21)),
        hexOf(ConwayEncoders.drep(new Cert.DRep.Cred(Credential.scriptHash(h28(0x21))))));
  }

  @Test
  void aKeyAndAScriptDRepOfTheSameHashDiffer() {
    assertFalse(
        Arrays.equals(
            ConwayEncoders.drep(new Cert.DRep.Cred(Credential.keyHash(h28(1)))),
            ConwayEncoders.drep(new Cert.DRep.Cred(Credential.scriptHash(h28(1))))));
  }

  @Test
  void anIndefiniteDRepComesOutDefinite() {
    assertEquals("8103", hexOf(reencodeDRep(hex("9f03ff"))));
    assertEquals(
        "8201581c" + hexOf(h28(0x22)),
        hexOf(reencodeDRep(cat(hex("9f01"), bstr(h28(0x22)), hex("ff")))));
  }

  // ---- voting_procedure ---------------------------------------------------------------------

  @Test
  void aVotingProcedureIsWrittenFromTheVoteAndTheAnchor() {
    assertEquals("8201f6", hexOf(ConwayEncoders.votingProcedure(Governance.Vote.YES, null)));
    assertEquals(
        "82" + "02" + "82" + "6161" + "5820" + hexOf(h32(0x31)),
        hexOf(
            ConwayEncoders.votingProcedure(
                Governance.Vote.ABSTAIN, new Cert.Anchor("a", h32(0x31)))));
  }

  @Test
  void aChangedVoteOrAnchorChangesTheBytes() {
    byte[] yes = ConwayEncoders.votingProcedure(Governance.Vote.YES, null);
    byte[] no = ConwayEncoders.votingProcedure(Governance.Vote.NO, null);
    byte[] anchored =
        ConwayEncoders.votingProcedure(Governance.Vote.YES, new Cert.Anchor("", h32(0)));
    assertFalse(Arrays.equals(yes, no));
    assertFalse(Arrays.equals(yes, anchored));
  }

  @Test
  void aVotingProcedureSampleKeepsItsAnchorAndComesOutMinimal() {
    // a non-minimal vote head: the record is rebuilt from the typed vote, not echoed
    byte[] sample = cat(hex("82" + "1801"), hex("82"), hex("63616263"), bstr(h32(0x32)));
    byte[] got = reencodeVote(sample);
    assertEquals("8201" + "82" + "63616263" + "5820" + hexOf(h32(0x32)), hexOf(got));
    assertFalse(Arrays.equals(sample, got));
    assertEquals("8200f6", hexOf(reencodeVote(hex("8200f6"))));
  }

  // ---- datum_option -------------------------------------------------------------------------

  @Test
  void aDatumOptionIsWrittenFromTheHashOrTheInlineBytes() {
    assertEquals(
        "8200" + "5820" + hexOf(h32(0x41)),
        hexOf(ConwayEncoders.datumOption(new Transaction.Output.OutputDatum(h32(0x41), null))));
    assertEquals(
        "8201" + "d818" + "42" + "0102",
        hexOf(ConwayEncoders.datumOption(new Transaction.Output.OutputDatum(null, hex("0102")))));
  }

  @Test
  void aDatumOptionWithBothOrNeitherIsRefused() {
    assertThrows(
        IllegalStateException.class,
        () -> ConwayEncoders.datumOption(new Transaction.Output.OutputDatum(h32(1), hex("01"))));
    assertThrows(
        IllegalStateException.class,
        () -> ConwayEncoders.datumOption(new Transaction.Output.OutputDatum(null, null)));
    assertThrows(IllegalStateException.class, () -> ConwayEncoders.datumOption(null));
  }

  @Test
  void anIndefiniteDatumOptionKeepsItsInlineDataVerbatimAndRebuildsTheRecord() {
    // the outer record is rebuilt (definite); the inline data is the memoised BinaryData, as is
    byte[] inline = hex("9f0102ff");
    byte[] sample = cat(hex("9f01"), hex("d818"), bstr(inline), hex("ff"));
    byte[] got = reencodeDatum(sample);
    assertEquals("8201" + "d818" + "44" + "9f0102ff", hexOf(got));
    assertFalse(Arrays.equals(sample, got));
  }

  @Test
  void aHashDatumOptionSampleComesOutAsTheHashRecord() {
    byte[] sample = cat(hex("9f00"), bstr(h32(0x42)), hex("ff"));
    assertEquals("8200" + "5820" + hexOf(h32(0x42)), hexOf(reencodeDatum(sample)));
  }

  // ---- redeemer -----------------------------------------------------------------------------

  private static WitnessSet.Redeemer redeemer(
      WitnessSet.Redeemer.Tag tag, int index, byte[] data, long mem, long steps) {
    return new WitnessSet.Redeemer(tag, index, new byte[0], data, mem, steps);
  }

  @Test
  void aRedeemerIsWrittenFromItsFieldsWithTheRetainedData() {
    WitnessSet.Redeemer r = redeemer(WitnessSet.Redeemer.Tag.MINT, 2, hex("07"), 3, 4);
    assertEquals("84010207820304", hexOf(ConwayEncoders.redeemer(r)));
  }

  @Test
  void aRedeemerIndexAboveTwoToThe31IsNotWrittenNegative() {
    WitnessSet.Redeemer r =
        redeemer(WitnessSet.Redeemer.Tag.SPEND, (int) 0xffffffffL, hex("00"), 0, 0);
    assertEquals("84001affffffff00820000", hexOf(ConwayEncoders.redeemer(r)));
  }

  @Test
  void aChangedRedeemerFieldChangesTheBytes() {
    byte[] base =
        ConwayEncoders.redeemer(redeemer(WitnessSet.Redeemer.Tag.SPEND, 1, hex("07"), 3, 4));
    for (WitnessSet.Redeemer other :
        List.of(
            redeemer(WitnessSet.Redeemer.Tag.VOTE, 1, hex("07"), 3, 4),
            redeemer(WitnessSet.Redeemer.Tag.SPEND, 2, hex("07"), 3, 4),
            redeemer(WitnessSet.Redeemer.Tag.SPEND, 1, hex("08"), 3, 4),
            redeemer(WitnessSet.Redeemer.Tag.SPEND, 1, hex("07"), 5, 4),
            redeemer(WitnessSet.Redeemer.Tag.SPEND, 1, hex("07"), 3, 5))) {
      assertFalse(Arrays.equals(base, ConwayEncoders.redeemer(other)));
    }
  }

  @Test
  void aRedeemerWithoutRetainedDataIsRefused() {
    assertThrows(
        IllegalStateException.class,
        () ->
            ConwayEncoders.redeemer(
                new WitnessSet.Redeemer(WitnessSet.Redeemer.Tag.SPEND, 0, null, null, 0, 0)));
  }

  @Test
  void anIndefiniteRedeemerComesOutDefiniteAroundTheVerbatimData() {
    byte[] sample =
        cat(hex("9f"), hex("03"), hex("1a000f4240"), hex("9f0102ff"), hex("820a14"), hex("ff"));
    byte[] got = reencodeRedeemer(sample);
    // record and ex_units are rebuilt; the Data item is the verbatim indefinite list
    assertEquals("84031a000f42409f0102ff820a14", hexOf(got));
    assertFalse(Arrays.equals(sample, got));
    // the harness normalises the whole re-encoding, data included
    assertEquals("84031a000f4240820102820a14", hexOf(CborNormalizer.normalize(got)));
  }

  // ---- script -------------------------------------------------------------------------------

  @Test
  void aPlutusReferenceScriptIsWrittenAsItsLanguageAndBytes() {
    assertEquals("8201410a", hexOf(reencodeScript(hex("8201410a"))));
    assertEquals("820243010203", hexOf(reencodeScript(hex("820243010203"))));
    assertEquals("8203410a", hexOf(reencodeScript(hex("8203410a"))));
  }

  @Test
  void aChangedPlutusLanguageOrByteChangesTheBytes() {
    String v1 = hexOf(reencodeScript(hex("8201410a")));
    assertNotEquals(v1, hexOf(reencodeScript(hex("8202410a"))));
    assertNotEquals(v1, hexOf(reencodeScript(hex("8201410b"))));
  }

  @Test
  void aChunkedPlutusScriptIsRefusedByTheDecoderBeforeVersion12() {
    // the verdict is the wire decoder's: it is not re-encoded as one byte string
    assertThrows(
        RuntimeException.class,
        () -> reencodeScript(hex("8201" + "5f" + "410a" + "420b0c" + "ff")));
  }

  @Test
  void aNativeReferenceScriptIsWrittenFromTheTypedTree() {
    // [0, [1, [[0, keyhash], [4, 5], [5, 9], [3, -1, []], [2, []]]]], definite, by hand
    String canonical =
        "8200"
            + "8201"
            + "85"
            + "8200581c"
            + hexOf(h28(0x51))
            + "820405"
            + "820509"
            + "83032080"
            + "820280";
    assertEquals(canonical, hexOf(reencodeScript(hex(canonical))));
  }

  @Test
  void aNativeReferenceScriptWithIndefiniteContainersComesOutDefiniteFromTheTree() {
    String indefinite = "8200" + "9f01" + "9f" + "8200581c" + hexOf(h28(0x52)) + "ff" + "ff";
    String canonical = "8200" + "8201" + "81" + "8200581c" + hexOf(h28(0x52));
    byte[] got = reencodeScript(hex(indefinite));
    assertEquals(canonical, hexOf(got));
    assertFalse(Arrays.equals(hex(indefinite), got));
  }

  @Test
  void aChangedNativeScriptFieldChangesTheBytes() {
    String a = hexOf(reencodeScript(hex("8200" + "820405")));
    assertNotEquals(a, hexOf(reencodeScript(hex("8200" + "820406"))));
    assertNotEquals(a, hexOf(reencodeScript(hex("8200" + "820505"))));
  }

  @Test
  void aSlotAboveTwoToThe63IsWrittenUnsigned() {
    String sample = "8200" + "8204" + "1bffffffffffffffff";
    assertEquals(sample, hexOf(reencodeScript(hex(sample))));
  }

  @Test
  void theTypedNativeTreeAgreesWithTheRetainedMemoOnACanonicalScript() {
    // upstream's Timelock is memoised: bean's rawScript is that memo and the typed tree must agree
    String canonical =
        "8201" + "83" + "8200581c" + hexOf(h28(0x53)) + "820401" + "83030281" + "820507";
    DecodedTransaction t = decode(tx(MIN_BODY, cat(hex("a10181"), hex(canonical)), hex("f6")));
    WitnessSet.NativeScriptWitness w = only(t.witnessSet().nativeScripts(), "native script");
    assertEquals(canonical, hexOf(w.rawScript()));
    assertEquals(canonical, hexOf(ConwayEncoders.nativeScript(w.script())));
  }

  @Test
  void aGuardScriptIsWrittenAsTagSixAndACredential() {
    // Dijkstra Scripts.hs:289 (d93c6546): RequireGuard cred -> [6, cred]
    NativeScript guard = new NativeScript.RequireGuard(Credential.scriptHash(h28(0x54)));
    assertEquals(
        "82" + "06" + "8201581c" + hexOf(h28(0x54)), hexOf(ConwayEncoders.nativeScript(guard)));
    NativeScript keyGuard = new NativeScript.RequireGuard(Credential.keyHash(h28(0x54)));
    assertNotEquals(
        hexOf(ConwayEncoders.nativeScript(guard)), hexOf(ConwayEncoders.nativeScript(keyGuard)));
  }

  @Test
  void aNativeTreeNestedBeyondTheBoundIsRefusedNotAStackOverflow() {
    NativeScript s = new NativeScript.InvalidBefore(1);
    for (int i = 0; i < 300; i++) {
      s = new NativeScript.All(List.of(s));
    }
    NativeScript deep = s;
    assertThrows(IllegalStateException.class, () -> ConwayEncoders.nativeScript(deep));
  }

  @Test
  void anOutputWithNoTypedReferenceScriptOrTwoIsRefused() {
    Transaction.Output none = new Transaction.Output(new byte[] {0x61}, null);
    assertThrows(IllegalStateException.class, () -> ConwayEncoders.referenceScript(none));
    WitnessSet.PlutusScript plutus =
        new WitnessSet.PlutusScript(WitnessSet.PlutusScript.Language.V1, hex("0a"));
    WitnessSet.NativeScriptWitness nat =
        new WitnessSet.NativeScriptWitness(h28(1), new NativeScript.InvalidBefore(1));
    Transaction.Output both =
        new Transaction.Output(new byte[] {0x61}, null, 0, 0, plutus, nat, h28(1), null, 0);
    assertThrows(IllegalStateException.class, () -> ConwayEncoders.referenceScript(both));
  }

  // ---- certificate --------------------------------------------------------------------------

  /** The canonical (definite) certificates, by hand, one per arm the typed object carries. */
  private static List<byte[]> canonicalCertificates() {
    byte[] key = cred(0, 0x61);
    byte[] script = cred(1, 0x62);
    byte[] pool = bstr(h28(0x63));
    byte[] drepKey = cred(0, 0x64);
    byte[] anchor = arr(2, hex("63616263"), bstr(h32(0x65)));
    return List.of(
        arr(2, hex("00"), key), // 0 stake_registration
        arr(2, hex("01"), script), // 1 stake_deregistration
        arr(3, hex("02"), key, pool), // 2 stake_delegation
        arr(3, hex("04"), pool, hex("1903e8")), // 4 pool_retirement
        arr(3, hex("07"), key, hex("1a000f4240")), // 7 reg_cert
        arr(3, hex("08"), script, hex("1bffffffffffffffff")), // 8 unreg_cert, a refund >= 2^63
        arr(3, hex("09"), key, hex("8102")), // 9 vote_deleg, always abstain
        arr(4, hex("0a"), key, pool, hex("8103")), // 10 stake_vote_deleg
        arr(4, hex("0b"), key, pool, hex("05")), // 11 stake_reg_deleg
        arr(4, hex("0c"), key, drepKey, hex("06")), // 12 vote_reg_deleg
        arr(5, hex("0d"), key, pool, drepKey, hex("07")), // 13 stake_vote_reg_deleg
        arr(3, hex("0e"), key, script), // 14 auth_committee_hot
        arr(3, hex("0f"), key, anchor), // 15 resign_committee_cold, anchor
        arr(3, hex("0f"), script, hex("f6")), // 15 resign_committee_cold, nil anchor
        arr(4, hex("10"), key, hex("08"), anchor), // 16 reg_drep, anchor
        arr(4, hex("10"), script, hex("09"), hex("f6")), // 16 reg_drep, nil anchor
        arr(3, hex("11"), key, hex("0a")), // 17 unreg_drep
        arr(3, hex("12"), key, anchor), // 18 update_drep, anchor
        arr(3, hex("12"), script, hex("f6"))); // 18 update_drep, nil anchor
  }

  @Test
  void everyCanonicalCertificateArmRoundTripsToItsHandBuiltBytes() {
    for (byte[] cert : canonicalCertificates()) {
      assertEquals(hexOf(cert), hexOf(reencodeCert(cert)), hexOf(cert));
    }
  }

  @Test
  void anIndefiniteCertificateComesOutDefinite() {
    byte[] indefinite = cat(hex("9f09"), cred(1, 0x71), hex("8102"), hex("ff"));
    byte[] got = reencodeCert(indefinite);
    assertEquals(hexOf(arr(3, hex("09"), cred(1, 0x71), hex("8102"))), hexOf(got));
    assertFalse(Arrays.equals(indefinite, got));
  }

  @Test
  void aChangedCertificateFieldChangesTheBytes() {
    byte[] a = reencodeCert(arr(3, hex("07"), cred(0, 1), hex("05")));
    byte[] otherDeposit = reencodeCert(arr(3, hex("07"), cred(0, 1), hex("06")));
    byte[] otherCred = reencodeCert(arr(3, hex("07"), cred(1, 1), hex("05")));
    byte[] otherTag = reencodeCert(arr(3, hex("08"), cred(0, 1), hex("05")));
    for (byte[] other : List.of(otherDeposit, otherCred, otherTag)) {
      assertFalse(Arrays.equals(a, other));
    }
  }

  @Test
  void theAnchorOfTags15And18IsKeptNotInventedAndNilStaysNil() {
    byte[] anchor = arr(2, hex("63616263"), bstr(h32(0x65)));
    byte[] otherAnchor = arr(2, hex("63616264"), bstr(h32(0x65)));
    for (String tag : List.of("0f", "12")) {
      byte[] withAnchor = arr(3, hex(tag), cred(0, 1), anchor);
      byte[] withNil = arr(3, hex(tag), cred(0, 1), hex("f6"));
      assertEquals(hexOf(withAnchor), hexOf(reencodeCert(withAnchor)), tag);
      assertEquals(hexOf(withNil), hexOf(reencodeCert(withNil)), tag);
      // a different anchor is a different certificate
      assertNotEquals(
          hexOf(reencodeCert(withAnchor)),
          hexOf(reencodeCert(arr(3, hex(tag), cred(0, 1), otherAnchor))),
          tag);
    }
  }

  @Test
  void aCertificateIsWrittenFromTheTypedRecordToo() {
    Credential key = Credential.keyHash(h28(0x91));
    assertEquals(
        hexOf(arr(3, hex("07"), cred(0, 0x91), hex("1903e8"))),
        hexOf(ConwayEncoders.certificate(new Cert.RegStaking(key, OptionalLong.of(1000)))));
    assertEquals(
        hexOf(arr(2, hex("00"), cred(0, 0x91))),
        hexOf(ConwayEncoders.certificate(new Cert.RegStaking(key, OptionalLong.empty()))));
    // the one-argument forms carry no anchor and write nil
    assertEquals(
        hexOf(arr(3, hex("12"), cred(0, 0x91), hex("f6"))),
        hexOf(ConwayEncoders.certificate(new Cert.UpdateDRep(key))));
    assertEquals(
        hexOf(arr(3, hex("0f"), cred(0, 0x91), hex("f6"))),
        hexOf(ConwayEncoders.certificate(new Cert.ResignColdCommittee(key))));
    assertEquals(
        hexOf(arr(3, hex("12"), cred(0, 0x91), arr(2, hex("6161"), bstr(h32(7))))),
        hexOf(
            ConwayEncoders.certificate(
                new Cert.UpdateDRep(key, Optional.of(new Cert.Anchor("a", h32(7)))))));
  }

  // ---- pool registration ---------------------------------------------------------------------

  private static byte[] text(String s) {
    byte[] b = s.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    return cat(new byte[] {(byte) (0x60 | b.length)}, b);
  }

  private static final byte[] LEIOS_KEY =
      cat(hex("82"), bstr(fill(0x44, 96)), bstr(fill(0x45, 48)));

  /** A canonical pool registration, by hand; {@code key} adds the decoder-version-12 slot. */
  private static byte[] canonicalPool(boolean key, byte[] margin, byte[] owners, byte[] relays) {
    return cat(
        hex(key ? "8b03" : "8a03"),
        bstr(h28(0x81)),
        bstr(h32(0x82)),
        key ? LEIOS_KEY : new byte[0],
        hex("1a000f4240"), // pledge
        hex("1903e8"), // cost
        margin,
        bstr(cat(hex("e1"), h28(0x83))),
        owners,
        relays,
        arr(2, text("u"), bstr(h32(0x84)))); // metadata
  }

  private static final byte[] HALF = hex("d81e820102");
  private static final byte[] OWNERS = cat(hex("d90102"), arr(2, bstr(h28(0x01)), bstr(h28(0x02))));
  private static final byte[] RELAYS =
      arr(
          3,
          arr(4, hex("00"), hex("1901bb"), bstr(fill(0x0a, 4)), hex("f6")),
          arr(3, hex("01"), hex("f6"), text("a.example")),
          arr(2, hex("02"), text("b.example")));

  private static byte[] reencodePool(byte[] cert, int pv) {
    DecodedTransaction t = ConwayTx.decodeTransaction(txWithBody(bodyWith(4, list1(cert))), pv);
    return ConwayEncoders.certificate(only(t.body().certificates().certs(), "certificate"));
  }

  @Test
  void aCanonicalPoolRegistrationRoundTripsWithAndWithoutTheLeiosKey() {
    byte[] plain = canonicalPool(false, HALF, OWNERS, RELAYS);
    assertEquals(hexOf(plain), hexOf(reencodePool(plain, PV)));
    byte[] keyed = canonicalPool(true, HALF, OWNERS, RELAYS);
    assertEquals(hexOf(keyed), hexOf(reencodePool(keyed, 12)));
  }

  @Test
  void everyRelayKindRoundTripsAndNilPartsStayNil() {
    byte[] relays =
        arr(
            6,
            arr(4, hex("00"), hex("f6"), hex("f6"), hex("f6")), // all nil
            arr(4, hex("00"), hex("1901bb"), hex("f6"), bstr(fill(0x0b, 16))), // port + ipv6
            arr(4, hex("00"), hex("f6"), bstr(fill(0x0c, 4)), bstr(fill(0x0d, 16))),
            arr(3, hex("01"), hex("1901bb"), text("h.example")),
            arr(3, hex("01"), hex("f6"), text("")),
            arr(2, hex("02"), text("m")));
    byte[] cert = canonicalPool(false, HALF, OWNERS, relays);
    assertEquals(hexOf(cert), hexOf(reencodePool(cert, PV)));
  }

  @Test
  void theMarginIsWrittenReducedAndWithAnyWord64Terms() {
    // 2/4 is written 1/2: Rational reduces on decode
    assertEquals(
        hexOf(canonicalPool(false, HALF, OWNERS, RELAYS)),
        hexOf(reencodePool(canonicalPool(false, hex("d81e820204"), OWNERS, RELAYS), PV)));
    // terms near 2^64: the reduced pair, as the reference wrote it for the dataset sample shape
    byte[] big = hex("d81e82" + "1bfffffffffffffe98" + "1bfffffffffffffeaa");
    byte[] reduced = hex("d81e82" + "1b7fffffffffffff4c" + "1b7fffffffffffff55");
    assertEquals(
        hexOf(canonicalPool(false, reduced, OWNERS, RELAYS)),
        hexOf(reencodePool(canonicalPool(false, big, OWNERS, RELAYS), 12)));
    // 0 and 1 are the bounds of a unit interval
    for (String m : List.of("d81e820001", "d81e820101")) {
      byte[] cert = canonicalPool(false, hex(m), OWNERS, RELAYS);
      assertEquals(hexOf(cert), hexOf(reencodePool(cert, PV)), m);
    }
  }

  @Test
  void theOwnersAreWrittenAsASortedTaggedSetWhateverTheirInputOrder() {
    byte[] unsorted = cat(hex("9f"), bstr(h28(0x09)), bstr(h28(0x03)), bstr(h28(0x05)), hex("ff"));
    byte[] sorted = cat(hex("d90102"), arr(3, bstr(h28(0x03)), bstr(h28(0x05)), bstr(h28(0x09))));
    byte[] got = reencodePool(canonicalPool(false, HALF, unsorted, RELAYS), PV);
    assertEquals(hexOf(canonicalPool(false, HALF, sorted, RELAYS)), hexOf(got));
    assertFalse(Arrays.equals(canonicalPool(false, HALF, unsorted, RELAYS), got));
    // a tagged, already sorted set and an empty set
    byte[] empty = cat(hex("d90102"), hex("80"));
    byte[] cert = canonicalPool(false, HALF, empty, RELAYS);
    assertEquals(hexOf(cert), hexOf(reencodePool(cert, PV)));
  }

  @Test
  void anIndefinitePoolRegistrationComesOutDefinite() {
    byte[] key =
        cat(
            hex("9f"),
            bstr(fill(0x44, 96)),
            hex("5f"),
            bstr(fill(0x45, 24)),
            bstr(fill(0x45, 24)),
            hex("ff"),
            hex("ff"));
    byte[] indefinite =
        cat(
            hex("9f03"),
            hex("5f"),
            bstr(h28(0x81)),
            hex("ff"), // chunked operator
            bstr(h32(0x82)),
            key,
            hex("1a000f4240"),
            hex("1903e8"),
            hex("d81e9f0102ff"),
            bstr(cat(hex("e1"), h28(0x83))),
            hex("d901029f"),
            bstr(h28(0x01)),
            bstr(h28(0x02)),
            hex("ff"),
            hex("9f"),
            hex("9f02"),
            text("b.example"),
            hex("ff"),
            hex("ff"),
            hex("9f"),
            text("u"),
            bstr(h32(0x84)),
            hex("ff"),
            hex("ff"));
    byte[] got = reencodePool(indefinite, 12);
    assertEquals(
        hexOf(canonicalPool(true, HALF, OWNERS, arr(1, arr(2, hex("02"), text("b.example"))))),
        hexOf(got));
  }

  @Test
  void aNilMetadataAndANilLeiosSlotAreWrittenAsNilMetadataAndNoSlot() {
    byte[] cert =
        cat(
            hex("8b03"),
            bstr(h28(0x81)),
            bstr(h32(0x82)),
            hex("f6"), // the slot, present and empty: upstream's SNothing
            hex("00"),
            hex("00"),
            HALF,
            bstr(cat(hex("e1"), h28(0x83))),
            OWNERS,
            hex("80"),
            hex("f6"));
    byte[] expected =
        cat(
            hex("8a03"),
            bstr(h28(0x81)),
            bstr(h32(0x82)),
            hex("00"),
            hex("00"),
            HALF,
            bstr(cat(hex("e1"), h28(0x83))),
            OWNERS,
            hex("80"),
            hex("f6"));
    assertEquals(hexOf(expected), hexOf(reencodePool(cert, 12)));
  }

  @Test
  void aChangedPoolFieldChangesTheBytes() {
    byte[] base = reencodePool(canonicalPool(false, HALF, OWNERS, RELAYS), PV);
    byte[] otherMargin = reencodePool(canonicalPool(false, hex("d81e820103"), OWNERS, RELAYS), PV);
    byte[] otherOwners =
        reencodePool(
            canonicalPool(false, HALF, cat(hex("d90102"), arr(1, bstr(h28(0x01)))), RELAYS), PV);
    byte[] otherRelays =
        reencodePool(
            canonicalPool(false, HALF, OWNERS, arr(1, arr(2, hex("02"), text("c.example")))), PV);
    byte[] withKey = reencodePool(canonicalPool(true, HALF, OWNERS, RELAYS), 12);
    for (byte[] other : List.of(otherMargin, otherOwners, otherRelays, withKey)) {
      assertFalse(Arrays.equals(base, other));
    }
  }

  @Test
  void aPoolRegistrationBuiltRatherThanDecodedIsRefused() {
    assertThrows(
        IllegalStateException.class,
        () -> ConwayEncoders.certificate(new Cert.PoolRegister(h28(1), h32(2))));
    assertThrows(
        IllegalStateException.class,
        () ->
            ConwayEncoders.certificate(
                new Cert.PoolRegister(
                    h28(1), h32(2), null, 1, 2, 0.5, new byte[0], List.of(), List.of("h"))));
  }

  @Test
  void theProjectionViewsOfADecodedPoolRegistrationAreUnchanged() {
    DecodedTransaction t =
        decode(txWithBody(bodyWith(4, list1(canonicalPool(false, HALF, OWNERS, RELAYS)))));
    Cert.PoolRegister p = (Cert.PoolRegister) only(t.body().certificates().certs(), "certificate");
    assertEquals(0.5, p.margin());
    assertEquals(List.of("10.10.10.10:443", "a.example", "b.example"), p.relays());
    assertEquals(3, p.wireRelays().size());
    assertEquals(Optional.empty(), p.leiosKeySlot());
    assertEquals(Ratio.of(1, 2), p.marginExact());
  }

  // ---- certificate sets --------------------------------------------------------------------

  @Test
  void aCertificateSetIsATaggedSequenceInInsertionOrder() {
    Credential a = Credential.keyHash(h28(0x61));
    Credential b = Credential.keyHash(h28(0x62));
    List<Cert> certs =
        List.of(
            new Cert.RegStaking(b, OptionalLong.of(5)),
            new Cert.UnRegStaking(a, OptionalLong.of(5)));
    assertEquals(
        "d90102"
            + "82"
            + hexOf(arr(3, hex("07"), cred(0, 0x62), hex("05")))
            + hexOf(arr(3, hex("08"), cred(0, 0x61), hex("05"))),
        hexOf(ConwayEncoders.certificates(certs)));
    assertEquals("d9010280", hexOf(ConwayEncoders.certificates(List.of())));
    assertNotEquals(
        hexOf(ConwayEncoders.certificates(certs)),
        hexOf(ConwayEncoders.certificates(List.of(certs.get(1), certs.get(0)))));
  }

  @Test
  void aLeiosKeyRegistrationIsNotAConwayCertificate() {
    assertThrows(
        IllegalStateException.class,
        () ->
            ConwayEncoders.certificate(
                new Cert.LeiosKeyRegister(h28(1), fill(2, 96), fill(3, 48))));
  }

  // ---- sets and sequences above 23 elements ----------------------------------------------

  /**
   * A set or sequence of {@code n} items as upstream's {@code variableListLenEncoding} writes it
   * (Encoder.hs:442-468): definite up to 23 elements, {@code 9f ... ff} above.
   */
  private static byte[] seq(int n, java.util.function.IntFunction<byte[]> item) {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    out.writeBytes(n <= 23 ? new byte[] {(byte) (0x80 | n)} : hex("9f"));
    for (int i = 1; i <= n; i++) {
      out.writeBytes(item.apply(i));
    }
    if (n > 23) {
      out.writeBytes(hex("ff"));
    }
    return out.toByteArray();
  }

  /**
   * The same items under a definite header of any size: the non-canonical spelling of {@code seq}.
   */
  private static byte[] definiteSeq(int n, java.util.function.IntFunction<byte[]> item) {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
    out.writeBytes(n < 24 ? new byte[] {(byte) (0x80 | n)} : hex("98" + String.format("%02x", n)));
    for (int i = 1; i <= n; i++) {
      out.writeBytes(item.apply(i));
    }
    return out.toByteArray();
  }

  private static byte[] regCert(int i) {
    return arr(2, hex("00"), cred(0, i));
  }

  private static byte[] reencodeCertSet(byte[] set) {
    DecodedTransaction t = decode(txWithBody(bodyWith(4, set)));
    return ConwayEncoders.certificates(t.body().certificates().certs());
  }

  @Test
  void aCertificateSetOf23IsDefiniteAndOf24IsIndefiniteAsUpstream() {
    byte[] d23 = cat(hex("d90102"), seq(23, ConwayEncodersTest::regCert));
    assertEquals(0x97, d23[3] & 0xff);
    assertEquals(hexOf(d23), hexOf(ConwayEncoders.certificates(decodedCerts(d23))));
    byte[] d24 = cat(hex("d90102"), seq(24, ConwayEncodersTest::regCert));
    assertEquals(0x9f, d24[3] & 0xff);
    assertEquals(0xff, d24[d24.length - 1] & 0xff);
    assertEquals(hexOf(d24), hexOf(ConwayEncoders.certificates(decodedCerts(d24))));
  }

  private static List<Cert> decodedCerts(byte[] set) {
    return decode(txWithBody(bodyWith(4, set))).body().certificates().certs();
  }

  @Test
  void aDefiniteCertificateSetOf24ComesOutIndefiniteNotAsTheInput() {
    byte[] definite = cat(hex("d90102"), definiteSeq(24, ConwayEncodersTest::regCert));
    byte[] canonical = cat(hex("d90102"), seq(24, ConwayEncodersTest::regCert));
    byte[] got = reencodeCertSet(definite);
    assertEquals(hexOf(canonical), hexOf(got));
    assertFalse(Arrays.equals(definite, got));
  }

  @Test
  void aCertificateSetIsAFixedPointOfDecodeAndEncodeAtEverySize() {
    for (int n : new int[] {1, 22, 23, 24, 25, 40}) {
      byte[] set = cat(hex("d90102"), seq(n, ConwayEncodersTest::regCert));
      assertEquals(hexOf(set), hexOf(reencodeCertSet(set)), "n=" + n);
    }
    // HC1: a supplied empty set is not a Conway value: the body decode refuses it
    // (Conway/TxBody.hs:197-201 fieldGuarded "Certificates" "non-empty").
    byte[] empty = cat(hex("d90102"), seq(0, ConwayEncodersTest::regCert));
    assertThrows(IllegalStateException.class, () -> reencodeCertSet(empty));
  }

  @Test
  void aCertificateSetOf24ChangesWithOneChangedElement() {
    byte[] a = cat(hex("d90102"), seq(24, ConwayEncodersTest::regCert));
    byte[] b =
        cat(hex("d90102"), seq(24, i -> i == 24 ? arr(2, hex("01"), cred(0, 24)) : regCert(i)));
    assertNotEquals(hexOf(reencodeCertSet(a)), hexOf(reencodeCertSet(b)));
  }

  @Test
  void poolOwnersAndRelaysOf23AreDefiniteAndOf24IndefiniteAsUpstream() {
    for (int n : new int[] {23, 24}) {
      byte[] owners = cat(hex("d90102"), seq(n, i -> bstr(h28(i))));
      byte[] relays = seq(n, i -> arr(2, hex("02"), text("r" + (i % 10))));
      byte[] cert = canonicalPool(false, HALF, owners, relays);
      assertEquals(hexOf(cert), hexOf(reencodePool(cert, PV)), "n=" + n);
    }
    byte[] owners = cat(hex("d90102"), seq(24, i -> bstr(h28(i))));
    assertEquals(0x9f, owners[3] & 0xff);
    byte[] relays = seq(24, i -> arr(2, hex("02"), text("r")));
    assertEquals(0x9f, relays[0] & 0xff);
  }

  @Test
  void definitePoolOwnersAndRelaysOf24ComeOutIndefinite() {
    byte[] defOwners = cat(hex("d90102"), definiteSeq(24, i -> bstr(h28(i))));
    byte[] defRelays = definiteSeq(24, i -> arr(2, hex("02"), text("r")));
    byte[] owners = cat(hex("d90102"), seq(24, i -> bstr(h28(i))));
    byte[] relays = seq(24, i -> arr(2, hex("02"), text("r")));
    byte[] input = canonicalPool(false, HALF, defOwners, defRelays);
    byte[] got = reencodePool(input, PV);
    assertEquals(hexOf(canonicalPool(false, HALF, owners, relays)), hexOf(got));
    assertFalse(Arrays.equals(input, got));
  }

  @Test
  void aNativeScriptListOf23IsDefiniteAndOf24IndefiniteAsUpstream() {
    for (int tag : new int[] {1, 2}) {
      for (int n : new int[] {23, 24}) {
        byte[] script = cat(hex("820" + tag), seq(n, i -> cat(hex("8200581c"), h28(i))));
        byte[] wrapped = cat(hex("8200"), script);
        assertEquals(hexOf(wrapped), hexOf(reencodeScript(wrapped)), "tag " + tag + " n=" + n);
      }
    }
    byte[] mof = cat(hex("8200"), cat(hex("830320"), seq(24, i -> cat(hex("8200581c"), h28(i)))));
    assertEquals(hexOf(mof), hexOf(reencodeScript(mof)));
    // nested: a 24-element All inside a 1-element Any
    byte[] nested =
        cat(
            hex("8200"),
            cat(
                hex("8202"),
                seq(1, i -> cat(hex("8201"), seq(24, j -> cat(hex("8200581c"), h28(j)))))));
    assertEquals(hexOf(nested), hexOf(reencodeScript(nested)));
  }

  @Test
  void aDefiniteNativeScriptListOf24ComesOutIndefinite() {
    byte[] definite =
        cat(hex("8200"), hex("8201"), definiteSeq(24, i -> cat(hex("8200581c"), h28(i))));
    byte[] canonical = cat(hex("8200"), hex("8201"), seq(24, i -> cat(hex("8200581c"), h28(i))));
    byte[] got = reencodeScript(definite);
    assertEquals(hexOf(canonical), hexOf(got));
    assertFalse(Arrays.equals(definite, got));
  }

  // ---- the model --------------------------------------------------------------------------

  @Test
  void anAnchorIsComparedByContent() {
    assertEquals(new Cert.Anchor("u", h32(1)), new Cert.Anchor("u", h32(1)));
    assertEquals(new Cert.Anchor("u", h32(1)).hashCode(), new Cert.Anchor("u", h32(1)).hashCode());
    assertNotEquals(new Cert.Anchor("u", h32(1)), new Cert.Anchor("u", h32(2)));
    assertNotEquals(new Cert.Anchor("u", h32(1)), new Cert.Anchor("v", h32(1)));
  }

  @Test
  void theCompatConstructorsAndANullAnchorMeanNoAnchor() {
    Credential key = Credential.keyHash(h28(1));
    assertEquals(Optional.empty(), new Cert.UpdateDRep(key).anchor());
    assertEquals(Optional.empty(), new Cert.UpdateDRep(key, null).anchor());
    assertEquals(Optional.empty(), new Cert.ResignColdCommittee(key).anchor());
    assertEquals(Optional.empty(), new Cert.ResignColdCommittee(key, null).anchor());
  }

  @Test
  void theDecoderKeepsTheAnchorOfTags15And18() {
    byte[] anchor = arr(2, hex("6161"), bstr(h32(9)));
    DecodedTransaction t =
        decode(
            txWithBody(
                bodyWith(
                    4,
                    cat(
                        hex("84"),
                        arr(3, hex("0f"), cred(0, 1), anchor),
                        arr(3, hex("0f"), cred(0, 2), hex("f6")),
                        arr(3, hex("12"), cred(0, 3), anchor),
                        arr(3, hex("12"), cred(0, 4), hex("f6"))))));
    List<Cert> certs = t.body().certificates().certs();
    assertEquals(
        Optional.of(new Cert.Anchor("a", h32(9))),
        ((Cert.ResignColdCommittee) certs.get(0)).anchor());
    assertEquals(Optional.empty(), ((Cert.ResignColdCommittee) certs.get(1)).anchor());
    assertEquals(
        Optional.of(new Cert.Anchor("a", h32(9))), ((Cert.UpdateDRep) certs.get(2)).anchor());
    assertEquals(Optional.empty(), ((Cert.UpdateDRep) certs.get(3)).anchor());
  }

  // ---- the transaction ---------------------------------------------------------------------

  @Test
  void aTransactionIsWrittenFromItsRetainedPartsWithTheFlagAndTheAux() {
    byte[] body = MIN_BODY;
    byte[] wits = hex("a0");
    byte[] aux = hex("a0");
    for (boolean valid : new boolean[] {true, false}) {
      byte[] wire = cat(hex("84"), body, wits, hex(valid ? "f5" : "f4"), aux);
      DecodedTransaction t = decode(wire);
      assertEquals(valid, t.valid());
      assertEquals(hexOf(wire), hexOf(ConwayTx.encodeTransaction(t)));
    }
    byte[] noAux = cat(hex("84"), body, wits, hex("f5"), hex("f6"));
    assertEquals(hexOf(noAux), hexOf(ConwayTx.encodeTransaction(decode(noAux))));
  }

  @Test
  void anIndefiniteTransactionIsWrittenDefiniteOverTheVerbatimParts() {
    byte[] indefinite = cat(hex("9f"), MIN_BODY, hex("a0"), hex("f5"), hex("f6"), hex("ff"));
    DecodedTransaction t = decode(indefinite);
    byte[] got = ConwayTx.encodeTransaction(t);
    assertEquals(hexOf(cat(hex("84"), MIN_BODY, hex("a0"), hex("f5"), hex("f6"))), hexOf(got));
    assertFalse(Arrays.equals(indefinite, got));
    assertTrue(Arrays.equals(t.rawBody(), MIN_BODY), "the body bytes are the retained slice");
  }

  @Test
  void aChangedFlagOrPartChangesTheTransactionBytes() {
    DecodedTransaction a = decode(cat(hex("84"), MIN_BODY, hex("a0"), hex("f5"), hex("f6")));
    DecodedTransaction invalid = decode(cat(hex("84"), MIN_BODY, hex("a0"), hex("f4"), hex("f6")));
    DecodedTransaction aux = decode(cat(hex("84"), MIN_BODY, hex("a0"), hex("f5"), hex("a0")));
    assertFalse(Arrays.equals(ConwayTx.encodeTransaction(a), ConwayTx.encodeTransaction(invalid)));
    assertFalse(Arrays.equals(ConwayTx.encodeTransaction(a), ConwayTx.encodeTransaction(aux)));
  }
}
