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
package com.zw3rk.bean.index.leios;

import com.zw3rk.bean.index.IndexPoint;
import java.util.Collection;
import java.util.List;
import java.util.Optional;

/**
 * Leios-specific storage/query contract. This is deliberately separate from {@code QueryIndex} so
 * canonical UTxO, asset, handle, DEX, Kupo, UtxoRPC, and Ogmios ledger-state views stay unchanged.
 */
public interface LeiosIndex extends AutoCloseable {

  void putEb(LeiosEb eb);

  void putVotes(Collection<LeiosVote> votes);

  void putEbTxs(LeiosEbTxRefs txRefs);

  void putDecodeRate(LeiosDecodeRate decodeRate);

  void putRbCert(LeiosRbCert cert);

  void updateFollowerStatus(LeiosFollowerStatus status);

  /**
   * Roll back canonical ranking-block certificate rows strictly after {@code target}. Off-chain EB
   * and vote observations are not canonical-chain data and are retained/pruned by slot retention.
   */
  void rollbackTo(IndexPoint target);

  void rollbackToOrigin();

  /** Prune off-chain EB/vote/tx-ref/decode rows older than {@code slot}; RB cert rows are kept. */
  void pruneBeforeSlot(long slot);

  Optional<LeiosEb> ebByHash(byte[] ebHash);

  List<LeiosEb> ebsAtSlot(long slot);

  List<LeiosEb> ebsInRange(long fromSlot, long toSlot);

  List<LeiosVote> votesByEb(byte[] ebHash);

  List<VoterParticipation> voterParticipation(long fromSlot, long toSlot);

  Optional<LeiosEbTxRefs> ebTxRefs(byte[] ebHash);

  Optional<LeiosDecodeRate> decodeRate(byte[] ebHash);

  Optional<LeiosRbCert> rbCertByBlockHash(byte[] blockHash);

  List<LeiosRbCert> rbCertsInRange(long fromSlot, long toSlot);

  LeiosStats stats();

  LeiosFollowerStatus followerStatus();

  @Override
  default void close() {}
}
