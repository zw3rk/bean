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
import static com.zw3rk.bean.ledger.conway.ScriptDataBuilder.nothing;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.plutus.uplc.Builtins;
import com.zw3rk.bean.plutus.uplc.UplcAst;
import java.lang.reflect.Method;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * Plutus V4 step L2 (J4), the valid neighbour: the V3 products the V4 encoders re-shape keep their
 * V3 encoding, {@code Constr 0 fields}. This is plutus's own case "legacy encodings unchanged"
 * ({@code plutus-ledger-api/test/Spec/V4/Encoding.hs:427-434} at plutus {@code 261766ad}), checked
 * against bean's existing V3 helpers, which the V4 work leaves as they are.
 *
 * <p>The rule: the V3 types derive {@code makeIsDataSchemaIndexed … [(…, 0)]} ({@code
 * PlutusLedgerApi/V3/Tx.hs:81} {@code TxOutRef}; {@code V3/Contexts.hs:686} {@code
 * GovernanceActionId}, {@code :692} {@code Constitution}, {@code :695} {@code ProtocolVersion}),
 * and plutus-tx's {@code Rational} is the pair {@code (n, d)} ({@code PlutusTx/Ratio.hs:156-158}).
 * The ledger hands a PlutusV3 script exactly these at the pin, cardano-ledger {@code a8202cd7f3}
 * {@code eras/conway/impl/src/Cardano/Ledger/Conway/TxInfo.hs:570-571} ({@code transTxIn}), {@code
 * :682-684} ({@code transGovActionId}), {@code :710} ({@code transBoundedRational}), {@code :721}
 * ({@code PV3.Constitution}), {@code :772} ({@code transProtVer}); and at the relays' {@code
 * cardano-ledger-conway-1.22.1.0}, {@code :538-539, :647-649, :675, :686, :736}, the same.
 *
 * <p>Each tree is checked twice: against the tree built with bean's primitives, and, through {@code
 * serialiseData}, against the canonical bytes plutus's {@code encodeData} gives that tree ({@code
 * PlutusCore/Data.hs:146-166}), written out by hand. The V3 {@code AssetClass} of the same upstream
 * case has no bean helper (no V3 script context carries it), so it is not checked here. The helpers
 * that {@link ScriptContextBuilder} keeps private are reached by reflection.
 */
final class PlutusV3LegacyEncodingTest {

  private static final byte[] TX_ID = "transaction".getBytes(StandardCharsets.US_ASCII);

  private static byte[] privateHelper(String name, Class<?> parameter, Object argument)
      throws ReflectiveOperationException {
    Method m = ScriptContextBuilder.class.getDeclaredMethod(name, parameter);
    m.setAccessible(true);
    return (byte[]) m.invoke(null, argument);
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

  /** {@code V3.TxOutRef txId 2} = {@code Constr 0 [B "transaction", I 2]} ({@code :428}). */
  @Test
  void transactionReference() {
    assertV3(
        constr(0, List.of(b(TX_ID), i(2))),
        "d8799f4b7472616e73616374696f6e02ff",
        ScriptDataBuilder.txOutRef(new Transaction.Input(TX_ID, 2)));
  }

  /**
   * {@code V3.GovernanceActionId txId 2} = {@code Constr 0 [B "transaction", I 2]} ({@code :429}).
   */
  @Test
  void governanceActionIdentifier() throws ReflectiveOperationException {
    assertV3(
        constr(0, List.of(b(TX_ID), i(2))),
        "d8799f4b7472616e73616374696f6e02ff",
        privateHelper(
            "plutusGovActionId",
            Governance.GovActionId.class,
            new Governance.GovActionId(TX_ID, 2)));
  }

  /** {@code V3.ProtocolVersion 11 0} = {@code Constr 0 [I 11, I 0]} ({@code :430}). */
  @Test
  void protocolVersion() throws ReflectiveOperationException {
    assertV3(
        constr(0, List.of(i(11), i(0))),
        "d8799f0b00ff",
        privateHelper(
            "protocolVersion",
            Governance.ProtocolVersion.class,
            new Governance.ProtocolVersion(11, 0)));
  }

  /**
   * {@code V3.Constitution Nothing} = {@code Constr 0 [Nothing]} ({@code :431}). bean writes it
   * inside the {@code NewConstitution} arm ({@code Constr 5 [Maybe GovernanceActionId,
   * Constitution]}), so the arm is checked with both {@code Maybe}s empty.
   */
  @Test
  void constitution() throws ReflectiveOperationException {
    assertV3(
        constr(5, List.of(nothing(), constr(0, List.of(nothing())))),
        "d87e9fd87a80d8799fd87a80ffff",
        privateHelper(
            "governanceAction",
            Governance.GovAction.class,
            new Governance.GovAction.NewConstitution(
                Optional.empty(), Optional.empty(), Optional.empty())));
  }

  /** {@code Ratio.unsafeRatio 1 2} = {@code Constr 0 [I 1, I 2]} ({@code :432}), the quorum. */
  @Test
  void rational() throws ReflectiveOperationException {
    assertV3(
        constr(0, List.of(i(1), i(2))),
        "d8799f0102ff",
        privateHelper(
            "committeeQuorum",
            Governance.UnitInterval.class,
            new Governance.UnitInterval(BigInteger.ONE, BigInteger.TWO)));
  }
}
