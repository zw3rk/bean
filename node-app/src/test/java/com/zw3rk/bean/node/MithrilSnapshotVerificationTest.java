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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.diagnostics.mithril.MithrilCertificate;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import com.zw3rk.bean.node.MithrilSnapshotVerification.VerificationPolicy;
import com.zw3rk.bean.node.mithril.AncillaryManifest;
import com.zw3rk.bean.node.mithril.CardanoDatabaseDigests;
import com.zw3rk.bean.node.mithril.MithrilVerificationException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * Regression for the beacon-binding off-by-one found by the live snapshot E2E (2026-06-15): the
 * ancillary archive carries the last/still-being-created immutable file ({@code beacon + 1}), not
 * the certified beacon's own immutable file. So the binding must be {@code ancillary == beacon +
 * 1}, not equality — observed on real preview snapshots (beacon 26577 ↔ ancillary 26578; 26580 ↔
 * 26581).
 */
final class MithrilSnapshotVerificationTest {
  private static final HexFormat HEX = HexFormat.of();

  @Test
  void ancillaryImmutableIsBeaconPlusOne() {
    assertTrue(MithrilSnapshotVerification.ancillaryImmutableMatchesBeacon(26578, 26577));
    assertTrue(MithrilSnapshotVerification.ancillaryImmutableMatchesBeacon(26581, 26580));
    assertFalse(
        MithrilSnapshotVerification.ancillaryImmutableMatchesBeacon(26580, 26580),
        "equality (the original off-by-one) must NOT match");
    assertFalse(MithrilSnapshotVerification.ancillaryImmutableMatchesBeacon(26583, 26580));
  }

  @Test
  void warnOnlyAllowsMissingManifestForNonPublicOrDevPaths(@TempDir Path dir) throws Exception {
    Path snapshot = emptySnapshotDir(dir);

    assertDoesNotThrow(
        () -> MithrilSnapshotVerification.verify(snapshot, null, VerificationPolicy.WARN_ONLY));
  }

  @Test
  void strictModeRejectsMissingManifest(@TempDir Path dir) throws Exception {
    Path snapshot = emptySnapshotDir(dir);

    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> MithrilSnapshotVerification.verify(snapshot, null, VerificationPolicy.STRICT));
    assertTrue(e.getMessage().contains("ancillary_manifest.json"));
  }

  @Test
  void insecureDevOverrideSkipsSnapshotVerificationLoudly(@TempDir Path dir) throws Exception {
    Path snapshot = emptySnapshotDir(dir);

    assertDoesNotThrow(
        () ->
            MithrilSnapshotVerification.verify(
                snapshot, null, VerificationPolicy.INSECURE_DEV_OVERRIDE));
  }

  @Test
  void strictModeRejectsMissingCertificateChainAfterValidManifest(@TempDir Path dir)
      throws Exception {
    Path snapshot = emptySnapshotDir(dir);
    writeSignedManifest(dir, "ledger/42/state", "STATE".getBytes(StandardCharsets.UTF_8));

    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () -> MithrilSnapshotVerification.verify(snapshot, null, VerificationPolicy.STRICT));
    assertTrue(e.getMessage().contains("certificate chain"));
  }

  @Test
  void selectedLedgerDirectoryMustBeTheExactSignedStateAndTablesPair(@TempDir Path dir)
      throws Exception {
    Path signed = dir.resolve("ledger/100");
    Files.createDirectories(signed);
    Files.writeString(signed.resolve("state"), "SIGNED-STATE");
    Files.writeString(signed.resolve("tables"), "SIGNED-TABLES");
    writeSignedManifest(
        dir,
        new String[] {"ledger/100/state", "ledger/100/tables"},
        new byte[][] {
          "SIGNED-STATE".getBytes(StandardCharsets.UTF_8),
          "SIGNED-TABLES".getBytes(StandardCharsets.UTF_8)
        });

    assertDoesNotThrow(
        () -> MithrilSnapshotVerification.verify(signed, null, VerificationPolicy.WARN_ONLY));

    Path unsigned = dir.resolve("ledger/101");
    Files.createDirectories(unsigned);
    Files.writeString(unsigned.resolve("state"), "UNSIGNED-STATE");
    Files.writeString(unsigned.resolve("tables"), "UNSIGNED-TABLES");
    assertEquals(
        signed.toAbsolutePath().normalize(),
        SnapshotDownloader.signedLedgerDir(dir),
        "the downloader consumes the highest signed pair, not the highest extracted directory");
    MithrilVerificationException failure =
        assertThrows(
            MithrilVerificationException.class,
            () -> MithrilSnapshotVerification.verify(unsigned, null, VerificationPolicy.WARN_ONLY));
    assertTrue(failure.getMessage().contains("selected snapshot"));
  }

  @Test
  void selectedSignedStateAndTablesRejectSymbolicLinks(@TempDir Path dir) throws Exception {
    for (String linkedName : List.of("state", "tables")) {
      Path fixture = Files.createDirectory(dir.resolve("linked-" + linkedName));
      Path snapshot = Files.createDirectories(fixture.resolve("ledger/100"));
      byte[] state = "SIGNED-STATE".getBytes(StandardCharsets.UTF_8);
      byte[] tables = "SIGNED-TABLES".getBytes(StandardCharsets.UTF_8);
      Path outside = Files.createDirectory(fixture.resolve("outside"));
      Files.write(outside.resolve(linkedName), linkedName.equals("state") ? state : tables);
      if (linkedName.equals("state")) {
        Files.createSymbolicLink(snapshot.resolve("state"), outside.resolve("state"));
        Files.write(snapshot.resolve("tables"), tables);
      } else {
        Files.write(snapshot.resolve("state"), state);
        Files.createSymbolicLink(snapshot.resolve("tables"), outside.resolve("tables"));
      }
      writeSignedManifest(
          fixture,
          new String[] {"ledger/100/state", "ledger/100/tables"},
          new byte[][] {state, tables});

      MithrilVerificationException failure =
          assertThrows(
              MithrilVerificationException.class,
              () ->
                  MithrilSnapshotVerification.verify(snapshot, null, VerificationPolicy.WARN_ONLY));
      assertTrue(failure.getMessage().contains("symbolic link"));
    }
  }

  @Test
  void strictBeaconBindingAcceptsManifestImmutableBeaconPlusOne(@TempDir Path dir) {
    Path chainFile = dir.resolve("certificate-chain.json");

    assertDoesNotThrow(
        () ->
            MithrilSnapshotVerification.bindBeaconToSnapshot(
                certWithBeaconAndRoot(41L, null),
                manifestWithImmutable(42),
                chainFile,
                VerificationPolicy.STRICT));
  }

  @Test
  void strictBeaconBindingRejectsMismatchAndMissingBinding(@TempDir Path dir) {
    Path chainFile = dir.resolve("certificate-chain.json");

    assertThrows(
        MithrilVerificationException.class,
        () ->
            MithrilSnapshotVerification.bindBeaconToSnapshot(
                certWithBeaconAndRoot(40L, null),
                manifestWithImmutable(42),
                chainFile,
                VerificationPolicy.STRICT));
    IllegalStateException missing =
        assertThrows(
            IllegalStateException.class,
            () ->
                MithrilSnapshotVerification.bindBeaconToSnapshot(
                    certWithBeaconAndRoot(null, null),
                    manifestWithImmutable(42),
                    chainFile,
                    VerificationPolicy.STRICT));
    assertTrue(missing.getMessage().contains("beacon binding"));
  }

  @Test
  void strictDigestBindingAcceptsMatchingTinyDigestRoot(@TempDir Path dir) throws Exception {
    Path chainFile = dir.resolve("certificate-chain.json");
    String digests = tinyDigestsJson("a".repeat(64));
    Files.writeString(dir.resolve("cardano-database-digests.json"), digests);
    String root = CardanoDatabaseDigests.rootHex(digests.getBytes(StandardCharsets.UTF_8));

    assertDoesNotThrow(
        () ->
            MithrilSnapshotVerification.bindDigestsToCertificate(
                certWithBeaconAndRoot(41L, root), chainFile, VerificationPolicy.STRICT));
  }

  @Test
  void strictDigestBindingRejectsMissingMismatchedAndUnboundDigests(@TempDir Path dir)
      throws Exception {
    Path chainFile = dir.resolve("certificate-chain.json");

    assertThrows(
        IllegalStateException.class,
        () ->
            MithrilSnapshotVerification.bindDigestsToCertificate(
                certWithBeaconAndRoot(41L, "00"), chainFile, VerificationPolicy.STRICT));

    Files.writeString(
        dir.resolve("cardano-database-digests.json"), tinyDigestsJson("b".repeat(64)));
    assertThrows(
        MithrilVerificationException.class,
        () ->
            MithrilSnapshotVerification.bindDigestsToCertificate(
                certWithBeaconAndRoot(41L, "00"), chainFile, VerificationPolicy.STRICT));

    IllegalStateException missingRoot =
        assertThrows(
            IllegalStateException.class,
            () ->
                MithrilSnapshotVerification.bindDigestsToCertificate(
                    certWithBeaconAndRoot(41L, null), chainFile, VerificationPolicy.STRICT));
    assertTrue(missingRoot.getMessage().contains("cardano_database_merkle_root"));
  }

  @Test
  void publicProducerSnapshotPolicyFailsClosedUnlessExplicitDevOverrideIsActive() {
    // CON-10: the 4-argument overload configures no pin, so a public producer resolves WARN_ONLY
    // (STRICT without pinned roots is TOFU). These three assertions previously expected STRICT:
    // that encoded the defect. The --insecure-snapshot refusal below still keys on the protected
    // producer role, pin or not.
    assertEquals(
        VerificationPolicy.WARN_ONLY,
        NodeBootstrap.snapshotVerificationPolicy(
            true, NetworkTarget.resolve("preview").magic(), false, false));
    assertEquals(
        VerificationPolicy.WARN_ONLY,
        NodeBootstrap.snapshotVerificationPolicy(
            true, NetworkTarget.resolve("preprod").magic(), false, false));
    assertEquals(
        VerificationPolicy.WARN_ONLY,
        NodeBootstrap.snapshotVerificationPolicy(
            true, NetworkTarget.resolve("mainnet").magic(), false, false));

    IllegalStateException e =
        assertThrows(
            IllegalStateException.class,
            () ->
                NodeBootstrap.snapshotVerificationPolicy(
                    true, NetworkTarget.resolve("preview").magic(), true, false));
    assertTrue(e.getMessage().contains("BEAN_ALLOW_INSECURE_PUBLIC_PRODUCER_SNAPSHOT"));

    assertEquals(
        VerificationPolicy.INSECURE_DEV_OVERRIDE,
        NodeBootstrap.snapshotVerificationPolicy(
            true, NetworkTarget.resolve("preview").magic(), true, true));
    assertEquals(
        VerificationPolicy.WARN_ONLY,
        NodeBootstrap.snapshotVerificationPolicy(
            true, NetworkTarget.resolve("leios").magic(), false, false));
    assertEquals(
        VerificationPolicy.INSECURE_DEV_OVERRIDE,
        NodeBootstrap.snapshotVerificationPolicy(
            false, NetworkTarget.resolve("preview").magic(), true, false));
  }

  @Test
  void pinnedRootGateProtectsPublicFollowersButLeavesCustomDevNetworksEscaped() {
    assertEquals(
        VerificationPolicy.WARN_ONLY,
        NodeBootstrap.snapshotVerificationPolicy(false, 2L, false, false, false));
    assertEquals(
        VerificationPolicy.STRICT,
        NodeBootstrap.snapshotVerificationPolicy(false, 2L, false, false, true));
    assertEquals(
        VerificationPolicy.WARN_ONLY,
        NodeBootstrap.snapshotVerificationPolicy(false, 42L, false, false, true));
    assertThrows(
        IllegalStateException.class,
        () -> NodeBootstrap.snapshotVerificationPolicy(false, 2L, true, false, true));
    assertEquals(
        VerificationPolicy.INSECURE_DEV_OVERRIDE,
        NodeBootstrap.snapshotVerificationPolicy(false, 2L, true, true, true));
    assertEquals("preview", NodeBootstrap.pinnedSnapshotNetwork(2L, true));
    assertEquals("preprod", NodeBootstrap.pinnedSnapshotNetwork(1L, true));
    assertEquals("mainnet", NodeBootstrap.pinnedSnapshotNetwork(764824073L, true));
    assertEquals(null, NodeBootstrap.pinnedSnapshotNetwork(42L, true));
    assertEquals(null, NodeBootstrap.pinnedSnapshotNetwork(2L, false));
  }

  @Test
  void bundledPublicRootsMatchTheLocalFixturesAndRejectSubstitution() throws Exception {
    for (String network : List.of("preview", "preprod", "mainnet")) {
      for (String root : List.of("ancillary.vkey", "genesis.vkey")) {
        String resource = "/mithril/vkeys/" + network + "/" + root;
        byte[] pinned;
        try (var input = MithrilSnapshotVerificationTest.class.getResourceAsStream(resource)) {
          assertTrue(input != null, "missing local pinned-root fixture " + resource);
          pinned =
              AncillaryManifest.decodeProtocolKeyHex(
                  new String(input.readAllBytes(), StandardCharsets.UTF_8).trim(), 32);
        }
        assertDoesNotThrow(
            () -> MithrilSnapshotVerification.requirePinnedRoot(pinned, network, root));
        byte[] substituted = pinned.clone();
        substituted[0] ^= 1;
        assertThrows(
            MithrilVerificationException.class,
            () -> MithrilSnapshotVerification.requirePinnedRoot(substituted, network, root));
      }
    }
  }

  private static Path emptySnapshotDir(Path base) throws Exception {
    Path snapshot = base.resolve("ledger/42");
    Files.createDirectories(snapshot);
    Files.writeString(snapshot.resolve("state"), "STATE");
    return snapshot;
  }

  private static void writeSignedManifest(Path base, String rel, byte[] content) throws Exception {
    Path file = base.resolve(rel);
    Files.createDirectories(file.getParent());
    Files.write(file, content);
    String hash = sha256Hex(content);
    byte[] sk = new byte[32];
    Arrays.fill(sk, (byte) 0x42);
    byte[] vkey = Ed25519.derivePublicKey(sk);
    byte[] sig = Ed25519.sign(sk, manifestHash(rel, hash));
    String json =
        "{\"data\":{\""
            + rel
            + "\":\""
            + hash
            + "\"},\"signature\":\""
            + HEX.formatHex(sig)
            + "\"}";
    Files.writeString(base.resolve("ancillary_manifest.json"), json);
    Files.writeString(base.resolve("ancillary.vkey"), HEX.formatHex(vkey));
  }

  private static void writeSignedManifest(Path base, String[] paths, byte[][] contents)
      throws Exception {
    StringBuilder data = new StringBuilder();
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    for (int i = 0; i < paths.length; i++) {
      if (i > 0) {
        data.append(',');
      }
      String hash = sha256Hex(contents[i]);
      data.append('"').append(paths[i]).append("\":\"").append(hash).append('"');
      md.update(paths[i].getBytes(StandardCharsets.UTF_8));
      md.update(hash.getBytes(StandardCharsets.UTF_8));
    }
    byte[] sk = new byte[32];
    Arrays.fill(sk, (byte) 0x42);
    byte[] vkey = Ed25519.derivePublicKey(sk);
    byte[] sig = Ed25519.sign(sk, md.digest());
    Files.writeString(
        base.resolve("ancillary_manifest.json"),
        "{\"data\":{" + data + "},\"signature\":\"" + HEX.formatHex(sig) + "\"}");
    Files.writeString(base.resolve("ancillary.vkey"), HEX.formatHex(vkey));
  }

  private static byte[] manifestHash(String path, String sha256Hex) throws Exception {
    MessageDigest md = MessageDigest.getInstance("SHA-256");
    md.update(path.getBytes(StandardCharsets.UTF_8));
    md.update(sha256Hex.getBytes(StandardCharsets.UTF_8));
    return md.digest();
  }

  private static String sha256Hex(byte[] data) throws Exception {
    return HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(data));
  }

  private static AncillaryManifest manifestWithImmutable(long immutable) {
    return new AncillaryManifest(
        List.of(new AncillaryManifest.Entry("immutable/" + immutable + ".chunk", "00")),
        new byte[64]);
  }

  private static MithrilCertificate certWithBeaconAndRoot(Long beaconImmutable, String root) {
    EnumMap<ProtocolMessage.PartKey, String> parts = new EnumMap<>(ProtocolMessage.PartKey.class);
    if (root != null) {
      parts.put(ProtocolMessage.PartKey.CARDANO_DATABASE_MERKLE_ROOT, root);
    }
    return new MithrilCertificate(
        "hash",
        "previous",
        1,
        new ProtocolMessage(parts),
        "",
        "",
        "",
        "",
        new MithrilCertificate.Parameters(5, 100, 0.20d),
        beaconImmutable == null
            ? null
            : new MithrilCertificate.CardanoDatabaseBeacon(1, beaconImmutable));
  }

  private static String tinyDigestsJson(String digest) {
    return "[{\"immutable_file_name\":\"00000.chunk\",\"digest\":\"" + digest + "\"}]";
  }
}
