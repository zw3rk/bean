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
package com.zw3rk.bean.node;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.pq.PqAlgId;
import com.zw3rk.bean.node.wallet.PqWalletKeys;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * {@code NodeBootstrap.ownPoolIds} on a post-quantum pool dir. The classical {@code
 * PoolKeys.loadFrom} fails there at its first read (a PQ {@code kes.skey} is a CBOR array, not the
 * byte string the classical loader reads — "expected major type 2 but found major type 4", seen
 * live on the Bean+Dingo PQ devnet), so self-exclusion silently never excluded the node's own pool.
 * The PQ fallback must yield the same Blake2b-224 of the cold key object that {@code
 * PqPoolKeys.poolId()} computes.
 */
final class NodeBootstrapOwnPoolIdsTest {

  private static String hex(byte[] bytes) {
    return HexFormat.of().formatHex(bytes);
  }

  private static PqWalletKeys.SigSkey coldKey() {
    byte[] seed = new byte[32];
    for (int i = 0; i < seed.length; i++) {
      seed[i] = (byte) (i + 1);
    }
    return PqWalletKeys.sigKey(PqAlgId.FN_DSA_512, PqWalletKeys.KIND_COLD, seed);
  }

  @Test
  void pqColdVkeyDirYieldsItsPoolId(@TempDir Path dir) throws Exception {
    PqWalletKeys.SigSkey cold = coldKey();
    PqWalletKeys.writeSigKeyFiles(dir.resolve("cold.skey"), dir.resolve("cold.vkey"), cold);

    Set<String> ids = NodeBootstrap.ownPoolIds(List.of(dir), "devnet");

    assertEquals(Set.of(hex(Blake2b.hash224(cold.verificationKeyObject()))), ids);
  }

  @Test
  void pqOpcertOnlyDirYieldsItsPoolId(@TempDir Path dir) throws Exception {
    byte[] coldObject = coldKey().verificationKeyObject();
    byte[] opcert =
        new CborWriter()
            .writeArrayHeader(2)
            .writeArrayHeader(4)
            .writeBytes(new byte[32])
            .writeUInt(0)
            .writeUInt(0)
            .writeBytes(new byte[64])
            .writeBytes(coldObject)
            .toByteArray();
    PqWalletKeys.writeEnvelope(
        dir.resolve("opcert.cert"),
        "NodeOperationalCertificatePQ_EXPERIMENTAL",
        "Operational Certificate (post-quantum, experimental)",
        opcert);

    Set<String> ids = NodeBootstrap.ownPoolIds(List.of(dir), "devnet");

    assertEquals(Set.of(hex(Blake2b.hash224(coldObject))), ids);
  }

  @Test
  void unloadableDirYieldsNoPoolId(@TempDir Path dir) {
    assertTrue(NodeBootstrap.ownPoolIds(List.of(dir.resolve("missing")), "devnet").isEmpty());
    assertTrue(NodeBootstrap.ownPoolIds(List.of(dir), "devnet").isEmpty());
    assertTrue(Files.isDirectory(dir));
  }
}
