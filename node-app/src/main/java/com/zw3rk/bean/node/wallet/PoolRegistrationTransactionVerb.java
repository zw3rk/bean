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
package com.zw3rk.bean.node.wallet;

import com.zw3rk.bean.consensus.leios.LeiosPopDst;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.BlsVote;
import com.zw3rk.bean.crypto.Ed25519;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.LeiosPrototype;
import com.zw3rk.bean.ledger.conway.PoolParameters;
import com.zw3rk.bean.ledger.conway.PoolRegistrationCert;
import com.zw3rk.bean.ledger.dijkstra.DijkstraTx;
import com.zw3rk.bean.node.Bech32Support;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;

/**
 * {@code bean-wallet pool-registration-transaction}: wrap a finished W49 pool registration
 * certificate (from {@code pool-registration} / {@code bls-registration-certificate}, or {@code
 * w49-bls-cert.sh}) into a signed Dijkstra transaction. It never submits and never reads a node.
 *
 * <pre>
 *   bean-wallet pool-registration-transaction --pool-cert-file FILE
 *       --tx-in TXID#IX=LOVELACE ... --funding-addr ADDR [--change-addr ADDR]
 *       --min-fee-a N --min-fee-b N --ttl SLOT [--deposit LOVELACE] [--min-change LOVELACE]
 *       --payment-skey FILE --cold-skey FILE (--owner-skey FILE ... | --no-owner-witnesses)
 *       [--network-id 0|1] --out-file FILE
 * </pre>
 *
 * <h2>Witnesses (cardano-ledger {@code 7e72138b4b4979d6b3159ea5c3adcd2c290f9e7f})</h2>
 *
 * <ul>
 *   <li><b>Funding key</b>: the payment credential of every spent input (UTXOW).
 *   <li><b>Cold key</b>: a pool registration needs the operator's witness — {@code
 *       getVKeyWitnessDijkstraTxCert (DijkstraTxCertPool p) = poolCertKeyHashWitness p}, {@code
 *       Dijkstra/TxCert.hs:350}, {@code RegPool p -> sppId p} ({@code Core/TxCert.hs:162-165}).
 *   <li><b>Pool owners' stake keys</b>: required unless the certificate re-registers an existing
 *       pool and differs from its latest (active or pending) parameters <em>only</em> in the BLS
 *       key — {@code poolOwnersWitnessRequired}, {@code Dijkstra/UTxO.hs:180-203}, applied by
 *       {@code getWitsVKeyNeeded} ({@code UTxO.hs:170-171}) and {@code validateDijkstraNeededWitnesses}
 *       ({@code Rules/Utxow.hs:510-528}; owners are also not required when the tx is phase-2
 *       invalid). This tool cannot see the ledger, so it fails closed: it requires every owner's
 *       signing key, or {@code --no-owner-witnesses} when the operator has checked that only the BLS
 *       key differs from the ledger's latest parameters. An extra witness is harmless; a missing
 *       one is {@code MissingVKeyWitnessesUTXOW} after the fee is spent.
 *   <li>The reward-account key is never a witness requirement for a pool certificate.
 * </ul>
 *
 * <p>A re-registration keeps the pool's deposit, so {@code --deposit} defaults to 0; pass the live
 * {@code poolDeposit} only for a pool that is not yet registered.
 */
final class PoolRegistrationTransactionVerb {

  private PoolRegistrationTransactionVerb() {}

  private static final HexFormat HEX = HexFormat.of();

  /** Raised for any operator-facing refusal; carries the message printed after {@code error:}. */
  private static final class Refusal extends RuntimeException {
    Refusal(String message) {
      super(message);
    }
  }

  static int run(List<String> args, PrintStream out, PrintStream err) throws IOException {
    Path certFile = null;
    Path outFile = null;
    Path paymentSkey = null;
    Path coldSkey = null;
    List<Path> ownerSkeys = new ArrayList<>();
    boolean noOwnerWitnesses = false;
    List<PoolRegistrationTx.Utxo> inputs = new ArrayList<>();
    String fundingAddr = null;
    String changeAddr = null;
    Long minFeeA = null;
    Long minFeeB = null;
    Long ttl = null;
    long deposit = 0;
    long minChange = 1_000_000L;
    int networkId = 0;
    try {
      for (int i = 0; i < args.size(); i++) {
        String flag = args.get(i);
        switch (flag) {
          case "--pool-cert-file" -> certFile = Path.of(value(args, ++i, flag));
          case "--out-file" -> outFile = Path.of(value(args, ++i, flag));
          case "--payment-skey" -> paymentSkey = Path.of(value(args, ++i, flag));
          case "--cold-skey" -> coldSkey = Path.of(value(args, ++i, flag));
          case "--owner-skey" -> ownerSkeys.add(Path.of(value(args, ++i, flag)));
          case "--no-owner-witnesses" -> noOwnerWitnesses = true;
          case "--tx-in" -> inputs.add(parseInput(value(args, ++i, flag)));
          case "--funding-addr" -> fundingAddr = value(args, ++i, flag);
          case "--change-addr" -> changeAddr = value(args, ++i, flag);
          case "--min-fee-a" -> minFeeA = coin(value(args, ++i, flag), flag);
          case "--min-fee-b" -> minFeeB = coin(value(args, ++i, flag), flag);
          case "--ttl" -> ttl = coin(value(args, ++i, flag), flag);
          case "--deposit" -> deposit = coin(value(args, ++i, flag), flag);
          case "--min-change" -> minChange = coin(value(args, ++i, flag), flag);
          case "--network-id" -> {
            String v = value(args, ++i, flag);
            if (!v.equals("0") && !v.equals("1")) {
              throw new Refusal("--network-id needs 0 (testnet) or 1 (mainnet)");
            }
            networkId = Integer.parseInt(v);
          }
          default -> throw new Refusal("unknown pool-registration-transaction flag: " + flag);
        }
      }
      require(certFile, "--pool-cert-file");
      require(outFile, "--out-file");
      require(paymentSkey, "--payment-skey");
      require(coldSkey, "--cold-skey");
      require(fundingAddr, "--funding-addr");
      require(minFeeA, "--min-fee-a");
      require(minFeeB, "--min-fee-b");
      require(ttl, "--ttl");
      if (inputs.isEmpty()) {
        throw new Refusal("at least one --tx-in TXID#IX=LOVELACE is required");
      }
      if (noOwnerWitnesses == !ownerSkeys.isEmpty()) {
        throw new Refusal(
            "give the owners' signing keys (--owner-skey, repeatable) or --no-owner-witnesses"
                + " (only if the ledger's latest parameters differ in the BLS key alone), not both");
      }
      if (Files.exists(outFile)) {
        throw new Refusal("refusing to replace an existing transaction file: " + outFile);
      }
      if (!LeiosPrototype.active().atLeast(LeiosPrototype.W49)) {
        throw new Refusal(
            "the armed generation is "
                + LeiosPrototype.active()
                + ": this builds the W49 transaction. Pass --dijkstra-genesis <file> or"
                + " --prototype w49");
      }
      return build(
          certFile,
          outFile,
          paymentSkey,
          coldSkey,
          ownerSkeys,
          inputs,
          fundingAddr,
          changeAddr == null ? fundingAddr : changeAddr,
          minFeeA,
          minFeeB,
          ttl,
          deposit,
          minChange,
          networkId,
          out);
    } catch (Refusal | IllegalArgumentException | IllegalStateException refused) {
      err.println("error: " + refused.getMessage());
      return 2;
    }
  }

  private static int build(
      Path certFile,
      Path outFile,
      Path paymentSkeyFile,
      Path coldSkeyFile,
      List<Path> ownerSkeyFiles,
      List<PoolRegistrationTx.Utxo> inputs,
      String fundingAddr,
      String changeAddr,
      long minFeeA,
      long minFeeB,
      long ttl,
      long deposit,
      long minChange,
      int networkId,
      PrintStream out)
      throws IOException {
    byte[] certCbor = TextEnvelopes.certBytes(certFile);
    PoolRegistrationCert cert = decodeCert(certCbor, networkId);

    // The certificate must be the W49 BLS registration this tool exists for: a verifying
    // 192/96 bls_key. A keyless or unverifiable certificate would seat a mute pool.
    PoolParameters.BlsKey bls =
        cert.blsKey()
            .orElseThrow(() -> new Refusal("the certificate carries no bls_key (keyless pool)"));
    if (!BlsVote.verifyPossessionProofW49(
        bls.publicKey(),
        bls.possessionProof(),
        LeiosPopDst.forPrototype(LeiosPrototype.active()))) {
      throw new Refusal(
          "the bls_key possession proof does not verify (BlsKeyInvalidProofOfPossession on-chain)");
    }

    byte[] fundingAddress = decodeAddress(fundingAddr, "--funding-addr", networkId);
    byte[] changeAddress = decodeAddress(changeAddr, "--change-addr", networkId);
    byte[] fundingKeyHash = paymentKeyHash(fundingAddress, "--funding-addr");

    List<byte[]> secrets = new ArrayList<>();
    try {
      byte[] payment = TextEnvelopes.keyBytes(paymentSkeyFile, "payment-signing-key", 32);
      secrets.add(payment);
      requireHash(
          Blake2b.hash224(Ed25519.derivePublicKey(payment)),
          fundingKeyHash,
          "--payment-skey does not belong to --funding-addr (its inputs would be unwitnessed)");

      byte[] cold = TextEnvelopes.keyBytes(coldSkeyFile, "cold-signing-key", 32);
      secrets.add(cold);
      requireHash(
          Blake2b.hash224(Ed25519.derivePublicKey(cold)),
          cert.poolId(),
          "--cold-skey is not the certificate's pool operator key (missing cold witness)");

      List<byte[]> ownerHashes = new ArrayList<>();
      for (Credential owner : cert.owners()) {
        ownerHashes.add(owner.hash());
      }
      List<byte[]> suppliedOwners = new ArrayList<>();
      for (Path file : ownerSkeyFiles) {
        byte[] sk = TextEnvelopes.keyBytes(file, "stake-signing-key", 32);
        secrets.add(sk);
        byte[] h = Blake2b.hash224(Ed25519.derivePublicKey(sk));
        if (ownerHashes.stream().noneMatch(o -> Arrays.equals(o, h))) {
          throw new Refusal(
              "--owner-skey " + file + " is not one of the certificate's pool owners");
        }
        suppliedOwners.add(h);
      }
      if (!ownerSkeyFiles.isEmpty()) {
        for (byte[] owner : ownerHashes) {
          if (suppliedOwners.stream().noneMatch(s -> Arrays.equals(s, owner))) {
            throw new Refusal(
                "no --owner-skey for pool owner "
                    + HEX.formatHex(owner)
                    + " (use --no-owner-witnesses only if just the BLS key differs)");
          }
        }
      }

      PoolRegistrationTx.Built built =
          PoolRegistrationTx.build(
              new PoolRegistrationTx.Request(
                  inputs, changeAddress, certCbor, deposit, ttl, minFeeA, minFeeB, minChange,
                  secrets));
      selfCheck(built);

      Files.writeString(
          outFile,
          HEX.formatHex(built.tx()) + System.lineSeparator(),
          StandardCharsets.UTF_8,
          StandardOpenOption.CREATE_NEW,
          StandardOpenOption.WRITE);

      out.println("pool            : " + HEX.formatHex(cert.poolId()));
      out.println(
          "bls_key         : "
              + bls.publicKey().length
              + " bytes, proof "
              + bls.possessionProof().length
              + " bytes, possession proof VERIFIES");
      out.println("txid            : " + HEX.formatHex(built.txId()));
      out.println("inputs          : " + inputs.size());
      out.println("deposit         : " + deposit + " lovelace");
      out.println("fee             : " + built.fee() + " lovelace");
      out.println("change          : " + built.change() + " lovelace");
      out.println("ttl             : slot " + ttl);
      out.println("witnesses       : " + built.witnessKeyHashes().size() + " vkey");
      for (byte[] h : built.witnessKeyHashes()) {
        out.println("  " + HEX.formatHex(h) + "  " + role(h, fundingKeyHash, cert));
      }
      out.println("NOT SUBMITTED. Written to " + outFile);
      return 0;
    } finally {
      for (byte[] sk : secrets) {
        Arrays.fill(sk, (byte) 0);
      }
    }
  }

  /** Decode and require the exact bytes to be what this wallet would encode (canonical, network). */
  private static PoolRegistrationCert decodeCert(byte[] certCbor, int networkId) {
    byte[] wrapped = new byte[certCbor.length + 1];
    wrapped[0] = (byte) 0x81;
    System.arraycopy(certCbor, 0, wrapped, 1, certCbor.length);
    PoolRegistrationCert cert;
    try {
      var certs =
          com.zw3rk.bean.ledger.conway.StakeDelegationCerts.decodeCertificates(
              new com.zw3rk.bean.cbor.CborReader(java.lang.foreign.MemorySegment.ofArray(wrapped)));
      if (certs.poolRegistrations().size() != 1) {
        throw new Refusal("--pool-cert-file holds no single pool_registration_cert");
      }
      cert = PoolRegistrationCert.from(certs.poolRegistrations().get(0), networkId);
    } catch (Refusal refusal) {
      throw refusal;
    } catch (RuntimeException malformed) {
      // Includes a compressed 96/48 (W42-shaped) bls_key, which the armed W49 gate refuses.
      throw new Refusal("--pool-cert-file does not decode as a W49 certificate: "
          + malformed.getMessage());
    }
    if (!Arrays.equals(cert.encode(), certCbor)) {
      throw new Refusal(
          "the certificate does not re-encode identically (non-canonical encoding, or its"
              + " reward-account network differs from --network-id "
              + networkId
              + "): refusing to sign bytes the wallet cannot reproduce");
    }
    return cert;
  }

  /** Re-decode what was written and verify every signature against the txid. */
  private static void selfCheck(PoolRegistrationTx.Built built) {
    var decoded = DijkstraTx.decodeTransaction(built.tx(), LeiosPrototype.active());
    if (!Arrays.equals(Blake2b.hash256(decoded.rawBody()), built.txId())) {
      throw new IllegalStateException("self-check: txid mismatch");
    }
    var witnesses = decoded.witnessSet().orElseThrow().vkeyWitnesses();
    if (witnesses.size() != built.witnessKeyHashes().size()) {
      throw new IllegalStateException("self-check: witness count mismatch");
    }
    for (var w : witnesses) {
      if (!Ed25519.verify(w.vkey(), built.txId(), w.signature())) {
        throw new IllegalStateException("self-check: a vkey witness does not verify");
      }
    }
  }

  private static String role(byte[] hash, byte[] fundingKeyHash, PoolRegistrationCert cert) {
    if (Arrays.equals(hash, fundingKeyHash)) {
      return "funding (input) key";
    }
    if (Arrays.equals(hash, cert.poolId())) {
      return "pool cold key";
    }
    return "pool owner stake key";
  }

  // ---- parsing helpers ------------------------------------------------------------

  private static String value(List<String> args, int i, String flag) {
    if (i >= args.size()) {
      throw new Refusal(flag + " needs a value");
    }
    return args.get(i);
  }

  private static void require(Object value, String flag) {
    if (value == null) {
      throw new Refusal(flag + " is required");
    }
  }

  private static long coin(String text, String flag) {
    try {
      return Long.parseUnsignedLong(text);
    } catch (NumberFormatException notCoin) {
      throw new Refusal(flag + " is a non-negative integer, not " + text);
    }
  }

  private static PoolRegistrationTx.Utxo parseInput(String spec) {
    int hash = spec.indexOf('#');
    int eq = spec.indexOf('=');
    if (hash < 0 || eq < hash) {
      throw new Refusal("--tx-in must be TXID#IX=LOVELACE, not " + spec);
    }
    byte[] txId;
    try {
      txId = HEX.parseHex(spec.substring(0, hash).toLowerCase(Locale.ROOT));
    } catch (IllegalArgumentException notHex) {
      throw new Refusal("--tx-in transaction id is not hex: " + spec);
    }
    if (txId.length != 32) {
      throw new Refusal("--tx-in transaction id must be 32 bytes: " + spec);
    }
    return new PoolRegistrationTx.Utxo(
        txId,
        Integer.parseInt(spec.substring(hash + 1, eq)),
        coin(spec.substring(eq + 1), "--tx-in value"));
  }

  /** An address as bech32 (CIP-19) or raw hex; its network nibble must match {@code networkId}. */
  static byte[] decodeAddress(String text, String flag, int networkId) {
    byte[] raw;
    String lower = text.trim().toLowerCase(Locale.ROOT);
    if (lower.startsWith("addr")) {
      int sep = lower.lastIndexOf('1');
      if (sep < 1 || lower.length() - sep - 1 < 7) {
        throw new Refusal(flag + " is not a bech32 address");
      }
      String hrp = lower.substring(0, sep);
      int[] values = new int[lower.length() - sep - 1];
      for (int i = 0; i < values.length; i++) {
        int v = Bech32Support.CHARSET.indexOf(lower.charAt(sep + 1 + i));
        if (v < 0) {
          throw new Refusal(flag + " has a non-bech32 character");
        }
        values[i] = v;
      }
      if (!Bech32Support.verifyChecksum(Bech32Support.hrpExpand(hrp), values)) {
        throw new Refusal(flag + " has a bad bech32 checksum");
      }
      raw = Bech32Support.bits5to8(Arrays.copyOf(values, values.length - 6));
    } else {
      try {
        raw = HEX.parseHex(lower);
      } catch (IllegalArgumentException notHex) {
        throw new Refusal(flag + " is neither a bech32 address nor hex");
      }
    }
    if (raw.length < 29) {
      throw new Refusal(flag + " is too short for a Shelley address");
    }
    if ((raw[0] & 0x0F) != networkId) {
      throw new Refusal(
          flag + " is for network " + (raw[0] & 0x0F) + ", not --network-id " + networkId);
    }
    return raw;
  }

  /** The payment key hash of a Shelley address whose payment credential is a key. */
  private static byte[] paymentKeyHash(byte[] address, String flag) {
    int type = (address[0] & 0xFF) >> 4;
    if (type > 7 || (type & 1) != 0) {
      throw new Refusal(flag + " does not have a key-hash payment credential");
    }
    return Arrays.copyOfRange(address, 1, 29);
  }

  private static void requireHash(byte[] actual, byte[] expected, String message) {
    if (!Arrays.equals(actual, expected)) {
      throw new Refusal(message);
    }
  }
}
