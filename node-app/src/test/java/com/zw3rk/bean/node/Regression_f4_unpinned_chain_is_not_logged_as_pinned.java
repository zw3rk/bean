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

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.diagnostics.snapshot.SnapshotBundleLoader;
import com.zw3rk.bean.node.MithrilSnapshotVerification.VerificationPolicy;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * <b>F4</b>: with no pinned network, {@code MithrilSnapshotVerification} checks the certificate
 * chain against whatever {@code genesis.vkey} sits beside the snapshot, and then logged "verified
 * to the pinned genesis vkey". The log claimed a trust root that was never compared with Bean's
 * bundled one. It must say which key the chain was checked against.
 *
 * <p>No cardano-ledger rule governs this: Mithril snapshot trust is outside the ledger. Upstream's
 * only Mithril code, {@code scripts/mithril-download.sh:68} (cardano-ledger {@code a8202cd7f3} and
 * {@code cardano-ledger-conway-1.22.1.0}, identical), takes the genesis key from Mithril's
 * configuration, never from the snapshot directory.
 *
 * <p>INFO lines go to {@code System.out} through {@code BeanConsoleLogger}, resolved per call, so
 * redirecting it around the call captures the line.
 */
final class Regression_f4_unpinned_chain_is_not_logged_as_pinned {

  @Test
  void aChainCheckedAgainstTheKeyBesideTheSnapshotIsLoggedAsNotPinned(@TempDir Path dir)
      throws Exception {
    Path ledger = MithrilTestLayout.write(dir);

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    PrintStream saved = System.out;
    SnapshotBundleLoader.VerifiedBundle verified;
    try {
      System.setOut(new PrintStream(out, true, StandardCharsets.UTF_8));
      verified = MithrilSnapshotVerification.verify(ledger, null, VerificationPolicy.STRICT, null);
    } finally {
      System.setOut(saved);
    }
    String log = out.toString(StandardCharsets.UTF_8);

    assertTrue(log.contains("✓ Mithril certificate chain verified"), log);
    assertFalse(log.contains("pinned genesis vkey"), "no pin was compared:\n" + log);
    assertTrue(log.contains("NOT pinned"), log);
    assertTrue(log.contains(dir.resolve("genesis.vkey").toString()), "which key:\n" + log);
    // The valid neighbour: the log changes, the verdict does not.
    assertTrue(verified.authenticated());
  }
}
