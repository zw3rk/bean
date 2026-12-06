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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.api.LedgerApplyTxErrorDecoder;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Wave 2, batch IL1: the ApplyTxErr wire forms of the DELEG, GOVCERT, GOV and UTXOW failures the
 * reject codec did not model (CN80, CN81, CN82, CN83, CN86, CN87, CN88, CN89, CN96, CN102, CN103,
 * CN104). The expected tails are written by hand from cardano-ledger {@code a8202cd7f3}: {@code
 * Conway/Rules/Deleg.hs:129-143} (DELEG Sum 1 {@code To Coin}, Sum 7/8 {@code To mm}), {@code
 * GovCert.hs:131-136} (Sum 4 {@code ToGroup mm}), {@code Gov.hs:261-276} (Sum 1 {@code To ga},
 * Sum 7 {@code To members}), {@code Utxow.hs:248-256} (Sum 10, 14, 18) and {@code
 * Alonzo/Rules/Utxo.hs:442-443} (OutputTooBig {@code (actualSize, maxValueSize, txOut)}).
 */
final class HardForkApplyTxErrCodecIl1Test {

  private static final HexFormat HEX = HexFormat.of();
  private static final String H28 = "581c" + "11".repeat(28);
  private static final String H32 = "5820" + "aa".repeat(32);

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static void assertTail(byte[] bytes, String expectedTail) {
    String hex = HEX.formatHex(bytes);
    assertTrue(hex.endsWith(expectedTail), hex + " should end with " + expectedTail);
  }

  private static ConwayApplyTxErr roundTrip(ConwayApplyTxErr failure, boolean dijkstra) {
    byte[] bytes =
        dijkstra
            ? HardForkApplyTxErrCodec.encodeDijkstra(failure)
            : HardForkApplyTxErrCodec.encode(failure);
    ConwayApplyTxErr back = HardForkApplyTxErrCodec.decodeFirst(bytes).orElseThrow();
    assertEquals(failure.getClass(), back.getClass(), failure.toString());
    assertArrayEquals(
        bytes,
        dijkstra
            ? HardForkApplyTxErrCodec.encodeDijkstra(back)
            : HardForkApplyTxErrCodec.encode(back),
        failure.toString());
    return back;
  }

  // ---- CN80 / CN81 / CN86: DELEG Sum 1, 7, 8 -----------------------------------------------

  /** (+) CN86: Sum 1 is {@code [1, coin]}, Sum 7 and Sum 8 carry the nested Mismatch. */
  @Test
  void delegSumOneSevenAndEightEndWithTheirUpstreamBytes() {
    String deleg = "8202" + "8201" + "8201";
    assertTail(
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.DelegIncorrectDeposit(2_000_000)),
        deleg + "8201" + "1a001e8480");
    assertTail(
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.DelegDepositMismatch(5, 2)),
        deleg + "8207" + "820502");
    assertTail(
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.DelegRefundMismatch(10, 3)),
        deleg + "8208" + "820a03");
  }

  /** (+) CN86: all three round-trip in both envelopes and project to the public API. */
  @Test
  void delegFailuresRoundTripInBothEnvelopes() {
    for (boolean dijkstra : new boolean[] {false, true}) {
      assertEquals(
          new ConwayApplyTxErr.DelegIncorrectDeposit(7),
          roundTrip(new ConwayApplyTxErr.DelegIncorrectDeposit(7), dijkstra));
      assertEquals(
          new ConwayApplyTxErr.DelegDepositMismatch(7, 5),
          roundTrip(new ConwayApplyTxErr.DelegDepositMismatch(7, 5), dijkstra));
      assertEquals(
          new ConwayApplyTxErr.DelegRefundMismatch(7, 5),
          roundTrip(new ConwayApplyTxErr.DelegRefundMismatch(7, 5), dijkstra));
    }
    assertInstanceOf(
        LedgerApplyTxErrorDecoder.DelegRefundMismatch.class,
        LedgerApplyTxErrorDecoder.decodeFirst(
                HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.DelegRefundMismatch(7, 5)))
            .orElseThrow());
    assertInstanceOf(
        LedgerApplyTxErrorDecoder.DelegIncorrectDeposit.class,
        LedgerApplyTxErrorDecoder.decodeFirst(
                HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.DelegIncorrectDeposit(7)))
            .orElseThrow());
  }

  /** (-) CN86: an unmodelled DELEG tag (0) still decodes to empty. */
  @Test
  void anUnknownDelegTagStaysEmpty() {
    byte[] zero =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(HardForkApplyTxErrCodec.CONWAY_ERA_INDEX)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeUInt(1)
            .toByteArray();
    assertTrue(HardForkApplyTxErrCodec.decodeFirst(zero).isEmpty());
  }

  // ---- CN87: GOVCERT Sum 4 ------------------------------------------------------------------

  /** (+) CN87: Conway {@code [4, provided, expected]} (ToGroup), Dijkstra nested. */
  @Test
  void drepIncorrectRefundIsGovCertSumFour() {
    assertTail(
        HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.DRepIncorrectRefund(5, 2)),
        "8202" + "8201" + "8203" + "83040502");
    assertTail(
        HardForkApplyTxErrCodec.encodeDijkstra(new ConwayApplyTxErr.DRepIncorrectRefund(5, 2)),
        "8202" + "8200" + "8201" + "8203" + "8204" + "820502");
    for (boolean dijkstra : new boolean[] {false, true}) {
      assertEquals(
          new ConwayApplyTxErr.DRepIncorrectRefund(5, 2),
          roundTrip(new ConwayApplyTxErr.DRepIncorrectRefund(5, 2), dijkstra));
    }
    assertInstanceOf(
        LedgerApplyTxErrorDecoder.DRepIncorrectRefund.class,
        LedgerApplyTxErrorDecoder.decodeFirst(
                HardForkApplyTxErrCodec.encode(new ConwayApplyTxErr.DRepIncorrectRefund(5, 2)))
            .orElseThrow());
  }

  // ---- CN82 / CN83: GOV Sum 1 and Sum 7 ----------------------------------------------------

  /** (+) CN82: {@code [1, [0, null, ppUpdate, null]]} for a parameter change without a parent. */
  @Test
  void malformedProposalCarriesTheParameterChange() {
    ConwayApplyTxErr.MalformedProposal failure =
        new ConwayApplyTxErr.MalformedProposal(
            Optional.empty(), new byte[] {(byte) 0xa1, 0x03, 0x00}, Optional.empty());
    assertTail(HardForkApplyTxErrCodec.encode(failure), "8203" + "8201" + "8400f6a10300f6");
    ConwayApplyTxErr.MalformedProposal back =
        (ConwayApplyTxErr.MalformedProposal) roundTrip(failure, false);
    assertArrayEquals(failure.protocolParamUpdate(), back.protocolParamUpdate());
    assertTrue(back.prevAction().isEmpty());
    assertTrue(back.guardrailScriptHash().isEmpty());
    roundTrip(failure, true);
  }

  /** (+) CN82: the previous action id and the guardrails hash survive the round trip. */
  @Test
  void malformedProposalKeepsParentAndGuardrail() {
    ConwayApplyTxErr.MalformedProposal failure =
        new ConwayApplyTxErr.MalformedProposal(
            Optional.of(new Transaction.Input(filled(32, 0xbb), 2)),
            new byte[] {(byte) 0xa1, 0x03, 0x00},
            Optional.of(filled(28, 0x11)));
    ConwayApplyTxErr.MalformedProposal back =
        (ConwayApplyTxErr.MalformedProposal) roundTrip(failure, false);
    assertEquals(new Transaction.Input(filled(32, 0xbb), 2), back.prevAction().orElseThrow());
    assertArrayEquals(filled(28, 0x11), back.guardrailScriptHash().orElseThrow());
  }

  /** (-) CN82: a GOV Sum 1 whose action is not a parameter change is unmodelled (empty). */
  @Test
  void malformedProposalOfAnotherActionIsEmpty() {
    byte[] infoAction =
        new CborWriter()
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(HardForkApplyTxErrCodec.CONWAY_ERA_INDEX)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(3)
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(1)
            .writeUInt(6)
            .toByteArray();
    assertTrue(HardForkApplyTxErrCodec.decodeFirst(infoAction).isEmpty());
  }

  /** (+) CN83: {@code [7, {cred => epoch}]}, keys in {@code Ord Credential} order (script first). */
  @Test
  void expirationEpochTooSmallIsAMapInCredentialOrder() {
    ConwayApplyTxErr.ExpirationEpochTooSmall failure =
        new ConwayApplyTxErr.ExpirationEpochTooSmall(
            List.of(
                new ConwayApplyTxErr.ExpirationEpochTooSmall.Member(
                    new ConwayApplyTxErr.Cred(0, filled(28, 0x11)), 5),
                new ConwayApplyTxErr.ExpirationEpochTooSmall.Member(
                    new ConwayApplyTxErr.Cred(1, filled(28, 0x22)), 6)));
    assertTail(
        HardForkApplyTxErrCodec.encode(failure),
        "8203" + "8207" + "a2" + "8201" + "581c" + "22".repeat(28) + "06" + "8200" + H28 + "05");
    ConwayApplyTxErr.ExpirationEpochTooSmall back =
        (ConwayApplyTxErr.ExpirationEpochTooSmall) roundTrip(failure, false);
    assertEquals(2, back.members().size());
    assertEquals(1, back.members().get(0).credential().kind(), "script credential first");
    assertEquals(6, back.members().get(0).epoch());
    roundTrip(failure, true);
    assertInstanceOf(
        LedgerApplyTxErrorDecoder.ExpirationEpochTooSmall.class,
        LedgerApplyTxErrorDecoder.decodeFirst(HardForkApplyTxErrCodec.encode(failure))
            .orElseThrow());
  }

  /** (+) CN96: GOV Sum 13 {@code DisallowedVotesDuringBootstrap} names its votes. */
  @Test
  void disallowedVotesDuringBootstrapRoundTrips() {
    ConwayApplyTxErr.DisallowedVotesDuringBootstrap failure =
        new ConwayApplyTxErr.DisallowedVotesDuringBootstrap(
            List.of(
                new ConwayApplyTxErr.VoterVote(
                    new ConwayApplyTxErr.Voter(2, filled(28, 0x33)),
                    new Transaction.Input(filled(32, 0x44), 1))));
    byte[] bytes = HardForkApplyTxErrCodec.encode(failure);
    assertTrue(
        HEX.formatHex(bytes).contains("8203" + "820d" + "81" + "82" + "82" + "02"),
        HEX.formatHex(bytes));
    ConwayApplyTxErr.DisallowedVotesDuringBootstrap back =
        (ConwayApplyTxErr.DisallowedVotesDuringBootstrap) roundTrip(failure, false);
    assertEquals(1, back.votes().size());
    roundTrip(failure, true);
  }

  // ---- CN88: OutputTooBigUTxO ----------------------------------------------------------------

  private static ConwayApplyTxErr.OutputTooBig.Output output(long size, long max) {
    return new ConwayApplyTxErr.OutputTooBig.Output(
        filled(29, 0x61), 5, MultiAsset.EMPTY, size, max);
  }

  /** (+) CN88: the measured size and the pp limit are on the wire and decode back. */
  @Test
  void outputTooBigCarriesSizeAndLimit() {
    ConwayApplyTxErr.OutputTooBig failure =
        new ConwayApplyTxErr.OutputTooBig(List.of(output(70, 64)));
    byte[] bytes = HardForkApplyTxErrCodec.encode(failure);
    assertTrue(HEX.formatHex(bytes).contains("83" + "1846" + "1840" + "a2"), HEX.formatHex(bytes));
    ConwayApplyTxErr.OutputTooBig back =
        (ConwayApplyTxErr.OutputTooBig) HardForkApplyTxErrCodec.decodeFirst(bytes).orElseThrow();
    assertEquals(70, back.outputs().get(0).actualSize());
    assertEquals(64, back.outputs().get(0).maxValueSize());
    byte[] dijkstra = HardForkApplyTxErrCodec.encodeDijkstra(failure);
    ConwayApplyTxErr.OutputTooBig backD =
        (ConwayApplyTxErr.OutputTooBig) HardForkApplyTxErrCodec.decodeFirst(dijkstra).orElseThrow();
    assertEquals(70, backD.outputs().get(0).actualSize());
    assertEquals(64, backD.outputs().get(0).maxValueSize());
  }

  /** (-, regression) CN88: an output built without a measure still encodes the old 0/0 form. */
  @Test
  void anUnmeasuredOutputKeepsTheZeroForm() {
    ConwayApplyTxErr.OutputTooBig failure =
        new ConwayApplyTxErr.OutputTooBig(
            List.of(new ConwayApplyTxErr.OutputTooBig.Output(filled(29, 0x61), 5, MultiAsset.EMPTY)));
    String hex = HEX.formatHex(HardForkApplyTxErrCodec.encode(failure));
    assertTrue(hex.contains("83" + "00" + "00" + "a2"), hex);
  }

  // ---- CN89 / CN103: MissingRedeemers for every purpose -------------------------------------

  /** (+) CN89/CN103: a minting entry is {@code [1, policyId]} with the script hash after it. */
  @Test
  void aMintingRedeemerIsAnAsItemPolicyId() {
    byte[] policy = filled(28, 0x11);
    byte[] item = new CborWriter().writeBytes(policy).toByteArray();
    ConwayApplyTxErr.MissingRedeemers failure =
        new ConwayApplyTxErr.MissingRedeemers(
            List.of(ConwayApplyTxErr.SpendRedeemer.ofItem(1, item, policy)));
    assertTail(
        HardForkApplyTxErrCodec.encode(failure),
        "8201" + "820a" + "81" + "82" + "8201" + H28 + H28);
  }

  /** (+) CN89/CN103: every purpose 0-5 round-trips in both envelopes, item bytes verbatim. */
  @Test
  void everyPurposeRoundTrips() {
    byte[] script = filled(28, 0x77);
    byte[][] items = {
      null,
      new CborWriter().writeBytes(filled(28, 0x11)).toByteArray(),
      new CborWriter().writeArrayHeader(2).writeUInt(1).writeBytes(filled(28, 0x12)).toByteArray(),
      new CborWriter().writeBytes(filled(29, 0xf1)).toByteArray(),
      new CborWriter().writeArrayHeader(2).writeUInt(3).writeBytes(filled(28, 0x13)).toByteArray(),
      new CborWriter()
          .writeArrayHeader(4)
          .writeUInt(5)
          .writeBytes(filled(29, 0xe1))
          .writeArrayHeader(1)
          .writeUInt(6)
          .writeArrayHeader(2)
          .writeText("")
          .writeBytes(filled(32, 0))
          .toByteArray()
    };
    for (boolean dijkstra : new boolean[] {false, true}) {
      for (int tag = 0; tag <= 5; tag++) {
        ConwayApplyTxErr.SpendRedeemer entry =
            tag == 0
                ? new ConwayApplyTxErr.SpendRedeemer(
                    new Transaction.Input(filled(32, 0x55), 3), script)
                : ConwayApplyTxErr.SpendRedeemer.ofItem(tag, items[tag], script);
        ConwayApplyTxErr.MissingRedeemers back =
            (ConwayApplyTxErr.MissingRedeemers)
                roundTrip(new ConwayApplyTxErr.MissingRedeemers(List.of(entry)), dijkstra);
        ConwayApplyTxErr.SpendRedeemer got = back.redeemers().get(0);
        assertEquals(tag, got.purposeTag(), "tag " + tag);
        assertArrayEquals(script, got.scriptHash());
        if (tag == 0) {
          assertEquals(entry.input(), got.input());
          assertEquals(null, got.rawItem());
        } else {
          assertArrayEquals(items[tag], got.rawItem(), "item of tag " + tag);
        }
      }
    }
  }

  /** (regression) CN89: the spending shape is byte-identical to the one bean always emitted. */
  @Test
  void aSpendingRedeemerKeepsItsBytes() {
    ConwayApplyTxErr.MissingRedeemers failure =
        new ConwayApplyTxErr.MissingRedeemers(
            List.of(
                new ConwayApplyTxErr.SpendRedeemer(
                    new Transaction.Input(filled(32, 0xaa), 0), filled(28, 0x11))));
    assertTail(
        HardForkApplyTxErrCodec.encode(failure),
        "8201" + "820a" + "81" + "82" + "8200" + "82" + H32 + "00" + H28);
  }

  /** (-) CN96: the API projection names a non-spending purpose instead of dropping the failure. */
  @Test
  void theApiProjectionKeepsANonSpendingEntry() {
    byte[] item = new CborWriter().writeBytes(filled(28, 0x11)).toByteArray();
    LedgerApplyTxErrorDecoder.MissingRedeemers projected =
        (LedgerApplyTxErrorDecoder.MissingRedeemers)
            LedgerApplyTxErrorDecoder.decodeFirst(
                    HardForkApplyTxErrCodec.encode(
                        new ConwayApplyTxErr.MissingRedeemers(
                            List.of(
                                ConwayApplyTxErr.SpendRedeemer.ofItem(
                                    1, item, filled(28, 0x11))))))
                .orElseThrow();
    assertEquals(1, projected.redeemers().get(0).purposeTag());
    assertArrayEquals(item, projected.redeemers().get(0).rawItem());
  }

  // ---- CN102: UTXOW Sum 14 ----------------------------------------------------------------

  /** (+) CN102: {@code [14, 258([txin, ...])]}, inputs in Ord order. */
  @Test
  void unspendableUtxoNoDatumHashIsAnInputSet() {
    ConwayApplyTxErr.UnspendableUtxoNoDatumHash failure =
        new ConwayApplyTxErr.UnspendableUtxoNoDatumHash(
            List.of(
                new Transaction.Input(filled(32, 0xaa), 0),
                new Transaction.Input(filled(32, 0x01), 1)));
    assertTail(
        HardForkApplyTxErrCodec.encode(failure),
        "8201"
            + "820e"
            + "d90102"
            + "82"
            + "82"
            + "5820"
            + "01".repeat(32)
            + "01"
            + "82"
            + H32
            + "00");
    for (boolean dijkstra : new boolean[] {false, true}) {
      ConwayApplyTxErr.UnspendableUtxoNoDatumHash back =
          (ConwayApplyTxErr.UnspendableUtxoNoDatumHash) roundTrip(failure, dijkstra);
      assertEquals(2, back.inputs().size());
    }
    assertInstanceOf(
        LedgerApplyTxErrorDecoder.UnspendableUtxoNoDatumHash.class,
        LedgerApplyTxErrorDecoder.decodeFirst(HardForkApplyTxErrCodec.encode(failure))
            .orElseThrow());
  }

  // ---- CN104: ScriptIntegrityHashMismatch (Sum 18) from protocol major 11 -------------------

  /** (regression) CN104: the pre-11 form is still Sum 13, byte for byte. */
  @Test
  void theBelowElevenFormIsStillSumThirteen() {
    ConwayApplyTxErr.ScriptIntegrityHashMismatch failure =
        new ConwayApplyTxErr.ScriptIntegrityHashMismatch(filled(32, 0xaa), null);
    assertTail(HardForkApplyTxErrCodec.encode(failure), "8201" + "830d" + "81" + H32 + "80");
    assertFalse(failure.sum18());
    assertTail(
        HardForkApplyTxErrCodec.encodeDijkstra(failure), "8201" + "820d" + "82" + "81" + H32 + "80");
  }

  /** (+) CN104: Sum 18 is {@code [18, [supplied, expected], expectedOriginalBytes]}. */
  @Test
  void theElevenFormIsSumEighteenWithTheOriginalBytes() {
    ConwayApplyTxErr.ScriptIntegrityHashMismatch failure =
        new ConwayApplyTxErr.ScriptIntegrityHashMismatch(
            filled(32, 0xaa), null, true, new byte[] {1, 2, 3});
    assertTail(
        HardForkApplyTxErrCodec.encode(failure),
        "8201" + "8312" + "82" + "81" + H32 + "80" + "81" + "43010203");
    for (boolean dijkstra : new boolean[] {false, true}) {
      ConwayApplyTxErr.ScriptIntegrityHashMismatch back =
          (ConwayApplyTxErr.ScriptIntegrityHashMismatch) roundTrip(failure, dijkstra);
      assertTrue(back.sum18());
      assertArrayEquals(new byte[] {1, 2, 3}, back.expectedOriginalBytes());
      assertArrayEquals(filled(32, 0xaa), back.provided());
      assertEquals(null, back.computed());
    }
  }

  /** (-) CN104: Sum 18 without the original bytes (SNothing) is a different, still valid, shape. */
  @Test
  void theElevenFormWithoutOriginalBytes() {
    ConwayApplyTxErr.ScriptIntegrityHashMismatch failure =
        new ConwayApplyTxErr.ScriptIntegrityHashMismatch(null, filled(32, 0xbb), true, null);
    ConwayApplyTxErr.ScriptIntegrityHashMismatch back =
        (ConwayApplyTxErr.ScriptIntegrityHashMismatch) roundTrip(failure, false);
    assertEquals(null, back.expectedOriginalBytes());
    assertTrue(back.sum18());
  }
}
