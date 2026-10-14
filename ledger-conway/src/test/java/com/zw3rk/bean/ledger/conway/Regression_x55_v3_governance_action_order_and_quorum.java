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

import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.b;
import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.constr;
import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.i;
import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.list;
import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.map;
import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.nothing;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.plutus.uplc.Builtins;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.math.BigInteger;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * X55: the {@code Set} and {@code Map} fields of a PlutusV3 {@code GovernanceAction}, and the
 * committee quorum, reach a script as the ledger holds them, not as the transaction wrote them.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3} {@code
 * eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:689-728} ({@code transGovAction}, {@code
 * transMap}; {@code cardano-ledger-conway-1.22.1.0} the same text at {@code :654-693}):
 *
 * <ul>
 *   <li>{@code TreasuryWithdrawals withdrawals _} is {@code transMap transAccountAddress
 *       transCoinToLovelace withdrawals} ({@code :700-703}), {@code Map.toList} of a {@code Map
 *       AccountAddress Coin}: ascending by the derived {@code Ord AccountAddress}, the network
 *       first ({@code Testnet < Mainnet}, {@code
 *       libs/cardano-ledger-core/src/Cardano/Ledger/BaseTypes.hs: 885-888}), then the credential
 *       ({@code Address.hs:183-190}); the key keeps the credential only ({@code
 *       Plutus/TxInfo.hs:157-158}).
 *   <li>{@code UpdateCommittee _ ccToRemove ccToAdd threshold} is {@code Set.toList ccToRemove},
 *       {@code transMap … ccToAdd} and {@code transBoundedRational threshold} ({@code :705-710}):
 *       the removed and added credentials ascending by the derived {@code Ord Credential}, {@code
 *       ScriptHashObj} before {@code KeyHashObj}, then the hash ({@code Credential.hs:98-101}); the
 *       quorum is {@code PV3.fromHaskellRatio . unboundRational} ({@code
 *       Plutus/TxInfo.hs:118-119}), the ratio the decoder built with {@code n % d} ({@code
 *       libs/cardano-ledger-binary/src/Cardano/Ledger/Binary/Plain.hs:159-168}), so in lowest
 *       terms.
 * </ul>
 *
 * <p>Each expected tree is checked twice: against the tree built with bean's primitives in the
 * ledger's order, and, through {@code serialiseData}, against the canonical bytes plutus's {@code
 * encodeData} gives it, written out by hand ({@code Constr} {@code i < 7} is tag {@code 121 + i},
 * fields and lists indefinite, maps definite).
 */
final class Regression_x55_v3_governance_action_order_and_quorum {

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static String hex(int b, int n) {
    return String.format("%02x", b).repeat(n);
  }

  private static byte[] serialiseData(byte[] data) {
    UplcAst.Const result =
        Builtins.evaluateBuiltin(
            UplcAst.BuiltinFunction.SERIALISE_DATA, List.of(new UplcAst.Const.DataValue(data)));
    return ((UplcAst.Const.ByteStringValue) result).bytes();
  }

  private static void assertV3(byte[] expectedTree, String canonicalHex, byte[] actual) {
    assertArrayEquals(expectedTree, actual, () -> HexFormat.of().formatHex(actual));
    assertEquals(canonicalHex, HexFormat.of().formatHex(serialiseData(actual)));
  }

  private static byte[] account(int header, int fill) {
    byte[] a = new byte[29];
    a[0] = (byte) header;
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] keyCred(int fill) {
    return constr(0, List.of(b(filled(28, fill))));
  }

  private static byte[] scriptCred(int fill) {
    return constr(1, List.of(b(filled(28, fill))));
  }

  private static String keyCredHex(int fill) {
    return "d8799f581c" + hex(fill, 28) + "ff";
  }

  private static String scriptCredHex(int fill) {
    return "d87a9f581c" + hex(fill, 28) + "ff";
  }

  private static Governance.GovAction.UpdateCommittee updateCommittee(
      List<Credential> removed,
      List<Governance.CommitteeMember> added,
      long numerator,
      long denominator) {
    return new Governance.GovAction.UpdateCommittee(
        Optional.empty(),
        removed,
        added,
        new Governance.UnitInterval(
            BigInteger.valueOf(numerator), BigInteger.valueOf(denominator)));
  }

  /**
   * (−) The removed set and the added map in wire order key, script, key, the ledger's order is
   * script first, then by hash.
   */
  @Test
  void updateCommitteeMembersAreInCredentialOrder() {
    byte[] actual =
        ScriptContextBuilder.governanceAction(
            updateCommittee(
                List.of(
                    Credential.keyHash(filled(28, 0x11)),
                    Credential.scriptHash(filled(28, 0x22)),
                    Credential.keyHash(filled(28, 0x05))),
                List.of(
                    new Governance.CommitteeMember(Credential.keyHash(filled(28, 0x11)), 50),
                    new Governance.CommitteeMember(Credential.scriptHash(filled(28, 0x33)), 60),
                    new Governance.CommitteeMember(Credential.keyHash(filled(28, 0x04)), 70)),
                1,
                2));
    byte[] expected =
        constr(
            4,
            List.of(
                nothing(),
                list(List.of(scriptCred(0x22), keyCred(0x05), keyCred(0x11))),
                map(
                    List.of(
                        new byte[][] {scriptCred(0x33), i(60)},
                        new byte[][] {keyCred(0x04), i(70)},
                        new byte[][] {keyCred(0x11), i(50)})),
                constr(0, List.of(i(1), i(2)))));
    String canonical =
        "d87d9f"
            + "d87a80"
            + "9f"
            + scriptCredHex(0x22)
            + keyCredHex(0x05)
            + keyCredHex(0x11)
            + "ff"
            + "a3"
            + scriptCredHex(0x33)
            + "183c"
            + keyCredHex(0x04)
            + "1846"
            + keyCredHex(0x11)
            + "1832"
            + "d8799f0102ff"
            + "ff";
    assertV3(expected, canonical, actual);
  }

  /** (−) A quorum written 2/4 reaches the script as 1/2; 0/5 as 0/1; 6/6 as 1/1. */
  @Test
  void theQuorumIsInLowestTerms() {
    long[][] cases = {{2, 4, 1, 2}, {0, 5, 0, 1}, {6, 6, 1, 1}, {9, 12, 3, 4}};
    for (long[] c : cases) {
      byte[] actual =
          ScriptContextBuilder.committeeQuorum(
              new Governance.UnitInterval(BigInteger.valueOf(c[0]), BigInteger.valueOf(c[1])));
      assertV3(
          constr(0, List.of(i(c[2]), i(c[3]))),
          "d8799f" + String.format("%02x%02x", c[2], c[3]) + "ff",
          actual);
    }
    // Inside the action, too.
    byte[] action =
        ScriptContextBuilder.governanceAction(updateCommittee(List.of(), List.of(), 10, 20));
    assertV3(
        constr(
            4, List.of(nothing(), list(List.of()), map(List.of()), constr(0, List.of(i(1), i(2))))),
        "d87d9fd87a8080a0d8799f0102ffff",
        action);
  }

  /**
   * (−) Treasury withdrawals written mainnet-key, testnet-key, testnet-script reach the script
   * testnet first, and within it the script credential first.
   */
  @Test
  void treasuryWithdrawalsAreInAccountAddressOrder() {
    Governance.GovAction.TreasuryWithdrawals tw =
        new Governance.GovAction.TreasuryWithdrawals(
            List.of(account(0xE1, 0x01), account(0xE0, 0x09), account(0xF0, 0x0F)),
            List.of(100L, 200L, 300L),
            600,
            Optional.empty());
    byte[] expected =
        constr(
            2,
            List.of(
                map(
                    List.of(
                        new byte[][] {scriptCred(0x0F), i(300)},
                        new byte[][] {keyCred(0x09), i(200)},
                        new byte[][] {keyCred(0x01), i(100)})),
                nothing()));
    String canonical =
        "d87b9f"
            + "a3"
            + scriptCredHex(0x0F)
            + "19012c"
            + keyCredHex(0x09)
            + "18c8"
            + keyCredHex(0x01)
            + "1864"
            + "d87a80"
            + "ff";
    assertV3(expected, canonical, ScriptContextBuilder.governanceAction(tw));
  }

  /**
   * (+) A proposal written in the ledger's order with a quorum in lowest terms keeps its bytes:
   * {@code ScriptContextBuilderTest}'s single-entry arms, and a sorted multi-entry action.
   */
  @Test
  void anActionAlreadyInLedgerOrderKeepsItsBytes() {
    byte[] actual =
        ScriptContextBuilder.governanceAction(
            updateCommittee(
                List.of(
                    Credential.scriptHash(filled(28, 0x22)), Credential.keyHash(filled(28, 0x05))),
                List.of(new Governance.CommitteeMember(Credential.keyHash(filled(28, 0x77)), 50)),
                2,
                3));
    assertV3(
        constr(
            4,
            List.of(
                nothing(),
                list(List.of(scriptCred(0x22), keyCred(0x05))),
                map(List.<byte[][]>of(new byte[][] {keyCred(0x77), i(50)})),
                constr(0, List.of(i(2), i(3))))),
        "d87d9fd87a809f"
            + scriptCredHex(0x22)
            + keyCredHex(0x05)
            + "ffa1"
            + keyCredHex(0x77)
            + "1832d8799f0203ffff",
        actual);
    Governance.GovAction.TreasuryWithdrawals tw =
        new Governance.GovAction.TreasuryWithdrawals(
            List.of(account(0xF0, 0x02), account(0xE0, 0x01)),
            List.of(7L, 8L),
            15,
            Optional.of(filled(28, 0x55)));
    assertV3(
        constr(
            2,
            List.of(
                map(
                    List.of(
                        new byte[][] {scriptCred(0x02), i(7)}, new byte[][] {keyCred(0x01), i(8)})),
                constr(0, List.of(b(filled(28, 0x55)))))),
        "d87b9fa2"
            + scriptCredHex(0x02)
            + "07"
            + keyCredHex(0x01)
            + "08d8799f581c"
            + hex(0x55, 28)
            + "ffff",
        ScriptContextBuilder.governanceAction(tw));
  }
}
