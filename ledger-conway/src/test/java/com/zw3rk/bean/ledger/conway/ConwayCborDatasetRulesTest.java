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

import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.cat;
import static com.zw3rk.bean.ledger.conway.ConwayCborDatasetWrappers.hex;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.testkit.cbordataset.EraContext;
import com.zw3rk.bean.testkit.cbordataset.RuleMapping;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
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
    c.put("auxiliary_data", new byte[][] {hex("a10763616263"), hex("63616263")});
    c.put("block", new byte[][] {block("80"), block("8180")});
    c.put(
        "certificate",
        new byte[][] {
          cat(hex("8200"), keyCredential(0x31)), cat(hex("821863"), keyCredential(0x31))
        });
    c.put("cost_models", new byte[][] {hex("a100820b15"), hex("a1008160")});
    c.put("credential", new byte[][] {keyCredential(0x32), cat(hex("8202581c"), h28(0x32))});
    c.put(
        "datum_option",
        new byte[][] {cat(hex("8200"), h32(0x33)), cat(hex("8200581f"), fill(0x33, 31))});
    c.put("drep", new byte[][] {cat(hex("8201581c"), h28(0x34)), hex("8105")});
    c.put(
        "gov_action",
        new byte[][] {cat(hex("8203"), hex("82"), h32(0x35), hex("07")), hex("8109")});
    c.put("header", new byte[][] {header(), hex("8100")});
    c.put("header_body", new byte[][] {headerBody(), hex("8100")});
    c.put("native_script", new byte[][] {cat(hex("8200581c"), h28(0x36)), hex("820900")});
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
    c.put("protocol_param_update", new byte[][] {hex("a100182c"), hex("a1149f0102ff")});
    c.put("redeemer", new byte[][] {hex("84010207820304"), hex("84090207820304")});
    c.put("redeemers", new byte[][] {hex("a18201028205820304"), hex("a18209008200820000")});
    c.put("relay", new byte[][] {hex("82026b" + "6578616d706c652e6f7267"), hex("820200")});
    // (-) sample: an unknown script type; the transaction-part walk refuses the script_ref.
    c.put("script", new byte[][] {hex("8201410a"), hex("8209410a")});
    c.put("transaction", new byte[][] {tx(), hex("8100")});
    c.put("transaction_body", new byte[][] {ConwayCborDatasetWrappers.MIN_BODY, hex("a10080")});
    c.put(
        "transaction_input",
        new byte[][] {
          cat(hex("82"), h32(0x39), hex("03")),
          cat(hex("8258"), hex("1f"), fill(0x39, 31), hex("03"))
        });
    c.put(
        "transaction_output",
        new byte[][] {
          cat(hex("82581de1"), h28(0x3a), hex("0a")), cat(hex("a1"), hex("09"), hex("00"))
        });
    // {0: [[vkey, signature]]}: from Conway a present vkey-witness field is not empty
    c.put(
        "transaction_witness_set",
        new byte[][] {
          cat(hex("a10081825820"), fill(0x3b, 32), hex("5840"), fill(0x3c, 64)), hex("a10980")
        });
    c.put(
        "voting_procedure",
        new byte[][] {cat(hex("8200"), ConwayCborDatasetWrappers.anchor()), hex("8209f6")});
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
