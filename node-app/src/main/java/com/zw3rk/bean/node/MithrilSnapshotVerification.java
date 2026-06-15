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

import com.zw3rk.bean.node.mithril.AncillaryManifest;
import com.zw3rk.bean.node.mithril.MithrilAncillaryVerifier;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Bootstrap-time Mithril snapshot verification (ADR-0013 track 1, Tier 1): before bean trusts a
 * ledger snapshot, verify the Mithril ancillary Ed25519 signature over the {@code state}/{@code
 * tables} files it loads.
 *
 * <p>Policy (fail-closed where possible, non-breaking where not):
 *
 * <ul>
 *   <li>{@code --insecure-snapshot} — skip entirely (devnets, hand-built snapshots), logged loudly;
 *   <li>an {@code ancillary_manifest.json} found (in the snapshot dir or an ancestor) is verified
 *       against its {@code ancillary.vkey} — any failure (bad signature, file mismatch, missing
 *       file, missing key) <b>aborts the boot</b>;
 *   <li>no manifest present — a prominent warning that the snapshot is unverified (the current
 *       {@code make snapshot} flow does not yet persist the manifest); boot continues so existing
 *       usage is not broken. Tighten to fail-closed once persistence lands.
 * </ul>
 *
 * The manifest's file paths are relative to the directory the manifest sits in (the unpacked
 * ancillary base), so that directory is used as the verification base.
 */
final class MithrilSnapshotVerification {

  private static final String MANIFEST = "ancillary_manifest.json";
  private static final String DEFAULT_VKEY = "ancillary.vkey";

  private MithrilSnapshotVerification() {}

  static void verifyOrWarn(Path snapshotState, Path vkeyOverride, boolean insecure)
      throws IOException {
    Path snapshotDir = Files.isDirectory(snapshotState) ? snapshotState : snapshotState.getParent();
    if (insecure) {
      System.out.println(
          "⚠ Mithril snapshot verification SKIPPED (--insecure-snapshot) — the snapshot is trusted"
              + " unverified");
      return;
    }
    if (snapshotDir == null) {
      warnUnverified("snapshot path has no directory");
      return;
    }

    // The manifest lives at the ancillary base, which may be the snapshot dir or an ancestor (the
    // ledger snapshot sits at <db>/ledger/<slot> while the manifest roots at <db>). Walk up a few.
    Path manifestFile = findUpwards(snapshotDir, MANIFEST, 3);
    if (manifestFile == null) {
      warnUnverified("no " + MANIFEST + " found in or above " + snapshotDir);
      return;
    }
    Path baseDir = manifestFile.getParent();

    Path vkeyFile = vkeyOverride != null ? vkeyOverride : baseDir.resolve(DEFAULT_VKEY);
    if (!Files.isRegularFile(vkeyFile)) {
      throw new IllegalStateException(
          "Mithril ancillary manifest "
              + manifestFile
              + " is present but its verification key ("
              + vkeyFile
              + ") is not — pass --mithril-ancillary-vkey <path>, or --insecure-snapshot to skip");
    }

    AncillaryManifest manifest = AncillaryManifest.parse(Files.readAllBytes(manifestFile));
    MithrilAncillaryVerifier verifier = MithrilAncillaryVerifier.fromVkeyFile(vkeyFile);
    verifier.verify(baseDir, manifest); // throws MithrilVerificationException → aborts the boot
    System.out.printf(
        "✓ Mithril ancillary signature verified (%d files, base %s)%n",
        manifest.sortedEntries().size(), baseDir);
  }

  /** Find {@code name} in {@code start} or up to {@code maxUp} ancestor directories; else null. */
  private static Path findUpwards(Path start, String name, int maxUp) {
    Path dir = start;
    for (int up = 0; up <= maxUp && dir != null; up++, dir = dir.getParent()) {
      Path candidate = dir.resolve(name);
      if (Files.isRegularFile(candidate)) {
        return candidate;
      }
    }
    return null;
  }

  private static void warnUnverified(String why) {
    System.out.println(
        "⚠ snapshot NOT cryptographically verified ("
            + why
            + "). Run `make snapshot` to persist the Mithril ancillary manifest + key, or pass"
            + " --insecure-snapshot to silence. See ADR-0013.");
  }
}
