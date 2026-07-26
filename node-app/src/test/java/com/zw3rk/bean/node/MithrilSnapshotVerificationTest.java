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

    Files.writeString(dir.resolve("cardano-database-digests.json"), tinyDigestsJson("b".repeat(64)));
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
    assertEquals(
        VerificationPolicy.STRICT,
        NodeBootstrap.snapshotVerificationPolicy(
            true, NetworkTarget.resolve("preview").magic(), false, false));
    assertEquals(
        VerificationPolicy.STRICT,
        NodeBootstrap.snapshotVerificationPolicy(
            true, NetworkTarget.resolve("preprod").magic(), false, false));
    assertEquals(
        VerificationPolicy.STRICT,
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
    EnumMap<ProtocolMessage.PartKey, String> parts =
        new EnumMap<>(ProtocolMessage.PartKey.class);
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
