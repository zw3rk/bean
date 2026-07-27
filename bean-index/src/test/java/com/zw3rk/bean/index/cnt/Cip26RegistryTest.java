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
package com.zw3rk.bean.index.cnt;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.kalxas.model.AssetId;
import java.nio.charset.StandardCharsets;
import java.util.HexFormat;
import org.junit.jupiter.api.Test;

/** CIP-26 off-chain token registry parse + overlay (ADR-0011; rules 4/8). */
final class Cip26RegistryTest {

  private static final HexFormat HEX = HexFormat.of();
  private final AssetId bean = new AssetId(fill(), "BEAN".getBytes(StandardCharsets.UTF_8));

  private static byte[] fill() {
    byte[] p = new byte[28];
    java.util.Arrays.fill(p, (byte) 0x0A);
    return p;
  }

  private String mappingJson() {
    return "{"
        + "\"subject\":\""
        + Cip26Registry.subjectOf(bean)
        + "\","
        + "\"name\":{\"value\":\"Bean Token\",\"sequenceNumber\":0,\"signatures\":[]},"
        + "\"ticker\":{\"value\":\"BEAN\",\"sequenceNumber\":0,\"signatures\":[]},"
        + "\"decimals\":{\"value\":6,\"sequenceNumber\":0,\"signatures\":[]},"
        + "\"url\":{\"value\":\"https://bean.example\",\"sequenceNumber\":0},"
        + "\"description\":{\"value\":\"A test token\",\"sequenceNumber\":0},"
        + "\"logo\":{\"value\":\"iVBORw0KGgo=\",\"sequenceNumber\":0}"
        + "}";
  }

  @Test
  void parsesSignedPropertyEntry() {
    Cip26Entry e = Cip26Registry.parseEntry(mappingJson());
    assertEquals(Cip26Registry.subjectOf(bean), e.subject());
    assertEquals("Bean Token", e.name());
    assertEquals("BEAN", e.ticker());
    assertEquals(6, e.decimalsOpt().orElseThrow());
    assertEquals("https://bean.example", e.url());
    assertEquals("A test token", e.description());
    assertEquals("iVBORw0KGgo=", e.logoBase64());
  }

  @Test
  void registersAndOverlaysByAsset() {
    Cip26Registry registry = new Cip26Registry().add(mappingJson());
    assertEquals("BEAN", registry.lookup(bean).orElseThrow().ticker());
    assertEquals(6, registry.decimals(bean).orElseThrow());

    AssetId other = new AssetId(fill(), "OTHER".getBytes(StandardCharsets.UTF_8));
    assertTrue(registry.lookup(other).isEmpty());
    assertTrue(registry.decimals(other).isEmpty(), "unregistered -> caller defaults to 0 / CIP-68");
  }

  @Test
  void subjectIsPolicyConcatAssetNameHex() {
    assertEquals(
        HEX.formatHex(bean.policyId()) + HEX.formatHex(bean.assetName()),
        Cip26Registry.subjectOf(bean));
  }

  @Test
  void toleratesBareValuesAndRejectsMalformed() {
    Cip26Entry bare = Cip26Registry.parseEntry("{\"subject\":\"abcd\",\"ticker\":\"X\"}");
    assertEquals("X", bare.ticker());
    assertThrows(IllegalArgumentException.class, () -> Cip26Registry.parseEntry("[]"));
    assertThrows(
        IllegalArgumentException.class,
        () -> Cip26Registry.parseEntry("{\"name\":{\"value\":\"x\"}}"));
  }

  @Test
  void rejectsMalformedDecimalsInsteadOfTruncating() {
    assertThrows(
        IllegalArgumentException.class,
        () -> Cip26Registry.parseEntry("{\"subject\":\"abcd\",\"decimals\":{\"value\":6.5}}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> Cip26Registry.parseEntry("{\"subject\":\"abcd\",\"decimals\":{\"value\":6.0}}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> Cip26Registry.parseEntry("{\"subject\":\"abcd\",\"decimals\":{\"value\":-1}}"));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            Cip26Registry.parseEntry("{\"subject\":\"abcd\",\"decimals\":{\"value\":2147483648}}"));
    assertThrows(
        IllegalArgumentException.class,
        () -> Cip26Registry.parseEntry("{\"subject\":\"abcd\",\"decimals\":{\"value\":\"6\"}}"));
  }
}
