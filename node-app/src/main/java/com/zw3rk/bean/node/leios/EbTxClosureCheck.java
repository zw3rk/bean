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
 * EbTxStore}: every keyed read of a stored closure — the fold, the boot refold, the settled
 * checkpointer, N2C serving — re-hashes its bytes against the EB hash it is keyed under.
 *
 * <p>An EB is the CBOR map {@code {Blake2b-256(tx) => size(tx)}} in reference order and its hash is
 * Blake2b-256 of that map ({@link EndorserBlock#id}); every closure was deposited only after each
 * body hashed to its reference, so the stored bodies alone determine the EB hash. A record that no
 * longer does is local corruption.
 *
 * <p><b>Default MONITOR (owner rule: count first).</b> A mismatch is counted ({@link #mismatches},
 * {@code bean_leios_eb_tx_store_rehash_mismatch_total}) and logged with the EB key, the record's
 * offset and the committed vs re-hashed EB hash, and the record is still served as before. {@code
 * -Dcardano.bean.leios.ebTxStore.rehash=enforce} refuses it instead: read as not held, its index
 * entry dropped, re-acquired by the ordinary fetch path and persisted again. Stricter than
 * upstream, which does not re-hash its LeiosDb on use; records keyed under an EB hash from bean's
 * retired fixed-width EB encoder would be refused, and a refused certified closure holds the CertRB
 * fold. The default flips to enforce only after a zero-mismatch monitor run on darwin-2's store.
 */
public final class EbTxClosureCheck {

  /** The mode property: {@code monitor} (default) or {@code enforce}. */
  public static final String PROPERTY = "cardano.bean.leios.ebTxStore.rehash";

  private EbTxClosureCheck() {}

  private static final LongAdder MISMATCHES = new LongAdder();

  /** Stored closures that failed the re-hash since start, across every attached store. */
  public static long mismatches() {
    return MISMATCHES.sum();
  }

  /** Whether {@code ebHash} is the hash of the EB whose closure is {@code txs}. */
  public static boolean commits(byte[] ebHash, List<byte[]> txs) {
    return Arrays.equals(ebHashOf(txs), ebHash);
  }

  /**
   * The EB hash {@code txs} commits to: {@link EndorserBlock#id} over {@code (Blake2b-256(tx),
   * tx.length)}; {@code null} when no EB can reference them (e.g. over the reference ceiling).
   */
  public static byte[] ebHashOf(List<byte[]> txs) {
    try {
      List<EndorserBlock.TxRef> refs = new ArrayList<>(txs.size());
      for (byte[] tx : txs) {
        refs.add(new EndorserBlock.TxRef(Blake2b.hash256(tx), tx.length));
      }
      return new EndorserBlock(refs).id();
    } catch (RuntimeException notAnEb) {
      return null;
    }
  }

  /** Attach the re-hash to {@code store} in the mode {@link #PROPERTY} selects. */
  public static void attach(EbTxStore store) {
    store.setClosureCheck(
        EbTxClosureCheck::ebHashOf, enforce(System.getProperty(PROPERTY)), MISMATCHES::increment);
  }

  /** Only {@code enforce} (any case) refuses; anything else, including unset, is MONITOR. */
  static boolean enforce(String mode) {
    return "enforce".equalsIgnoreCase(mode == null ? "" : mode.trim());
  }
}
