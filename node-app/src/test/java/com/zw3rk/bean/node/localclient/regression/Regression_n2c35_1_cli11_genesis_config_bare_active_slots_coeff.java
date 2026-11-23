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
package com.zw3rk.bean.node.localclient.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.network.protocols.era.Era;
import com.zw3rk.bean.node.genesis.ShelleyGenesis;
import com.zw3rk.bean.node.localclient.LocalStateQueryDispatcher;
import com.zw3rk.bean.node.localclient.NodeQueryState;
import java.io.InputStream;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.Arrays;
import org.junit.jupiter.api.Test;

/**
 * N2C35-1: {@code GetGenesisConfig} from a loaded {@code shelley-genesis.json} must encode {@code
 * activeSlotsCoeff} as a bare {@code [num, den]} pair — no CBOR tag 30.
 *
 * <p>Live wire proof (cardano-cli 11.2.2.0 {@code query tip} vs bean, N2C V23): bean answered the
 * Conway {@code GetGenesisConfig} query ({@code [0, [0, [6, [11]]]]}) with a 788-byte result whose
 * byte 14 is {@code 0xd8} — tag 30 opening field3 — and cli 11.2.2.0 fails there with {@code
 * DeserialiseFailure 14 "expected list len or indef"}: its Shelley-v16 {@code CompactGenesis}
 * decoder wants a bare list. Shelley's own {@code ToCBOR} pins the genesis encoding to {@code
 * shelleyProtVer} ({@code natVersion@2}), below the {@code natVersion@9} threshold where {@code
 * encodeRatio} emits the tag — hence {@code [1, 20]} bare, exactly as the table (no-genesis) path
 * already answers, live-verified against cardano-cli 10.x. The file-backed path used the tagged
 * {@code writeRatio} form instead: that was the live bug.
 *
 * <p>Grounding: the query bytes and the buggy reply are vendored byte-exact from the captures
 * ({@code captures/c2n-11.bin} file offset 93, 10 bytes; {@code captures/n2c-11.bin} file offset
 * 45, 788 bytes — the failing {@code MsgResult} whose payload byte 14 is {@code 0xd8}).
 * {@code a0}/{@code rho}/{@code tau}/{@code d} stay tag-30 unconditionally ({@code BoundedRatio}),
 * only the coefficient loses the tag. The file path writes rationals reduced ({@code tau} 0.2 as
 * {@code [1, 5]}, exactly as the captured reply carries it); the no-genesis table path pins the
 * unreduced {@code [2, 10]} ({@code LocalStateQueryDispatcherTest}), a pre-existing,
 * semantically-nil difference this fix deliberately leaves untouched.
 */
final class Regression_n2c35_1_cli11_genesis_config_bare_active_slots_coeff {

  private static byte[] resource(String name) throws Exception {
    try (InputStream in =
        Regression_n2c35_1_cli11_genesis_config_bare_active_slots_coeff.class.getResourceAsStream(
            "/n2c-cli11/" + name)) {
      byte[] bytes = in.readAllBytes();
      if (bytes.length == 0) {
        throw new IllegalStateException("empty resource: " + name);
      }
      return bytes;
    }
  }

  private static byte[] hex(String s) {
    s = s.replace(" ", "");
    byte[] out = new byte[s.length() / 2];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) Integer.parseInt(s.substring(2 * i, 2 * i + 2), 16);
    }
    return out;
  }

  /**
   * Preview's real {@code shelley-genesis.json} constants, exactly as the captured 788-byte reply
   * carries them: magic 2, {@code activeSlotsCoeff} 0.05, securityParam 432, epochLength 86400,
   * systemStart 2022-10-25T00:00:00Z, 7 federated delegates, genesis-frozen Shelley pparams with
   * protocol version [6, 0].
   */
  private static final String PREVIEW_GENESIS =
      "{\"networkMagic\": 2,"
          + " \"networkId\": \"Testnet\","
          + " \"epochLength\": 86400,"
          + " \"slotLength\": 1,"
          + " \"activeSlotsCoeff\": 0.05,"
          + " \"securityParam\": 432,"
          + " \"slotsPerKESPeriod\": 129600,"
          + " \"maxKESEvolutions\": 62,"
          + " \"updateQuorum\": 5,"
          + " \"maxLovelaceSupply\": 45000000000000000,"
          + " \"systemStart\": \"2022-10-25T00:00:00Z\","
          + " \"protocolParams\": {\"minFeeA\": 44, \"minFeeB\": 155381,"
          + " \"maxBlockBodySize\": 65536, \"maxTxSize\": 16384, \"maxBlockHeaderSize\": 1100,"
          + " \"keyDeposit\": 2000000, \"poolDeposit\": 500000000, \"eMax\": 18, \"nOpt\": 150,"
          + " \"a0\": 0.3, \"rho\": 0.003, \"tau\": 0.2, \"decentralisationParam\": 1,"
          + " \"minUTxOValue\": 1000000, \"minPoolCost\": 340000000,"
          + " \"protocolVersion\": {\"major\": 6, \"minor\": 0}},"
          + " \"genDelegs\": {"
          + "\"12b0f443d02861948a0fce9541916b014e8402984c7b83ad70a834ce\":"
          + " {\"delegate\":"
          + " \"7c54a168c731f2f44ced620f3cca7c2bd90731cab223d5167aa994e6\", \"vrf\":"
          + " \"62d546a35e1be66a2b06e29558ef33f4222f1c466adbb59b52d800964d4e60ec\"},"
          + "\"3df542796a64e399b60c74acfbdb5afa1e114532fa36b46d6368ef3a\":"
          + " {\"delegate\":"
          + " \"c44bc2f3cc7e98c0f227aa399e4035c33c0d775a0985875fff488e20\", \"vrf\":"
          + " \"4f9d334decadff6eba258b2df8ae1f02580a2628bce47ae7d957e1acd3f42a3c\"},"
          + "\"93fd5083ff20e7ab5570948831730073143bea5a5d5539852ed45889\":"
          + " {\"delegate\":"
          + " \"82a02922f10105566b70366b07c758c8134fa91b3d8ae697dfa5e8e0\", \"vrf\":"
          + " \"8a57e94a9b4c65ec575f35d41edb1df399fa30fdf10775389f5d1ef670ca3f9f\"},"
          + "\"a86cab3ea72eabb2e8aafbbf4abbd2ba5bdfd04eea26a39b126a78e4\":"
          + " {\"delegate\":"
          + " \"10257f6d3bae913514bdc96c9170b3166bf6838cca95736b0e418426\", \"vrf\":"
          + " \"1b54aad6b013145a0fc74bb5c2aa368ebaf3999e88637d78e09706d0cc29874a\"},"
          + "\"b799804a28885bd49c0e1b99d8b3b26de0fac17a5cf651ecf0c872f0\":"
          + " {\"delegate\":"
          + " \"ebe606e22d932d51be2c1ce87e7d7e4c9a7d1f7df4a5535c29e23d22\", \"vrf\":"
          + " \"b3fc06a1f8ee69ff23185d9af453503be8b15b2652e1f9fb7c3ded6797a2d6f9\"},"
          + "\"d125812d6ab973a2c152a0525b7fd32d36ff13555a427966a9cac9b1\":"
          + " {\"delegate\":"
          + " \"e302198135fb5b00bfe0b9b5623426f7cf03179ab7ba75f945d5b79b\", \"vrf\":"
          + " \"b45ca2ed95f92248fa0322ce1fc9f815a5a5aa2f21f1adc2c42c4dccfc7ba631\"},"
          + "\"ef27651990a26449a40767d5e06cdef1670a3f3ff4b951d385b51787\":"
          + " {\"delegate\":"
          + " \"0e0b11e80d958732e587585d30978d683a061831d1b753878f549d05\", \"vrf\":"
          + " \"b860ec844f6cd476c4fabb4aa1ca72d5c74d82f3835aed3c9515a35b6e048719\"}"
          + "}}";

  private static LocalStateQueryDispatcher fileBackedDispatcher() {
    return new LocalStateQueryDispatcher(
        2L,
        NodeQueryState.GENESIS,
        () -> Era.CONWAY,
        null,
        null,
        null,
        null,
        ShelleyGenesis.parse(PREVIEW_GENESIS));
  }

  /** The captured cli 11.2.2.0 query B' as the BlockQuery bytes {@link #answer} consumes. */
  private static byte[] capturedBlockQuery() throws Exception {
    byte[] wire = resource("c2n-11-query-b-prime.bin");
    assertEquals(10, wire.length);
    assertArrayEquals(hex("82 03"), Arrays.copyOfRange(wire, 0, 2), "MsgQuery tag 3 prefix");
    return Arrays.copyOfRange(wire, 2, 10);
  }

  // ----- (-) field3 is a bare [1, 20], exactly where cli 11.2.2.0 failed -----

  @Test
  void coeffFieldIsABarePairWhereCli11Failed() throws Exception {
    byte[] out = fileBackedDispatcher().answer(capturedBlockQuery());
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(1, r.readArrayHeader(), "current-era success envelope [1, ...]");
    assertEquals(15, r.readArrayHeader(), "CompactGenesis's 15 fields");
    assertArrayEquals(
        hex("83 19 07 e6 19 01 2a 00"),
        r.readRawItem().toArray(ValueLayout.JAVA_BYTE),
        "preview systemStart 2022-10-25 (day 298)");
    assertEquals(2, r.readUInt(), "preview networkMagic");
    assertEquals(0, r.readUInt(), "Testnet networkId");
    assertArrayEquals(
        hex("82 01 14"),
        r.readRawItem().toArray(ValueLayout.JAVA_BYTE),
        "activeSlotsCoeff 1/20, bare [num, den] — no tag 30 (was d8 1e 82 01 14)");
  }

  // ----- (-) whole reply is the captured 788 bytes minus the 2 tag bytes -----

  @Test
  void wholeReplyIsTheCaptureMinusTheTag() throws Exception {
    byte[] buggy = resource("n2c-11-genesis-config-reply.bin");
    assertEquals(788, buggy.length, "captured MsgResult payload");
    assertEquals(
        (byte) 0xd8, buggy[14], "captured payload byte 14 opens tag 30 (the cli 11 failure)");
    assertEquals((byte) 0x1e, buggy[15]);
    byte[] golden = resource("genesis-config-bare-coeff-golden.bin");
    assertEquals(784, golden.length);
    byte[] spliced = new byte[buggy.length - 4];
    System.arraycopy(buggy, 2, spliced, 0, 12);
    System.arraycopy(buggy, 16, spliced, 12, buggy.length - 16);
    assertArrayEquals(
        spliced, golden, "golden provenance: captured reply minus MsgResult [4,] and tag 30");
    assertArrayEquals(
        golden, fileBackedDispatcher().answer(capturedBlockQuery()), "fixed reply is the golden");
  }

  // ----- (-) the fix is not hardcoded to 1/20 -----

  @Test
  void nonUnitCoeffIsAlsoBare() throws Exception {
    String genesis =
        "{\"networkMagic\": 164, \"networkId\": \"Testnet\", \"epochLength\": 21600,"
            + " \"slotLength\": 2, \"activeSlotsCoeff\": 0.1, \"securityParam\": 108,"
            + " \"slotsPerKESPeriod\": 100, \"maxKESEvolutions\": 10, \"updateQuorum\": 3,"
            + " \"maxLovelaceSupply\": 12345, \"systemStart\": \"2026-08-07T00:00:00Z\","
            + " \"protocolParams\": {\"minFeeA\": 45, \"minFeeB\": 155382,"
            + " \"maxBlockBodySize\": 65537, \"maxTxSize\": 16385, \"maxBlockHeaderSize\": 1101,"
            + " \"keyDeposit\": 2000001, \"poolDeposit\": 500000001, \"eMax\": 19, \"nOpt\": 151,"
            + " \"a0\": 0.25, \"rho\": 0.004, \"tau\": 0.21, \"decentralisationParam\": 0.9,"
            + " \"minUTxOValue\": 1000001, \"minPoolCost\": 340000001,"
            + " \"protocolVersion\": {\"major\": 10, \"minor\": 0}}, \"genDelegs\": {}}";
    LocalStateQueryDispatcher dispatcher =
        new LocalStateQueryDispatcher(
            164L,
            NodeQueryState.GENESIS,
            () -> Era.CONWAY,
            null,
            null,
            null,
            null,
            ShelleyGenesis.parse(genesis));
    byte[] out = dispatcher.answer(hex("82 00 82 00 82 06 81 0b"));
    CborReader r = new CborReader(MemorySegment.ofArray(out));
    assertEquals(1, r.readArrayHeader());
    assertEquals(15, r.readArrayHeader());
    r.skipValue(); // systemStart
    r.skipValue(); // networkMagic
    r.skipValue(); // networkId
    assertArrayEquals(
        hex("82 01 0a"),
        r.readRawItem().toArray(ValueLayout.JAVA_BYTE),
        "activeSlotsCoeff 1/10, bare [num, den] — no tag 30");
  }
}
