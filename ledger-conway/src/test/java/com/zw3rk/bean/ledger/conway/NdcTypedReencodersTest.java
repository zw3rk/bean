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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.testkit.cbordataset.CborNormalizer;
import com.zw3rk.bean.testkit.cbordataset.EraContext;
import com.zw3rk.bean.testkit.cbordataset.RuleMapping;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * The NDC #15 re-encoders ({@link NdcTypedReencoders}) and their overlay ({@link
 * ConwayNdcReencoders}) on hand-built bytes, no dataset byte. Positive: a typed value, or a sample
 * the production wire decoder accepts, comes out as the canonical bytes written here by hand.
 * Negative: a changed field changes the bytes; a non-canonical sample (indefinite containers) comes
 * out in the canonical form and not as the input, so the encoder does not echo the input; what the
 * typed object cannot carry is not reproduced and is not silently guessed.
 */
class NdcTypedReencodersTest {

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

  private static EraContext ctx() {
    return new EraContext("conway", PV + ".0", "hand-built");
  }

  private static List<RuleMapping> overlaid() {
    return ConwayNdcReencoders.overlay(ConwayCborDatasetMappings.rules(ctx()), PV);
  }

  private static RuleMapping mapping(String rule) {
    return overlaid().stream().filter(m -> m.rule().equals(rule)).findFirst().orElseThrow();
  }

  /** The overlay's re-encoding of {@code sample}, as the harness sees it before normalising. */
  private static byte[] reencode(String rule, byte[] sample) throws Throwable {
    return mapping(rule).codec().run(sample);
  }

  private static void assertDeclaredRejection(String rule, byte[] sample) {
    RuleMapping m = mapping(rule);
    Throwable thrown = assertThrows(Throwable.class, () -> m.codec().run(sample));
    assertTrue(m.isDeclaredRejection(thrown), "a declared rejection, got " + thrown);
  }

  // ---- the overlay as a whole ---------------------------------------------------------------

  @Test
  void theOverlayReencodesExactlyTheSevenRulesAndLeavesTheRestAlone() {
    List<RuleMapping> base = ConwayCborDatasetMappings.rules(ctx());
    List<RuleMapping> over = ConwayNdcReencoders.overlay(base, PV);
    assertEquals(base.size(), over.size());
    for (int i = 0; i < base.size(); i++) {
      RuleMapping b = base.get(i);
      RuleMapping o = over.get(i);
      assertEquals(b.rule(), o.rule());
      if (ConwayNdcReencoders.REENCODED.contains(b.rule())) {
        assertEquals(RuleMapping.State.DECODE_ONLY, b.state(), b.rule());
        assertEquals(RuleMapping.State.ROUND_TRIP, o.state(), b.rule());
        assertNotNull(o.reason(), "the report states the basis of " + b.rule());
        assertEquals(b.rejections(), o.rejections());
      } else {
        assertSame(b, o, b.rule() + " must not change");
      }
    }
    for (String untouched : List.of("block", "header_body", "transaction")) {
      assertEquals(RuleMapping.State.DECODE_ONLY, mapping(untouched).state(), untouched);
    }
  }

  @Test
  void theOverlayRefusesABaseRuleThatIsNotDecodeOnly() {
    List<RuleMapping> already = overlaid(); // the seven rules are ROUND_TRIP now
    assertThrows(IllegalStateException.class, () -> ConwayNdcReencoders.overlay(already, PV));
  }

  @Test
  void theVerdictIsTheOriginalMappingsNotTheOverlays() {
    // a 31-byte tx id is the wire decoder's refusal, not something to re-encode
    assertDeclaredRejection(
        "transaction_input", cat(hex("8258"), hex("1f"), fill(0x39, 31), hex("03")));
    // a byte after the item is the original single-item pre-check's refusal
    assertDeclaredRejection(
        "transaction_input", cat(hex("82"), bstr(h32(0x39)), hex("03"), hex("00")));
  }

  // ---- transaction_input --------------------------------------------------------------------

  @Test
  void aTransactionInputIsWrittenFromItsFields() {
    byte[] got = NdcTypedReencoders.transactionInput(new Transaction.Input(h32(0x11), 300));
    assertEquals("82" + "5820" + hexOf(h32(0x11)) + "19012c", hexOf(got));
  }

  @Test
  void aChangedInputFieldChangesTheBytes() {
    byte[] a = NdcTypedReencoders.transactionInput(new Transaction.Input(h32(0x11), 3));
    byte[] otherIndex = NdcTypedReencoders.transactionInput(new Transaction.Input(h32(0x11), 4));
    byte[] otherId = NdcTypedReencoders.transactionInput(new Transaction.Input(h32(0x12), 3));
    assertFalse(Arrays.equals(a, otherIndex));
    assertFalse(Arrays.equals(a, otherId));
  }

  @Test
  void anIndefiniteInputComesOutDefiniteNotAsTheInput() throws Throwable {
    byte[] indefinite = cat(hex("9f"), bstr(h32(0x11)), hex("1903e8"), hex("ff"));
    byte[] got = reencode("transaction_input", indefinite);
    assertEquals("82" + "5820" + hexOf(h32(0x11)) + "1903e8", hexOf(got));
    assertFalse(Arrays.equals(indefinite, got), "the sample's bytes must not be echoed");
  }

  // ---- drep ---------------------------------------------------------------------------------

  @Test
  void aDRepIsWrittenFromItsConstructor() {
    assertEquals("8102", hexOf(NdcTypedReencoders.drep(new Cert.DRep.AlwaysAbstain())));
    assertEquals("8103", hexOf(NdcTypedReencoders.drep(new Cert.DRep.AlwaysNoConfidence())));
    assertEquals(
        "8200581c" + hexOf(h28(0x21)),
        hexOf(NdcTypedReencoders.drep(new Cert.DRep.Cred(Credential.keyHash(h28(0x21))))));
    assertEquals(
        "8201581c" + hexOf(h28(0x21)),
        hexOf(NdcTypedReencoders.drep(new Cert.DRep.Cred(Credential.scriptHash(h28(0x21))))));
  }

  @Test
  void aKeyAndAScriptDRepOfTheSameHashDiffer() {
    assertFalse(
        Arrays.equals(
            NdcTypedReencoders.drep(new Cert.DRep.Cred(Credential.keyHash(h28(1)))),
            NdcTypedReencoders.drep(new Cert.DRep.Cred(Credential.scriptHash(h28(1))))));
  }

  @Test
  void anIndefiniteDRepComesOutDefinite() throws Throwable {
    assertEquals("8103", hexOf(reencode("drep", hex("9f03ff"))));
    assertEquals(
        "8201581c" + hexOf(h28(0x22)),
        hexOf(reencode("drep", cat(hex("9f01"), bstr(h28(0x22)), hex("ff")))));
  }

  // ---- voting_procedure ---------------------------------------------------------------------

  @Test
  void aVotingProcedureIsWrittenFromTheVoteAndTheAnchor() {
    assertEquals("8201f6", hexOf(NdcTypedReencoders.votingProcedure(Governance.Vote.YES, null)));
    assertEquals(
        "82" + "02" + "82" + "6161" + "5820" + hexOf(h32(0x31)),
        hexOf(
            NdcTypedReencoders.votingProcedure(
                Governance.Vote.ABSTAIN, new Cert.Anchor("a", h32(0x31)))));
  }

  @Test
  void aChangedVoteOrAnchorChangesTheBytes() {
    byte[] yes = NdcTypedReencoders.votingProcedure(Governance.Vote.YES, null);
    byte[] no = NdcTypedReencoders.votingProcedure(Governance.Vote.NO, null);
    byte[] anchored =
        NdcTypedReencoders.votingProcedure(Governance.Vote.YES, new Cert.Anchor("", h32(0)));
    assertFalse(Arrays.equals(yes, no));
    assertFalse(Arrays.equals(yes, anchored));
  }

  @Test
  void aVotingProcedureSampleKeepsItsAnchorAndComesOutMinimal() throws Throwable {
    // a non-minimal vote head: the record is rebuilt from the typed vote, not echoed
    byte[] sample = cat(hex("82" + "1801"), hex("82"), hex("63616263"), bstr(h32(0x32)));
    byte[] got = reencode("voting_procedure", sample);
    assertEquals("8201" + "82" + "63616263" + "5820" + hexOf(h32(0x32)), hexOf(got));
    assertFalse(Arrays.equals(sample, got));
    assertEquals("8200f6", hexOf(reencode("voting_procedure", hex("8200f6"))));
  }

  // ---- datum_option -------------------------------------------------------------------------

  @Test
  void aDatumOptionIsWrittenFromTheHashOrTheInlineBytes() {
    assertEquals(
        "8200" + "5820" + hexOf(h32(0x41)),
        hexOf(NdcTypedReencoders.datumOption(new Transaction.Output.OutputDatum(h32(0x41), null))));
    assertEquals(
        "8201" + "d818" + "42" + "0102",
        hexOf(
            NdcTypedReencoders.datumOption(new Transaction.Output.OutputDatum(null, hex("0102")))));
  }

  @Test
  void aDatumOptionWithBothOrNeitherIsRefused() {
    assertThrows(
        IllegalStateException.class,
        () ->
            NdcTypedReencoders.datumOption(new Transaction.Output.OutputDatum(h32(1), hex("01"))));
    assertThrows(
        IllegalStateException.class,
        () -> NdcTypedReencoders.datumOption(new Transaction.Output.OutputDatum(null, null)));
    assertThrows(IllegalStateException.class, () -> NdcTypedReencoders.datumOption(null));
  }

  @Test
  void anIndefiniteDatumOptionKeepsItsInlineDataVerbatimAndRebuildsTheRecord() throws Throwable {
    // the outer record is rebuilt (definite); the inline data is the memoised BinaryData, as is
    byte[] inline = hex("9f0102ff");
    byte[] sample = cat(hex("9f01"), hex("d818"), bstr(inline), hex("ff"));
    byte[] got = reencode("datum_option", sample);
    assertEquals("8201" + "d818" + "44" + "9f0102ff", hexOf(got));
    assertFalse(Arrays.equals(sample, got));
  }

  @Test
  void aHashDatumOptionSampleComesOutAsTheHashRecord() throws Throwable {
    byte[] sample = cat(hex("9f00"), bstr(h32(0x42)), hex("ff"));
    assertEquals("8200" + "5820" + hexOf(h32(0x42)), hexOf(reencode("datum_option", sample)));
  }

  // ---- redeemer -----------------------------------------------------------------------------

  private static WitnessSet.Redeemer redeemer(
      WitnessSet.Redeemer.Tag tag, int index, byte[] data, long mem, long steps) {
    return new WitnessSet.Redeemer(tag, index, new byte[0], data, mem, steps);
  }

  @Test
  void aRedeemerIsWrittenFromItsFieldsWithTheRetainedData() {
    WitnessSet.Redeemer r = redeemer(WitnessSet.Redeemer.Tag.MINT, 2, hex("07"), 3, 4);
    assertEquals("84010207820304", hexOf(NdcTypedReencoders.redeemer(r)));
  }

  @Test
  void aRedeemerIndexAboveTwoToThe31IsNotWrittenNegative() {
    WitnessSet.Redeemer r =
        redeemer(WitnessSet.Redeemer.Tag.SPEND, (int) 0xffffffffL, hex("00"), 0, 0);
    assertEquals("84001affffffff00820000", hexOf(NdcTypedReencoders.redeemer(r)));
  }

  @Test
  void aChangedRedeemerFieldChangesTheBytes() {
    byte[] base =
        NdcTypedReencoders.redeemer(redeemer(WitnessSet.Redeemer.Tag.SPEND, 1, hex("07"), 3, 4));
    for (WitnessSet.Redeemer other :
        List.of(
            redeemer(WitnessSet.Redeemer.Tag.VOTE, 1, hex("07"), 3, 4),
            redeemer(WitnessSet.Redeemer.Tag.SPEND, 2, hex("07"), 3, 4),
            redeemer(WitnessSet.Redeemer.Tag.SPEND, 1, hex("08"), 3, 4),
            redeemer(WitnessSet.Redeemer.Tag.SPEND, 1, hex("07"), 5, 4),
            redeemer(WitnessSet.Redeemer.Tag.SPEND, 1, hex("07"), 3, 5))) {
      assertFalse(Arrays.equals(base, NdcTypedReencoders.redeemer(other)));
    }
  }

  @Test
  void aRedeemerWithoutRetainedDataIsRefused() {
    assertThrows(
        IllegalStateException.class,
        () ->
            NdcTypedReencoders.redeemer(
                new WitnessSet.Redeemer(WitnessSet.Redeemer.Tag.SPEND, 0, null, null, 0, 0)));
  }

  @Test
  void anIndefiniteRedeemerComesOutDefiniteAroundTheVerbatimData() throws Throwable {
    byte[] sample =
        cat(hex("9f"), hex("03"), hex("1a000f4240"), hex("9f0102ff"), hex("820a14"), hex("ff"));
    byte[] got = reencode("redeemer", sample);
    // record and ex_units are rebuilt; the Data item is the verbatim indefinite list
    assertEquals("84031a000f42409f0102ff820a14", hexOf(got));
    assertFalse(Arrays.equals(sample, got));
    // the harness normalises the whole re-encoding, data included
    assertEquals("84031a000f4240820102820a14", hexOf(CborNormalizer.normalize(got)));
  }

  // ---- script -------------------------------------------------------------------------------

  @Test
  void aPlutusReferenceScriptIsWrittenAsItsLanguageAndBytes() throws Throwable {
    assertEquals("8201410a", hexOf(reencode("script", hex("8201410a"))));
    assertEquals("820243010203", hexOf(reencode("script", hex("820243010203"))));
    assertEquals("8203410a", hexOf(reencode("script", hex("8203410a"))));
  }

  @Test
  void aChangedPlutusLanguageOrByteChangesTheBytes() throws Throwable {
    String v1 = hexOf(reencode("script", hex("8201410a")));
    assertNotEquals(v1, hexOf(reencode("script", hex("8202410a"))));
    assertNotEquals(v1, hexOf(reencode("script", hex("8201410b"))));
  }

  @Test
  void aChunkedPlutusScriptIsADeclaredRejectionBeforeDecoderVersion12() {
    // the verdict is the wire decoder's: it is not re-encoded as one byte string
    assertDeclaredRejection("script", hex("8201" + "5f" + "410a" + "420b0c" + "ff"));
  }

  @Test
  void aNativeReferenceScriptIsWrittenFromTheTypedTree() throws Throwable {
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
    assertEquals(canonical, hexOf(reencode("script", hex(canonical))));
  }

  @Test
  void aNativeReferenceScriptWithIndefiniteContainersComesOutDefiniteFromTheTree()
      throws Throwable {
    String indefinite = "8200" + "9f01" + "9f" + "8200581c" + hexOf(h28(0x52)) + "ff" + "ff";
    String canonical = "8200" + "8201" + "81" + "8200581c" + hexOf(h28(0x52));
    byte[] got = reencode("script", hex(indefinite));
    assertEquals(canonical, hexOf(got));
    assertFalse(Arrays.equals(hex(indefinite), got));
  }

  @Test
  void aChangedNativeScriptFieldChangesTheBytes() throws Throwable {
    String a = hexOf(reencode("script", hex("8200" + "820405")));
    assertNotEquals(a, hexOf(reencode("script", hex("8200" + "820406"))));
    assertNotEquals(a, hexOf(reencode("script", hex("8200" + "820505"))));
  }

  @Test
  void aSlotAboveTwoToThe63IsWrittenUnsigned() throws Throwable {
    String sample = "8200" + "8204" + "1bffffffffffffffff";
    assertEquals(sample, hexOf(reencode("script", hex(sample))));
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
        arr(4, hex("10"), key, hex("08"), anchor), // 16 reg_drep, anchor
        arr(4, hex("10"), script, hex("09"), hex("f6")), // 16 reg_drep, nil anchor
        arr(3, hex("11"), key, hex("0a"))); // 17 unreg_drep
  }

  @Test
  void everyCanonicalCertificateArmRoundTripsToItsHandBuiltBytes() throws Throwable {
    for (byte[] cert : canonicalCertificates()) {
      assertEquals(hexOf(cert), hexOf(reencode("certificate", cert)), hexOf(cert));
    }
  }

  @Test
  void anIndefiniteCertificateComesOutDefinite() throws Throwable {
    byte[] indefinite = cat(hex("9f09"), cred(1, 0x71), hex("8102"), hex("ff"));
    byte[] got = reencode("certificate", indefinite);
    assertEquals(hexOf(arr(3, hex("09"), cred(1, 0x71), hex("8102"))), hexOf(got));
    assertFalse(Arrays.equals(indefinite, got));
  }

  @Test
  void aChangedCertificateFieldChangesTheBytes() throws Throwable {
    byte[] a = reencode("certificate", arr(3, hex("07"), cred(0, 1), hex("05")));
    byte[] otherDeposit = reencode("certificate", arr(3, hex("07"), cred(0, 1), hex("06")));
    byte[] otherCred = reencode("certificate", arr(3, hex("07"), cred(1, 1), hex("05")));
    byte[] otherTag = reencode("certificate", arr(3, hex("08"), cred(0, 1), hex("05")));
    for (byte[] other : List.of(otherDeposit, otherCred, otherTag)) {
      assertFalse(Arrays.equals(a, other));
    }
  }

  @Test
  void aRegDRepAnchorIsKeptButTags15And18AreRefusedBecauseBeanDropsTheirAnchor() throws Throwable {
    byte[] anchor = arr(2, hex("63616263"), bstr(h32(0x65)));
    // kept: bean's RegDRep carries it
    byte[] reg = arr(4, hex("10"), cred(0, 1), hex("08"), anchor);
    assertEquals(hexOf(reg), hexOf(reencode("certificate", reg)));
    // not retained: bean's decoder reads and drops the anchor of tags 15 and 18 (ConwayTx.java), so
    // the typed object cannot reproduce it. The encoder refuses whatever the sample's anchor is,
    // nil included: a nil it wrote would not come from anything bean decoded. The overlay turns the
    // refusal into an empty re-encoding (a non-pass), never into a guess.
    for (byte[] anchorOrNil : List.of(anchor, hex("f6"))) {
      byte[] update = arr(3, hex("12"), cred(0, 1), anchorOrNil);
      byte[] resign = arr(3, hex("0f"), cred(0, 1), anchorOrNil);
      assertEquals(0, reencode("certificate", update).length, hexOf(update));
      assertEquals(0, reencode("certificate", resign).length, hexOf(resign));
    }
  }

  @Test
  void aPoolRegistrationIsAcceptedByTheDecoderButNotReencoded() throws Throwable {
    byte[] pool =
        arr(
            10,
            hex("03"),
            bstr(h28(0x81)),
            bstr(h32(0x82)),
            hex("00"),
            hex("00"),
            hex("d81e820102"),
            ConwayCborDatasetWrappers.rewardAccount(),
            hex("80"),
            hex("80"),
            hex("f6"));
    // the verdict is the decoder's (it accepts); the encoder refuses, so the re-encoding is empty,
    // which the harness reports as a refusal on a valid sample and never as a pass
    assertEquals(0, reencode("certificate", pool).length);
  }

  @Test
  void theCertificateEncoderRefusesTheArmsItCannotCarry() {
    assertThrows(
        IllegalStateException.class,
        () -> NdcTypedReencoders.certificate(new Cert.PoolRegister(h28(1), h32(2))));
    Credential key = Credential.keyHash(h28(1));
    assertThrows(
        IllegalStateException.class,
        () -> NdcTypedReencoders.certificate(new Cert.ResignColdCommittee(key)));
    assertThrows(
        IllegalStateException.class,
        () -> NdcTypedReencoders.certificate(new Cert.UpdateDRep(key)));
    assertThrows(
        IllegalStateException.class,
        () ->
            NdcTypedReencoders.certificate(
                new Cert.LeiosKeyRegister(h28(1), fill(2, 96), fill(3, 48))));
  }

  @Test
  void aCertificateIsWrittenFromTheTypedRecordToo() {
    Credential key = Credential.keyHash(h28(0x91));
    assertEquals(
        hexOf(arr(3, hex("07"), cred(0, 0x91), hex("1903e8"))),
        hexOf(NdcTypedReencoders.certificate(new Cert.RegStaking(key, OptionalLong.of(1000)))));
    assertEquals(
        hexOf(arr(2, hex("00"), cred(0, 0x91))),
        hexOf(NdcTypedReencoders.certificate(new Cert.RegStaking(key, OptionalLong.empty()))));
  }
}
