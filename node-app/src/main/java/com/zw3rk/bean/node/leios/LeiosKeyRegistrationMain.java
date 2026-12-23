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

import com.zw3rk.bean.consensus.leios.LeiosPopDst;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.ledger.conway.LeiosKeyRegistrationCert;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.node.forge.PoolKeys;
import com.zw3rk.bean.node.genesis.DijkstraGenesis;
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
 *   bean-leios-key-cert --pool-keys DIR [--pubkey HEX96] [--out FILE] [--prototype w42|w49]
 *                       [--dijkstra-genesis FILE | --shelley-genesis FILE]
 * </pre>
 *
 * <p><b>W42 only.</b> The {@code leios-main} line (rc-2026w49) has no tag-19 certificate: with a
 * W49 generation (explicit or from the genesis) this tool refuses and points at {@code bean-wallet
 * bls-registration-certificate}, which builds the W49 pool re-registration carrying the verified
 * uncompressed {@code bls_key}.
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
 * <p><b>Which tag.</b> The proof is created under the proof-of-possession domain-separation tag of
 * the network's Leios generation, which is printed: W35 → SIGNING_SUITE, W36 → POP_SUITE. The
 * generation comes from {@code --prototype w36|w42}, or from the network's {@code
 * dijkstra-genesis.json} ({@code --dijkstra-genesis FILE}, or the sibling of {@code
 * --shelley-genesis FILE}); see {@link #resolvePopDst}. A genesis that names no known generation,
 * or that contradicts {@code --prototype}, is refused rather than defaulted to W35 — a wrong tag
 * seats the pool KEYLESS with no error anywhere. With none of these the process's own resolution
 * applies, as before. Reading the printed line before submitting is the point of printing it.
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
    LeiosPrototype explicitPrototype = null;
    Path dijkstraGenesis = null;
    Path shelleyGenesis = null;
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
        case "--prototype" -> {
          if (++i >= args.length) {
            return usage(err, "--prototype needs w42|w49|w51|w51a");
          }
          try {
            explicitPrototype = LeiosPrototype.resolveOverride(args[i]).orElse(null);
          } catch (IllegalArgumentException bad) {
            return usage(err, "--prototype must be w42|w49|w51|w51a, got " + args[i]);
          }
          if (explicitPrototype == null) {
            return usage(err, "--prototype must be w42|w49|w51|w51a, got a blank value");
          }
        }
        case "--dijkstra-genesis" -> {
          if (++i >= args.length) {
            return usage(err, "--dijkstra-genesis needs a file path");
          }
          dijkstraGenesis = Path.of(args[i]);
        }
        case "--shelley-genesis" -> {
          if (++i >= args.length) {
            return usage(err, "--shelley-genesis needs a file path");
          }
          shelleyGenesis = Path.of(args[i]);
        }
        default -> {
          return usage(err, "unknown argument " + args[i]);
        }
      }
    }
    if (poolKeysDir == null) {
      return usage(err, "--pool-keys is required");
    }
    if (dijkstraGenesis == null && shelleyGenesis != null) {
      Path sibling = shelleyGenesis.resolveSibling(DijkstraGenesis.FILE_NAME);
      dijkstraGenesis = Files.isReadable(sibling) ? sibling : null;
    }
    LeiosPrototype generation;
    BlsVote.PopDst popDst;
    try {
      generation = resolveGeneration(explicitPrototype, dijkstraGenesis, shelleyGenesis);
      popDst =
          generation != null
              ? LeiosPopDst.forPrototype(generation)
              : LeiosPopVerifier.activePopDst();
    } catch (IllegalArgumentException refused) {
      err.println(refused.getMessage());
      return 2;
    }
    if (generation != null && generation.atLeast(LeiosPrototype.W49)) {
      err.println(
          "this tool emits the W42 bls_key_registration_cert (tag 19), which does not exist on"
              + " W49 (leios-main) networks: upstream registers the BLS key inside pool_params"
              + " (cardano-ledger #6290). Build the pool re-registration with"
              + " bean-wallet bls-registration-certificate instead.");
      return 2;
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
    LeiosKeyRegistrationCert cert = blsKey.registrationCert(poolId, popDst);
    String certHex = HEX.formatHex(cert.encode());

    out.println("pool_keyhash          " + HEX.formatHex(poolId));
    out.println("bls_pubkey            " + HEX.formatHex(cert.blsPubKey()));
    out.println("bls_possession_proof  " + HEX.formatHex(cert.blsPop()));
    out.println("pop_dst               " + popDst);
    out.println("certificate           " + certHex);
    out.println();
    out.println(
        "The transaction carrying this certificate must be vkey-witnessed by the pool COLD key "
            + HEX.formatHex(cert.requiredWitness())
            + " — no script witness is possible, and the certificate carries no deposit. The pool"
            + " must already be registered. The key becomes committee-visible two epoch boundaries"
            + " after the transaction is accepted.");
    if (popDst == BlsVote.PopDst.SIGNING_SUITE) {
      out.println();
      out.println(
          "WARNING: the proof above uses the PRE-cardano-base#695 domain-separation tag. That is"
              + " correct for a W35 network and WRONG on a Leios network. Re-run with --prototype"
              + " w42, or with the network's dijkstra-genesis.json, if this network arms Leios.");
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

  /**
   * The proof-of-possession tag to register under.
   *
   * <p>With Leios context — an explicit {@code --prototype}, or a {@code dijkstra-genesis.json}
   * given or found beside {@code --shelley-genesis} — the generation decides ({@link
   * LeiosPopDst#forPrototype}, so {@code -Dcardano.bean.leios.pop.dst} still outranks it). A
   * genesis must positively name a generation ({@link DijkstraGenesis#recognisedPrototype}): one
   * that names none, is unreadable or corrupt, or contradicts {@code --prototype}, is refused. A
   * wrong tag is not an error anywhere on chain — it seats the pool KEYLESS forever — so this tool
   * never guesses W35 on a Leios network.
   *
   * <p>With no Leios context the process's own resolution applies, as before this change.
   *
   * @throws IllegalArgumentException when the generation is refused
   */
  static BlsVote.PopDst resolvePopDst(LeiosPrototype explicitPrototype, Path dijkstraGenesis) {
    LeiosPrototype generation = resolveGeneration(explicitPrototype, dijkstraGenesis);
    return generation != null
        ? LeiosPopDst.forPrototype(generation)
        : LeiosPopVerifier.activePopDst();
  }

  /**
   * The Leios generation the tool works under: an explicit {@code --prototype}, or the generation
   * the given {@code dijkstra-genesis.json} declares ({@link DijkstraGenesis#recognisedPrototype}),
   * or {@code null} with no Leios context (the process's own resolution then applies, as before).
   *
   * @throws IllegalArgumentException when the generation is refused
   */
  static LeiosPrototype resolveGeneration(LeiosPrototype explicitPrototype, Path dijkstraGenesis) {
    return resolveGeneration(explicitPrototype, dijkstraGenesis, null);
  }

  /**
   * {@link #resolveGeneration(LeiosPrototype, Path)} on the network: a W49 key set is lifted to W51
   * by the shelley-genesis ({@code shelleyGenesis}, or the sibling of {@code dijkstraGenesis}) when
   * it is magic 164 with systemStart at or after 2026-12-18 ({@link LeiosPrototype#forGenesis}),
   * and {@code --prototype w51} forces W51 on a W49 key set ({@link LeiosPrototype#reconcile}).
   */
  static LeiosPrototype resolveGeneration(
      LeiosPrototype explicitPrototype, Path dijkstraGenesis, Path shelleyGenesis) {
    LeiosPrototype fromGenesis = null;
    if (dijkstraGenesis != null) {
      String json;
      try {
        json = Files.readString(dijkstraGenesis);
      } catch (IOException | RuntimeException unreadable) {
        throw new IllegalArgumentException(
            "cannot read " + dijkstraGenesis + ": " + unreadable.getMessage(), unreadable);
      }
      try {
        fromGenesis =
            DijkstraGenesis.recognisedPrototype(json)
                .orElseThrow(
                    () ->
                        new IllegalArgumentException(
                            dijkstraGenesis
                                + " names no Leios generation this tool knows (24 top-level keys is"
                                + " W42 or W49). Refusing to guess: pass --prototype w42 or"
                                + " --prototype w49 with a genesis that agrees"));
      } catch (IllegalArgumentException refused) {
        throw new IllegalArgumentException(
            "refusing " + dijkstraGenesis + ": " + refused.getMessage(), refused);
      }
    }
    if (fromGenesis != null) {
      // The W51 date rule reads the shelley-genesis. This tool only ever used --shelley-genesis to
      // find the dijkstra-genesis beside it, and W49 and W51 register under the same PoP tag
      // (LeiosPopDst), so a shelley-genesis that does not parse keeps the key-set reading.
      try {
        fromGenesis = DijkstraGenesis.generationOnNetwork(dijkstraGenesis, shelleyGenesis);
      } catch (IOException | RuntimeException noNetworkReading) {
        // keep the key-set reading
      }
    }
    if (explicitPrototype == LeiosPrototype.W51 && fromGenesis == LeiosPrototype.W49) {
      return LeiosPrototype.W51; // the owner's explicit force on a W49 key set (reconcile)
    }
    if (explicitPrototype == LeiosPrototype.W51A
        && (fromGenesis == LeiosPrototype.W49 || fromGenesis == LeiosPrototype.W51)) {
      return LeiosPrototype.W51A; // the explicit 11.3.0 force (reconcile)
    }
    if (explicitPrototype != null && fromGenesis != null && explicitPrototype != fromGenesis) {
      throw new IllegalArgumentException(
          "--prototype "
              + explicitPrototype
              + " contradicts "
              + dijkstraGenesis
              + ", which declares "
              + fromGenesis
              + ". Refusing: a proof under the wrong tag seats the pool KEYLESS");
    }
    return explicitPrototype != null ? explicitPrototype : fromGenesis;
  }

  private static int usage(PrintStream err, String problem) {
    err.println(problem);
    err.println(
        "usage: bean-leios-key-cert --pool-keys DIR [--pubkey HEX96] [--out FILE]"
            + " [--prototype w42|w49] [--dijkstra-genesis FILE | --shelley-genesis FILE]");
    err.println(
        "W42 only: --prototype w49 (or a W49 dijkstra-genesis.json) is refused with a pointer to"
            + " bean-wallet bls-registration-certificate, which builds the W49 pool"
            + " re-registration.");
    return 1;
  }
}
