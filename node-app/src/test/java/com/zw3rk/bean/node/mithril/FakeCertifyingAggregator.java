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
import com.zw3rk.bean.diagnostics.mithril.ProtocolMessage;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * A fake aggregator for {@link CertifiedRoots} / {@link MithrilStoreVerifyMain} tests: artifact
 * listings per kind and certificates by hash, each with a one-certificate-deep chain to a stub
 * genesis certificate (the chain verifier is injected by the test).
 */
final class FakeCertifyingAggregator implements SignerAggregatorClient {

  static final String GENESIS_HASH = "00".repeat(32);

  private final Map<SignedEntityKind, List<ArtifactEntry>> artifacts = new HashMap<>();
  private final Map<String, MithrilCertificate> certificates = new HashMap<>();
  int certificateCalls;
  private final Map<String, MithrilCertificate> secondFetch = new HashMap<>();
  private final Map<String, Integer> fetches = new HashMap<>();

  FakeCertifyingAggregator() {
    certificates.put(GENESIS_HASH, certificate(GENESIS_HASH, "", 1, Map.of(), null, "g"));
  }

  private static MithrilCertificate certificate(
      String hash,
      String previous,
      long epoch,
      Map<ProtocolMessage.PartKey, String> parts,
      MithrilCertificate.CardanoDatabaseBeacon beacon,
      String genesisSignature) {
    EnumMap<ProtocolMessage.PartKey, String> m = new EnumMap<>(ProtocolMessage.PartKey.class);
    m.putAll(parts);
    return new MithrilCertificate(
        hash,
        previous,
        epoch,
        new ProtocolMessage(m),
        "signed",
        "avk",
        "multi",
        genesisSignature,
        new MithrilCertificate.Parameters(5, 100, 0.2),
        beacon);
  }

  /** A CardanoDatabase artifact row and its certificate, which carries {@code rootHex}. */
  FakeCertifyingAggregator addCdb(long epoch, long immutable, String certHash, String rootHex) {
    return addCdb(epoch, immutable, immutable, certHash, rootHex);
  }

  /** A CardanoDatabase certificate that the artifact listing does not show (an old one). */
  FakeCertifyingAggregator addCdbCertificateOnly(
      long epoch, long immutable, String certHash, String rootHex) {
    certificates.put(
        certHash,
        certificate(
            certHash,
            GENESIS_HASH,
            epoch,
            Map.of(ProtocolMessage.PartKey.CARDANO_DATABASE_MERKLE_ROOT, rootHex),
            new MithrilCertificate.CardanoDatabaseBeacon(epoch, immutable),
            ""));
    return this;
  }

  /** From the second fetch of {@code hash} on, answer with a certificate carrying {@code root}. */
  FakeCertifyingAggregator answerLaterFetchesWithCdbRoot(
      String hash, long epoch, long immutable, String rootHex) {
    secondFetch.put(
        hash,
        certificate(
            hash,
            GENESIS_HASH,
            epoch,
            Map.of(ProtocolMessage.PartKey.CARDANO_DATABASE_MERKLE_ROOT, rootHex),
            new MithrilCertificate.CardanoDatabaseBeacon(epoch, immutable),
            ""));
    return this;
  }

  /** As {@link #addCdb(long, long, String, String)} but the certificate names another file no. */
  FakeCertifyingAggregator addCdb(
      long epoch, long listedImmutable, long certImmutable, String certHash, String rootHex) {
    artifacts
        .computeIfAbsent(SignedEntityKind.CARDANO_DATABASE, k -> new ArrayList<>())
        .add(new ArtifactEntry(new Beacon.CardanoDatabase(epoch, listedImmutable), certHash));
    certificates.put(
        certHash,
        certificate(
            certHash,
            GENESIS_HASH,
            epoch,
            Map.of(ProtocolMessage.PartKey.CARDANO_DATABASE_MERKLE_ROOT, rootHex),
            new MithrilCertificate.CardanoDatabaseBeacon(epoch, certImmutable),
            ""));
    return this;
  }

  /** As {@link #addCdb}, but the listing row carries another epoch than the certificate (AD54). */
  FakeCertifyingAggregator addCdbListedEpoch(
      long listedEpoch, long certEpoch, long immutable, String certHash, String rootHex) {
    addCdb(certEpoch, immutable, immutable, certHash, rootHex);
    List<ArtifactEntry> rows = artifacts.get(SignedEntityKind.CARDANO_DATABASE);
    rows.set(
        rows.size() - 1,
        new ArtifactEntry(new Beacon.CardanoDatabase(listedEpoch, immutable), certHash));
    return this;
  }

  /** As {@link #addCtx}, with a listing row epoch other than the certificate's (AD54). */
  FakeCertifyingAggregator addCtxListedEpoch(
      long listedEpoch, long certEpoch, long block, String certHash, String rootHex) {
    addCtx(certEpoch, block, block, certHash, rootHex);
    List<ArtifactEntry> rows = artifacts.get(SignedEntityKind.CARDANO_TRANSACTIONS);
    rows.set(
        rows.size() - 1,
        new ArtifactEntry(new Beacon.CardanoTransactions(listedEpoch, block), certHash));
    return this;
  }

  /** A CardanoTransactions artifact row and its certificate (signed block {@code signedBlock}). */
  FakeCertifyingAggregator addCtx(
      long epoch, long block, long signedBlock, String certHash, String rootHex) {
    artifacts
        .computeIfAbsent(SignedEntityKind.CARDANO_TRANSACTIONS, k -> new ArrayList<>())
        .add(new ArtifactEntry(new Beacon.CardanoTransactions(epoch, block), certHash));
    return addCtxCertificateOnly(epoch, signedBlock, certHash, rootHex);
  }

  /** A CardanoTransactions certificate that the artifact listing does not show (an old one). */
  FakeCertifyingAggregator addCtxCertificateOnly(
      long epoch, long signedBlock, String certHash, String rootHex) {
    certificates.put(
        certHash,
        certificate(
            certHash,
            GENESIS_HASH,
            epoch,
            Map.of(
                ProtocolMessage.PartKey.CARDANO_TRANSACTIONS_MERKLE_ROOT,
                rootHex,
                ProtocolMessage.PartKey.LATEST_BLOCK_NUMBER,
                Long.toString(signedBlock)),
            null,
            ""));
    return this;
  }

  @Override
  public List<ArtifactEntry> artifacts(SignedEntityKind kind) {
    return List.copyOf(artifacts.getOrDefault(kind, List.of()));
  }

  @Override
  public Optional<CertificateEntry> certificate(String hash) {
    certificateCalls++;
    int n = fetches.merge(hash, 1, Integer::sum);
    MithrilCertificate c =
        n > 1 && secondFetch.containsKey(hash) ? secondFetch.get(hash) : certificates.get(hash);
    return c == null ? Optional.empty() : Optional.of(new CertificateEntry(c, Optional.empty()));
  }

  @Override
  public EpochSettings epochSettings() {
    throw new UnsupportedOperationException();
  }

  @Override
  public AggregatorFeatures features() {
    throw new UnsupportedOperationException();
  }

  @Override
  public void registerSigner(String jsonBody) {
    throw new UnsupportedOperationException();
  }

  @Override
  public SignatureOutcome registerSignatures(String jsonBody) {
    throw new UnsupportedOperationException();
  }

  @Override
  public RegistrationRound registeredSigners(long epoch) {
    throw new UnsupportedOperationException();
  }
}
