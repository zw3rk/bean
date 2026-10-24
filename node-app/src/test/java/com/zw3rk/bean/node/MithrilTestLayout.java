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

import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.diagnostics.mithril.MithrilCertificate;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import com.zw3rk.bean.node.mithril.CardanoDatabaseDigests;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.HexFormat;

/**
 * A complete Mithril snapshot layout, built by hand, in the shape {@code SnapshotDownloader}
 * writes: {@code ledger/42/{state,tables}}, {@code immutable/00042.chunk}, a signed {@code
 * ancillary_manifest.json} with its {@code ancillary.vkey}, a one-certificate {@code
 * certificate-chain.json} (a genesis certificate whose CardanoDatabase beacon is immutable 41 and
 * whose signed Merkle root is that of {@code cardano-database-digests.json}) and its {@code
 * genesis.vkey}. Both keys are fresh test keys, not Mithril's: every check of {@link
 * MithrilSnapshotVerification} passes except the comparison with Bean's bundled roots.
 *
 * <p>The {@code state} file is the smallest snapshot {@code SnapshotLoader.loadChainPoint} reads
 * (an at-origin header state), so the layout also loads through {@code SnapshotBundleLoader}.
 */
final class MithrilTestLayout {
  private static final HexFormat HEX = HexFormat.of();

  /** {@code [1, [0, [[], 0]]]}: snapshot version 1, a ledger state, an at-origin header state. */
  static final byte[] AT_ORIGIN_STATE = {
    (byte) 0x82, 0x01, (byte) 0x82, 0x00, (byte) 0x82, (byte) 0x80, 0x00
  };

  private MithrilTestLayout() {}

  /** Write the complete layout under {@code base} and return its {@code ledger/42} directory. */
  static Path write(Path base) throws Exception {
    byte[] ancillarySecret = new byte[32];
    Arrays.fill(ancillarySecret, (byte) 0x42);
    byte[] genesisSecret = new byte[32];
    Arrays.fill(genesisSecret, (byte) 0x24);

    Path ledger = Files.createDirectories(base.resolve("ledger/42"));
    String[] paths = {"immutable/00042.chunk", "ledger/42/state", "ledger/42/tables"};
    byte[][] contents = {
      "CHUNK".getBytes(StandardCharsets.UTF_8),
      AT_ORIGIN_STATE,
      "TABLES".getBytes(StandardCharsets.UTF_8)
    };
    StringBuilder data = new StringBuilder();
    MessageDigest manifestHash = MessageDigest.getInstance("SHA-256");
    for (int i = 0; i < paths.length; i++) {
      Path file = base.resolve(paths[i]);
      Files.createDirectories(file.getParent());
      Files.write(file, contents[i]);
      String sha = HEX.formatHex(MessageDigest.getInstance("SHA-256").digest(contents[i]));
      data.append(i > 0 ? "," : "").append('"').append(paths[i]).append("\":\"").append(sha);
      data.append('"');
      manifestHash.update(paths[i].getBytes(StandardCharsets.UTF_8));
      manifestHash.update(sha.getBytes(StandardCharsets.UTF_8));
    }
    byte[] manifestSig = Ed25519.sign(ancillarySecret, manifestHash.digest());
    Files.writeString(
        base.resolve("ancillary_manifest.json"),
        "{\"data\":{" + data + "},\"signature\":\"" + HEX.formatHex(manifestSig) + "\"}");
    Files.writeString(
        base.resolve("ancillary.vkey"), HEX.formatHex(Ed25519.derivePublicKey(ancillarySecret)));

    String digests =
        "[{\"immutable_file_name\":\"00041.chunk\",\"digest\":\"" + "c".repeat(64) + "\"}]";
    Files.writeString(base.resolve("cardano-database-digests.json"), digests);
    String root = CardanoDatabaseDigests.rootHex(digests.getBytes(StandardCharsets.UTF_8));

    EnumMap<ProtocolMessage.PartKey, String> parts = new EnumMap<>(ProtocolMessage.PartKey.class);
    parts.put(ProtocolMessage.PartKey.CURRENT_EPOCH, "1");
    parts.put(ProtocolMessage.PartKey.CARDANO_DATABASE_MERKLE_ROOT, root);
    String signedMessage = new ProtocolMessage(parts).computeHash();
    byte[] genesisSig =
        Ed25519.sign(genesisSecret, signedMessage.getBytes(StandardCharsets.US_ASCII));
    String certificate =
        "{\"hash\":\"genesis\",\"previous_hash\":\"\",\"epoch\":1,"
            + "\"signed_entity_type\":{\"CardanoDatabase\":{\"epoch\":1,"
            + "\"immutable_file_number\":41}},"
            + "\"metadata\":{\"network\":\"preview\",\"version\":\"0.1.0\","
            + "\"initiated_at\":\"2026-01-01T00:00:00Z\","
            + "\"sealed_at\":\"2026-01-01T00:00:01Z\","
            + "\"parameters\":{\"k\":5,\"m\":100,\"phi_f\":0.2},\"signers\":[]},"
            + "\"protocol_message\":{\"message_parts\":{\"current_epoch\":\"1\","
            + "\"cardano_database_merkle_root\":\""
            + root
            + "\"}},\"signed_message\":\""
            + signedMessage
            + "\",\"aggregate_verification_key\":\"\",\"multi_signature\":\"\","
            + "\"genesis_signature\":\""
            + HEX.formatHex(genesisSig)
            + "\"}";
    // The synthetic certificate now carries complete metadata, so its hash recomputes: parse
    // once and store the real hash so cert.matchesComputedHash() succeeds.
    String computedHash =
        MithrilCertificate.parse(certificate.getBytes(StandardCharsets.UTF_8)).computedHash();
    String chained =
        certificate.replace("\"hash\":\"genesis\"", "\"hash\":\"" + computedHash + "\"");
    Files.writeString(base.resolve("certificate-chain.json"), "[" + chained + "]");
    Files.writeString(
        base.resolve("genesis.vkey"), HEX.formatHex(Ed25519.derivePublicKey(genesisSecret)));
    return ledger;
  }
}
