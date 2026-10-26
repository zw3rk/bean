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
package com.zw3rk.bean.node.sync;

import com.zw3rk.bean.node.mithril.CertifiedRoots;
import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import com.zw3rk.bean.node.mithril.MithrilImmutableDigester;
import com.zw3rk.bean.node.mithril.history.BackfillTimers;
import com.zw3rk.bean.node.mithril.history.CertifiedDigestsSource;
import com.zw3rk.bean.node.mithril.history.DigestList;
import com.zw3rk.bean.node.mithril.history.MithrilHistoryBackfillMain;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * The authority of the two import tools (C7, owner ruling 2026-10-14, "Yes, on by default"): the
 * Mithril-certified digest list of the network's immutable files. A chunk is imported only when its
 * bytes are the bytes of the certified file; everything else is refused before its blocks reach the
 * store. The fold's rules ({@link ChainStore}) still run on every block as a second check.
 *
 * <p><b>What the list stands for.</b> Each entry is {@code SHA-256} of one file of the Mithril
 * signers' cardano-node immutable DB ({@code NNNNN.chunk}, {@code .primary}, {@code .secondary};
 * mithril {@code ImmutableFile::compute_raw_hash}, {@code
 * internal/cardano-node/mithril-cardano-node-internal-database/src/entities/immutable_file.rs:126-134}
 * at {@code 3f6cb73f}), and only completed files are listed ({@code list_completed_in_dir}, same
 * file {@code :156-170}). A cardano-node writes a block there only after it has fully validated it:
 * the Byron body proof ({@code Cardano/Chain/Block/Validation.hs:307-336}, {@code :375}), the BBODY
 * body hash ({@code Shelley/Rules/Bbody.hs:288} at cardano-ledger {@code a8202cd7f3}), and every
 * UTXO/UTXOW rule, scripts, withdrawals and deposits included, which the fold cannot judge.
 *
 * <p><b>How it is trusted.</b> Exactly as the history decode scan and the backfill trust it: the
 * list's Merkle root must equal the {@code cardano_database_merkle_root} of a CardanoDatabase
 * certificate whose chain verifies to the bundled Mithril genesis key ({@link
 * CertifiedRoots#requireDigestListCertified}, through {@link
 * MithrilHistoryBackfillMain#liveCertifier}). The certification runs once, BEFORE the list is
 * parsed or any chunk is read; a list that does not certify is never used.
 *
 * <p><b>The certified tip.</b> {@link #chunkCount} is the number of chunks numbered contiguously
 * from 0 that the list covers. The import tools stop there ("Stop at the certified tip"); the
 * node's own follow, which judges every block with the ledger rules, takes the rest.
 */
public final class CertifiedChunkDigests {

  /**
   * A chunk (or one of its index files) whose bytes are not the certified file, or that the
   * certified list does not cover. Never a warning: the import stops.
   */
  public static final class NotCertified extends IllegalStateException {
    private final long chunkNo;

    NotCertified(long chunkNo, String message) {
      super(message);
      this.chunkNo = chunkNo;
    }

    /** The refused chunk. */
    public long chunkNo() {
      return chunkNo;
    }
  }

  /** The networks with a public Mithril aggregator and a bundled Mithril genesis key, by magic. */
  private static final Map<Long, String> MITHRIL_NETWORKS =
      Map.of(764824073L, "mainnet", 1L, "preprod", 2L, "preview");

  private final Map<String, String> digests;
  private final long chunkCount;

  private CertifiedChunkDigests(Map<String, String> digests) {
    this.digests = Map.copyOf(digests);
    long n = 0;
    while (this.digests.containsKey(MithrilImmutableDigester.fileName(n, "chunk"))) {
      n++;
    }
    this.chunkCount = n;
  }

  /**
   * Certify {@code digestsJson} with {@code certifier} FIRST (it throws when the list is not the
   * certified one), and only then parse it. Nothing of a list that does not certify is used.
   */
  public static CertifiedChunkDigests certify(
      byte[] digestsJson, CertifiedDigestsSource.Certifier certifier) throws IOException {
    Objects.requireNonNull(digestsJson, "digestsJson");
    Objects.requireNonNull(certifier, "certifier").requireCertified(digestsJson);
    return new CertifiedChunkDigests(DigestList.parse(digestsJson));
  }

  /**
   * The certified list of {@code network}: read from {@code digestsFile}, else fetched from {@code
   * digestsUrl}, else from the network's public aggregator, then certified against {@code
   * aggregator} (null: the network's public aggregator) and the bundled genesis key.
   *
   * @throws IllegalArgumentException when {@code network} has no public Mithril aggregator
   */
  public static CertifiedChunkDigests load(
      String network, Path digestsFile, String digestsUrl, String aggregator)
      throws IOException, InterruptedException {
    CertifiedRoots roots = CertifiedRoots.forNetwork(network, aggregator);
    byte[] json =
        digestsFile != null
            ? Files.readAllBytes(digestsFile)
            : MithrilHistoryBackfillMain.fetchDigests(
                digestsUrl != null ? digestsUrl : defaultDigestsUrl(network));
    return certify(
        json, MithrilHistoryBackfillMain.liveCertifier(roots, BackfillTimers.disabled()));
  }

  /** The Mithril network name of a network magic, or empty when it has no aggregator. */
  public static Optional<String> mithrilNetwork(long magic) {
    return Optional.ofNullable(MITHRIL_NETWORKS.get(magic));
  }

  /**
   * {@code network} when it has a Mithril aggregator (mainnet, preprod, preview).
   *
   * @throws IllegalArgumentException naming why the import tools import nothing there
   */
  public static String requireMithrilNetwork(String network) {
    if (network == null || !MITHRIL_NETWORKS.containsValue(network)) {
      throw new IllegalArgumentException(noAggregator("network '" + network + "'"));
    }
    return network;
  }

  /**
   * Why an import tool refuses a network without a Mithril aggregator, and what to use instead. The
   * owner's ruling (2026-10-14, "Stop at the certified tip"): with no certified list there is
   * nothing to import.
   */
  public static String noAggregator(String network) {
    return network
        + " has no Mithril aggregator: the import tools take only chunks that match the"
        + " Mithril-certified digest list, so they import nothing here. Run the node itself on"
        + " this network: it follows its peers from genesis and judges every block with the"
        + " ledger rules.";
  }

  /** The aggregator's digest-list endpoint of {@code network}. */
  public static String defaultDigestsUrl(String network) {
    return CertifiedRoots.defaultAggregator(network) + "/artifact/cardano-database/digests";
  }

  /** The number of chunks, numbered contiguously from 0, that the certified list covers. */
  public long chunkCount() {
    return chunkCount;
  }

  /**
   * Require that {@code chunkBytes} is the certified {@code NNNNN.chunk}. The chunk file holds the
   * blocks themselves; the two index files hold no block content and are separate certified files.
   *
   * @throws NotCertified naming the chunk and both digests on a mismatch, or when the list does not
   *     cover the chunk
   */
  public void requireChunk(long chunkNo, byte[] chunkBytes) {
    require(chunkNo, "chunk", chunkBytes);
  }

  /**
   * Require that all three files of a chunk (as rebuilt from its blocks) are the certified ones.
   *
   * @throws NotCertified naming the chunk, the file and both digests on the first mismatch
   */
  public void requireTrio(long chunkNo, ImmutableFileReconstructor.Trio trio) {
    requireDigest(chunkNo, "chunk", trio.sha256Chunk());
    requireDigest(chunkNo, "primary", trio.sha256Primary());
    requireDigest(chunkNo, "secondary", trio.sha256Secondary());
  }

  private void require(long chunkNo, String ext, byte[] bytes) {
    requireDigest(chunkNo, ext, sha256(bytes));
  }

  private void requireDigest(long chunkNo, String ext, byte[] sha256) {
    String name = MithrilImmutableDigester.fileName(chunkNo, ext);
    try {
      DigestList.verify(digests, name, HexFormat.of().formatHex(sha256));
    } catch (IllegalStateException refused) {
      throw new NotCertified(
          chunkNo,
          "chunk "
              + chunkNo
              + " refused: "
              + refused.getMessage()
              + " — nothing of this chunk is stored");
    }
  }

  private static byte[] sha256(byte[] bytes) {
    try {
      return MessageDigest.getInstance("SHA-256").digest(bytes);
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException("SHA-256 must be available on every supported JVM", e);
    }
  }

  static String sha256Hex(byte[] bytes) {
    return HexFormat.of().formatHex(sha256(bytes));
  }
}
