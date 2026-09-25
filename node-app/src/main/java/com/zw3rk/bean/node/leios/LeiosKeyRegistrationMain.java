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
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * Emit a pool's Dijkstra Leios voting-key registration certificate (on-chain tag 19,
 * cardano-ledger#6048) from its key directory.
 *
 * <pre>
 *   bean-leios-key-cert --pool-keys DIR [--pubkey HEX96] [--out FILE]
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
 * <p><b>Which key (L-KEYREG1ST).</b> Since {@code prototype-2026w38} a pool's {@code
 * leios-bls.skey} may hold a JSON <em>array</em> of envelopes — the rotation pair that carries the
 * pool across the boundary where its registered key expires — and the runbook writes that array
 * <b>previous first</b>. This tool therefore prints EVERY key the directory holds and, when there
 * is more than one, <b>refuses</b> until the operator names one with {@code --pubkey}. It must not
 * choose: a pool certificate is a FULL REPLACEMENT, so registering the superseded half of the pair
 * rolls the pool back onto the key it is rotating away from and the pool goes mute at exactly the
 * boundary the pair exists to cover — the same silent muting an omitted {@code leios_key} causes,
 * visible only as votes stopping.
 *
 * <p>The proof is created under the {@linkplain LeiosPopVerifier#activePopDst() generation} PoP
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
    byte[] wantedPubKey = null;
    for (int i = 0; i < args.length; i++) {
      switch (args[i]) {
        case "--pool-keys" -> {
          if (++i >= args.length) {
            return usage(err, "--pool-keys needs a directory");
          }
          poolKeysDir = Path.of(args[i]);
        }
        case "--pubkey" -> {
          if (++i >= args.length) {
            return usage(err, "--pubkey needs a 96-byte compressed G2 key in hex");
          }
          try {
            wantedPubKey = HEX.parseHex(args[i].trim().toLowerCase(Locale.ROOT));
          } catch (IllegalArgumentException notHex) {
            return usage(err, "--pubkey is not hex: " + args[i]);
          }
          if (wantedPubKey.length != LEIOS_PUBKEY_LENGTH) {
            return usage(
                err,
                "--pubkey must be "
                    + LEIOS_PUBKEY_LENGTH
                    + " bytes (compressed G2), got "
                    + wantedPubKey.length);
          }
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
    // L-KEYREG1ST: read EVERY key, never just the first. loadFromPoolDir answers all.get(0), which
    // the runbook's previous-first rotation array makes the SUPERSEDED key.
    List<LeiosOperatorBlsKey> blsKeys = LeiosOperatorBlsKey.loadAllFromPoolDir(poolKeysDir);
    if (blsKeys.isEmpty()) {
      err.println(
          "no "
              + LeiosOperatorBlsKey.FILE_NAME
              + " in "
              + poolKeysDir
              + " — this pool has no Leios voting key, so there is nothing to register");
      return 2;
    }

    // Print every key on disk BEFORE deciding anything, so the operator sees the whole rotation
    // pair whether the run proceeds or refuses.
    for (int i = 0; i < blsKeys.size(); i++) {
      out.println(
          String.format(
              "leios_bls_key[%d]      %s", i, HEX.formatHex(blsKeys.get(i).verificationKey())));
    }

    LeiosOperatorBlsKey blsKey = select(blsKeys, wantedPubKey, poolKeysDir, err);
    if (blsKey == null) {
      return 3;
    }

    // Goes through verifiedRegistrationCert: an unverifiable proof cannot reach the wire, and
    // under #6048 an unverifiable proof invalidates the whole transaction rather than merely
    // leaving the seat keyless.
    LeiosKeyRegistrationCert cert = blsKey.registrationCert(poolId);
    String certHex = HEX.formatHex(cert.encode());

    out.println("pool_keyhash          " + HEX.formatHex(poolId));
    out.println("bls_pubkey            " + HEX.formatHex(cert.blsPubKey()));
    out.println("bls_possession_proof  " + HEX.formatHex(cert.blsPop()));
    out.println("pop_dst               " + LeiosPopVerifier.activePopDst());
    out.println("certificate           " + certHex);
    out.println();
    out.println(
        "The transaction carrying this certificate must be vkey-witnessed by the pool COLD key "
            + HEX.formatHex(cert.requiredWitness())
            + " — no script witness is possible, and the certificate carries no deposit. The pool"
            + " must already be registered. The key becomes committee-visible two epoch boundaries"
            + " after the transaction is accepted.");
    if (LeiosPopVerifier.activePopDst() == BlsVote.PopDst.SIGNING_SUITE) {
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

  /** cardano-base's compressed G2 verification key: 96 bytes. */
  private static final int LEIOS_PUBKEY_LENGTH = 96;

  /**
   * Pick the one key to register, or {@code null} after explaining why it cannot be picked.
   *
   * <p>With one key on disk the choice is unambiguous and {@code --pubkey}, if given, only has to
   * agree. With a rotation pair there is no safe default: registering either half is an
   * irreversible full replacement of the pool's {@code leios_key}, and the wrong half silently
   * mutes the pool. So the tool refuses and makes the operator name the key.
   */
  private static LeiosOperatorBlsKey select(
      List<LeiosOperatorBlsKey> keys, byte[] wantedPubKey, Path poolKeysDir, PrintStream err) {
    if (wantedPubKey != null) {
      for (LeiosOperatorBlsKey key : keys) {
        if (Arrays.equals(key.verificationKey(), wantedPubKey)) {
          return key;
        }
      }
      err.println(
          "--pubkey "
              + HEX.formatHex(wantedPubKey)
              + " is not one of the "
              + keys.size()
              + " key(s) in "
              + poolKeysDir.resolve(LeiosOperatorBlsKey.FILE_NAME)
              + " (listed above) — refusing to register a key this pool cannot sign with");
      return null;
    }
    if (keys.size() > 1) {
      err.println(
          "REFUSING: "
              + poolKeysDir.resolve(LeiosOperatorBlsKey.FILE_NAME)
              + " holds "
              + keys.size()
              + " keys (a prototype-2026w38 rotation pair), and the runbook writes that array"
              + " PREVIOUS FIRST. A pool certificate is a FULL REPLACEMENT of leios_key, so"
              + " registering the superseded half rolls the pool back onto an expiring key and it"
              + " goes mute with no error anywhere. Name the key to register:"
              + " --pubkey <one of the leios_bls_key[..] values printed above>");
      return null;
    }
    return keys.get(0);
  }

  private static int usage(PrintStream err, String problem) {
    err.println(problem);
    err.println("usage: bean-leios-key-cert --pool-keys DIR [--pubkey HEX96] [--out FILE]");
    return 1;
  }
}
