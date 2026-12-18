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
import com.zw3rk.bean.network.protocols.leios.EndorserBlock;
import com.zw3rk.bean.storage.EbTxStore;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.LongAdder;

/**
 * BF-3: the commitment re-hash of a stored Endorser Block closure, attached to the durable {@link
 * EbTxStore} so no stored closure reaches the fold, the boot refold, the settled checkpointer or
 * N2C serving unless its bytes still commit to the EB hash it is keyed under.
 *
 * <p>An EB is the CBOR map {@code {Blake2b-256(tx) => size(tx)}} in reference order and its hash is
 * Blake2b-256 of that map ({@link EndorserBlock#id}); every closure was deposited only after each
 * body hashed to its reference, so the stored bodies alone determine the EB hash. A record that no
 * longer does is local corruption: the store refuses it (reads it as not held, drops its index
 * entry) and the ordinary fetch path re-acquires authenticated bytes.
 *
 * <p>{@code -Dcardano.bean.leios.ebTxStore.rehash=monitor} keeps serving such a record and only
 * counts it ({@link EbTxStore#closureCheckMismatches}); the default is {@code enforce}.
 */
public final class EbTxClosureCheck {

  /** The mode property: {@code enforce} (default) or {@code monitor}. */
  public static final String PROPERTY = "cardano.bean.leios.ebTxStore.rehash";

  private EbTxClosureCheck() {}

  private static final LongAdder MISMATCHES = new LongAdder();

  /** Stored closures that failed the re-hash since start, across every attached store. */
  public static long mismatches() {
    return MISMATCHES.sum();
  }

  /** Whether {@code ebHash} is the hash of the EB whose closure is {@code txs}. */
  public static boolean commits(byte[] ebHash, List<byte[]> txs) {
    try {
      List<EndorserBlock.TxRef> refs = new ArrayList<>(txs.size());
      for (byte[] tx : txs) {
        refs.add(new EndorserBlock.TxRef(Blake2b.hash256(tx), tx.length));
      }
      return Arrays.equals(new EndorserBlock(refs).id(), ebHash);
    } catch (RuntimeException notAnEb) {
      return false; // e.g. over the reference ceiling: no EB commits to it
    }
  }

  /** Attach the re-hash to {@code store} in the mode {@link #PROPERTY} selects. */
  public static void attach(EbTxStore store) {
    store.setClosureCheck(
        (ebHash, txs) -> {
          boolean commits = commits(ebHash, txs);
          if (!commits) {
            MISMATCHES.increment();
          }
          return commits;
        },
        enforce(System.getProperty(PROPERTY)));
  }

  /** {@code monitor} (any case) counts only; anything else, including unset, enforces. */
  static boolean enforce(String mode) {
    return !"monitor".equalsIgnoreCase(mode == null ? "" : mode.trim());
  }
}
