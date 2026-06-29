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
package com.zw3rk.bean.index.dex;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.index.cnt.Bech32;
import com.zw3rk.bean.index.cnt.CardanoAddress;
import com.zw3rk.bean.index.cnt.PlutusData;
import com.zw3rk.bean.index.http.JsonParser;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.math.BigInteger;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Durable Splash/Spectrum live pool seeds for the future decoder cycle. */
final class SplashSpectrumFixtureSeedTest {

  private static final HexFormat HEX = HexFormat.of();
  private static final String CFMM_V1_POOL = "/dex/splash-spectrum/cfmm-v1/pool-e022.properties";
  private static final String CFMM_V5_POOL = "/dex/splash-spectrum/cfmm-v5/pool-a866.properties";
  private static final String CFMM_V6_POOL = "/dex/splash-spectrum/cfmm-v6/pool-89bb.properties";
  private static final String WEIGHTED_V2_POOL =
      "/dex/splash-spectrum/weighted-v2/pool-2435.properties";
  private static final String UNRESOLVED_LIVE_FAMILIES =
      "/dex/splash-spectrum/unresolved-live-families.tsv";
  private static final String POLICY_GATES = "/dex/splash-spectrum/policy-gates.tsv";
  private static final String OPERATION_MANIFEST = "/dex/splash-spectrum/operation-manifest.json";
  private static final List<String> POOL_RESOURCES =
      List.of(CFMM_V1_POOL, CFMM_V5_POOL, CFMM_V6_POOL, WEIGHTED_V2_POOL);

  @Test
  void livePoolSeedsPinKoiosOutputShape() {
    for (String resource : POOL_RESOURCES) {
      PoolFixture fixture = loadPool(resource);

      assertEquals("mainnet", required(fixture.properties(), "network"), resource);
      assertTrue(
          List.of("cfmm_v1_pool", "cfmm_v5_pool", "cfmm_v6_pool", "weighted_v2_pool")
              .contains(fixture.surface()),
          resource);
      assertSourceRevision(fixture, resource);
      assertTrue(fixture.ref().contains("#"), resource);
      assertTrue(fixture.address().startsWith("addr1x"), resource);
      assertTrue(fixture.stakeAddress().startsWith("stake1"), resource);
      assertEquals(28, fixture.paymentCredential().length, resource);
      assertEquals(
          fixture.paymentCredentialHex(),
          CardanoAddress.paymentCredentialHex(Bech32.decode(fixture.address()).data())
              .orElseThrow(),
          resource);
      assertTrue(fixture.coin() > 0, resource);
      assertTrue(fixture.epochNo() > 0, resource);
      assertTrue(fixture.blockNo() > 0, resource);
      assertTrue(fixture.txTimestamp() > 0, resource);
      assertTrue(fixture.datumInfoAvailable(), resource);
      assertFalse(fixture.referenceScriptPresent(), resource);
      assertFalse(fixture.isSpent(), resource);
      assertArrayEquals(fixture.datumHash(), Blake2b.hash256(fixture.inlineDatum()), resource);

      PlutusData.Constr top =
          assertInstanceOf(PlutusData.Constr.class, PlutusData.decode(fixture.inlineDatum()));
      assertEquals(fixture.expectedTopConstructor(), top.alternative(), resource);
      assertEquals(fixture.expectedTopFields(), top.fields().size(), resource);
    }
  }

  @Test
  void livePoolSeedsPinDatumAndApiPoolModel() {
    for (String resource : POOL_RESOURCES) {
      PoolFixture fixture = loadPool(resource);
      PlutusData.Constr top =
          assertInstanceOf(PlutusData.Constr.class, PlutusData.decode(fixture.inlineDatum()));

      assertEquals(new AssetKey(fixture.poolNftPolicy(), fixture.poolNftName()), assetAt(top, 0));
      assertEquals(new AssetKey(fixture.assetXPolicy(), fixture.assetXName()), assetAt(top, 1));
      assertEquals(new AssetKey(fixture.assetYPolicy(), fixture.assetYName()), assetAt(top, 2));
      assertEquals(new AssetKey(fixture.lqTokenPolicy(), fixture.lqTokenName()), assetAt(top, 3));
      assertEquals(BigInteger.valueOf(fixture.apiPoolFeeNumX()), dataInt(top.fields().get(4)));
      assertEquals(fixture.apiPoolFeeNumX(), fixture.apiPoolFeeNumY(), resource);

      assertTrue(List.of("cfmm", "weighted").contains(fixture.apiPoolType()), resource);
      assertTrue(List.of("v1", "v2", "v5", "v6").contains(fixture.apiVersion()), resource);
      assertTrue(fixture.apiVerified(), resource);
      assertEquals(assetKey(fixture.poolNftPolicy(), fixture.poolNftName()), fixture.apiPoolId());
      assertEquals(".", fixture.apiXAsset(), resource);
      assertEquals(BigInteger.valueOf(fixture.coin()), fixture.apiXAmount(), resource);
      assertEquals(assetKey(fixture.assetYPolicy(), fixture.assetYName()), fixture.apiYAsset());
      assertEquals(fixture.assetYQuantity(), fixture.apiYAmount(), resource);
      assertEquals(assetKey(fixture.lqTokenPolicy(), fixture.lqTokenName()), fixture.apiLqAsset());
      assertEquals(fixture.lqTokenQuantity(), fixture.apiLqAmount(), resource);
      assertEquals(BigInteger.ONE, fixture.poolNftQuantity(), resource);
      assertTrue(fixture.poolNftFingerprint().startsWith("asset1"), resource);
      assertTrue(fixture.assetYFingerprint().startsWith("asset1"), resource);
      assertTrue(fixture.lqTokenFingerprint().startsWith("asset1"), resource);

      switch (fixture.surface()) {
        case "cfmm_v1_pool" -> assertCfmmV1Tail(fixture, top, resource);
        case "cfmm_v5_pool" -> assertCfmmV5Tail(fixture, top, resource);
        case "cfmm_v6_pool" -> assertCfmmV6Tail(fixture, top, resource);
        case "weighted_v2_pool" -> assertWeightedV2Tail(fixture, top, resource);
        default -> throw new AssertionError("unexpected surface " + fixture.surface());
      }
    }
  }

  @Test
  void fixtureSeedsDoNotImplyPublicSplashSpectrumCoverage() {
    for (String resource : POOL_RESOURCES) {
      PoolFixture fixture = loadPool(resource);

      assertFalse(fixture.decoderRegistered(), resource);
      assertFalse(fixture.publicCoverageVerified(), resource);
      assertFalse(
          DexRegistry.mainnet().defs().stream()
              .anyMatch(
                  d -> {
                    String name = d.displayName().toLowerCase();
                    return name.contains("splash") || name.contains("spectrum");
                  }),
          resource);
    }
  }

  @Test
  void unresolvedLiveFamilySeedsPinBacklogCredentials() {
    List<UnresolvedFamily> families = loadUnresolvedFamilies();

    assertEquals(5, families.size(), "audit pins five unresolved live credentials");
    assertEquals(
        Set.of("cfmm:v2", "cfmm:v4", "stable:v1", "weighted:v1"),
        families.stream()
            .map(UnresolvedFamily::family)
            .collect(java.util.stream.Collectors.toSet()));
    assertEquals(
        2,
        families.stream().filter(f -> f.family().equals("weighted:v1")).count(),
        "weighted:v1 has two live credentials");
    assertEquals(168, families.stream().mapToLong(UnresolvedFamily::apiRows).sum());
    assertEquals(168, families.stream().mapToLong(UnresolvedFamily::inlineDatumRows).sum());
    assertEquals(0, families.stream().mapToLong(UnresolvedFamily::spentRows).sum());

    assertUnresolvedSeed(
        families,
        "cfmm:v2",
        "cfmm_v2_pool",
        "6b9c456aa650cb808a9ab54326e039d5235ed69f069c9664a8fe5b69",
        76,
        "2ae608671beb7e1e3a81b85ac5cad19d283285029fe58900d7d65b0ca2e25999#2",
        "unresolved_pinned_repos");
    assertUnresolvedSeed(
        families,
        "cfmm:v4",
        "cfmm_v4_pool",
        "f002facfd69d51b63e7046c6d40349b0b17c8dd775ee415c66af3ccc",
        56,
        "d67a76d8161911c674b7619298d9461ddde0071aa480e19d78f71e92f5ee0352#1",
        "unresolved_fake_pool_hash_only");
    assertUnresolvedSeed(
        families,
        "stable:v1",
        "stable_v1_pool",
        "5d3df99fcfbbf282bd76a3d76a2e30bdd22e61c56f1462447938933b",
        1,
        "700a02d18880b5f24d340740c812fa2d99d934f8067d67f33ce1c30732ea9430#0",
        "unresolved_stable_pool_hash_differs");
    assertUnresolvedSeed(
        families,
        "weighted:v1",
        "weighted_v1_pool",
        "cced077b21e5898610d411e174b8a7eca61669f8347ab04624fcfe4f",
        9,
        "5266815480202b8d561a437375a558348692168ee2729a64a4fb1e983e0af467#0",
        "unresolved_pinned_repos");
    assertUnresolvedSeed(
        families,
        "weighted:v1",
        "weighted_v1_pool",
        "f60fd1e70f4b9dfc09cdde8d7f7f1277de2694c82a516d7d3cc9e03e",
        26,
        "e62694fbb2b80a373caa6f9526b35a115a7cfb3059bec73b9253aa85a8f974da#0",
        "unresolved_parser_spec_fixtures_only");
  }

  @Test
  void unresolvedLiveFamilySeedsStayLocalOnlyAndUnregistered() {
    List<UnresolvedFamily> families = loadUnresolvedFamilies();

    assertFalse(
        DexRegistry.mainnet().defs().stream()
            .anyMatch(
                d -> {
                  String name = d.displayName().toLowerCase();
                  return name.contains("splash") || name.contains("spectrum");
                }));

    for (UnresolvedFamily family : families) {
      assertTrue(
          List.of("cfmm_v2_pool", "cfmm_v4_pool", "stable_v1_pool", "weighted_v1_pool")
              .contains(family.surface()),
          family.family());
      assertEquals(28, family.paymentCredential().length, family.family());
      assertTrue(family.sampleRef().matches("[0-9a-f]{64}#[0-9]+"), family.family());
      assertTrue(family.apiRows() > 0, family.family());
      assertEquals(0, family.spentRows(), family.family());
      assertEquals(family.apiRows(), family.inlineDatumRows(), family.family());
      assertTrue(family.sourceArtifactMarker().startsWith("unresolved_"), family.family());
      assertFalse(family.sourceArtifactResolved(), family.family());
      assertFalse(family.decoderRegistered(), family.family());
      assertFalse(family.publicCoverageVerified(), family.family());
    }
  }

  @Test
  void policyGateSeedsStayExplicitAndNonPublic() {
    List<PolicyGate> gates = loadPolicyGates();

    assertEquals(3, gates.size(), "audit pins one stale API row and two stable-ref gates");
    assertEquals(
        Set.of("stale_api_row", "mainnet_stable_ref"),
        gates.stream().map(PolicyGate::gateType).collect(java.util.stream.Collectors.toSet()));
    assertFalse(
        DexRegistry.mainnet().defs().stream()
            .anyMatch(
                d -> {
                  String name = d.displayName().toLowerCase();
                  return name.contains("splash") || name.contains("spectrum");
                }));

    List<PolicyGate> staleRows =
        gates.stream().filter(g -> g.gateType().equals("stale_api_row")).toList();
    assertEquals(1, staleRows.size());
    PolicyGate staleRow = staleRows.getFirst();
    assertEquals("cfmm:v5", staleRow.family());
    assertEquals("cfmm_v5_pool", staleRow.operationOrSurface());
    assertEquals(28, staleRow.credential().length);
    assertTrue(staleRow.sampleRef().matches("[0-9a-f]{64}#[0-9]+"));
    assertEquals("api_row_spent_despite_duplicated_false", staleRow.observedStatus());
    assertEquals(
        "exclude_from_golden_source_until_api_filter_or_documented_exclusion",
        staleRow.requiredPolicy());
    assertTrue(staleRow.sourceArtifactResolved());
    assertFalse(staleRow.decoderRegistered());
    assertFalse(staleRow.publicCoverageVerified());

    List<PolicyGate> stableRefs =
        gates.stream().filter(g -> g.gateType().equals("mainnet_stable_ref")).toList();
    assertEquals(2, stableRefs.size());
    assertEquals(
        Set.of("depositStable", "redeemStable"),
        stableRefs.stream()
            .map(PolicyGate::operationOrSurface)
            .collect(java.util.stream.Collectors.toSet()));
    for (PolicyGate stableRef : stableRefs) {
      assertEquals("stable:v1", stableRef.family());
      assertEquals(28, stableRef.credential().length, stableRef.operationOrSurface());
      assertTrue(stableRef.sampleRef().matches("[0-9a-f]{64}#[0-9]+"));
      assertEquals("mainnet_ref_unresolved_preprod_ref_resolves", stableRef.observedStatus());
      assertEquals(
          "exclude_stable_operations_from_mainnet_coverage_until_corrected_mainnet_refs",
          stableRef.requiredPolicy());
      assertFalse(stableRef.sourceArtifactResolved(), stableRef.operationOrSurface());
      assertFalse(stableRef.decoderRegistered(), stableRef.operationOrSurface());
      assertFalse(stableRef.publicCoverageVerified(), stableRef.operationOrSurface());
    }
  }

  @Test
  void operationManifestPinsSettingsRefsAndStableRefBlockers() {
    Map<String, Object> root = asMap(JsonParser.parse(readResource(OPERATION_MANIFEST)));

    assertEquals(1L, number(root, "manifest_version").longValue());
    assertEquals(20L, number(root, "operation_count").longValue());
    Map<String, Object> source = asMap(root.get("source"));
    assertEquals("https://spectrum.fi/settings.json", source.get("url"));
    assertEquals("W/\"6a0df729-14b31\"", source.get("etag"));
    assertEquals("Wed, 20 May 2026 18:02:17 GMT", source.get("last_modified"));
    assertEquals(
        "c1368ac76db49a769626ec6f9d9029f6d1f651c3f344266da5950c12d400b64c",
        source.get("content_sha256"));

    Map<String, Object> beaconPolicy = asMap(root.get("beacon_policy"));
    assertEquals(Boolean.FALSE, beaconPolicy.get("available_from_settings"));
    assertEquals("not_listed_in_settings_json", beaconPolicy.get("status"));

    Map<String, Object> stableRefPolicy = asMap(root.get("stable_ref_policy"));
    assertEquals(
        "unresolved_until_corrected_mainnet_refs_or_primary_evidence",
        stableRefPolicy.get("status"));
    assertEquals(
        Set.of("depositStable", "redeemStable"),
        asList(stableRefPolicy.get("operations")).stream()
            .map(SplashSpectrumFixtureSeedTest::asString)
            .collect(java.util.stream.Collectors.toSet()));

    List<Map<String, Object>> operations =
        asList(root.get("operations")).stream().map(SplashSpectrumFixtureSeedTest::asMap).toList();
    assertEquals(number(root, "operation_count").intValue(), operations.size());
    Map<String, Map<String, Object>> byName =
        operations.stream()
            .collect(java.util.stream.Collectors.toMap(op -> asString(op.get("name")), op -> op));
    assertEquals(
        Set.of(
            "spotOrder",
            "spotOrderV2",
            "spotOrderV3",
            "snekfunOrder",
            "snekfunOrderV2",
            "swapDefault",
            "depositDefault",
            "depositFeeSwitch",
            "depositWeighted",
            "redeemDefault",
            "redeemFeeSwitch",
            "redeemWeighted",
            "redeemWeightedV2",
            "depositWeightedOld",
            "depositStable",
            "depositRoyalty",
            "depositDoubleRoyalty",
            "redeemStable",
            "redeemRoyalty",
            "redeemDoubleRoyalty"),
        byName.keySet());
    assertEquals(5L, operations.stream().filter(op -> "order".equals(op.get("role"))).count());
    assertEquals(15L, operations.stream().filter(op -> "material".equals(op.get("role"))).count());

    Set<String> stableOperations = Set.of("depositStable", "redeemStable");
    for (Map<String, Object> operation : operations) {
      String name = asString(operation.get("name"));
      assertTrue(asString(operation.get("script_credential")).matches("[0-9a-f]{56}"), name);
      assertTrue(asString(operation.get("mainnet_ref")).matches("[0-9a-f]{64}#[0-9]+"), name);
      assertEquals(Boolean.FALSE, operation.get("decoder_registered"), name);
      assertEquals(Boolean.FALSE, operation.get("public_coverage_verified"), name);

      if (stableOperations.contains(name)) {
        assertEquals(Boolean.TRUE, operation.get("mainnet_ref_unresolved"), name);
        assertTrue(asString(operation.get("unresolved_reason")).contains("Koios mainnet"), name);
      } else {
        assertEquals(Boolean.FALSE, operation.get("mainnet_ref_unresolved"), name);
      }
    }

    assertEquals(
        "dbe7a3d8a1d82990992a38eea1a2efaa68e931e252fc92ca1383809b",
        byName.get("spotOrder").get("script_credential"));
    assertEquals(
        "763ae98e8832e614173da19e360b8763a45a6b554edd5ac9690a95631fdd4250#0",
        byName.get("depositStable").get("mainnet_ref"));
    assertEquals(
        "763ae98e8832e614173da19e360b8763a45a6b554edd5ac9690a95631fdd4250#1",
        byName.get("redeemStable").get("mainnet_ref"));
  }

  private static AssetKey assetAt(PlutusData.Constr top, int fieldIndex) {
    PlutusData.Constr asset =
        assertInstanceOf(PlutusData.Constr.class, top.fields().get(fieldIndex));
    assertEquals(0, asset.alternative());
    assertEquals(2, asset.fields().size());
    return new AssetKey(
        HEX.formatHex(assertInstanceOf(PlutusData.DataBytes.class, asset.fields().get(0)).bytes()),
        HEX.formatHex(assertInstanceOf(PlutusData.DataBytes.class, asset.fields().get(1)).bytes()));
  }

  private static void assertSourceRevision(PoolFixture fixture, String resource) {
    switch (fixture.surface()) {
      case "cfmm_v1_pool" -> {
        assertEquals("spectrum-finance/cardano-dex-contracts", fixture.sourceRepo(), resource);
        assertEquals(
            "c25c8ab7daf52871d29efd00d3dac236cc9d6a36", fixture.sourceRevision(), resource);
        assertEquals(
            "aa0873d0bfefbc869a108d84198a397a5df5984e",
            required(fixture.properties(), "source_blob_constants"),
            resource);
        assertEquals(
            "cardano-dex-contracts-onchain/ErgoDex/PConstants.hs",
            required(fixture.properties(), "source_path_constants"),
            resource);
      }
      case "weighted_v2_pool" -> {
        assertEquals("splashprotocol/protocol-sdk", fixture.sourceRepo(), resource);
        assertEquals(
            "ebc01e8871284c6ac450c35e8d5e3bcab7d5fb56", fixture.sourceRevision(), resource);
        assertEquals(
            "createWeightedPool.ts", required(fixture.properties(), "source_path_mapping"));
      }
      case "cfmm_v5_pool" -> {
        assertEquals("splashprotocol/protocol-sdk", fixture.sourceRepo(), resource);
        assertEquals(
            "ebc01e8871284c6ac450c35e8d5e3bcab7d5fb56", fixture.sourceRevision(), resource);
        assertEquals("createCfmmPool.ts", required(fixture.properties(), "source_path_mapping"));
      }
      case "cfmm_v6_pool" -> {
        assertEquals("splashprotocol/splash-core", fixture.sourceRepo(), resource);
        assertEquals(
            "f10d67840c62ef302cba1984c99ccc726a6456ae", fixture.sourceRevision(), resource);
        assertEquals(
            "dffde644590a6a2d1472e1cbf29fd700b45209bc",
            required(fixture.properties(), "source_blob_constants"),
            resource);
        assertEquals(
            "plutarch-validators/WhalePoolsDex/PConstants.hs",
            required(fixture.properties(), "source_path_constants"),
            resource);
      }
      default -> throw new AssertionError("unexpected surface " + fixture.surface());
    }
  }

  private static void assertCfmmV1Tail(
      PoolFixture fixture, PlutusData.Constr top, String resource) {
    assertEquals("v1", fixture.apiVersion(), resource);
    assertEquals(0, fixture.apiTreasuryFee(), resource);
    assertEquals(0, fixture.apiTreasuryX(), resource);
    assertEquals(0, fixture.apiTreasuryY(), resource);
    PlutusData.DataList stakeAdminPolicies =
        assertInstanceOf(PlutusData.DataList.class, top.fields().get(5));
    assertEquals(1, stakeAdminPolicies.items().size(), resource);
    assertArrayEquals(
        fixture.stakeAdminPolicy(),
        assertInstanceOf(PlutusData.DataBytes.class, stakeAdminPolicies.items().getFirst()).bytes(),
        resource);
    assertEquals(fixture.apiPoolLqBound(), dataInt(top.fields().get(6)), resource);
  }

  private static void assertCfmmV5Tail(
      PoolFixture fixture, PlutusData.Constr top, String resource) {
    assertEquals("v5", fixture.apiVersion(), resource);
    assertEquals(
        BigInteger.valueOf(fixture.apiTreasuryFee()), dataInt(top.fields().get(5)), resource);
    assertEquals(
        BigInteger.valueOf(fixture.apiTreasuryX()), dataInt(top.fields().get(6)), resource);
    assertEquals(
        BigInteger.valueOf(fixture.apiTreasuryY()), dataInt(top.fields().get(7)), resource);
    assertStakingCredentialList(fixture, top.fields().get(8), resource);
    assertEquals(BigInteger.ZERO, dataInt(top.fields().get(9)), resource);
    assertArrayEquals(
        fixture.expectedTailBytes(),
        assertInstanceOf(PlutusData.DataBytes.class, top.fields().get(10)).bytes(),
        resource);
    assertEquals(BigInteger.ZERO, fixture.apiPoolLqBound(), resource);
    assertEquals(0, fixture.apiRoyaltyFee(), resource);
    assertEquals(0, fixture.apiRoyaltyX(), resource);
    assertEquals(0, fixture.apiRoyaltyY(), resource);
    assertEquals(0, fixture.apiRoyaltyNonce(), resource);
    assertEquals(0, fixture.apiRoyaltyPk().length, resource);
    assertEquals("", fixture.apiRoyaltyUserAddress(), resource);
  }

  private static void assertCfmmV6Tail(
      PoolFixture fixture, PlutusData.Constr top, String resource) {
    assertEquals("v6", fixture.apiVersion(), resource);
    assertEquals(
        BigInteger.valueOf(fixture.apiTreasuryFee()), dataInt(top.fields().get(5)), resource);
    assertEquals(
        BigInteger.valueOf(fixture.apiRoyaltyFee()), dataInt(top.fields().get(6)), resource);
    assertEquals(
        BigInteger.valueOf(fixture.apiTreasuryX()), dataInt(top.fields().get(7)), resource);
    assertEquals(
        BigInteger.valueOf(fixture.apiTreasuryY()), dataInt(top.fields().get(8)), resource);
    assertEquals(BigInteger.valueOf(fixture.apiRoyaltyX()), dataInt(top.fields().get(9)), resource);
    assertEquals(
        BigInteger.valueOf(fixture.apiRoyaltyY()), dataInt(top.fields().get(10)), resource);
    assertStakingCredentialList(fixture, top.fields().get(11), resource);
    assertArrayEquals(
        fixture.expectedTailBytes(),
        assertInstanceOf(PlutusData.DataBytes.class, top.fields().get(12)).bytes(),
        resource);
    assertArrayEquals(
        fixture.apiRoyaltyPk(),
        assertInstanceOf(PlutusData.DataBytes.class, top.fields().get(13)).bytes(),
        resource);
    assertEquals(
        BigInteger.valueOf(fixture.apiRoyaltyNonce()), dataInt(top.fields().get(14)), resource);
    assertEquals(BigInteger.ZERO, fixture.apiPoolLqBound(), resource);
    assertFalse(fixture.apiRoyaltyUserAddress().isBlank(), resource);
  }

  private static void assertWeightedV2Tail(
      PoolFixture fixture, PlutusData.Constr top, String resource) {
    assertEquals("v2", fixture.apiVersion(), resource);
    assertEquals(1, fixture.apiXWeight(), resource);
    assertEquals(4, fixture.apiYWeight(), resource);
    assertEquals(
        BigInteger.valueOf(fixture.apiTreasuryFee()), dataInt(top.fields().get(5)), resource);
    assertEquals(
        BigInteger.valueOf(fixture.apiTreasuryX()), dataInt(top.fields().get(6)), resource);
    assertEquals(
        BigInteger.valueOf(fixture.apiTreasuryY()), dataInt(top.fields().get(7)), resource);
    assertEquals(BigInteger.ZERO, fixture.apiPoolLqBound(), resource);

    assertStakingCredentialList(fixture, top.fields().get(8), resource);

    assertArrayEquals(
        fixture.expectedTailBytes(),
        assertInstanceOf(PlutusData.DataBytes.class, top.fields().get(9)).bytes(),
        resource);
  }

  private static void assertStakingCredentialList(
      PoolFixture fixture, PlutusData data, String resource) {
    PlutusData.DataList stakingData = assertInstanceOf(PlutusData.DataList.class, data);
    assertEquals(1, stakingData.items().size(), resource);
    PlutusData.Constr outer =
        assertInstanceOf(PlutusData.Constr.class, stakingData.items().getFirst());
    assertEquals(0, outer.alternative(), resource);
    assertEquals(1, outer.fields().size(), resource);
    PlutusData.Constr inner = assertInstanceOf(PlutusData.Constr.class, outer.fields().getFirst());
    assertEquals(1, inner.alternative(), resource);
    assertEquals(1, inner.fields().size(), resource);
    assertArrayEquals(
        fixture.expectedStakingCredential(),
        assertInstanceOf(PlutusData.DataBytes.class, inner.fields().getFirst()).bytes(),
        resource);
  }

  private static BigInteger dataInt(PlutusData data) {
    return assertInstanceOf(PlutusData.DataInt.class, data).value();
  }

  private static String assetKey(String policy, String name) {
    return policy.isEmpty() && name.isEmpty() ? "." : policy + "." + name;
  }

  private static PoolFixture loadPool(String resource) {
    Properties p = loadProperties(resource);
    String txId = required(p, "tx_id");
    long outputIndex = Long.parseLong(required(p, "output_index"));
    return new PoolFixture(
        txId + "#" + outputIndex,
        required(p, "surface"),
        required(p, "source_repo"),
        required(p, "source_revision"),
        required(p, "address"),
        required(p, "stake_address"),
        hex(p, "payment_credential"),
        Long.parseLong(required(p, "coin")),
        hex(p, "datum_hash"),
        Boolean.parseBoolean(required(p, "datum_info_available")),
        Boolean.parseBoolean(required(p, "reference_script_present")),
        Boolean.parseBoolean(required(p, "is_spent")),
        Long.parseLong(required(p, "epoch_no")),
        Long.parseLong(required(p, "block_no")),
        Long.parseLong(required(p, "tx_timestamp")),
        Integer.parseInt(required(p, "expected_top_constructor")),
        Integer.parseInt(required(p, "expected_top_fields")),
        hex(p, "inline_datum"),
        required(p, "api_pool_type"),
        required(p, "api_version"),
        Boolean.parseBoolean(required(p, "api_verified")),
        required(p, "api_pool_id"),
        required(p, "api_x_asset"),
        bigInt(p, "api_x_amount"),
        Long.parseLong(p.getProperty("api_x_weight", "0").trim()),
        required(p, "api_y_asset"),
        bigInt(p, "api_y_amount"),
        Long.parseLong(p.getProperty("api_y_weight", "0").trim()),
        required(p, "api_lq_asset"),
        bigInt(p, "api_lq_amount"),
        Long.parseLong(required(p, "api_pool_fee_num_x")),
        Long.parseLong(required(p, "api_pool_fee_num_y")),
        Long.parseLong(required(p, "api_treasury_fee")),
        Long.parseLong(required(p, "api_treasury_x")),
        Long.parseLong(required(p, "api_treasury_y")),
        Long.parseLong(p.getProperty("api_royalty_fee", "0").trim()),
        Long.parseLong(p.getProperty("api_royalty_x", "0").trim()),
        Long.parseLong(p.getProperty("api_royalty_y", "0").trim()),
        Long.parseLong(p.getProperty("api_royalty_nonce", "0").trim()),
        optionalHex(p, "api_royalty_pk"),
        p.getProperty("api_royalty_user_address", "").trim(),
        bigInt(p, "api_pool_lq_bound"),
        required(p, "pool_nft_policy"),
        required(p, "pool_nft_name"),
        bigInt(p, "pool_nft_quantity"),
        required(p, "pool_nft_fingerprint"),
        p.getProperty("asset_x_policy", "").trim(),
        p.getProperty("asset_x_name", "").trim(),
        required(p, "asset_y_policy"),
        required(p, "asset_y_name"),
        bigInt(p, "asset_y_quantity"),
        required(p, "asset_y_fingerprint"),
        required(p, "lq_token_policy"),
        required(p, "lq_token_name"),
        bigInt(p, "lq_token_quantity"),
        required(p, "lq_token_fingerprint"),
        optionalHex(p, "stake_admin_policy"),
        optionalHex(p, "expected_staking_credential"),
        optionalHex(p, "expected_tail_bytes"),
        Boolean.parseBoolean(required(p, "public_coverage_verified")),
        Boolean.parseBoolean(required(p, "decoder_registered")),
        p);
  }

  private static Properties loadProperties(String resource) {
    Properties p = new Properties();
    try (InputStream in = SplashSpectrumFixtureSeedTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      p.load(in);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
    return p;
  }

  private static List<UnresolvedFamily> loadUnresolvedFamilies() {
    InputStream in =
        SplashSpectrumFixtureSeedTest.class.getResourceAsStream(UNRESOLVED_LIVE_FAMILIES);
    if (in == null) {
      throw new IllegalStateException("missing resource " + UNRESOLVED_LIVE_FAMILIES);
    }
    try (in;
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, UTF_8))) {
      return reader
          .lines()
          .filter(line -> !line.isBlank())
          .filter(line -> !line.startsWith("#"))
          .skip(1)
          .map(UnresolvedFamily::parse)
          .toList();
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + UNRESOLVED_LIVE_FAMILIES, e);
    }
  }

  private static List<PolicyGate> loadPolicyGates() {
    InputStream in = SplashSpectrumFixtureSeedTest.class.getResourceAsStream(POLICY_GATES);
    if (in == null) {
      throw new IllegalStateException("missing resource " + POLICY_GATES);
    }
    try (in;
        BufferedReader reader = new BufferedReader(new InputStreamReader(in, UTF_8))) {
      return reader
          .lines()
          .filter(line -> !line.isBlank())
          .filter(line -> !line.startsWith("#"))
          .skip(1)
          .map(PolicyGate::parse)
          .toList();
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + POLICY_GATES, e);
    }
  }

  private static String readResource(String resource) {
    try (InputStream in = SplashSpectrumFixtureSeedTest.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IllegalStateException("missing resource " + resource);
      }
      return new String(in.readAllBytes(), UTF_8);
    } catch (IOException e) {
      throw new IllegalStateException("failed to read " + resource, e);
    }
  }

  private static void assertUnresolvedSeed(
      List<UnresolvedFamily> families,
      String expectedFamily,
      String expectedSurface,
      String expectedPaymentCredential,
      long expectedRows,
      String expectedSampleRef,
      String expectedSourceArtifactMarker) {
    UnresolvedFamily family =
        families.stream()
            .filter(
                f ->
                    f.family().equals(expectedFamily)
                        && f.paymentCredentialHex().equals(expectedPaymentCredential))
            .findFirst()
            .orElseThrow(
                () ->
                    new AssertionError(
                        "missing unresolved fixture seed "
                            + expectedFamily
                            + " "
                            + expectedPaymentCredential));

    assertEquals(expectedSurface, family.surface(), expectedFamily);
    assertEquals(expectedRows, family.apiRows(), expectedFamily);
    assertEquals(0, family.spentRows(), expectedFamily);
    assertEquals(expectedRows, family.inlineDatumRows(), expectedFamily);
    assertEquals(expectedSampleRef, family.sampleRef(), expectedFamily);
    assertEquals(expectedSourceArtifactMarker, family.sourceArtifactMarker(), expectedFamily);
    assertFalse(family.sourceArtifactResolved(), expectedFamily);
    assertFalse(family.decoderRegistered(), expectedFamily);
    assertFalse(family.publicCoverageVerified(), expectedFamily);
  }

  private static byte[] hex(Properties p, String key) {
    return HEX.parseHex(required(p, key));
  }

  private static byte[] optionalHex(Properties p, String key) {
    String value = p.getProperty(key, "").trim();
    return value.isEmpty() ? new byte[0] : HEX.parseHex(value);
  }

  private static BigInteger bigInt(Properties p, String key) {
    return new BigInteger(required(p, key));
  }

  private static String required(Properties p, String key) {
    String value = p.getProperty(key);
    if (value == null || value.isBlank()) {
      throw new IllegalStateException("missing " + key);
    }
    return value.trim();
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> asMap(Object value) {
    return (Map<String, Object>) value;
  }

  @SuppressWarnings("unchecked")
  private static List<Object> asList(Object value) {
    return (List<Object>) value;
  }

  private static String asString(Object value) {
    return assertInstanceOf(String.class, value);
  }

  private static Number number(Map<String, Object> map, String key) {
    Object value = map.get(key);
    if (value instanceof Number n) {
      return n;
    }
    throw new IllegalStateException("missing number " + key);
  }

  private record AssetKey(String policy, String name) {}

  private record UnresolvedFamily(
      String family,
      String surface,
      byte[] paymentCredential,
      long apiRows,
      long spentRows,
      long inlineDatumRows,
      String sampleRef,
      String sourceArtifactMarker,
      boolean sourceArtifactResolved,
      boolean decoderRegistered,
      boolean publicCoverageVerified) {
    private static UnresolvedFamily parse(String line) {
      String[] fields = line.split("\\t", -1);
      if (fields.length != 11) {
        throw new IllegalStateException("bad unresolved family row: " + line);
      }
      return new UnresolvedFamily(
          fields[0],
          fields[1],
          HEX.parseHex(fields[2]),
          Long.parseLong(fields[3]),
          Long.parseLong(fields[4]),
          Long.parseLong(fields[5]),
          fields[6],
          fields[7],
          Boolean.parseBoolean(fields[8]),
          Boolean.parseBoolean(fields[9]),
          Boolean.parseBoolean(fields[10]));
    }

    UnresolvedFamily {
      paymentCredential = paymentCredential.clone();
    }

    @Override
    public byte[] paymentCredential() {
      return paymentCredential.clone();
    }

    String paymentCredentialHex() {
      return HEX.formatHex(paymentCredential);
    }
  }

  private record PolicyGate(
      String gateType,
      String family,
      String operationOrSurface,
      byte[] credential,
      String sampleRef,
      String observedStatus,
      String requiredPolicy,
      boolean sourceArtifactResolved,
      boolean decoderRegistered,
      boolean publicCoverageVerified) {
    private static PolicyGate parse(String line) {
      String[] fields = line.split("\\t", -1);
      if (fields.length != 10) {
        throw new IllegalStateException("bad policy gate row: " + line);
      }
      return new PolicyGate(
          fields[0],
          fields[1],
          fields[2],
          HEX.parseHex(fields[3]),
          fields[4],
          fields[5],
          fields[6],
          Boolean.parseBoolean(fields[7]),
          Boolean.parseBoolean(fields[8]),
          Boolean.parseBoolean(fields[9]));
    }

    PolicyGate {
      credential = credential.clone();
    }

    @Override
    public byte[] credential() {
      return credential.clone();
    }
  }

  private record PoolFixture(
      String ref,
      String surface,
      String sourceRepo,
      String sourceRevision,
      String address,
      String stakeAddress,
      byte[] paymentCredential,
      long coin,
      byte[] datumHash,
      boolean datumInfoAvailable,
      boolean referenceScriptPresent,
      boolean isSpent,
      long epochNo,
      long blockNo,
      long txTimestamp,
      int expectedTopConstructor,
      int expectedTopFields,
      byte[] inlineDatum,
      String apiPoolType,
      String apiVersion,
      boolean apiVerified,
      String apiPoolId,
      String apiXAsset,
      BigInteger apiXAmount,
      long apiXWeight,
      String apiYAsset,
      BigInteger apiYAmount,
      long apiYWeight,
      String apiLqAsset,
      BigInteger apiLqAmount,
      long apiPoolFeeNumX,
      long apiPoolFeeNumY,
      long apiTreasuryFee,
      long apiTreasuryX,
      long apiTreasuryY,
      long apiRoyaltyFee,
      long apiRoyaltyX,
      long apiRoyaltyY,
      long apiRoyaltyNonce,
      byte[] apiRoyaltyPk,
      String apiRoyaltyUserAddress,
      BigInteger apiPoolLqBound,
      String poolNftPolicy,
      String poolNftName,
      BigInteger poolNftQuantity,
      String poolNftFingerprint,
      String assetXPolicy,
      String assetXName,
      String assetYPolicy,
      String assetYName,
      BigInteger assetYQuantity,
      String assetYFingerprint,
      String lqTokenPolicy,
      String lqTokenName,
      BigInteger lqTokenQuantity,
      String lqTokenFingerprint,
      byte[] stakeAdminPolicy,
      byte[] expectedStakingCredential,
      byte[] expectedTailBytes,
      boolean publicCoverageVerified,
      boolean decoderRegistered,
      Properties properties) {
    PoolFixture {
      paymentCredential = paymentCredential.clone();
      datumHash = datumHash.clone();
      inlineDatum = inlineDatum.clone();
      apiRoyaltyPk = apiRoyaltyPk.clone();
      stakeAdminPolicy = stakeAdminPolicy.clone();
      expectedStakingCredential = expectedStakingCredential.clone();
      expectedTailBytes = expectedTailBytes.clone();
    }

    @Override
    public byte[] paymentCredential() {
      return paymentCredential.clone();
    }

    @Override
    public byte[] datumHash() {
      return datumHash.clone();
    }

    @Override
    public byte[] inlineDatum() {
      return inlineDatum.clone();
    }

    @Override
    public byte[] stakeAdminPolicy() {
      return stakeAdminPolicy.clone();
    }

    @Override
    public byte[] apiRoyaltyPk() {
      return apiRoyaltyPk.clone();
    }

    @Override
    public byte[] expectedStakingCredential() {
      return expectedStakingCredential.clone();
    }

    @Override
    public byte[] expectedTailBytes() {
      return expectedTailBytes.clone();
    }

    String paymentCredentialHex() {
      return HEX.formatHex(paymentCredential);
    }
  }
}
