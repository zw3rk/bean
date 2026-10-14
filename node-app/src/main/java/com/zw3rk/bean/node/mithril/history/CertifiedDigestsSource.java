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
package com.zw3rk.bean.node.mithril.history;

import com.zw3rk.bean.node.mithril.ImmutableFileReconstructor;
import java.io.IOException;
import java.util.Objects;

/**
 * Closes the backfill's trust gap (S2e): the digest list it verifies archives against must be the
 * certified one. Before the first archive is requested ({@link HistoryBackfillRunner} would trust
 * it against the list and write the stores), {@link Certifier#requireCertified} must accept the
 * list: its Merkle root has to equal the {@code cardano_database_merkle_root} of a chain-verified
 * CardanoDatabase certificate. The check runs once, BEFORE the first archive is requested (S3a:
 * with a parallel prefetch no archive may be fetched ahead of it). If it refuses, nothing was
 * downloaded, verified against the list or written.
 *
 * <p>The {@link Certifier} is public because the two import tools ({@code
 * com.zw3rk.bean.node.sync.CertifiedChunkDigests}) trust the list on exactly the same terms.
 */
public final class CertifiedDigestsSource implements ImmutableChunkSource {

  /**
   * Accepts the digest list or throws; production: {@code
   * CertifiedRoots#requireDigestListCertified}.
   */
  @FunctionalInterface
  public interface Certifier {
    void requireCertified(byte[] digestsJson) throws IOException;
  }

  private final ImmutableChunkSource delegate;
  private final byte[] digestsJson;
  private final Certifier certifier;
  private boolean certified;

  CertifiedDigestsSource(ImmutableChunkSource delegate, byte[] digestsJson, Certifier certifier) {
    this.delegate = Objects.requireNonNull(delegate, "delegate");
    this.digestsJson = Objects.requireNonNull(digestsJson, "digestsJson");
    this.certifier = Objects.requireNonNull(certifier, "certifier");
  }

  @Override
  public ImmutableFileReconstructor.Trio fetch(long chunkNo) throws IOException {
    requireCertifiedOnce();
    return delegate.fetch(chunkNo);
  }

  /**
   * Certify before the FIRST fetch. Concurrent callers (parallel fetch threads) block here until
   * the one check is done; if it fails every caller sees the failure and nothing was requested.
   */
  private synchronized void requireCertifiedOnce() throws IOException {
    if (!certified) {
      certifier.requireCertified(digestsJson);
      certified = true;
    }
  }
}
