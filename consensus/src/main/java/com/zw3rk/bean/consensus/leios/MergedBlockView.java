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
package com.zw3rk.bean.consensus.leios;

import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The <b>merged block view</b> a Node-to-Client consumer sees for a certified Ranking Block
 * (CIP-0164 "merged block for client interfaces"; M8.1 "serve merged N2C"): the RB's own
 * transactions followed by the transactions of the EB it certifies. A client (e.g. {@code
 * cardano-cli} over LocalChainSync) sees one block carrying both, even though on the wire they
 * diffuse separately.
 *
 * <p>Pure list logic, freeze-independent. <b>PIN-AT-BUILD:</b> the exact client-facing ordering and
 * the merged-block CDDL are set with the testnet release; this concatenates RB txs then the
 * certified-EB txs (de-duplicating by content, since an EB references txs not already in the RB).
 */
public final class MergedBlockView {

  private MergedBlockView() {}

  /**
   * The RB's transactions, then the certified EB's transactions not already present (by content).
   */
  public static List<byte[]> merged(List<byte[]> rbTxs, List<byte[]> certifiedEbTxs) {
    List<byte[]> out = new ArrayList<>(rbTxs.size() + certifiedEbTxs.size());
    Set<ByteBuffer> seen = HashSet.newHashSet(rbTxs.size() + certifiedEbTxs.size());
    for (byte[] tx : rbTxs) {
      if (seen.add(ByteBuffer.wrap(tx))) {
        out.add(tx);
      }
    }
    for (byte[] tx : certifiedEbTxs) {
      if (seen.add(ByteBuffer.wrap(tx))) {
        out.add(tx);
      }
    }
    return out;
  }
}
