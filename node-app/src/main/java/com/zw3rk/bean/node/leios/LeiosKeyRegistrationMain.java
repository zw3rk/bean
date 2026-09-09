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

import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationCert;
import com.zw3rk.bean.node.forge.PoolKeys;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.Optional;

/**
 * Emit a pool's Dijkstra Leios voting-key registration certificate (on-chain tag 19,
 * cardano-ledger#6048) from its key directory.
 *
 * <pre>
 *   bean-leios-key-cert --pool-keys DIR [--out FILE]
 * </pre>
 *
 * <p>At the respin every pool has to submit one of these in its first hour — the key does not
 * become committee-visible for two more epoch boundaries, so the clock starts when the certificate
 * lands, not when it is written. cardano-cli support for tag 19 is an unchecked box on the upstream
 * issue, so this exists to keep us off that critical path.
 *
 * <p><b>What this does and does not do.</b> It produces the <em>certificate</em>: the part whose
 * bytes are fixed by the CDDL and whose proof of possession only bean can generate from the
 * operator BLS key. It does <b>not</b> build or sign the surrounding transaction. That needs a
 * funded input, a fee, a change address and the pool's <em>cold signing key</em>, none of which
 * this repository has a path for — bean loads a cold <em>verification</em> key only, because
 * forging delegates to KES through the operational certificate, and a cold signing key belongs in
 * an offline procedure rather than in a node binary. Splice the printed certificate into a
 * transaction whose witness set signs with the cold key named below.
 *
 * <p>The proof is created under the {@linkplain BlsVote#activePopDst() active} PoP
 * domain-separation tag, which is printed. Before the cardano-base#695 flip that is the pre-#695
 * tag and the certificate is for <em>today's</em> network; at the respin it must be the post-#695
 * one ({@code -Dcardano.bean.leios.pop.dst=pop}), or the ledger rejects the transaction. Reading
 * that line before submitting is the whole point of printing it.
 */
public final class LeiosKeyRegistrationMain {

  private LeiosKeyRegistrationMain() {}

  private static final HexFormat HEX = HexFormat.of();

  public static void main(String[] args) throws IOException {
    int status = run(args, System.out, System.err);
    if (status != 0) {
      System.exit(status);
    }
  }

  /** The whole command, with its streams injected so a test can read what an operator would see. */
  public static int run(String[] args, PrintStream out, PrintStream err) throws IOException {
    Path poolKeysDir = null;
    Path outFile = null;
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--pool-keys" -> {
          if (++i >= args.length) {
            return usage(err, "--pool-keys needs a directory");
          }
          poolKeysDir = Path.of(args[i]);
        }
        case "--out" -> {
          if (++i >= args.length) {
            return usage(err, "--out needs a file path");
          }
          outFile = Path.of(args[i]);
        }
        default -> {
          return usage(err, "unknown argument " + args[i]);
        }
      }
    }
    if (poolKeysDir == null) {
      return usage(err, "--pool-keys is required");
    }

    byte[] poolId = Blake2b.hash224(PoolKeys.loadFrom(poolKeysDir).coldVerificationKey());
    Optional<LeiosOperatorBlsKey> blsKey = LeiosOperatorBlsKey.loadFromPoolDir(poolKeysDir);
    if (blsKey.isEmpty()) {
      err.println(
          "no "
              + LeiosOperatorBlsKey.FILE_NAME
              + " in "
              + poolKeysDir
              + " — this pool has no Leios voting key, so there is nothing to register");
      return 2;
    }

    // Goes through verifiedRegistrationCert: an unverifiable proof cannot reach the wire, and
    // under #6048 an unverifiable proof invalidates the whole transaction rather than merely
    // leaving the seat keyless.
    LeiosKeyRegistrationCert cert = blsKey.get().registrationCert(poolId);
    String certHex = HEX.formatHex(cert.encode());

    out.println("pool_keyhash          " + HEX.formatHex(poolId));
    out.println("bls_pubkey            " + HEX.formatHex(cert.blsPubKey()));
    out.println("bls_possession_proof  " + HEX.formatHex(cert.blsPop()));
    out.println("pop_dst               " + BlsVote.activePopDst());
    out.println("certificate           " + certHex);
    out.println();
    out.println(
        "The transaction carrying this certificate must be vkey-witnessed by the pool COLD key "
            + HEX.formatHex(cert.requiredWitness())
            + " — no script witness is possible, and the certificate carries no deposit. The pool"
            + " must already be registered. The key becomes committee-visible two epoch boundaries"
            + " after the transaction is accepted.");
    if (BlsVote.activePopDst() == BlsVote.PopDst.SIGNING_SUITE) {
      out.println();
      out.println(
          "WARNING: the proof above uses the PRE-cardano-base#695 domain-separation tag. That is"
              + " correct for today's magic-164 and WRONG after the respin. Re-run with"
              + " -Dcardano.bean.leios.pop.dst=pop once the release confirms the flip.");
    }

    if (outFile != null) {
      Files.writeString(outFile, certHex + System.lineSeparator(), StandardCharsets.US_ASCII);
      out.println();
      out.println("certificate hex written to " + outFile);
    }
    return 0;
  }

  private static int usage(PrintStream err, String problem) {
    err.println(problem);
    err.println("usage: bean-leios-key-cert --pool-keys DIR [--out FILE]");
    return 1;
  }
}
