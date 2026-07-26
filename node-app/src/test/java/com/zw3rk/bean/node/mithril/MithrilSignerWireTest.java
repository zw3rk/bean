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
package com.zw3rk.bean.node.mithril;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.OperationalCert;
import com.zw3rk.bean.crypto.Sum6Kes;
import com.zw3rk.bean.diagnostics.internal.json.DiagnosticsJson;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link MithrilSignerWire} — the byte-exact register-signer / register-signatures wire codec,
 * pinned against the <b>real mithril golden vectors</b> ({@code register_signer.rs} / {@code
 * register_signature.rs} @ {@code e5f3c86b}). Each round-trip decodes a deployed golden to bytes
 * and re-encodes it, asserting the hex is reproduced character-for-character — so a payload bean
 * produces is one the live aggregator would accept, proven with zero network/oracle. The
 * produce-side test additionally ties a real {@link Sum6Kes} signature through the codec + bean's
 * own KES verify.
 */
final class MithrilSignerWireTest {

  private static final String VK_GOLDEN =
      "7b22766b223a5b3134352c32332c3135382c31322c3138332c3230392c33322c3134302c33372c3132342c3136362c3231352c3136302c3231352c3235302c3133342c3135342c3235302c3234312c3230362c3139342c3232322c382c35392c33332c392c35382c322c3235312c31302c33322c3135352c3232372c3134332c3232362c35372c3135312c37342c3139392c3131372c37352c3136382c3134302c34362c3233392c3134352c37322c31362c32312c3138312c3139332c3134362c38362c3231332c3230342c3139332c3232332c32352c3135372c33342c33332c3232372c35312c3132362c3132362c3135362c36342c3232302c3139392c3231332c31362c34352c3131302c3234332c33352c3134382c37312c3231382c3132342c3132332c31362c3132312c3135322c31382c32362c3231322c3231342c3230312c3139302c3137342c3131352c39372c3234392c3235342c3131362c3234335d2c22706f70223a5b3138332c3134352c3133392c3234322c3132302c3136302c35362c3131382c3234322c3230342c39312c38392c32312c3138342c382c34372c3231332c3130352c36332c3135302c32312c3231372c352c382c3231392c3138382c3131342c3230352c3136362c31362c3234302c3234302c3231342c31362c3230342c3231382c3139332c3138312c32342c35362c34352c39392c3234342c38312c32352c35322c3232342c36372c3136382c3136392c3130392c3132322c38372c34392c3137302c3138312c3135312c31352c3235322c3139352c3231312c3233342c3139352c34392c39312c31392c35312c3234312c33332c35382c3134302c3235322c3234322c362c342c34302c32312c3136372c3234392c3235312c33362c38372c36302c39362c36392c3135322c3231302c39382c3136352c352c362c34312c39362c3233352c37352c3138335d7d";
  private static final String KESSIG_GOLDEN =
      "7b227369676d61223a7b227369676d61223a7b227369676d61223a7b227369676d61223a7b227369676d61223a7b227369676d61223a5b33322c3235332c3134372c3132382c39302c3137372c31322c3231302c3232312c37332c31332c3234332c31302c36342c39322c3139322c3131342c3231302c3231372c3133312c3131322c3137322c3231362c3138372c38382c3138362c32372c31342c3134302c3230362c38312c3234332c3132342c3131342c3234362c3130342c35362c3131342c372c3131342c35372c3232392c3135362c32332c39342c32382c3137372c36302c3131302c34332c3136362c392c3139392c3233302c3133342c37302c3233322c3131362c3130302c36382c39342c3135332c3136342c31345d2c226c68735f706b223a5b3136332c3234362c39382c3232362c31302c36302c3131322c3234312c3136372c36322c3230302c3234382c39392c3133382c3136322c3137322c3137352c31332c3138392c392c302c3234392c34322c3232392c3231312c3230362c3235302c3136372c33382c36332c3138392c3134335d2c227268735f706b223a5b3137322c3138392c3138352c3233302c3234382c39342c3235312c3138312c3137392c38362c38342c32332c3137382c3230352c3232362c382c3233312c3230372c3231302c38332c36382c3231342c3231362c37342c3135362c3130322c32382c3233302c382c35322c3130312c3234355d7d2c226c68735f706b223a5b3134302c3230372c39382c3133362c3134312c3233312c3231352c3230342c35322c3135352c38392c3232332c34382c3134392c3138352c3135352c3131342c3235352c39332c3137352c3234332c37302c3137362c3134332c32342c3132352c32392c3231392c3135302c33362c3232352c33375d2c227268735f706b223a5b3137312c3232392c3139332c3130352c3233342c31382c3232392c38312c3235352c3139322c3133302c32352c33322c3138342c312c33392c39332c3138372c382c3233332c36392c37342c35362c3130312c37302c3231332c3232342c33322c31382c3130322c3235332c35355d7d2c226c68735f706b223a5b34322c302c31382c36382c3135332c3234312c3231342c3133352c3139342c34332c3231322c35382c36322c332c3136302c3133332c34342c37342c3131312c37382c3136322c3133322c35372c32362c3138392c36372c3132372c3232352c37352c3137312c31342c3131345d2c227268735f706b223a5b3133372c3135302c39302c3139362c3232322c3234312c3137392c3133372c3130362c33362c3130322c37322c35372c37312c3130392c3235302c392c33362c3134362c3234372c37342c3231362c31322c342c35322c33372c3233342c37302c3233342c37302c36362c34315d7d2c226c68735f706b223a5b3132312c3134352c3233352c3230392c3135322c39302c3135372c3231392c35312c34302c3136372c322c3137372c3138372c39372c3135332c3138392c3130392c3234392c38392c3231372c3135302c3139322c3131302c3232322c3138332c3134362c39392c3134352c35392c3132352c3132305d2c227268735f706b223a5b32362c38352c3137332c3235302c34382c36322c33382c3231392c39312c3138392c3136382c35322c3137392c34342c39332c39362c31362c3136392c38372c31302c3137302c312c3138392c322c3235352c3131312c3230342c3233372c3138312c3137342c31362c3231385d7d2c226c68735f706b223a5b372c37382c3233342c34362c32372c3234322c332c3234312c3231342c3131322c372c34302c3131372c39372c39332c3234322c3130342c3137302c39352c3138372c37382c3134312c3233382c35392c3231302c352c3133342c3234392c3231372c31302c3132312c33345d2c227268735f706b223a5b3134312c3130332c3232332c3233332c3230322c34302c3231352c3135362c3131342c36342c3231332c35392c3233332c33362c3234372c3132342c3130392c3138312c3230302c3136342c3232302c3230352c32392c3133332c3132302c3232342c3132312c3132362c36362c3235322c37312c3233325d7d2c226c68735f706b223a5b3134352c3139352c3234312c35332c3139392c3133362c33322c3235342c3131362c3132302c3137352c3232332c31382c37352c3134362c35312c3131362c3235332c3137342c3132312c3235342c3134302c3136392c33302c3135312c33332c3134392c3131342c3130322c3132332c3139302c33325d2c227268735f706b223a5b32362c3233332c3137382c3138372c3234342c33382c3138372c3132332c3133382c33312c34352c39382c37302c38322c3232392c39302c3137372c36352c3133332c3135372c39372c3233302c35302c37382c3134362c37302c3230322c3130312c35362c32302c3234372c3231375d7d";
  private static final String OPCERT_GOLDEN =
      "5b5b5b3230332c3130392c34302c32382c3235312c39342c35322c32342c3231322c3131362c3134392c38302c3138332c3136322c312c36322c352c3133332c35372c3230342c31352c3137322c3134372c38362c3132352c35392c31322c3235332c3130312c3138342c32332c31355d2c322c3132382c5b3133382c3131302c3139322c35302c38362c332c3136382c33342c3137322c31392c39312c3133392c3139302c3134302c31382c3137372c33312c34362c3132322c3130362c3233342c3137372c3130382c3232352c3230372c342c302c35392c3233372c3133352c3130342c39382c3133332c3133312c32392c3231322c3137312c3139342c3234342c3139312c3137392c3131392c34322c37352c3135302c36312c3232362c3132312c35342c3232332c3139332c3133382c3139302c32372c3138322c3135322c35362c32312c3136302c3230372c33352c3233372c3130322c31325d5d2c5b3230372c31322c3136382c3139302c34362c3131362c3139362c3133332c3139362c3233312c3132342c3235302c3134372c33372c3137352c3231312c3234372c3139382c3134302c3133392c3234362c3130342c3132342c3232372c34392c352c3235332c3232382c3130372c39332c3133362c3134345d5d";
  private static final String SINGLESIG_GOLDEN =
      "7b227369676d61223a5b3133302c3137372c31352c3232392c32342c3235312c3234372c3137312c3139362c3231302c3134332c3131332c38362c3138392c39322c35362c3131322c33332c3139332c3231322c35342c3231342c32382c3231362c3232372c3137332c3130302c3132372c3137382c34302c39382c38372c32392c3138312c3235352c3131312c3135372c3232342c3233352c34362c3130302c3136392c3233322c3138392c3235322c38322c3133392c33365d2c22696e6465786573223a5b302c312c332c342c362c382c392c31302c31312c31322c31342c31382c32312c32322c32332c32352c32362c32372c33302c33332c33342c33382c34312c34332c35302c35382c35392c36302c36312c36322c36372c36392c37312c37332c37352c37362c37372c38312c38322c38332c38342c39302c39312c39322c39332c39372c39385d2c227369676e65725f696e646578223a327d";

  // ---- byte-exact round-trips vs the real deployed goldens ------------------

  @Test
  void verificationKeyRoundTripsTheGoldenByteForByte() {
    byte[][] vkPop = MithrilSignerWire.verificationKeyFromHex(VK_GOLDEN);
    assertEquals(96, vkPop[0].length, "vk is 96-byte G2");
    assertEquals(96, vkPop[1].length, "pop is 96 bytes");
    assertEquals(
        VK_GOLDEN,
        MithrilSignerWire.verificationKeyHex(vkPop[0], vkPop[1]),
        "re-encoding the golden vk‖pop reproduces the deployed wire hex exactly");
  }

  @Test
  void kesSignatureRoundTripsTheGoldenByteForByte() {
    byte[] sig448 = MithrilSignerWire.kesSignatureFromHex(KESSIG_GOLDEN);
    assertEquals(Sum6Kes.SIGNATURE_SIZE, sig448.length, "Sum6Kes signature is 448 bytes");
    assertEquals(
        KESSIG_GOLDEN,
        MithrilSignerWire.kesSignatureHex(sig448),
        "the 6-level-nested Sum6Kes JSON re-encodes byte-for-byte");
  }

  @Test
  void operationalCertificateRoundTripsTheGoldenByteForByte() {
    List<?> outer = (List<?>) MithrilSignerWire.parseHexJson(OPCERT_GOLDEN);
    List<?> inner = (List<?>) outer.get(0);
    OperationalCert opcert =
        new OperationalCert(
            toBytes(inner.get(0)),
            (long) (Long) inner.get(1),
            (long) (Long) inner.get(2),
            toBytes(inner.get(3)));
    byte[] coldVk = toBytes(outer.get(1));
    assertEquals(
        OPCERT_GOLDEN,
        MithrilSignerWire.opcertHex(opcert, coldVk),
        "re-encoding the golden opcert reproduces the deployed wire hex exactly");
  }

  @Test
  @SuppressWarnings("unchecked")
  void singleSignatureRoundTripsTheGoldenByteForByte() {
    Map<String, Object> obj =
        (Map<String, Object>) MithrilSignerWire.parseHexJson(SINGLESIG_GOLDEN);
    byte[] sigma = toBytes(obj.get("sigma"));
    List<?> idx = (List<?>) obj.get("indexes");
    long[] indexes = idx.stream().mapToLong(o -> (Long) o).toArray();
    long signerIndex = (Long) obj.get("signer_index");
    assertEquals(48, sigma.length, "STM single-sig sigma is 48-byte G1");
    assertEquals(2L, signerIndex);
    assertEquals(
        SINGLESIG_GOLDEN,
        MithrilSignerWire.singleSignatureHex(sigma, indexes, signerIndex),
        "re-encoding the golden single-signature reproduces the deployed wire hex exactly");
  }

  // ---- produce side: a real bean Sum6Kes signature through the codec + verify

  @Test
  void beanKesSignatureThroughTheCodecStillVerifies() {
    // A real bean forge KES key + a 192-byte vk‖pop-shaped message, signed at evolution 3.
    byte[] seed = new byte[32];
    for (int i = 0; i < 32; i++) {
      seed[i] = (byte) (i * 7 + 1);
    }
    Sum6Kes.SignKey key = Sum6Kes.genKey(seed);
    int evolutions = 3;
    for (int p = 0; p < evolutions; p++) {
      key = Sum6Kes.update(key, p);
    }
    byte[] vkey = Sum6Kes.verificationKey(Sum6Kes.genKey(seed));
    byte[] message = "192-byte vk‖pop registration payload".getBytes(StandardCharsets.US_ASCII);
    byte[] sig = Sum6Kes.sign(key, evolutions, message);

    // Encode to the mithril wire JSON, decode back, and bean's own KES verify still accepts.
    String hex = MithrilSignerWire.kesSignatureHex(sig);
    byte[] decoded = MithrilSignerWire.kesSignatureFromHex(hex);
    assertArrayEquals(sig, decoded, "wire encode→decode is identity on a real Sum6Kes signature");
    assertTrue(
        Sum6Kes.verify(vkey, evolutions, message, decoded),
        "the round-tripped signature verifies at the same evolution against the key's vkey");
  }

  // ---- MithrilStakeDistribution entity beacon + body shape ------------------

  @Test
  void mithrilStakeDistributionEntityTypeIsABareEpochInteger() {
    // Upstream serde emits the MithrilStakeDistribution(Epoch) arm with the epoch as a BARE integer
    // (Epoch is a transparent u64), not an object — openapi.yaml example
    // {"MithrilStakeDistribution":
    // 246} @ e5f3c86b. Contrast CardanoDatabase, whose beacon is a {epoch,immutable_file_number}
    // object.
    assertEquals(
        "{\"MithrilStakeDistribution\":246}",
        MithrilSignerWire.entityTypeMithrilStakeDistributionJson(246L),
        "MSD entity_type beacon is a bare epoch integer (byte-exact vs the openapi example)");
    assertEquals(
        "{\"CardanoDatabase\":{\"epoch\":10,\"immutable_file_number\":1728}}",
        MithrilSignerWire.entityTypeCardanoDatabaseJson(10L, 1728L),
        "CardanoDatabase entity_type beacon is the {epoch,immutable_file_number} object");
  }

  @Test
  @SuppressWarnings("unchecked")
  void mithrilStakeDistributionSignatureBodyMatchesTheWireShape() {
    // Decode the deployed single-sig golden and rebuild a MithrilStakeDistribution
    // register-signatures
    // body; assert the exact serde-declaration-order JSON and that entity_type is the bare epoch.
    Map<String, Object> single =
        (Map<String, Object>) MithrilSignerWire.parseHexJson(SINGLESIG_GOLDEN);
    byte[] sigma = toBytes(single.get("sigma"));
    long[] indexes = ((List<?>) single.get("indexes")).stream().mapToLong(o -> (Long) o).toArray();
    long signerIndex = (Long) single.get("signer_index");
    String signedMessage = "6a7e737c312972d2346b65ac3075696e04286d046dddaf8004121e3d5e27cc0d";

    String body =
        MithrilSignerWire.registerMithrilStakeDistributionSignatureBody(
            246L, "party_id", sigma, indexes, signerIndex, signedMessage);

    String expected =
        "{\"entity_type\":{\"MithrilStakeDistribution\":246},\"party_id\":\"party_id\","
            + "\"signature\":\""
            + MithrilSignerWire.singleSignatureHex(sigma, indexes, signerIndex)
            + "\",\"indexes\":"
            + MithrilSignerWire.longArrayJson(indexes)
            + ",\"signed_message\":\""
            + signedMessage
            + "\"}";
    assertEquals(expected, body, "the MSD /register-signatures body is byte-exact (serde order)");

    // And it parses to the RegisterSignatureMessageHttp shape with a bare-integer entity beacon.
    Map<String, Object> parsed = (Map<String, Object>) DiagnosticsJson.parse(body);
    assertEquals(
        246L,
        ((Map<String, Object>) parsed.get("entity_type")).get("MithrilStakeDistribution"),
        "the entity_type carries the epoch as a bare integer, not an object");
    assertEquals("party_id", parsed.get("party_id"));
    assertEquals(signedMessage, parsed.get("signed_message"));
  }

  // ---- compact-JSON emitter edge cases --------------------------------------

  @Test
  void byteArrayJsonEmitsUnsignedDecimalsWithoutWhitespace() {
    assertEquals("[]", MithrilSignerWire.byteArrayJson(new byte[0]));
    assertEquals(
        "[0,127,128,255]",
        MithrilSignerWire.byteArrayJson(new byte[] {0, 127, (byte) 128, (byte) 255}),
        "bytes are unsigned 0..255, comma-separated, no spaces (serde_json shape)");
    assertEquals("[1,2,3]", MithrilSignerWire.longArrayJson(new long[] {1, 2, 3}));
  }

  private static byte[] toBytes(Object jsonIntArray) {
    List<?> list = (List<?>) jsonIntArray;
    byte[] out = new byte[list.size()];
    for (int i = 0; i < out.length; i++) {
      out[i] = (byte) (long) (Long) list.get(i);
    }
    return out;
  }
}
