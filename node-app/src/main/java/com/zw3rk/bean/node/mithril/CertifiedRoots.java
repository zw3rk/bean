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
package com.zw3rk.bean.node.mithril;

import com.zw3rk.bean.diagnostics.mithril.MithrilCertificate;
import com.zw3rk.bean.diagnostics.mithril.MithrilCertificateChain;
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Optional;

/**
 * Certified Merkle roots from a Mithril aggregator, each one chain-verified down to the bundled
 * genesis verification key by the existing {@link MithrilCertificateChain} (no new crypto here).
 * Used by {@link MithrilStoreVerifyMain} (compare a store's root with a certified one) and by the
 * backfill tool (check the digest list it trusts against a certified {@code
 * cardano_database_merkle_root}).
 *
 * <p>What the chain proof covers: each standard certificate's STM multi-signature over its protocol
 * message, the AVK and parameter hand-off between epochs, and the Ed25519 genesis signature at the
 * root ({@link MithrilCertificateChain#verifyChain}). It does not recompute a certificate's {@code
 * hash} field, and a CardanoDatabase beacon is not part of the signed message. So a root is trusted
 * only as a signed value. Comparing a store's own root with it stays sound: a wrong beacon can make
 * a genuine store look wrong, never make a wrong store look right. A CardanoTransactions beacon IS
 * signed ({@code latest_block_number}), and {@link #newestCtxWithin} checks it.
 *
 * <p>The aggregator lists only its {@link SignerAggregatorClient#LIST_MAX_ITEMS} newest artifacts
 * per kind, so only those beacons are reachable.
 */
public final class CertifiedRoots {

  /** Walks past this many certificates fail: a chain this long is not a real chain. */
  private static final int MAX_CHAIN = 20_000;

  /** The chain check; {@link MithrilCertificateChain#verifyChain} in production. */
  @FunctionalInterface
  interface ChainVerifier {
    boolean verify(List<MithrilCertificate> tipToGenesis, byte[] genesisVerificationKey);
  }

  /**
   * One chain-verified certified root.
   *
   * @param kind {@code CARDANO_DATABASE} or {@code CARDANO_TRANSACTIONS}
   * @param epoch the certificate's beacon epoch
   * @param number the immutable file number (CDB) or the block number (CTx) of the beacon
   * @param certificateHash the certificate that carries the root
   * @param rootHex the certified Merkle root, lower-case hex
   * @param chainLength certificates verified, tip to genesis inclusive
   */
  public record Certified(
      SignedEntityKind kind,
      long epoch,
      long number,
      String certificateHash,
      String rootHex,
      int chainLength) {}

  private final SignerAggregatorClient aggregator;
  private final byte[] genesisVerificationKey;
  private final ChainVerifier verifier;

  CertifiedRoots(
      SignerAggregatorClient aggregator, byte[] genesisVerificationKey, ChainVerifier verifier) {
    this.aggregator = aggregator;
    this.genesisVerificationKey = genesisVerificationKey.clone();
    this.verifier = verifier;
  }

  /** The public aggregator of {@code network}, or {@code aggregatorUrl} when it is not null. */
  public static CertifiedRoots forNetwork(String network, String aggregatorUrl) throws IOException {
    String url = aggregatorUrl != null ? aggregatorUrl : defaultAggregator(network);
    return new CertifiedRoots(
        new HttpSignerAggregatorClient(url),
        bundledGenesisKey(network),
        MithrilCertificateChain::verifyChain);
  }

  /** The public aggregator URL of {@code network} (mainnet, preprod, preview). */
  public static String defaultAggregator(String network) {
    return switch (network) {
      case "mainnet" -> "https://aggregator.release-mainnet.api.mithril.network/aggregator";
      case "preprod" -> "https://aggregator.release-preprod.api.mithril.network/aggregator";
      case "preview" -> "https://aggregator.pre-release-preview.api.mithril.network/aggregator";
      default ->
          throw new IllegalArgumentException(
              "no public Mithril aggregator for network '" + network + "' — pass --aggregator");
    };
  }

  private static byte[] bundledGenesisKey(String network) throws IOException {
    String resource = "/mithril/vkeys/" + network + "/genesis.vkey";
    try (InputStream in = CertifiedRoots.class.getResourceAsStream(resource)) {
      if (in == null) {
        throw new IOException("bundled Mithril genesis verification key is missing: " + resource);
      }
      return AncillaryManifest.decodeProtocolKeyHex(
          new String(in.readAllBytes(), StandardCharsets.UTF_8).trim(), 32);
    }
  }

  /**
   * The newest listed CardanoDatabase certificate whose immutable file number is below {@code
   * contiguousFrom0} (so {@link ImmutableDigestCache#merkleRoot} can answer for it),
   * chain-verified. Empty when no listed certificate is covered.
   *
   * @throws MithrilVerificationException when the chain does not verify, or the certificate
   *     disagrees with its listing row
   */
  public Optional<Certified> newestCdbWithin(long contiguousFrom0) throws IOException {
    List<Beacon.CardanoDatabase> rows = new ArrayList<>();
    List<String> hashes = new ArrayList<>();
    for (SignerAggregatorClient.ArtifactEntry e :
        aggregator.artifacts(SignedEntityKind.CARDANO_DATABASE)) {
      if (e.beacon() instanceof Beacon.CardanoDatabase b
          && b.immutableFileNumber() < contiguousFrom0) {
        rows.add(b);
        hashes.add(e.certificateHash());
      }
    }
    int best = -1;
    for (int i = 0; i < rows.size(); i++) {
      if (best < 0 || rows.get(i).immutableFileNumber() > rows.get(best).immutableFileNumber()) {
        best = i;
      }
    }
    if (best < 0) {
      return Optional.empty();
    }
    Beacon.CardanoDatabase beacon = rows.get(best);
    List<MithrilCertificate> chain = verifiedChain(hashes.get(best));
    MithrilCertificate cert = chain.get(0);
    MithrilCertificate.CardanoDatabaseBeacon certBeacon = cert.cardanoDatabaseBeacon();
    if (certBeacon == null || certBeacon.immutableFileNumber() != beacon.immutableFileNumber()) {
      throw new MithrilVerificationException(
          "certificate "
              + cert.hash()
              + " is not for CardanoDatabase immutable file "
              + beacon.immutableFileNumber()
              + " as its artifact listing says");
    }
    String root = requirePart(cert, ProtocolMessage.PartKey.CARDANO_DATABASE_MERKLE_ROOT);
    return Optional.of(
        new Certified(
            SignedEntityKind.CARDANO_DATABASE,
            cert.epoch(), // AD54: the chain-verified certificate's epoch, not the listing's
            beacon.immutableFileNumber(),
            cert.hash(),
            root,
            chain.size()));
  }

  /**
   * The newest listed CardanoTransactions certificate whose block number {@code bn} satisfies
   * {@code bn + 1 <= settledEnd} (the range store holds every range below it), chain-verified; its
   * signed {@code latest_block_number} must equal {@code bn}. Empty when none is covered.
   *
   * @throws MithrilVerificationException when the chain does not verify, or the signed block number
   *     differs from the listing row
   */
  public Optional<Certified> newestCtxWithin(long settledEnd) throws IOException {
    SignerAggregatorClient.ArtifactEntry best = null;
    for (SignerAggregatorClient.ArtifactEntry e :
        aggregator.artifacts(SignedEntityKind.CARDANO_TRANSACTIONS)) {
      // AD55: `bn < settledEnd` (not `bn + 1 <= settledEnd`) cannot wrap at Long.MAX_VALUE.
      if (e.beacon() instanceof Beacon.CardanoTransactions b
          && b.blockNumber() >= 0
          && b.blockNumber() < settledEnd) {
        if (best == null
            || b.blockNumber() > ((Beacon.CardanoTransactions) best.beacon()).blockNumber()) {
          best = e;
        }
      }
    }
    if (best == null) {
      return Optional.empty();
    }
    Beacon.CardanoTransactions beacon = (Beacon.CardanoTransactions) best.beacon();
    List<MithrilCertificate> chain = verifiedChain(best.certificateHash());
    MithrilCertificate cert = chain.get(0);
    String signedBlock = requirePart(cert, ProtocolMessage.PartKey.LATEST_BLOCK_NUMBER);
    if (!signedBlock.equals(Long.toString(beacon.blockNumber()))) {
      throw new MithrilVerificationException(
          "certificate "
              + cert.hash()
              + " signs latest_block_number "
              + signedBlock
              + " but its artifact listing says "
              + beacon.blockNumber());
    }
    String root = requirePart(cert, ProtocolMessage.PartKey.CARDANO_TRANSACTIONS_MERKLE_ROOT);
    return Optional.of(
        new Certified(
            SignedEntityKind.CARDANO_TRANSACTIONS,
            cert.epoch(), // AD54: the chain-verified certificate's epoch, not the listing's
            beacon.blockNumber(),
            cert.hash(),
            root,
            chain.size()));
  }

  /**
   * The CardanoDatabase certificate {@code hash}, fetched by hash (it need not be listed),
   * chain-verified. Empty when its immutable file number is not below {@code contiguousFrom0}.
   * Needed because the listing shows only the newest artifacts.
   *
   * @throws MithrilVerificationException when the chain does not verify or the certificate is not a
   *     CardanoDatabase one
   * @throws IOException when the aggregator does not know {@code hash}
   */
  public Optional<Certified> cdbByCertificate(String hash, long contiguousFrom0)
      throws IOException {
    List<MithrilCertificate> chain = verifiedChain(hash);
    MithrilCertificate cert = chain.get(0);
    MithrilCertificate.CardanoDatabaseBeacon beacon = cert.cardanoDatabaseBeacon();
    if (beacon == null
        || cert.protocolMessage()
            .part(ProtocolMessage.PartKey.CARDANO_DATABASE_MERKLE_ROOT)
            .isEmpty()) {
      throw new MithrilVerificationException(
          "certificate " + cert.hash() + " is not a CardanoDatabase certificate");
    }
    if (beacon.immutableFileNumber() >= contiguousFrom0) {
      return Optional.empty();
    }
    return Optional.of(
        new Certified(
            SignedEntityKind.CARDANO_DATABASE,
            beacon.epoch(),
            beacon.immutableFileNumber(),
            cert.hash(),
            requirePart(cert, ProtocolMessage.PartKey.CARDANO_DATABASE_MERKLE_ROOT),
            chain.size()));
  }

  /**
   * The CardanoTransactions certificate {@code hash}, fetched by hash (it need not be listed),
   * chain-verified; the block number is the SIGNED {@code latest_block_number} {@code bn}. Empty
   * when {@code bn + 1 > settledEnd}, that is when the range store does not yet hold every range
   * below the root.
   *
   * @throws MithrilVerificationException when the chain does not verify or the certificate is not a
   *     CardanoTransactions one
   * @throws IOException when the aggregator does not know {@code hash}
   */
  public Optional<Certified> ctxByCertificate(String hash, long settledEnd) throws IOException {
    List<MithrilCertificate> chain = verifiedChain(hash);
    MithrilCertificate cert = chain.get(0);
    ProtocolMessage msg = cert.protocolMessage();
    if (msg.part(ProtocolMessage.PartKey.LATEST_BLOCK_NUMBER).isEmpty()
        || msg.part(ProtocolMessage.PartKey.CARDANO_TRANSACTIONS_MERKLE_ROOT).isEmpty()) {
      throw new MithrilVerificationException(
          "certificate " + cert.hash() + " is not a CardanoTransactions certificate");
    }
    long bn;
    try {
      bn = Long.parseLong(requirePart(cert, ProtocolMessage.PartKey.LATEST_BLOCK_NUMBER));
    } catch (NumberFormatException e) {
      throw new MithrilVerificationException(
          "certificate " + cert.hash() + " signs a non-numeric latest_block_number");
    }
    if (bn + 1 > settledEnd) {
      return Optional.empty();
    }
    return Optional.of(
        new Certified(
            SignedEntityKind.CARDANO_TRANSACTIONS,
            cert.epoch(),
            bn,
            cert.hash(),
            requirePart(cert, ProtocolMessage.PartKey.CARDANO_TRANSACTIONS_MERKLE_ROOT),
            chain.size()));
  }

  /**
   * Require that {@code digestsJson} (the digest list the backfill trusts) hashes to the {@code
   * cardano_database_merkle_root} of a chain-verified CardanoDatabase certificate among the listed
   * ones. Returns that certificate.
   *
   * @throws MithrilVerificationException when no listed certificate carries the list's root, or the
   *     matching certificate's chain does not verify
   */
  public Certified requireDigestListCertified(byte[] digestsJson) throws IOException {
    String listRoot = CardanoDatabaseDigests.rootHex(digestsJson);
    int listed = 0;
    for (SignerAggregatorClient.ArtifactEntry e :
        aggregator.artifacts(SignedEntityKind.CARDANO_DATABASE)) {
      if (!(e.beacon() instanceof Beacon.CardanoDatabase b)) {
        continue;
      }
      listed++;
      Optional<SignerAggregatorClient.CertificateEntry> raw =
          aggregator.certificate(e.certificateHash());
      Optional<String> root =
          raw.flatMap(
              c ->
                  c.certificate()
                      .protocolMessage()
                      .part(ProtocolMessage.PartKey.CARDANO_DATABASE_MERKLE_ROOT));
      if (root.isPresent() && root.get().toLowerCase(Locale.ROOT).equals(listRoot)) {
        List<MithrilCertificate> chain = verifiedChain(e.certificateHash());
        // the chain walk fetched the tip again: the root that is trusted is the VERIFIED tip's
        String verifiedRoot =
            requirePart(chain.get(0), ProtocolMessage.PartKey.CARDANO_DATABASE_MERKLE_ROOT);
        if (!verifiedRoot.equals(listRoot)) {
          throw new MithrilVerificationException(
              "certificate "
                  + e.certificateHash()
                  + " carried the digest list's root when listed, but its verified chain tip"
                  + " carries "
                  + verifiedRoot
                  + " — the aggregator answered the same hash differently");
        }
        return new Certified(
            SignedEntityKind.CARDANO_DATABASE,
            b.epoch(),
            b.immutableFileNumber(),
            chain.get(0).hash(),
            listRoot,
            chain.size());
      }
    }
    throw new MithrilVerificationException(
        "the digest list's Merkle root "
            + listRoot
            + " equals the cardano_database_merkle_root of"
            + " none of the "
            + listed
            + " newest CardanoDatabase certificates — it is not the"
            + " certified list (fetch a fresh one with --digests-url)");
  }

  private static String requirePart(MithrilCertificate cert, ProtocolMessage.PartKey key) {
    return cert.protocolMessage()
        .part(key)
        .map(v -> v.toLowerCase(Locale.ROOT))
        .orElseThrow(
            () ->
                new MithrilVerificationException(
                    "certificate " + cert.hash() + " carries no " + key.wire()));
  }

  /** {@code tipHash}'s chain, tip first, verified down to the genesis key. */
  private List<MithrilCertificate> verifiedChain(String tipHash) throws IOException {
    List<MithrilCertificate> chain = new ArrayList<>();
    String hash = tipHash;
    long downloaded = 0;
    while (true) {
      if (chain.size() >= MAX_CHAIN) {
        throw new MithrilVerificationException(
            "certificate chain of " + tipHash + " exceeds " + MAX_CHAIN + " certificates");
      }
      Optional<SignerAggregatorClient.CertificateEntry> entry = aggregator.certificate(hash);
      if (entry.isEmpty()) {
        throw new IOException("aggregator has no certificate " + hash);
      }
      MithrilCertificate cert = entry.get().certificate();
      // ZD192: an aggregate download budget, as the raw-chain walk has (MithrilAggregatorClient):
      // MAX_CHAIN hops of the per-certificate cap alone would be ~156 GiB from a hostile
      // aggregator.
      downloaded += entry.get().wireBytes();
      if (downloaded > MithrilAggregatorClient.CHAIN_MAX_BYTES) {
        throw new MithrilVerificationException(
            "certificate chain of "
                + tipHash
                + " exceeds the "
                + MithrilAggregatorClient.CHAIN_MAX_BYTES
                + "-byte download budget");
      }
      // SEC-F-1: the fetched certificate must carry the requested hash — the walk keys every
      // subsequent link off it, so a mismatched tip silently verifies the wrong chain.
      if (!cert.hash().equals(hash)) {
        throw new MithrilVerificationException(
            "aggregator served certificate " + cert.hash() + " for requested certificate " + hash);
      }
      chain.add(cert);
      if (cert.isGenesis()) {
        break;
      }
      hash = cert.previousHash();
    }
    if (!verifier.verify(chain, genesisVerificationKey)) {
      throw new MithrilVerificationException(
          "the certificate chain of "
              + tipHash
              + " ("
              + chain.size()
              + " certificates) does not"
              + " verify to the bundled genesis verification key");
    }
    return chain;
  }
}
