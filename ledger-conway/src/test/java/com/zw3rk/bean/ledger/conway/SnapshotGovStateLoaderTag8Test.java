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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * DEBUG-EPOCHSTATE (tag 8): the snapshot decodes the splice reads — future pparams, the ratify
 * enacted items and enact fields, and the pulser's DRep states and proposals. All fixtures are
 * hand-built {@code ConwayGovState} arrays, so each shape is pinned independently of the
 * encoders.
 */
class SnapshotGovStateLoaderTag8Test {

  private static final HexFormat HEX = HexFormat.of();

  private static String bytes28(int b) {
    return String.format("%02x", b).repeat(28);
  }

  private static String bytes32(int b) {
    return String.format("%02x", b).repeat(32);
  }

  /** One {@code GovActionState}: {@code [id, cc, drep, pool, procedure, proposedIn, expiresAfter]}. */
  private static String gas(int txByte) {
    return "87" + "825820" + bytes32(txByte) + "00" + "a0a0a0" + "f6" + "00" + "01";
  }

  private static String credKey(int b) {
    return "8200" + "581c" + bytes28(b);
  }

  private static final String ANCHOR = "82" + "6b687474703a2f2f782e796f" + "5820" + bytes32(0xAA);

  private static final String ROOTS = "84" + "80".repeat(4);

  /**
   * A minimal but complete {@code ConwayGovState} with the given future-pparams item; everything
   * else is empty/absent-shaped.
   */
  private static byte[] govWithFuture(String future) {
    String gov =
        "87"
            + "82"
            + ROOTS
            + "a0" // proposals = [roots, omap]
            + "80" // no committee
            + "82"
            + ANCHOR
            + "f6" // constitution = [anchor, no guardrails]
            + "a0" // curPParams
            + "a10102" // prevPParams
            + future
            + "82" // dRepPulsingState = [PulsingSnapshot, RatifyState]
            + "84"
            + "a0a0a0a0" // PulsingSnapshot = [proposals, distr, dreps, pools], all empty
            + "84"
            + "87"
            + "80" // enact committee: none
            + "82"
            + ANCHOR
            + "f6" // enact constitution
            + "a0" // enact curPParams
            + "a10102" // enact prevPParams
            + "00" // enact treasury
            + "a0" // enact withdrawals
            + ROOTS // enact prevGovActionIds
            + "80" // rsEnacted: empty seq
            + "d9010280" // rsExpired: empty tag-258 set
            + "f4"; // not delayed
    return HEX.parseHex(gov);
  }

  @Test
  void futureNoUpdateIsTheBareTag() {
    SnapshotGovStateLoader.SnapshotFuturePParams f =
        SnapshotGovStateLoader.decodeFuturePParams(govWithFuture("8100"));
    assertTrue(f.noUpdate());
    assertFalse(f.definite());
    assertNull(f.pparamsOrNull());
  }

  @Test
  void futureDefiniteCarriesTheBlob() {
    SnapshotGovStateLoader.SnapshotFuturePParams f =
        SnapshotGovStateLoader.decodeFuturePParams(govWithFuture("8201a0"));
    assertFalse(f.noUpdate());
    assertTrue(f.definite());
    assertEquals("a0", HEX.formatHex(f.pparamsOrNull()));
  }

  @Test
  void futurePotentialNothingIsTheEmptyMaybe() {
    SnapshotGovStateLoader.SnapshotFuturePParams f =
        SnapshotGovStateLoader.decodeFuturePParams(govWithFuture("820280"));
    assertFalse(f.noUpdate());
    assertFalse(f.definite());
    assertNull(f.pparamsOrNull());
  }

  @Test
  void futurePotentialJustCarriesTheBlob() {
    SnapshotGovStateLoader.SnapshotFuturePParams f =
        SnapshotGovStateLoader.decodeFuturePParams(govWithFuture("820281a0"));
    assertFalse(f.noUpdate());
    assertFalse(f.definite());
    assertEquals("a0", HEX.formatHex(f.pparamsOrNull()));
  }

  @Test
  void futureUnknownTagRefuses() {
    assertThrows(
        IllegalArgumentException.class,
        () -> SnapshotGovStateLoader.decodeFuturePParams(govWithFuture("820381a0")));
  }

  @Test
  void ratifyEnactedItemsAreVerbatim() {
    String enacted = "82" + gas(0x11) + gas(0x22);
    String gov =
        "87"
            + "82"
            + ROOTS
            + "a0"
            + "80"
            + "82"
            + ANCHOR
            + "f6"
            + "a0"
            + "a10102"
            + "8100"
            + "82"
            + "84"
            + "a0a0a0a0"
            + "84"
            + "87"
            + "80"
            + "82"
            + ANCHOR
            + "f6"
            + "a0"
            + "a10102"
            + "00"
            + "a0"
            + ROOTS
            + enacted
            + "d9010280"
            + "f4";
    List<byte[]> items = SnapshotGovStateLoader.decodeRatifyEnactedItems(HEX.parseHex(gov));
    assertEquals(
        List.of(gas(0x11), gas(0x22)), items.stream().map(HEX::formatHex).toList());
  }

  @Test
  void ratifyEnactFieldsAreDecoded() {
    String gov =
        "87"
            + "82"
            + ROOTS
            + "a0"
            + "81"
            + "82"
            + "a1"
            + credKey(0x01)
            + "0a"
            + "d81e820103" // committee = [[{cold: 10}], 1/3]
            + "82"
            + ANCHOR
            + "5820"
            + bytes32(0xBB) // constitution = [anchor, guardrails hash]
            + "a0"
            + "a10102"
            + "8100"
            + "82"
            + "84"
            + "a0a0a0a0"
            + "84"
            + "87"
            + "81"
            + "82"
            + "a1"
            + credKey(0x01)
            + "0a"
            + "d81e820103" // enact committee (same)
            + "82"
            + ANCHOR
            + "5820"
            + bytes32(0xBB) // enact constitution (same)
            + "a0" // enact curPParams
            + "a10304" // enact prevPParams
            + "1b0000000000000064" // enact treasury = 100
            + "a1"
            + credKey(0x02)
            + "1903e8" // enact withdrawals = {cred: 1000}
            + ROOTS
            + "80"
            + "d90102"
            + "81"
            + "82"
            + "5820"
            + bytes32(0x33)
            + "05" // one expired id
            + "f5"; // delayed
    SnapshotGovStateLoader.EnactStateFields fields =
        SnapshotGovStateLoader.decodeRatifyEnactFields(HEX.parseHex(gov));
    assertTrue(fields.committeePresent());
    assertEquals(Map.of(Credential.keyHash(HEX.parseHex(bytes28(0x01))), 10L), fields.committeeMembers());
    assertEquals(1L, fields.committeeThresholdNum());
    assertEquals(3L, fields.committeeThresholdDen());
    assertEquals(ANCHOR, HEX.formatHex(fields.constitutionAnchor()));
    assertEquals(bytes32(0xBB), HEX.formatHex(fields.guardrailsOrNull()));
    assertEquals("a10304", HEX.formatHex(fields.prevPParams()));
    assertEquals(
        Map.of(Credential.keyHash(HEX.parseHex(bytes28(0x02))), 1000L), fields.withdrawals());

    SnapshotGovStateLoader.DecodedRatifyState ratify =
        SnapshotGovStateLoader.decodeRatifyState(HEX.parseHex(gov));
    assertEquals(100L, ratify.treasury());
    assertEquals(
        List.of(new GovActionId(HEX.parseHex(bytes32(0x33)), 5)), ratify.expired());
    assertTrue(ratify.delayed());
  }

  @Test
  void pulsingDRepStatesAreParsed() {
    // The delegator set rides the tag-258 set instance on the wire (also when empty).
    String withAnchor =
        "84" + "0c" + "81" + ANCHOR + "1903e8" + "d90102" + "81" + credKey(0x09);
    String withoutAnchor = "84" + "0d" + "80" + "1907d0" + "d90102" + "80";
    String gov =
        "87"
            + "82"
            + ROOTS
            + "a0"
            + "80"
            + "82"
            + ANCHOR
            + "f6"
            + "a0"
            + "a10102"
            + "8100"
            + "82"
            + "84"
            + "80" // psProposals: empty
            + "a0" // psDRepDistr: empty
            + "a2"
            + credKey(0x07)
            + withAnchor
            + credKey(0x08)
            + withoutAnchor // psDRepState
            + "a0" // psPoolDistr: empty
            + "80"; // RatifyState
    Map<Credential, SnapshotGovStateLoader.PulsingDRepState> states =
        SnapshotGovStateLoader.decodePulsingDRepStateMap(HEX.parseHex(gov));
    assertEquals(2, states.size());
    SnapshotGovStateLoader.PulsingDRepState anchored =
        states.get(Credential.keyHash(HEX.parseHex(bytes28(0x07))));
    assertEquals(12L, anchored.expiry());
    assertEquals(ANCHOR, HEX.formatHex(anchored.anchorOrNull()));
    assertEquals(1000L, anchored.deposit());
    assertEquals(List.of(Credential.keyHash(HEX.parseHex(bytes28(0x09)))), anchored.delegators());
    SnapshotGovStateLoader.PulsingDRepState bare =
        states.get(Credential.keyHash(HEX.parseHex(bytes28(0x08))));
    assertEquals(13L, bare.expiry());
    assertNull(bare.anchorOrNull());
    assertEquals(2000L, bare.deposit());
    assertTrue(bare.delegators().isEmpty());
  }

  @Test
  void pulsingSnapshotProposalsAreTheBoundarySet() {
    String live = gas(0x11);
    String frozen = gas(0x22);
    String gov =
        "87"
            + "82"
            + ROOTS
            + "81"
            + live // proposals omap: the live (voted) item
            + "80"
            + "82"
            + ANCHOR
            + "f6"
            + "a0"
            + "a10102"
            + "8100"
            + "82"
            + "84"
            + "81"
            + frozen // psProposals: the boundary-frozen item
            + "a0a0a0"
            + "80";
    Map<GovActionId, byte[]> proposals =
        SnapshotGovStateLoader.loadPulsingSnapshotProposalsRaw(HEX.parseHex(gov));
    assertEquals(List.of(frozen), proposals.values().stream().map(HEX::formatHex).toList());
  }
}
