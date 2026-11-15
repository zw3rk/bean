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
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.testkit.cbordataset.EraContext;
import com.zw3rk.bean.testkit.cbordataset.RuleMapping;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.zip.CRC32;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * Every Conway rule of the CBOR dataset, wired by {@link ConwayCborDatasetMappings}, on hand-built
 * bytes (no dataset byte is used): a minimal sample the rule's production decoder accepts (+), one
 * it rejects with a declared rejection type (-; one well-formed item, so the refusal is the cited
 * decoder's and not the mapping's single-item pre-check; script has none, see {@link #cases}), and
 * the same accepted sample with a byte after the item, which every mapping must reject. This is the
 * proof that each wrapper reaches the decoder it cites, at the report's protocol version; the
 * dataset run only measures bean against the corpus.
 */
class ConwayCborDatasetRulesTest {

  private static final int PV = 11;

  private static byte[] fill(int b, int n) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }

  private static byte[] h28(int b) {
    return fill(b, 28);
  }

  private static byte[] h32(int b) {
    return cat(hex("5820"), fill(b, 32));
  }

  private static byte[] keyCredential(int b) {
    return cat(hex("8200581c"), h28(b));
  }

  /** A Praos {@code header_body} with 10 fields of filler values: only the framing is real. */
  private static byte[] headerBody() {
    return cat(
        hex("8a0102"),
        h32(0x21),
        h32(0x22),
        h32(0x23),
        hex("825840"),
        fill(0x24, 64),
        hex("5850"),
        fill(0x25, 80),
        hex("07"),
        h32(0x26),
        hex("84"),
        h32(0x27),
        hex("0102"),
        hex("5840"),
        fill(0x28, 64),
        hex("820900"));
  }

  private static byte[] header() {
    return cat(hex("82"), headerBody(), hex("5901c0"), fill(0x29, 448));
  }

  private static byte[] block(String witnessSets) {
    return cat(hex("85"), header(), hex("80"), hex(witnessSets), hex("a0"), hex("80"));
  }

  /** rule -> {accepted sample, rejected sample}. */
  static Map<String, byte[][]> cases() {
    Map<String, byte[][]> c = new TreeMap<>();
    c.put("%constr<plutus_data>", new byte[][] {hex("d87980"), hex("00")});
    c.put(
        "%multiasset<positive_coin>",
        new byte[][] {
          cat(hex("a1581c"), h28(0x41), hex("a1416101")),
          cat(hex("a1581c"), h28(0x41), hex("a1416100"))
        });
    c.put(
        "addr_keyhash",
        new byte[][] {cat(hex("581c"), h28(0x42)), cat(hex("581b"), fill(0x42, 27))});
    c.put("address", new byte[][] {cat(hex("581d60"), h28(0x43)), hex("4100")});
    c.put(
        "alonzo_transaction_output",
        new byte[][] {
          cat(hex("82581d60"), h28(0x44), hex("0a")),
          cat(hex("a200581d60"), h28(0x44), hex("010a"))
        });
    c.put(
        "anchor",
        new byte[][] {cat(hex("8260"), h32(0x45)), cat(hex("8200"), h32(0x45))});
    c.put(
        "asset_name",
        new byte[][] {hex("43616263"), cat(hex("5821"), fill(0x46, 33))});
    c.put("auxiliary_data", new byte[][] {hex("a10763616263"), hex("63616263")});
    c.put("auxiliary_data_array", new byte[][] {hex("82a080"), hex("a0")});
    c.put(
        "auxiliary_data_hash",
        new byte[][] {h32(0x47), cat(hex("581f"), fill(0x47, 31))});
    c.put("auxiliary_data_map", new byte[][] {hex("d90103a0"), hex("a0")});
    c.put(
        "auxiliary_scripts",
        new byte[][] {cat(hex("818200581c"), h28(0x48)), hex("81820900")});
    c.put(
        "babbage_transaction_output",
        new byte[][] {
          cat(hex("a200581d60"), h28(0x49), hex("010a")),
          cat(hex("82581d60"), h28(0x49), hex("0a"))
        });
    c.put("big_int", new byte[][] {hex("182a"), hex("4100")});
    c.put("block", new byte[][] {block("80"), block("8180")});
    c.put("block_number", new byte[][] {hex("07"), hex("20")});
    c.put(
        "bootstrap_witness",
        new byte[][] {
          cat(
              hex("845820"),
              fill(0x4a, 32),
              hex("5840"),
              fill(0x4b, 64),
              hex("5820"),
              fill(0x4c, 32),
              hex("41a0")),
          hex("8400000000")
        });
    c.put(
        "bounded_bytes",
        new byte[][] {hex("420102"), cat(hex("5841"), fill(0x4d, 65))});
    c.put(
        "certificate",
        new byte[][] {
          cat(hex("8200"), keyCredential(0x31)), cat(hex("821863"), keyCredential(0x31))
        });
    c.put(
        "certificates",
        new byte[][] {cat(hex("818200"), keyCredential(0x4e)), hex("80")});
    c.put("coin", new byte[][] {hex("1864"), hex("20")});
    c.put(
        "committee_cold_credential",
        new byte[][] {keyCredential(0x4f), cat(hex("8202581c"), h28(0x4f))});
    c.put(
        "committee_hot_credential",
        new byte[][] {keyCredential(0x50), cat(hex("8202581c"), h28(0x50))});
    c.put(
        "constitution",
        new byte[][] {cat(hex("828260"), h32(0x51), hex("f6")), hex("81f6")});
    c.put("cost_models", new byte[][] {hex("a100820b15"), hex("a1008160")});
    c.put("credential", new byte[][] {keyCredential(0x32), cat(hex("8202581c"), h28(0x32))});
    c.put("data", new byte[][] {hex("d8184100"), hex("d81840")});
    c.put(
        "datum_option",
        new byte[][] {cat(hex("8200"), h32(0x33)), cat(hex("8200581f"), fill(0x33, 31))});
    c.put("dns_name", new byte[][] {hex("6b6578616d706c652e6f7267"), hex("00")});
    c.put("drep", new byte[][] {cat(hex("8201581c"), h28(0x34)), hex("8105")});
    c.put(
        "drep_credential",
        new byte[][] {keyCredential(0x52), cat(hex("8202581c"), h28(0x52))});
    c.put(
        "drep_voting_thresholds",
        new byte[][] {
          hex(
              "8ad81e820102d81e820102d81e820102d81e820102d81e820102"
                  + "d81e820102d81e820102d81e820102d81e820102d81e820102"),
          hex("81d81e820102")
        });
    c.put("epoch", new byte[][] {hex("05"), hex("20")});
    c.put(
        "ex_unit_prices",
        new byte[][] {hex("82d81e820102d81e820102"), hex("81d81e820102")});
    c.put("ex_units", new byte[][] {hex("820102"), hex("8101")});
    c.put(
        "gov_action",
        new byte[][] {cat(hex("8203"), hex("82"), h32(0x35), hex("07")), hex("8109")});
    c.put(
        "gov_action_id",
        new byte[][] {cat(hex("82"), h32(0x53), hex("00")), hex("820000")});
    c.put(
        "guardrails_script_hash",
        new byte[][] {cat(hex("581c"), h28(0x54)), hex("f6")});
    c.put("hash28", new byte[][] {cat(hex("581c"), h28(0x55)), hex("4100")});
    c.put("hash32", new byte[][] {h32(0x56), hex("4100")});
    c.put("header", new byte[][] {header(), hex("8100")});
    c.put("header_body", new byte[][] {headerBody(), hex("8100")});
    c.put("ipv4", new byte[][] {hex("4401020304"), hex("43010203")});
    c.put("ipv6", new byte[][] {cat(hex("50"), fill(0x57, 16)), hex("4401020304")});
    c.put("kes_period", new byte[][] {hex("03"), hex("20")});
    c.put("kes_vkey", new byte[][] {h32(0x58), hex("4100")});
    c.put("language", new byte[][] {hex("00"), hex("09")});
    c.put("major_protocol_version", new byte[][] {hex("0a"), hex("1863")});
    c.put("metadata", new byte[][] {hex("a1016161"), hex("a1616101")});
    c.put("metadatum", new byte[][] {hex("63616263"), hex("f6")});
    c.put(
        "mint",
        new byte[][] {
          cat(hex("a1581c"), h28(0x59), hex("a1416101")),
          cat(hex("a1581c"), h28(0x59), hex("a1416100"))
        });
    c.put("native_script", new byte[][] {cat(hex("8200581c"), h28(0x36)), hex("820900")});
    c.put("network_id", new byte[][] {hex("00"), hex("02")});
    c.put(
        "nonnegative_interval",
        new byte[][] {hex("d81e820102"), hex("d81e820100")});
    c.put("nonzero_int64", new byte[][] {hex("20"), hex("00")});
    c.put(
        "operational_cert",
        new byte[][] {
          cat(hex("84"), h32(0x5a), hex("01025840"), fill(0x5b, 64)), hex("8100")
        });
    c.put("plutus_v1_script", new byte[][] {hex("420102"), hex("00")});
    c.put("plutus_v2_script", new byte[][] {hex("420102"), hex("00")});
    c.put("plutus_v3_script", new byte[][] {hex("420102"), hex("00")});
    c.put("policy_id", new byte[][] {cat(hex("581c"), h28(0x5c)), hex("4100")});
    c.put("pool_keyhash", new byte[][] {cat(hex("581c"), h28(0x5d)), hex("4100")});
    c.put(
        "pool_metadata",
        new byte[][] {cat(hex("8260"), h32(0x5e)), hex("8160")});
    c.put(
        "pool_voting_thresholds",
        new byte[][] {
          hex("85d81e820102d81e820102d81e820102d81e820102d81e820102"),
          hex("81d81e820102")
        });
    c.put("positive_coin", new byte[][] {hex("01"), hex("00")});
    c.put(
        "proposal_procedure",
        new byte[][] {
          cat(
              hex("8400"),
              hex("581de1"),
              h28(0x37),
              hex("8106"),
              hex("826058"),
              hex("20"),
              fill(0x38, 32)),
          cat(
              hex("8400"),
              hex("581de1"),
              h28(0x37),
              hex("8109"),
              hex("826058"),
              hex("20"),
              fill(0x38, 32))
        });
    c.put(
        "proposal_procedures",
        new byte[][] {
          cat(hex("818400581de1"), h28(0x5f), hex("81068260"), h32(0x60)), hex("80")
        });
    c.put("protocol_param_update", new byte[][] {hex("a100182c"), hex("a1149f0102ff")});
    c.put("protocol_version", new byte[][] {hex("820a00"), hex("82186300")});
    c.put("redeemer", new byte[][] {hex("84010207820304"), hex("84090207820304")});
    c.put("redeemers", new byte[][] {hex("a18201028205820304"), hex("a18209008200820000")});
    c.put("relay", new byte[][] {hex("82026b" + "6578616d706c652e6f7267"), hex("820200")});
    c.put(
        "reward_account",
        new byte[][] {cat(hex("581de1"), h28(0x61)), hex("4100")});
    // (-) sample: an unknown script type; the transaction-part walk refuses the script_ref.
    c.put("script", new byte[][] {hex("8201410a"), hex("8209410a")});
    c.put("script_data_hash", new byte[][] {h32(0x62), hex("4100")});
    c.put("script_hash", new byte[][] {cat(hex("581c"), h28(0x63)), hex("4100")});
    c.put(
        "signature",
        new byte[][] {cat(hex("5840"), fill(0x64, 64)), hex("4100")});
    c.put("slot", new byte[][] {hex("09"), hex("20")});
    c.put(
        "stake_credential",
        new byte[][] {keyCredential(0x65), cat(hex("8202581c"), h28(0x65))});
    c.put("transaction", new byte[][] {tx(), hex("8100")});
    c.put("transaction_body", new byte[][] {ConwayCborDatasetWrappers.MIN_BODY, hex("a10080")});
    c.put("transaction_id", new byte[][] {h32(0x66), hex("4100")});
    c.put(
        "transaction_input",
        new byte[][] {
          cat(hex("82"), h32(0x39), hex("03")),
          cat(hex("8258"), hex("1f"), fill(0x39, 31), hex("03"))
        });
    c.put(
        "transaction_output",
        new byte[][] {
          cat(hex("82581d60"), h28(0x3a), hex("0a")), cat(hex("a1"), hex("09"), hex("00"))
        });
    // {0: [[vkey, signature]]}: from Conway a present vkey-witness field is not empty
    c.put(
        "transaction_witness_set",
        new byte[][] {
          cat(hex("a10081825820"), fill(0x3b, 32), hex("5840"), fill(0x3c, 64)), hex("a10980")
        });
    c.put("unit_interval", new byte[][] {hex("d81e820102"), hex("d81e820302")});
    c.put("url", new byte[][] {hex("63616263"), hex("00")});
    c.put("vkey", new byte[][] {h32(0x67), hex("4100")});
    c.put(
        "vkeywitness",
        new byte[][] {cat(hex("82"), h32(0x68), hex("5840"), fill(0x69, 64)), hex("820000")});
    c.put("vote", new byte[][] {hex("01"), hex("09")});
    c.put("voter", new byte[][] {cat(hex("8200581c"), h28(0x6a)), hex("820900")});
    c.put(
        "voting_procedure",
        new byte[][] {cat(hex("8200"), ConwayCborDatasetWrappers.anchor()), hex("8209f6")});
    c.put(
        "voting_procedures",
        new byte[][] {
          cat(hex("a18200581c"), h28(0x6b), hex("a182"), h32(0x6c), hex("008200f6")), hex("a0")
        });
    c.put("vrf_keyhash", new byte[][] {h32(0x6d), hex("4100")});
    c.put("vrf_vkey", new byte[][] {h32(0x6e), hex("4100")});
    c.put(
        "withdrawals",
        new byte[][] {cat(hex("a1581de1"), h28(0x6f), hex("01")), hex("a0")});
    return c;
  }

  private static byte[] tx() {
    return ConwayCborDatasetWrappers.txWithBody(ConwayCborDatasetWrappers.MIN_BODY);
  }

  private static RuleMapping mapping(String rule) {
    return ConwayCborDatasetMappings.rules(new EraContext("conway", PV + ".0", "hand-built"))
        .stream()
        .filter(m -> m.rule().equals(rule))
        .findFirst()
        .orElseThrow();
  }

  @TestFactory
  List<DynamicTest> aMinimalAcceptedSampleReachesTheDecoder() {
    List<DynamicTest> tests = new ArrayList<>();
    cases()
        .forEach(
            (rule, c) ->
                tests.add(
                    DynamicTest.dynamicTest(
                        rule + " (+)",
                        () -> assertDoesNotThrow(() -> mapping(rule).codec().run(c[0])))));
    return tests;
  }

  @TestFactory
  List<DynamicTest> aMinimalRejectedSampleIsADeclaredRejectionNotACrash() {
    List<DynamicTest> tests = new ArrayList<>();
    cases()
        .forEach(
            (rule, c) -> {
              if (c[1] == null) {
                return;
              }
              tests.add(
                  DynamicTest.dynamicTest(
                      rule + " (-)",
                      () -> {
                        // The rejection must come from the cited decoder, not from the
                        // mapping's own single-item pre-check on a truncated sample.
                        assertDoesNotThrow(
                            () -> ConwayCborDatasetWrappers.requireSingleItem(c[1]),
                            rule + ": the (-) sample is not exactly one well-formed item");
                        Throwable t =
                            assertThrows(Throwable.class, () -> mapping(rule).codec().run(c[1]));
                        assertTrue(mapping(rule).isDeclaredRejection(t), rule + ": " + t);
                      }));
            });
    return tests;
  }

  @TestFactory
  List<DynamicTest> aByteAfterTheItemIsRejected() {
    List<DynamicTest> tests = new ArrayList<>();
    cases()
        .forEach(
            (rule, c) ->
                tests.add(
                    DynamicTest.dynamicTest(
                        rule + " (trailing byte)",
                        () -> {
                          byte[] longer = cat(c[0], hex("00"));
                          Throwable t =
                              assertThrows(
                                  Throwable.class, () -> mapping(rule).codec().run(longer));
                          assertTrue(mapping(rule).isDeclaredRejection(t), rule + ": " + t);
                        })));
    return tests;
  }

  @Test
  void everyCorpusRuleHasACase() {
    List<String> rules =
        ConwayCborDatasetMappings.rules(new EraContext("conway", PV + ".0", "hand-built")).stream()
            .map(RuleMapping::rule)
            .filter(r -> !r.equals("plutus_data") && !r.equals("value"))
            .toList();
    assertEquals(rules.stream().sorted().toList(), List.copyOf(cases().keySet()));
  }

  // ---- NDC step 4: Byron canonical framing and the 8-byte map head ---------------------

  /** A CRC-valid Byron address sample (the content bytes) for the {@code payload} bytes. */
  private static byte[] byronAddress(byte[] payload) {
    CRC32 crc = new CRC32();
    crc.update(payload);
    return cat(hex("82d818"), bstr(payload), new CborWriter().writeUInt(crc.getValue()).toByteArray());
  }

  /** A Byron payload {@code [root, attributes, type]} with a definite 3-element head. */
  private static byte[] byronPayload(byte[] attributes) {
    return cat(hex("83"), bstr(fill(0x11, 28)), attributes, hex("00"));
  }

  @Test
  void byronAddressRefusesNonCanonicalFraming() {
    RuleMapping address = mapping("address");
    // The corpus stores an address sample byte-string-wrapped; the mapping unwraps one layer.
    byte[][] bad = {
      // indefinite-length tag-24 payload: decodeNestedCborBytes reads decodeBytes (definite-only)
      bstr(byronAddress(cat(hex("5f"), bstr(byronPayload(hex("a0"))), hex("ff")))),
      // indefinite-length attribute map: decodeMapSkel reads decodeMapLen (definite-only)
      bstr(byronAddress(byronPayload(cat(hex("bf01424101ff"))))),
      // descending attribute keys: decodeMapSkel enforces strictly increasing keys
      bstr(
          byronAddress(
              byronPayload(cat(hex("a202"), bstr(fill(0x09, 5)), hex("01"), bstr(fill(0x08, 2)))))),
      // indefinite-length attribute value: decodeBytes is definite-only
      bstr(byronAddress(byronPayload(cat(hex("a1035f4100ff")))))
    };
    for (byte[] sample : bad) {
      assertDoesNotThrow(
          () -> ConwayCborDatasetWrappers.requireSingleItem(sample),
          "the (-) sample is exactly one well-formed item");
      Throwable t = assertThrows(Throwable.class, () -> address.codec().run(sample));
      assertTrue(address.isDeclaredRejection(t), "a declared rejection, got " + t);
    }
  }

  @Test
  void byronWidePayloadHeadReencodesCanonically() throws Throwable {
    // The payload array with a 2-byte head (9803) decodes but re-encodes with the shortest head
    // (83), and the CRC is recomputed over the canonical payload bytes.
    byte[] payload = cat(hex("9803"), bstr(fill(0x11, 28)), hex("a000"));
    byte[] actual = mapping("address").codec().run(bstr(byronAddress(payload)));
    byte[] canonicalPayload = byronPayload(hex("a0"));
    CRC32 crc = new CRC32();
    crc.update(canonicalPayload);
    byte[] expected =
        bstr(
            cat(
                hex("82d818"),
                bstr(canonicalPayload),
                new CborWriter().writeUInt(crc.getValue()).toByteArray()));
    assertArrayEquals(expected, actual);
  }

  @Test
  void widestMapHeadIsNotAMapForm() {
    // cborg reports an 8-byte head as TypeMapLen64, which the map-vs-list/array dispatch does not
    // list: the output and the redeemers fall to the array/list arm and refuse the major mismatch.
    byte[] output = cat(hex("bb0000000000000002"), hex("00"), bstr(fill(0x49, 29)), hex("0100"));
    assertDoesNotThrow(() -> ConwayCborDatasetWrappers.requireSingleItem(output));
    Throwable outputRefused =
        assertThrows(Throwable.class, () -> mapping("babbage_transaction_output").codec().run(output));
    assertTrue(
        mapping("babbage_transaction_output").isDeclaredRejection(outputRefused),
        "a declared rejection, got " + outputRefused);
    byte[] redeemers = cat(hex("bb0000000000000001"), hex("820000"), hex("00"));
    assertDoesNotThrow(() -> ConwayCborDatasetWrappers.requireSingleItem(redeemers));
    Throwable redeemersRefused =
        assertThrows(Throwable.class, () -> mapping("redeemers").codec().run(redeemers));
    assertTrue(
        mapping("redeemers").isDeclaredRejection(redeemersRefused),
        "a declared rejection, got " + redeemersRefused);
  }

  @Test
  void aRoundTripRuleReturnsTheStoredOrReEncodedBytes() throws Throwable {
    byte[] aux = cases().get("auxiliary_data")[0];
    assertTrue(Arrays.equals(aux, mapping("auxiliary_data").codec().run(aux)));
    byte[] script = cases().get("native_script")[0];
    assertTrue(Arrays.equals(script, mapping("native_script").codec().run(script)));
    byte[] costs = cases().get("cost_models")[0];
    assertTrue(Arrays.equals(costs, mapping("cost_models").codec().run(costs)));
  }
}
