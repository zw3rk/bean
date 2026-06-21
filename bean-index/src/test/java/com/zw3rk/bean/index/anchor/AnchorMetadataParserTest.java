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
package com.zw3rk.bean.index.anchor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.anchor.MetadataArchive.AnchorRecord;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@link AnchorMetadataParser}: extracts ticker/name/homepage from verified pool (CIP-6) and DRep
 * (CIP-119) blobs, and (via {@link MetadataArchive}) fills the row's convenience fields on OK —
 * while the no-parser default and malformed input leave them empty.
 */
final class AnchorMetadataParserTest {

  private static byte[] utf8(String s) {
    return s.getBytes(StandardCharsets.UTF_8);
  }

  @Test
  void parsesPoolCip6Labels() {
    AnchorMetadataParser.Parsed p =
        AnchorMetadataParser.standard()
            .parse(
                "pool",
                utf8(
                    "{\"name\":\"BEAN"
                        + " Pool\",\"ticker\":\"BEAN\",\"homepage\":\"https://bean.example\",\"description\":\"x\"}"));
    assertEquals("BEAN", p.ticker());
    assertEquals("BEAN Pool", p.name());
    assertEquals("https://bean.example", p.homepage());
  }

  @Test
  void parsesDrepCip119GivenNameUnderBodyValue() {
    AnchorMetadataParser.Parsed p =
        AnchorMetadataParser.standard()
            .parse("drep", utf8("{\"body\":{\"givenName\":{\"@value\":\"BEAN DRep\"}}}"));
    assertEquals("BEAN DRep", p.name());
    assertNull(p.ticker(), "a DRep has no ticker");
  }

  @Test
  void parsesDrepBareGivenName() {
    AnchorMetadataParser.Parsed p =
        AnchorMetadataParser.standard().parse("drep", utf8("{\"givenName\":\"Alice\"}"));
    assertEquals("Alice", p.name());
  }

  @Test
  void malformedJsonYieldsEmptyLabels() {
    AnchorMetadataParser.Parsed p = AnchorMetadataParser.standard().parse("pool", utf8("not json"));
    assertNull(p.ticker());
    assertNull(p.name());
    assertNull(p.homepage());
  }

  @Test
  void noneParserAlwaysEmpty() {
    AnchorMetadataParser.Parsed p =
        AnchorMetadataParser.none().parse("pool", utf8("{\"ticker\":\"X\"}"));
    assertNull(p.ticker());
  }

  @Test
  void archiveFillsLabelsFromVerifiedPoolMetadata() {
    byte[] doc =
        utf8("{\"name\":\"BEAN Pool\",\"ticker\":\"BEAN\",\"homepage\":\"https://bean.example\"}");
    byte[] hash = Blake2b.hash256(doc);
    Map<String, byte[]> stored = new HashMap<>();
    MetadataArchive archive =
        new MetadataArchive(
            (url, h) -> new AnchorResolver.Result(AnchorResolver.Verdict.OK, doc),
            stored::put,
            AnchorMetadataParser.standard());

    MetadataArchive.ArchiveRow row =
        archive.archive(new AnchorRecord("preview", "pool", "pool1", "https://x/meta", hash), 1L);

    assertEquals("OK", row.hashVerified());
    assertEquals("BEAN", row.ticker(), "ticker surfaced from the verified blob");
    assertEquals("BEAN Pool", row.name());
    assertEquals("https://bean.example", row.homepage());
    assertTrue(row.toJson().contains("\"ticker\":\"BEAN\""));
  }

  @Test
  void archiveLeavesLabelsEmptyWithoutAParser() {
    byte[] doc = utf8("{\"ticker\":\"BEAN\"}");
    byte[] hash = Blake2b.hash256(doc);
    MetadataArchive archive =
        new MetadataArchive(
            (url, h) -> new AnchorResolver.Result(AnchorResolver.Verdict.OK, doc), (k, v) -> {});

    MetadataArchive.ArchiveRow row =
        archive.archive(new AnchorRecord("preview", "pool", "pool1", "https://x/meta", hash), 1L);

    assertEquals("", row.ticker(), "no parser ⇒ empty labels (back-compat with the 2-arg ctor)");
  }
}
