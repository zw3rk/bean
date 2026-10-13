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

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.network.protocols.blockfetch.BlockView;
import com.zw3rk.bean.node.sync.SyntheticConwayChain;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/**
 * Fixtures of the catch-up parity harness tests: a synthesized preview snapshot (the one of {@link
 * SnapshotBootFixture}) and a hand-built Conway chain on top of it. The chain registers a pool and
 * delegates stake in its first block, then spends the previous output block after block, so the
 * UTxO set, the stake state and the chain all move. Slots are spread so that the chain crosses the
 * candidate-freeze slot and the next epoch boundary of the snapshot's epoch.
 *
 * <p>The headers carry no real signatures and the body hash is a constant, so the follower's own
 * header and body checks cannot run on this chain; the harness tests run the applier alone (and a
 * test double for the refusal variants). The real checks run on real mainnet blocks (the {@code
 * catch-up-parity} target).
 */
final class ParityFixtures {

  private static final byte[] ISSUER = SyntheticConwayChain.filled(32, 0xA0);
  static final long SLOT_STEP = 2_500;

  private ParityFixtures() {}

  /** A fresh database directory with the synthesized snapshot, ready to boot. */
  static Supplier<CatchUpParityComposition> boot(Path dir) throws IOException {
    Path snap = SnapshotBootFixture.writeSnapshotDir(dir);
    Path genesis = dir.resolve("shelley-genesis.json");
    try (InputStream in =
        ParityFixtures.class.getResourceAsStream("/genesis/preview-shelley-genesis.json")) {
      Files.write(genesis, in.readAllBytes());
    }
    String[] args = {
      "--network",
      "preview",
      "--shelley-genesis",
      genesis.toString(),
      "--db-dir",
      dir.toString(),
      "--socket",
      dir.resolve("node.socket").toString(),
      "--snapshot",
      snap.toString(),
      "--insecure-snapshot",
      "--peers",
      "127.0.0.1:1,127.0.0.1:2",
    };
    return () -> {
      try {
        return CatchUpParityComposition.boot(args);
      } catch (Exception e) {
        throw new IllegalStateException(e);
      }
    };
  }

  /**
   * {@code n} blocks after the snapshot tip. {@code omitSpend} names block indices whose spend
   * transaction is left out (the removed-transaction variants).
   */
  static List<byte[]> chain(int n, Set<Integer> omitSpend) {
    return chain(n, omitSpend, SLOT_STEP);
  }

  /** As above, {@code step} slots apart. */
  static List<byte[]> chain(int n, Set<Integer> omitSpend, long step) {
    byte[] poolId = SyntheticConwayChain.filled(28, 0xAA);
    byte[] cred = SyntheticConwayChain.filled(28, 0x55);
    byte[] funding = bodyWithOutput(baseAddress(0x55), 100L);
    Transaction.Input cursor = new Transaction.Input(ConwayTx.txId(funding), 0);
    byte[] prev = SyntheticConwayChain.filled(32, 0xAB);
    List<byte[]> blocks = new ArrayList<>();
    for (int i = 0; i < n; i++) {
      long blockNo = SnapshotBootFixture.BLOCK_NO + 1 + i;
      long slot = SnapshotBootFixture.SLOT + step * (i + 1);
      byte[] block;
      if (i == 0) {
        block =
            block(
                blockNo,
                slot,
                prev,
                poolRegBody(poolId, SyntheticConwayChain.filled(32, 0x01)),
                funding,
                delegationBody(cred, poolId));
      } else if (omitSpend.contains(i)) {
        block = block(blockNo, slot, prev);
      } else {
        byte[] body =
            txBody(
                List.of(cursor),
                List.of(conwayTxOut(enterpriseAddr(10 + (i % 200)), 1_000_000 - i)));
        cursor = new Transaction.Input(ConwayTx.txId(body), 0);
        block = block(blockNo, slot, prev, body);
      }
      blocks.add(block);
      prev = SyntheticConwayChain.hashOf(block);
    }
    return blocks;
  }

  /**
   * A block whose header commits to its real body: the declared body hash and size are the ones
   * {@code FetchedBlockVerifier} recomputes, so the chain store accepts the block when it settles
   * it into the immutable store (a chain longer than k). The signatures stay fake.
   */
  private static byte[] block(long blockNo, long slot, byte[] prevHash, byte[]... txBodies) {
    byte[] draft =
        blockWith(blockNo, slot, prevHash, SyntheticConwayChain.filled(32, 0xEE), 1, txBodies);
    BlockView view = BlockView.decode(draft);
    return blockWith(
        blockNo, slot, prevHash, view.computedBodyHash(), view.committedBodySize(), txBodies);
  }

  private static byte[] blockWith(
      long blockNo,
      long slot,
      byte[] prevHash,
      byte[] bodyHash,
      long bodySize,
      byte[]... txBodies) {
    CborWriter b =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(BlockView.CONWAY_BLOCK)
            .writeArrayHeader(5)
            .writeEncoded(
                header(blockNo, slot, prevHash, 0x30 + (int) (blockNo % 200), bodyHash, bodySize))
            .writeArrayHeader(txBodies.length);
    for (byte[] body : txBodies) {
      b.writeEncoded(body);
    }
    b.writeArrayHeader(txBodies.length);
    for (int i = 0; i < txBodies.length; i++) {
      b.writeMapHeader(0);
    }
    return b.writeMapHeader(0).writeArrayHeader(0).toByteArray();
  }

  /** {@code SyntheticConwayChain.header} with the body commitment filled in. */
  private static byte[] header(
      long blockNo, long slot, byte[] prevHash, int vrf, byte[] bodyHash, long bodySize) {
    return new CborWriter()
        .writeArrayHeader(2)
        .writeArrayHeader(10)
        .writeUInt(blockNo)
        .writeUInt(slot)
        .writeBytes(prevHash)
        .writeBytes(ISSUER)
        .writeBytes(SyntheticConwayChain.filled(32, 0x22))
        .writeArrayHeader(2)
        .writeBytes(SyntheticConwayChain.filled(64, vrf))
        .writeBytes(SyntheticConwayChain.filled(80, 0x44))
        .writeUInt(bodySize)
        .writeBytes(bodyHash)
        .writeArrayHeader(4)
        .writeBytes(SyntheticConwayChain.filled(32, 0x55))
        .writeUInt(3)
        .writeUInt(0)
        .writeBytes(SyntheticConwayChain.filled(64, 0x66))
        .writeArrayHeader(2)
        .writeUInt(9)
        .writeUInt(0)
        .writeBytes(SyntheticConwayChain.filled(448, 0x77))
        .toByteArray();
  }

  private static byte[] delegationBody(byte[] staker, byte[] poolId) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(3)
        .writeUInt(2)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(staker)
        .writeBytes(poolId)
        .toByteArray();
  }

  private static byte[] poolRegBody(byte[] poolId, byte[] vrf) {
    return new CborWriter()
        .writeMapHeader(4)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(0)
        .writeUInt(2)
        .writeUInt(0)
        .writeUInt(4)
        .writeArrayHeader(1)
        .writeArrayHeader(10)
        .writeUInt(3)
        .writeBytes(poolId)
        .writeBytes(vrf)
        .writeUInt(0)
        .writeUInt(170_000_000L)
        .writeTag(30)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeUInt(1)
        .writeBytes(SyntheticConwayChain.filled(29, 0xE0))
        .writeArrayHeader(0)
        .writeArrayHeader(0)
        .writeNull()
        .toByteArray();
  }

  private static byte[] baseAddress(int stakeByte) {
    byte[] a = new byte[57];
    Arrays.fill(a, 1, 29, (byte) 0x11);
    Arrays.fill(a, 29, 57, (byte) stakeByte);
    return a;
  }

  private static byte[] bodyWithOutput(byte[] address, long coin) {
    return new CborWriter()
        .writeMapHeader(3)
        .writeUInt(0)
        .writeArrayHeader(0)
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(address)
        .writeUInt(1)
        .writeUInt(coin)
        .writeUInt(2)
        .writeUInt(170_000L)
        .toByteArray();
  }

  private static byte[] txBody(List<Transaction.Input> spends, List<byte[]> outs) {
    CborWriter w = new CborWriter().writeMapHeader(3).writeUInt(0).writeArrayHeader(spends.size());
    for (Transaction.Input s : spends) {
      w.writeArrayHeader(2).writeBytes(s.txId()).writeUInt(s.index());
    }
    w.writeUInt(1).writeArrayHeader(outs.size());
    for (byte[] o : outs) {
      w.writeEncoded(o);
    }
    w.writeUInt(2).writeUInt(0);
    return w.toByteArray();
  }

  private static byte[] enterpriseAddr(int fill) {
    byte[] a = new byte[29];
    a[0] = 0x60;
    Arrays.fill(a, 1, 29, (byte) fill);
    return a;
  }

  private static byte[] conwayTxOut(byte[] addr, long coin) {
    return new CborWriter()
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(addr)
        .writeUInt(1)
        .writeUInt(coin)
        .toByteArray();
  }
}
