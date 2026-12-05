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
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The historical version of shadow mode (rel-mithril 2026-11-22, owner item A1): every certificate
 * the aggregator still publishes for an entity is checked twice with bean's own code.
 *
 * <ol>
 *   <li><b>verify</b>: bean's verifier on the certificate itself ({@link
 *       MithrilCertificateChain#verifyStandard}: the recorded hash, {@code signed_message} equal to
 *       bean's hash of the protocol message, and the STM multi-signature against the certificate's
 *       aggregate verification key). This is what a node does to every certificate of its chain at
 *       boot.
 *   <li><b>entity</b>: bean's signer recomputes the entity's message parts from data bean holds and
 *       compares them, part by part, with the sealed message ({@link ShadowComparator}). What "data
 *       bean holds" means differs per kind and is part of each row's verdict:
 *       <ul>
 *         <li>CardanoDatabase: bean's digest store ({@code cdb-digests.bin}, built from the chain
 *             by the history backfill) through {@link CdbMessageBuilder}.
 *         <li>CardanoTransactions: bean's settled range store ({@code ctx-ranges.bin}) through
 *             {@link CtxMessageBuilder#rootCoveredBySettled}.
 *         <li>CardanoStakeDistribution: {@link CsdMessageBuilder} over the distribution the
 *             aggregator published with the artifact. That checks bean's leaf encoding and MMR, not
 *             bean's own ledger mark (that needs a replay per epoch, the H1 gate).
 *         <li>MithrilStakeDistribution: bean's seed-part code ({@link MithrilSeedParts}) over the
 *             signers and protocol parameters the artifact published; the result must equal the
 *             certificate's {@code next_aggregate_verification_key} and {@code
 *             next_protocol_parameters}.
 *       </ul>
 * </ol>
 *
 * Fetching is behind {@link Source} so the checks run offline in tests.
 */
final class MithrilBacktest {

  private MithrilBacktest() {}

  /** Where certificates and artifacts come from. */
  interface Source {
    /** {@code GET <aggregator><path>} as parsed JSON. */
    Object json(String path) throws IOException;

    /** {@code GET /certificate/<hash>}; empty on 404. */
    Optional<SignerAggregatorClient.CertificateEntry> certificate(String hash) throws IOException;
  }

  /** One checked certificate. {@code entity} is MATCH, MISMATCH or NOT_COMPUTABLE. */
  record Row(
      String kind,
      String beacon,
      String certificateHash,
      String verify,
      String entity,
      String detail) {

    String tsv() {
      return String.join(
          "\t", kind, beacon, certificateHash, verify, entity, detail.replace('\t', ' '));
    }
  }

  static final String MATCH = "MATCH";
  static final String MISMATCH = "MISMATCH";
  static final String NOT_COMPUTABLE = "NOT_COMPUTABLE";

  // ------------------------------------------------------------------------------ verify

  /**
   * Verify every n-th certificate only (the CLI's {@code --verify-every}; 1 = all). The STM check
   * costs about two seconds per mainnet certificate (k = 1944 signatures), which put a full mainnet
   * run past two hours; the entity comparison stays on every certificate. Set once before a run.
   */
  static volatile int verifyEvery = 1;

  private static final java.util.concurrent.atomic.AtomicLong VERIFY_SEQ =
      new java.util.concurrent.atomic.AtomicLong();

  /** Bean's verifier on one certificate: OK, FAIL(check), ERROR(reason), or NOT_SAMPLED. */
  static String verify(MithrilCertificate cert) {
    try {
      if (cert.isGenesis()) {
        return "SKIP_GENESIS";
      }
      if (verifyEvery > 1 && VERIFY_SEQ.incrementAndGet() % verifyEvery != 0) {
        return "NOT_SAMPLED";
      }
      if (MithrilCertificateChain.verifyStandard(cert)) {
        return "OK";
      }
      // Name the first failing check (the same order verifyStandard applies them).
      if (!cert.matchesComputedHash()) {
        return "FAIL(hash)";
      }
      if (!cert.signedMessage().equals(cert.protocolMessage().computeHash())) {
        return "FAIL(signed_message)";
      }
      if (!com.zw3rk.bean.diagnostics.mithril.MithrilStmVerifier.verify(cert)) {
        return "FAIL(stm)";
      }
      return "FAIL(epoch)";
    } catch (RuntimeException e) {
      return "ERROR(" + e.getClass().getSimpleName() + ": " + e.getMessage() + ")";
    }
  }

  private static Row compared(
      String kind,
      String beacon,
      SignerAggregatorClient.CertificateEntry entry,
      EntityMessageBuilder builder) {
    MithrilCertificate cert = entry.certificate();
    String v = verify(cert);
    try {
      ShadowComparator.Result r = ShadowComparator.compare(entry, builder);
      if (r.isMatch()) {
        return new Row(kind, beacon, cert.hash(), v, MATCH, "");
      }
      ProtocolMessage.PartKey part = r.firstDifferingPart().orElseThrow();
      return new Row(
          kind,
          beacon,
          cert.hash(),
          v,
          MISMATCH,
          part.wire()
              + " certificate="
              + r.expected().part(part).orElse("<absent>")
              + " bean="
              + r.recomputed().part(part).orElse("<absent>"));
    } catch (RuntimeException e) {
      return new Row(kind, beacon, cert.hash(), v, NOT_COMPUTABLE, "error: " + e.getMessage());
    }
  }

  // ------------------------------------------------------------------------------ per kind

  /** Every CardanoDatabase certificate of {@code epoch}. {@code cache} may be null. */
  static List<Row> cardanoDatabase(Source src, long epoch, ImmutableDigestCache cache)
      throws IOException {
    List<Row> rows = new ArrayList<>();
    for (Object item : list(src.json("/artifact/cardano-database/epoch/" + epoch))) {
      Map<?, ?> a = (Map<?, ?>) item;
      Map<?, ?> beacon = (Map<?, ?>) a.get("beacon");
      long file = ((Number) beacon.get("immutable_file_number")).longValue();
      String b = "(" + epoch + "," + file + ")";
      String hash = (String) a.get("certificate_hash");
      Optional<SignerAggregatorClient.CertificateEntry> entry = src.certificate(hash);
      if (entry.isEmpty()) {
        rows.add(new Row("CardanoDatabase", b, hash, "MISSING", NOT_COMPUTABLE, "404"));
        continue;
      }
      if (cache == null || file >= cache.contiguousFrom0()) {
        rows.add(
            new Row(
                "CardanoDatabase",
                b,
                hash,
                verify(entry.get().certificate()),
                NOT_COMPUTABLE,
                cache == null
                    ? "no digest store"
                    : "digest store covers files 0.." + (cache.contiguousFrom0() - 1)));
        continue;
      }
      rows.add(compared("CardanoDatabase", b, entry.get(), new CdbMessageBuilder(cache)));
    }
    return rows;
  }

  /**
   * The CardanoStakeDistribution certificate of {@code epoch} (its artifact's own distribution).
   */
  static List<Row> cardanoStakeDistribution(Source src, long epoch) throws IOException {
    Object json;
    try {
      json = src.json("/artifact/cardano-stake-distribution/epoch/" + epoch);
    } catch (IOException e) {
      return List.of(
          new Row(
              "CardanoStakeDistribution",
              "(" + epoch + ")",
              "-",
              "MISSING",
              NOT_COMPUTABLE,
              e.getMessage()));
    }
    Map<?, ?> a = (Map<?, ?>) json;
    String hash = (String) a.get("certificate_hash");
    String b = "(" + epoch + ")";
    Map<String, Long> byHex = new LinkedHashMap<>();
    for (Map.Entry<?, ?> e : ((Map<?, ?>) a.get("stake_distribution")).entrySet()) {
      String hex =
          PoolIdBech32.toPoolIdHex((String) e.getKey())
              .orElseThrow(() -> new IOException("not a pool id: " + e.getKey()));
      long stake = ((Number) e.getValue()).longValue();
      if (stake > 0) {
        byHex.put(hex, stake);
      }
    }
    Optional<SignerAggregatorClient.CertificateEntry> entry = src.certificate(hash);
    if (entry.isEmpty()) {
      return List.of(
          new Row("CardanoStakeDistribution", b, hash, "MISSING", NOT_COMPUTABLE, "404"));
    }
    CsdStakeSource published =
        new CsdStakeSource() {
          @Override
          public boolean markReady(long enteringEpoch) {
            return true;
          }

          @Override
          public Optional<Map<String, Long>> markSnapshot(long enteringEpoch) {
            return Optional.of(Map.copyOf(byHex));
          }
        };
    return List.of(
        compared("CardanoStakeDistribution", b, entry.get(), new CsdMessageBuilder(published)));
  }

  /** Every listed MithrilStakeDistribution: bean's seed parts over the published signers. */
  static List<Row> mithrilStakeDistributions(Source src) throws IOException {
    List<Row> rows = new ArrayList<>();
    for (Object item : list(src.json("/artifact/mithril-stake-distributions"))) {
      String artifactHash = (String) ((Map<?, ?>) item).get("hash");
      Map<?, ?> a = (Map<?, ?>) src.json("/artifact/mithril-stake-distribution/" + artifactHash);
      long epoch = ((Number) a.get("epoch")).longValue();
      String hash = (String) a.get("certificate_hash");
      String b = "(" + epoch + ")";
      Optional<SignerAggregatorClient.CertificateEntry> entry = src.certificate(hash);
      if (entry.isEmpty()) {
        rows.add(new Row("MithrilStakeDistribution", b, hash, "MISSING", NOT_COMPUTABLE, "404"));
        continue;
      }
      MithrilCertificate cert = entry.get().certificate();
      String v = verify(cert);
      try {
        List<MithrilAvk.Party> parties = new ArrayList<>();
        for (Object s : list(a.get("signers"))) {
          Map<?, ?> signer = (Map<?, ?>) s;
          byte[] vk96 =
              MithrilSignerWire.verificationKeyFromHex((String) signer.get("verification_key"))[0];
          parties.add(new MithrilAvk.Party(vk96, ((Number) signer.get("stake")).longValue()));
        }
        Map<?, ?> p = (Map<?, ?>) a.get("protocol_parameters");
        String avk = MithrilSeedParts.nextAggregateVerificationKeyHex(parties);
        String params =
            MithrilSeedParts.protocolParametersHashHex(
                ((Number) p.get("k")).longValue(),
                ((Number) p.get("m")).longValue(),
                ((Number) p.get("phi_f")).doubleValue());
        ProtocolMessage msg = cert.protocolMessage();
        String certAvk =
            msg.part(ProtocolMessage.PartKey.NEXT_AGGREGATE_VERIFICATION_KEY).orElse("");
        String certParams = msg.part(ProtocolMessage.PartKey.NEXT_PROTOCOL_PARAMETERS).orElse("");
        if (!avk.equals(certAvk)) {
          rows.add(
              new Row(
                  "MithrilStakeDistribution",
                  b,
                  hash,
                  v,
                  MISMATCH,
                  "next_aggregate_verification_key ("
                      + parties.size()
                      + " published signers) certificate="
                      + abbreviate(certAvk)
                      + " bean="
                      + abbreviate(avk)));
        } else if (!params.equals(certParams)) {
          rows.add(
              new Row(
                  "MithrilStakeDistribution",
                  b,
                  hash,
                  v,
                  MISMATCH,
                  "next_protocol_parameters certificate=" + certParams + " bean=" + params));
        } else {
          rows.add(
              new Row("MithrilStakeDistribution", b, hash, v, MATCH, parties.size() + " signers"));
        }
      } catch (RuntimeException e) {
        rows.add(
            new Row(
                "MithrilStakeDistribution",
                b,
                hash,
                v,
                NOT_COMPUTABLE,
                "error: " + e.getMessage()));
      }
    }
    return rows;
  }

  /**
   * CardanoTransactions certificates named by hash (the aggregator lists only its 20 newest, which
   * sit in the volatile window; older hashes must be supplied). {@code store} may be null.
   */
  static List<Row> cardanoTransactions(Source src, List<String> hashes, TxRangeRootStore store)
      throws IOException {
    List<Row> rows = new ArrayList<>();
    for (String hash : hashes) {
      Optional<SignerAggregatorClient.CertificateEntry> entry = src.certificate(hash);
      if (entry.isEmpty()) {
        rows.add(new Row("CardanoTransactions", "?", hash, "MISSING", NOT_COMPUTABLE, "404"));
        continue;
      }
      Optional<Beacon> beacon = entry.get().beacon();
      if (beacon.isEmpty() || !(beacon.get() instanceof Beacon.CardanoTransactions ctx)) {
        rows.add(
            new Row(
                "CardanoTransactions",
                "?",
                hash,
                verify(entry.get().certificate()),
                NOT_COMPUTABLE,
                "not a CardanoTransactions certificate"));
        continue;
      }
      String b = "(" + ctx.epoch() + "," + ctx.blockNumber() + ")";
      long settled = store == null ? 0 : store.settledEnd();
      if (store == null || ctx.blockNumber() + 1 > settled) {
        rows.add(
            new Row(
                "CardanoTransactions",
                b,
                hash,
                verify(entry.get().certificate()),
                NOT_COMPUTABLE,
                store == null
                    ? "no range store"
                    : "range store settles blocks below " + settled + " (volatile window)"));
        continue;
      }
      rows.add(compared("CardanoTransactions", b, entry.get(), settledCtxBuilder(store, settled)));
    }
    return rows;
  }

  /** The newest CardanoTransactions certificate hashes the aggregator lists. */
  static List<String> listedCardanoTransactions(Source src) throws IOException {
    List<String> out = new ArrayList<>();
    for (Object item : list(src.json("/artifact/cardano-transactions"))) {
      out.add((String) ((Map<?, ?>) item).get("certificate_hash"));
    }
    return out;
  }

  /** A CTx builder over the settled store only: the signer's own rule for settled blocks. */
  private static EntityMessageBuilder settledCtxBuilder(TxRangeRootStore store, long settled) {
    return new EntityMessageBuilder() {
      @Override
      public SignedEntityKind kind() {
        return SignedEntityKind.CARDANO_TRANSACTIONS;
      }

      @Override
      public Optional<Beacon> beaconFor(TimePoint timePoint) {
        return Optional.empty();
      }

      @Override
      public ProtocolMessage entityParts(Beacon beacon) {
        Beacon.CardanoTransactions ctx = (Beacon.CardanoTransactions) beacon;
        byte[] root =
            CtxMessageBuilder.rootCoveredBySettled(store, ctx.blockNumber(), settled)
                .orElseThrow(() -> new IllegalStateException("block beyond the settled store"));
        java.util.EnumMap<ProtocolMessage.PartKey, String> parts =
            new java.util.EnumMap<>(ProtocolMessage.PartKey.class);
        parts.put(
            ProtocolMessage.PartKey.CARDANO_TRANSACTIONS_MERKLE_ROOT,
            HexFormat.of().formatHex(root));
        parts.put(ProtocolMessage.PartKey.LATEST_BLOCK_NUMBER, Long.toString(ctx.blockNumber()));
        return new ProtocolMessage(parts);
      }
    };
  }

  // ------------------------------------------------------------------------------ summary

  /** Per kind: certificates, verify outcomes, entity outcomes, NOT_COMPUTABLE reasons. */
  static String summary(String network, List<Row> rows) {
    Map<String, Map<String, Integer>> byKind = new LinkedHashMap<>();
    for (Row r : rows) {
      Map<String, Integer> m = byKind.computeIfAbsent(r.kind(), k -> new LinkedHashMap<>());
      m.merge("certificates", 1, Integer::sum);
      m.merge("verify_" + bucket(r.verify()), 1, Integer::sum);
      m.merge("entity_" + r.entity(), 1, Integer::sum);
      if (r.entity().equals(NOT_COMPUTABLE)) {
        m.merge("reason: " + reasonBucket(r.detail()), 1, Integer::sum);
      }
    }
    StringBuilder sb = new StringBuilder();
    byKind.forEach(
        (kind, m) -> {
          sb.append(network).append(' ').append(kind).append(':');
          m.forEach((k, v) -> sb.append(' ').append(k).append('=').append(v));
          sb.append('\n');
        });
    return sb.toString();
  }

  private static String bucket(String verify) {
    int paren = verify.indexOf('(');
    return paren < 0 ? verify : verify.substring(0, paren);
  }

  private static String reasonBucket(String detail) {
    return detail.replaceAll("[0-9]+", "N");
  }

  private static String abbreviate(String s) {
    return s.length() <= 24 ? s : s.substring(0, 24) + "…";
  }

  private static List<?> list(Object json) throws IOException {
    if (json instanceof List<?> l) {
      return l;
    }
    throw new IOException(
        "expected a JSON array, got " + (json == null ? "null" : json.getClass()));
  }
}
