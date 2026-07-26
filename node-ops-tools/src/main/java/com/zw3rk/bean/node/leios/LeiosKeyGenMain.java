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
package com.zw3rk.bean.node.leios;

import com.zw3rk.bean.consensus.leios.LeiosVotingKey;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.SecureRandom;
import java.util.HexFormat;

/**
 * Generate a Leios committee <b>BLS voting key</b> ({@link LeiosVotingKey}) into a directory,
 * <b>without ever clobbering existing keys</b> — including the Preview SPO keys, which live in a
 * <em>different</em> directory ({@code devnet/data/preview-pool}). The default output is {@code
 * devnet/data/leios-keys}, deliberately separate; the generator additionally refuses to overwrite
 * any {@code leios-vote.*} already present.
 *
 * <p>This produces only the Leios-specific key (the BLS vote key cardano-cli cannot make). The
 * standard SPO forge keys (cold/VRF/KES/opcert) — needed to <em>also</em> produce ranking blocks —
 * are generated separately with cardano-cli into the same directory; producing/voting on the
 * testnet is owner-gated on registered stake regardless. Usage:
 *
 * <pre>gradle :node-ops-tools:leiosKeyGen -PleiosArgs="[--out DIR]"
 * </pre>
 */
public final class LeiosKeyGenMain {

  private LeiosKeyGenMain() {}

  public static void main(String[] args) throws Exception {
    Path out = Path.of("devnet", "data", "leios-keys");
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--out" -> out = Path.of(args[++i]);
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }

    // Safety: never write into the Preview pool key directory.
    Path normalized = out.toAbsolutePath().normalize();
    if (normalized.endsWith(Path.of("devnet", "data", "preview-pool"))
        || normalized.getFileName().toString().equals("preview-pool")) {
      System.err.println("✗ refusing to write Leios keys into the Preview pool directory: " + out);
      System.exit(2);
      return;
    }

    LeiosVotingKey key = LeiosVotingKey.generate(new SecureRandom());
    if (!key.verifiesPoP()) {
      throw new IllegalStateException("generated key failed its own proof-of-possession check");
    }
    key.writeTo(out); // throws FileAlreadyExistsException rather than overwrite

    System.out.printf("🫘 cardano-bean: generated a Leios BLS committee voting key in %s%n", out);
    System.out.println("  leios-vote.skey  (secret — keep safe; written 0600 where supported)");
    System.out.println(
        "  leios-vote.vkey  (public key, G2 96B) — register this with the committee");
    System.out.println(
        "  leios-vote.pop   (proof of possession, G1 48B) — register alongside vkey");
    System.out.println("  vkey = " + HexFormat.of().formatHex(key.publicKey()));
    System.out.println("  pop  = " + HexFormat.of().formatHex(key.proofOfPossession()));
    if (Files.exists(Path.of("devnet", "data", "preview-pool"))) {
      System.out.println("  (Preview pool keys in devnet/data/preview-pool were left untouched.)");
    }
  }
}
