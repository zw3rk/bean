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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bodyWith;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.bstr;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.rewardAccount;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.txWithBody;
import static com.zw3rk.bean.ledger.conway.TailFieldFixtures.filled;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Dijkstra's {@code poolOwnersWitnessRequired} (cardano-ledger {@code 7e72138b}, {@code
 * eras/dijkstra/impl/src/Cardano/Ledger/Dijkstra/UTxO.hs:187-202}) as bean models it: {@link
 * PoolParamsFingerprint} is {@code withoutBlsKey a == withoutBlsKey b}, {@link
 * CertState#poolOwnersWitnessRequired} is the lookup in {@code psStakePools} and {@code
 * psFutureStakePoolParams}, and {@link WitnessValidator} drops the owners an exempt certificate
 * added to the tx's needed keys and no others. Hand-built inputs; the real transaction is {@code
 * Regression_w49_pool_owners_need_not_sign_a_bls_only_reregistration} in ledger-dijkstra.
 */
final class W49PoolOwnerWitnessRuleTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final byte[] OPERATOR = filled(28, 0xAA);
  private static final byte[] OWNER = filled(28, 0x11);
  private static final byte[] OTHER_OWNER = filled(28, 0x12);
  private static final String OPERATOR_HEX = HEX.formatHex(OPERATOR);

  /** {@code [3, operator, vrf, pledge, cost, margin, reward, owners, relays, metadata]}. */
  private static byte[] cert(
      String cost, String margin, byte[] owners, String relays, String metadata) {
    return cat(
        hex("8a03"),
        bstr(OPERATOR),
        bstr(filled(32, 0xBB)),
        hex("00" + cost + margin),
        rewardAccount(),
        owners,
        hex(relays),
        hex(metadata));
  }

  private static byte[] owners(byte[]... keys) {
    byte[][] parts = new byte[keys.length + 1][];
    parts[0] = new byte[] {(byte) (0x80 + keys.length)};
    for (int i = 0; i < keys.length; i++) {
      parts[i + 1] = bstr(keys[i]);
    }
    return cat(parts);
  }

  private static Transaction tx(byte[]... certs) {
    byte[] list = cat(new byte[][] {new byte[] {(byte) (0x80 + certs.length)}});
    byte[][] parts = new byte[certs.length + 1][];
    parts[0] = list;
    System.arraycopy(certs, 0, parts, 1, certs.length);
    return ConwayTx.decodeTransaction(txWithBody(bodyWith(4, cat(parts))), 9).body();
  }

  private static Cert.PoolRegister registration(Transaction tx) {
    return (Cert.PoolRegister) tx.certificates().certs().get(0);
  }

  private static final byte[] BASE =
      cert(
          "1a0a21fe80",
          "d81e820114",
          owners(OWNER),
          "81830119" + "0bc2" + "6a6e636f64696e672e6c69",
          "f6");

  private static String fp(byte[] cert) {
    return PoolParamsFingerprint.of(registration(tx(cert)));
  }

  // ---- the equality ---------------------------------------------------------------------------

  @Test
  void theSameParametersFingerprintAlike() {
    assertEquals(fp(BASE), fp(BASE));
  }

  /** {@code UnitInterval} is a reduced rational: 2/40 is 1/20. */
  @Test
  void aMarginIsComparedAsAReducedRational() {
    byte[] twoFortieths =
        cert(
            "1a0a21fe80",
            "d81e8202182" + "8",
            owners(OWNER),
            "81830119" + "0bc2" + "6a6e636f64696e672e6c69",
            "f6");
    assertEquals(fp(BASE), fp(twoFortieths));
  }

  /** {@code sppOwners} is a {@code Set}: order is not part of the value. */
  @Test
  void ownersAreComparedAsASet() {
    byte[] ab = cert("1a0a21fe80", "d81e820114", owners(OWNER, OTHER_OWNER), "80", "f6");
    byte[] ba = cert("1a0a21fe80", "d81e820114", owners(OTHER_OWNER, OWNER), "80", "f6");
    assertEquals(fp(ab), fp(ba));
  }

  @Test
  void everyOtherParameterIsPartOfTheValue() {
    String base = fp(BASE);
    assertNotEquals(
        base,
        fp(
            cert(
                "1a0a21fe81",
                "d81e820114",
                owners(OWNER),
                "81830119" + "0bc2" + "6a6e636f64696e672e6c69",
                "f6")),
        "cost");
    assertNotEquals(
        base,
        fp(
            cert(
                "1a0a21fe80",
                "d81e820214",
                owners(OWNER),
                "81830119" + "0bc2" + "6a6e636f64696e672e6c69",
                "f6")),
        "margin");
    assertNotEquals(
        base,
        fp(
            cert(
                "1a0a21fe80",
                "d81e820114",
                owners(OTHER_OWNER),
                "81830119" + "0bc2" + "6a6e636f64696e672e6c69",
                "f6")),
        "owners");
    assertNotEquals(
        base, fp(cert("1a0a21fe80", "d81e820114", owners(OWNER), "80", "f6")), "relays");
    assertNotEquals(
        base,
        fp(
            cert(
                "1a0a21fe80",
                "d81e820114",
                owners(OWNER),
                "81830119" + "0bc2" + "6a6e636f64696e672e6c69",
                "8261" + "75" + "5820" + "00".repeat(32))),
        "metadata");
    assertNotEquals(
        base,
        fp(
            cert(
                "00",
                "d81e820114",
                owners(OWNER),
                "81830119" + "0bc2" + "6a6e636f64696e672e6c69",
                "f6")),
        "pledge");
  }

  // ---- the state lookup -----------------------------------------------------------------------

  private static CertState registered(Cert.PoolRegister first) {
    return CertState.EMPTY.applyCertificates(
        new Certificates(0, 0, true, 0L, 0L, List.of(first)), 0L, 500_000_000L, 0L);
  }

  @Test
  void aNewPoolNeedsItsOwners() {
    assertTrue(CertState.EMPTY.poolOwnersWitnessRequired(registration(tx(BASE))));
  }

  @Test
  void aRegisteredPoolReregisteredUnchangedNeedsNoOwner() {
    CertState state = registered(registration(tx(BASE)));
    assertFalse(state.poolOwnersWitnessRequired(registration(tx(BASE))));
    byte[] cheaper = cert("1a0a21fe7f", "d81e820114", owners(OWNER), "80", "f6");
    assertTrue(state.poolOwnersWitnessRequired(registration(tx(cheaper))));
  }

  /** Once a changed registration is pending it is the one compared, not the active one. */
  @Test
  void thePendingRegistrationIsTheLatest() {
    byte[] changed = cert("1a0a21fe81", "d81e820114", owners(OWNER), "80", "f6");
    CertState state = registered(registration(tx(BASE)));
    CertState pending =
        state.applyCertificates(
            new Certificates(0, 0, true, 0L, 0L, List.of(registration(tx(changed)))),
            0L,
            500_000_000L,
            0L);
    assertTrue(
        pending.poolOwnersWitnessRequired(registration(tx(BASE))), "the active one is stale");
    assertFalse(pending.poolOwnersWitnessRequired(registration(tx(changed))));
  }

  @Test
  void aStateThatTracksNoParametersAsksForTheOwners() {
    CertState tracked = CertState.registeredPools(java.util.Set.of(OPERATOR_HEX));
    assertTrue(tracked.poolOwnersWitnessRequired(registration(tx(BASE))));
    CertState unknown =
        new CertState(
            Map.of(),
            Map.of(),
            Map.of(OPERATOR_HEX, 0L),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(),
            Map.of(OPERATOR_HEX, PoolParamsFingerprint.UNKNOWN),
            Map.of(),
            ConstitutionalCommitteeState.UNKNOWN);
    assertTrue(unknown.poolOwnersWitnessRequired(registration(tx(BASE))));
  }

  // ---- the witness check ----------------------------------------------------------------------

  private static String missing(Transaction tx, boolean ownersRequired) {
    WitnessValidator validator = new WitnessValidator(Map.of(), -1);
    if (!ownersRequired) {
      validator.setPoolOwnersRequired(registration -> false);
    }
    ValidationException e =
        assertThrows(
            ValidationException.class,
            () -> validator.requireWitnesses(tx, new WitnessSet(List.of()), List.of()));
    return e.getMessage();
  }

  @Test
  void anExemptCertificateDropsOnlyItsOwnersFromTheNeededKeys() {
    Transaction tx = tx(BASE);
    String all = missing(tx, true);
    assertTrue(all.contains(HEX.formatHex(OWNER)) && all.contains(OPERATOR_HEX), all);
    String exempt = missing(tx, false);
    assertFalse(exempt.contains(HEX.formatHex(OWNER)), exempt);
    assertTrue(exempt.contains(OPERATOR_HEX), "the operator always signs: " + exempt);
  }

  /** The owner is also a delegating stake credential: that need survives the exemption. */
  @Test
  void aKeyNeededForAnotherReasonStaysNeeded() {
    byte[] delegation = cat(hex("830282" + "00"), bstr(OWNER), bstr(OPERATOR));
    Transaction tx = tx(BASE, delegation);
    assertTrue(missing(tx, false).contains(HEX.formatHex(OWNER)));
  }

  /** Conway, W42 and a missing predicate are unchanged: the owners always sign. */
  @Test
  void withoutThePredicateEveryOwnerSigns() {
    assertTrue(missing(tx(BASE), true).contains(HEX.formatHex(OWNER)));
  }
}
