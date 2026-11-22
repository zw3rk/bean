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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.json.DiagnosticsJson;
import com.zw3rk.bean.diagnostics.mithril.MithrilCertificate;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.UnaryOperator;
import org.junit.jupiter.api.Test;

/**
 * {@link MithrilBacktest} on real mainnet certificates, offline: the CSD-658 certificate against
 * its published distribution, and the MSD-652 certificate against epoch 653's signers (the
 * epoch-settings-652 next signers joined with round 651's stakes, the shape of an MSD artifact).
 * Each positive case has a negative twin with one value changed, which must be a MISMATCH naming
 * the part.
 */
final class MithrilBacktestTest {

  private static final String CSD_CERT =
      "69a21a264c7e57bbe5324484de643e18ebbf18315cf3db555f1f06a5fd02989e";

  @Test
  void csdFromThePublishedDistributionMatchesTheCertificate() throws IOException {
    List<MithrilBacktest.Row> rows =
        MithrilBacktest.cardanoStakeDistribution(csdSource(UnaryOperator.identity()), 658);
    assertEquals(1, rows.size());
    MithrilBacktest.Row r = rows.get(0);
    assertEquals(MithrilBacktest.MATCH, r.entity(), r.detail());
    // The mw1-shadow fixture keeps only a 96-character stub of multi_signature, so its recorded
    // hash no longer reproduces and bean's verifier must refuse it (the live backtest verifies the
    // real certificates; the MSD case below verifies a complete one offline).
    assertTrue(r.verify().startsWith("FAIL"), r.verify());
  }

  @Test
  void csdWithOneStakeChangedIsAMismatchOnTheRoot() throws IOException {
    List<MithrilBacktest.Row> rows =
        MithrilBacktest.cardanoStakeDistribution(
            csdSource(
                dist -> {
                  Map<String, Object> changed = new LinkedHashMap<>(dist);
                  String first = changed.keySet().iterator().next();
                  changed.put(first, ((Number) changed.get(first)).longValue() + 1);
                  return changed;
                }),
            658);
    MithrilBacktest.Row r = rows.get(0);
    assertEquals(MithrilBacktest.MISMATCH, r.entity());
    assertTrue(r.detail().startsWith("cardano_stake_distribution_merkle_root"), r.detail());
  }

  @Test
  void msdSeedPartsFromThePublishedSignersMatchTheCertificate() throws IOException {
    List<MithrilBacktest.Row> rows = MithrilBacktest.mithrilStakeDistributions(msdSource(false));
    assertEquals(1, rows.size());
    MithrilBacktest.Row r = rows.get(0);
    assertEquals(MithrilBacktest.MATCH, r.entity(), r.detail());
    assertEquals("OK", r.verify());
  }

  @Test
  void msdWithOneSignerMissingIsAMismatchOnTheNextAvk() throws IOException {
    MithrilBacktest.Row r = MithrilBacktest.mithrilStakeDistributions(msdSource(true)).get(0);
    assertEquals(MithrilBacktest.MISMATCH, r.entity());
    assertTrue(r.detail().startsWith("next_aggregate_verification_key"), r.detail());
  }

  @Test
  void summaryCountsPerKind() {
    List<MithrilBacktest.Row> rows =
        List.of(
            new MithrilBacktest.Row("CardanoDatabase", "(1,2)", "h1", "OK", "MATCH", ""),
            new MithrilBacktest.Row(
                "CardanoDatabase", "(1,3)", "h2", "OK", "NOT_COMPUTABLE", "covers files 0..2"));
    String s = MithrilBacktest.summary("mainnet", rows);
    assertTrue(s.contains("certificates=2"), s);
    assertTrue(s.contains("entity_MATCH=1"), s);
    assertTrue(s.contains("reason: covers files N..N=1"), s);
  }

  // ------------------------------------------------------------------------------ fixtures

  @SuppressWarnings("unchecked")
  private static MithrilBacktest.Source csdSource(UnaryOperator<Map<String, Object>> edit) {
    Map<String, Object> artifact =
        new LinkedHashMap<>(
            (Map<String, Object>) resourceJson("/mithril/vectors/csd-658-stake-distribution.json"));
    artifact.put("certificate_hash", CSD_CERT);
    artifact.put(
        "stake_distribution", edit.apply((Map<String, Object>) artifact.get("stake_distribution")));
    return source(
        Map.of("/artifact/cardano-stake-distribution/epoch/658", artifact),
        Map.of(CSD_CERT, "/mithril/mw1-shadow/mainnet-cert-csd-658.json"));
  }

  /** An MSD artifact for epoch 652 built from the captured live-652 files. */
  @SuppressWarnings("unchecked")
  private static MithrilBacktest.Source msdSource(boolean dropOne) {
    Map<String, Object> settings =
        (Map<String, Object>) resourceJson("/mithril/live-652/epoch-settings-652.json");
    Object reg = resourceJson("/mithril/live-652/reg651.json");
    List<Object> regs =
        reg instanceof Map<?, ?> m ? (List<Object>) m.get("registrations") : (List<Object>) reg;
    Map<String, Object> stake = new HashMap<>();
    for (Object o : regs) {
      Map<String, Object> e = (Map<String, Object>) o;
      stake.put((String) e.get("party_id"), e.get("stake"));
    }
    List<Object> signers = new ArrayList<>();
    for (Object o : (List<Object>) settings.get("next_signers")) {
      Map<String, Object> s = (Map<String, Object>) o;
      Object st = stake.get((String) s.get("party_id"));
      if (st != null) {
        signers.add(
            Map.of(
                "party_id", s.get("party_id"),
                "verification_key", s.get("verification_key"),
                "stake", st));
      }
    }
    if (dropOne) {
      signers.remove(0);
    }
    MithrilCertificate cert = MithrilCertificate.parse(bytes("/mithril/live-652/cert652-msd.json"));
    Map<String, Object> artifact = new LinkedHashMap<>();
    artifact.put("epoch", 652L);
    artifact.put("hash", "msd652");
    artifact.put("certificate_hash", cert.hash());
    artifact.put("signers", signers);
    artifact.put("protocol_parameters", Map.of("k", 1944L, "m", 16948L, "phi_f", 0.2));
    return source(
        Map.of(
            "/artifact/mithril-stake-distributions",
            List.of(Map.of("hash", "msd652")),
            "/artifact/mithril-stake-distribution/msd652",
            artifact),
        Map.of(cert.hash(), "/mithril/live-652/cert652-msd.json"));
  }

  private static MithrilBacktest.Source source(
      Map<String, Object> json, Map<String, String> certs) {
    return new MithrilBacktest.Source() {
      @Override
      public Object json(String path) throws IOException {
        Object o = json.get(path);
        if (o == null) {
          throw new IOException("404 " + path);
        }
        return o;
      }

      @Override
      @SuppressWarnings("unchecked")
      public Optional<SignerAggregatorClient.CertificateEntry> certificate(String hash) {
        String res = certs.get(hash);
        if (res == null) {
          return Optional.empty();
        }
        Object raw = resourceJson(res);
        return Optional.of(
            new SignerAggregatorClient.CertificateEntry(
                MithrilCertificate.fromJson(raw),
                Beacon.parse(((Map<String, Object>) raw).get("signed_entity_type"))));
      }
    };
  }

  private static Object resourceJson(String resource) {
    return DiagnosticsJson.parse(new String(bytes(resource), StandardCharsets.UTF_8));
  }

  private static byte[] bytes(String resource) {
    try (InputStream in = MithrilBacktestTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IOException("missing test resource " + resource);
      }
      return in.readAllBytes();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }
}
