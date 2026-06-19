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
package com.zw3rk.bean.index.utxorpc;

import com.zw3rk.bean.index.IndexPoint;
import com.zw3rk.bean.index.IndexQuery;
import com.zw3rk.bean.index.InMemoryIndex;
import com.zw3rk.bean.index.Match;
import com.zw3rk.bean.index.MatchFilter;
import com.zw3rk.bean.index.Pattern;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * The UtxoRPC (U5C) query/sync semantics over the index (ADR-0011, the gRPC-standard surface) — the
 * substantive mapping; the wire transport ({@code UtxoRpcServer}, Connect-protocol JSON) or a
 * binary gRPC/HTTP-2 server vendoring the {@code utxorpc.v1alpha} protos wraps this. Implements the
 * methods the index can answer: {@code QueryService.ReadUtxos} (by {@link U5cTxoRef}), {@code
 * SearchUtxos} (by a {@link Pattern} predicate — address/asset/policy), {@code ReadData} (datum by
 * hash), and {@code SyncService.ReadTip}. {@code ReadParams} / block streaming need the node's LSQ
 * and full-block retention and are out of the index's scope (ADR-0011).
 */
public final class UtxoRpcService {

  private final InMemoryIndex index;
  private final IndexQuery query;

  public UtxoRpcService(InMemoryIndex index) {
    this.index = Objects.requireNonNull(index, "index");
    this.query = new IndexQuery(index);
  }

  /** {@code QueryService.ReadUtxos}: the (present) UTxOs for the given refs. */
  public List<Match> readUtxos(List<U5cTxoRef> refs) {
    List<Match> out = new ArrayList<>(refs.size());
    synchronized (index) {
      for (U5cTxoRef ref : refs) {
        index.getMatch(ref.toOutputRef()).ifPresent(out::add);
      }
    }
    return out;
  }

  /** {@code QueryService.SearchUtxos}: current (unspent) UTxOs matching the predicate. */
  public List<Match> searchUtxos(Pattern predicate) {
    synchronized (index) {
      return query.query(predicate, MatchFilter.unspent());
    }
  }

  /** {@code QueryService.ReadData}: the datum (or witness/inline plutus data) for a hash. */
  public Optional<byte[]> readData(byte[] datumHash) {
    synchronized (index) {
      return index.datum(datumHash);
    }
  }

  /** {@code SyncService.ReadTip}: the current chain tip the index has reached. */
  public Optional<IndexPoint> readTip() {
    synchronized (index) {
      return index.tip();
    }
  }
}
