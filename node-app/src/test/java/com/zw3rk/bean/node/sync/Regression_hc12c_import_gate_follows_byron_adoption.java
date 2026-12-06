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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import com.zw3rk.bean.crypto.Sha3;
import com.zw3rk.bean.ledger.byron.ByronAddress;
import com.zw3rk.bean.network.protocols.ProtocolException;
import com.zw3rk.bean.storage.ImmutableDb;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * HC12 (c), round 3: the from-genesis import gate judges each Byron transaction under the
 * parameters the update system adopted at its block (cardano-ledger a8202cd7f3, {@code
 * Byron/Chain/Update/Validation/Interface.hs}, {@code Block/Validation.hs:362-506}), and a fold
 * that a refused batch left past an adoption boundary is rebuilt to the stored chain's state before
 * it takes another batch: the adoption the refused batch made does not survive it.
 *
 * <p>The network: protocol magic 2, k = 2 (an epoch is 20 slots), seven genesis keys delegating to
 * their own delegate keys, {@code minThd} 0.6 (4 of 7). Epoch 0 carries a proposal of version 0.1.0
 * raising {@code maxTxSize} from 4096 to 8192, four votes and four endorsements, so 0.1.0 is
 * adopted at epoch 1. Before this change the gate abstained on a transaction between the two sizes
 * for the whole chain, so the refusal in epoch 0 below did not happen.
 */
final class Regression_hc12c_import_gate_follows_byron_adoption {

  // A real preview Byron address (attribute 2 = magic 2), funded at genesis.
  private static final String FUNDED =
      "FHnt4NL7yPXvDWHa8bVs73UEUdJd64VxWXSFNqetECtYfTd9TtJguJ14Lu3feth";
  private static final byte[] BYRON_GENESIS_HASH = SyntheticConwayChain.filled(32, 0x5F);
  private static final long FUNDED_COIN = 30_000_000_000_000_000L;
  private static final int KEYS = 7;

  private static byte[] key(int kind, int i) {
    byte[] k = new byte[64];
    k[0] = (byte) kind;
    k[1] = (byte) i;
    return k;
  }

  private static byte[] genesisKey(int i) {
    return key(0x47, i);
  }

  private static byte[] delegateKey(int i) {
    return key(0x44, i);
  }

  /** Byron {@code hashKey}: Blake2b-224 of SHA3-256 of the key's CBOR byte string. */
  private static String keyHash(byte[] key) {
    byte[] cbor = new CborWriter().writeBytes(key).toByteArray();
    return HexFormat.of().formatHex(Blake2b.hash224(Sha3.hash256(cbor)));
  }

  private static Path byronGenesis(Path dir) throws IOException {
    StringBuilder stakeholders = new StringBuilder();
    StringBuilder delegation = new StringBuilder();
    for (int i = 0; i < KEYS; i++) {
      String h = keyHash(genesisKey(i));
      stakeholders.append(i == 0 ? "" : ",").append('"').append(h).append("\":1");
      delegation
          .append(i == 0 ? "" : ",")
          .append('"')
          .append(h)
          .append("\":{\"omega\":0,\"issuerPk\":\"")
          .append(Base64.getEncoder().encodeToString(genesisKey(i)))
          .append("\",\"delegatePk\":\"")
          .append(Base64.getEncoder().encodeToString(delegateKey(i)))
          .append("\",\"cert\":\"00\"}");
    }
    String json =
        "{\"protocolConsts\":{\"k\":2,\"protocolMagic\":2},\"startTime\":1666656000,"
            + "\"blockVersionData\":{\"maxTxSize\":\"4096\",\"updateImplicit\":\"100\","
            + "\"softforkRule\":{\"initThd\":\"900000000000000\",\"minThd\":\"600000000000000\","
            + "\"thdDecrement\":\"50000000000000\"},\"txFeePolicy\":"
            + "{\"summand\":\"155381000000000\",\"multiplier\":\"43946000000\"}},"
            + "\"bootStakeholders\":{"
            + stakeholders
            + "},\"heavyDelegation\":{"
            + delegation
            + "},\"nonAvvmBalances\":{\""
            + FUNDED
            + "\":\""
            + FUNDED_COIN
            + "\"},\"avvmDistr\":{}}";
    return Files.writeString(dir.resolve("byron-genesis.json"), json);
  }

  private static ChainStore store(ImmutableDb db, Path dir) throws IOException {
    return FromGenesisSyncMain.openStore(
        FromGenesisSyncMain.Options.parse(
            new String[] {
              "--magic", "2",
              "--expected-utxo", "1024",
              "--byron-slots-per-epoch", "20",
              "--genesis-hash", HexFormat.of().formatHex(BYRON_GENESIS_HASH),
              "--byron-genesis", byronGenesis(dir).toString()
            }),
        db);
  }

  private static final int[] INITIAL = {0, 0, 0};
  private static final int[] NEXT = {0, 1, 0};

  private static byte[] proposal() {
    CborWriter ppu = new CborWriter().writeArrayHeader(14);
    for (int field = 0; field < 14; field++) {
      if (field == 4) {
        ppu.writeArrayHeader(1).writeUInt(8192);
      } else {
        ppu.writeArrayHeader(0);
      }
    }
    return new CborWriter()
        .writeArrayHeader(7)
        .writeArrayHeader(3)
        .writeUInt(0)
        .writeUInt(1)
        .writeUInt(0)
        .writeEncoded(ppu.toByteArray())
        .writeArrayHeader(2)
        .writeText("cardano-sl")
        .writeUInt(1)
        .writeMapHeader(0)
        .writeMapHeader(0)
        .writeBytes(delegateKey(0))
        .writeBytes(new byte[64])
        .toByteArray();
  }

  private static byte[] vote(int voter, byte[] upId) {
    return new CborWriter()
        .writeArrayHeader(4)
        .writeBytes(delegateKey(voter))
        .writeBytes(upId)
        .writeBool(true)
        .writeBytes(new byte[64])
        .toByteArray();
  }

  /** A main block with a heavyweight signature by {@code issuer}'s delegate key. */
  private static byte[] main(
      long epoch,
      long slot,
      byte[] prevHash,
      int issuer,
      int[] pv,
      byte[] proposal,
      List<byte[]> votes,
      byte[]... txs) {
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(1)
            .writeArrayHeader(3)
            .writeArrayHeader(5)
            .writeUInt(2)
            .writeBytes(prevHash)
            .writeBytes(SyntheticConwayChain.filled(32, 0x0B))
            .writeArrayHeader(4)
            .writeArrayHeader(2)
            .writeUInt(epoch)
            .writeUInt(slot)
            .writeBytes(genesisKey(issuer))
            .writeArrayHeader(1)
            .writeUInt(1)
            .writeArrayHeader(2)
            .writeUInt(2)
            .writeArrayHeader(2)
            .writeArrayHeader(4)
            .writeUInt(0)
            .writeBytes(genesisKey(issuer))
            .writeBytes(delegateKey(issuer))
            .writeBytes(new byte[64])
            .writeBytes(new byte[64])
            .writeArrayHeader(4)
            .writeArrayHeader(3)
            .writeUInt(pv[0])
            .writeUInt(pv[1])
            .writeUInt(pv[2])
            .writeArrayHeader(2)
            .writeText("cardano-sl")
            .writeUInt(1)
            .writeMapHeader(0)
            .writeBytes(SyntheticConwayChain.filled(32, 0x0E))
            .writeArrayHeader(4)
            .writeArrayHeader(txs.length);
    for (byte[] tx : txs) {
      w.writeArrayHeader(2).writeEncoded(tx).writeArrayHeader(0);
    }
    w.writeUInt(0).writeArrayHeader(0).writeArrayHeader(2);
    if (proposal == null) {
      w.writeArrayHeader(0);
    } else {
      w.writeArrayHeader(1).writeEncoded(proposal);
    }
    w.writeArrayHeader(votes.size());
    for (byte[] v : votes) {
      w.writeEncoded(v);
    }
    // AD75: the header's body proof must be that of the body just written.
    return SyntheticByronChain.rebindBody(w.writeArrayHeader(1).writeMapHeader(0).toByteArray());
  }

  private static byte[] funded() {
    return ByronAddress.fromBase58(FUNDED).toCbor();
  }

  /** Spend the genesis output into {@code outputs} outputs, paying {@code fee}. */
  private static byte[] spend(int outputs, long fee) {
    byte[] outRef =
        new CborWriter()
            .writeArrayHeader(2)
            .writeBytes(Blake2b.hash256(funded()))
            .writeUInt(0)
            .toByteArray();
    CborWriter w =
        new CborWriter()
            .writeArrayHeader(3)
            .writeArrayHeader(1)
            .writeArrayHeader(2)
            .writeUInt(0)
            .writeCborInCbor(outRef)
            .writeArrayHeader(outputs);
    long each = (FUNDED_COIN - fee) / outputs;
    long last = FUNDED_COIN - fee - each * (outputs - 1);
    for (int i = 0; i < outputs; i++) {
      w.writeArrayHeader(2).writeEncoded(funded()).writeUInt(i == outputs - 1 ? last : each);
    }
    return w.writeMapHeader(0).toByteArray();
  }

  /** Epoch 0: boundary, proposal (slot 1), four votes (slot 2), four endorsements (slots 6-9). */
  private static List<byte[]> epochZero() {
    List<byte[]> blocks = new ArrayList<>();
    byte[] prev = SyntheticByronChain.boundary(0, BYRON_GENESIS_HASH);
    blocks.add(prev);
    byte[] p = proposal();
    byte[] upId = Blake2b.hash256(p);
    byte[] b = main(0, 1, SyntheticByronChain.hashOf(prev), 0, INITIAL, p, List.of());
    blocks.add(b);
    b =
        main(
            0,
            2,
            SyntheticByronChain.hashOf(b),
            1,
            INITIAL,
            null,
            List.of(vote(0, upId), vote(1, upId), vote(2, upId), vote(3, upId)));
    blocks.add(b);
    for (int i = 0; i < 4; i++) {
      b = main(0, 6 + i, SyntheticByronChain.hashOf(b), i, NEXT, null, List.of());
      blocks.add(b);
    }
    return blocks;
  }

  private static void refused(Path dir, byte[] block, String check) throws IOException {
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = store(db, dir);
      ProtocolException e =
          assertThrows(ProtocolException.class, () -> store.applyAndStore(List.of(block)));
      assertTrue(e.getMessage().contains(check), e.getMessage());
    }
  }

  @Test
  void aRefusedBatchPastTheBoundaryDoesNotKeepItsAdoption(@TempDir Path dir) throws IOException {
    List<byte[]> chain = epochZero();
    byte[] tip = SyntheticByronChain.hashOf(chain.get(chain.size() - 1));
    byte[] mid = spend(110, 1_000_000);
    assertTrue(mid.length + 2 > 4096 && mid.length + 2 <= 8192, "fixture: " + mid.length);
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      store(db, dir).applyAndStore(chain);
      assertEquals(7, db.size());
    }
    // A batch in epoch 1 the gate refuses (a fee below the minimum): its fold went through the
    // boundary and adopted 0.1.0, then the batch was refused.
    refused(dir, main(1, 1, tip, 4, INITIAL, null, List.of(), spend(1, 1_000)), "FeeTooSmall");
    // Reopened: the fold is rebuilt from the stored chain, which ends in epoch 0, so maxTxSize is
    // 4096 again and the mid-sized transaction at the end of epoch 0 is refused.
    refused(dir, main(0, 19, tip, 4, INITIAL, null, List.of(), mid), "TxValidationTxTooLarge");
    // In epoch 1 the stored chain's adoption applies: the same transaction is stored.
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = store(db, dir);
      store.applyAndStore(List.of(main(1, 1, tip, 4, INITIAL, null, List.of(), mid)));
      assertEquals(8, db.size());
      assertEquals(0, store.replay().byronRuleAbstained(), store.replay().byronRuleParameters());
      assertTrue(
          store.replay().byronRuleParameters().contains("adopted at epoch 1"),
          store.replay().byronRuleParameters());
    }
  }

  @Test
  void beforeTheBoundaryTheMidSizedTransactionIsRefused(@TempDir Path dir) throws IOException {
    List<byte[]> chain = new ArrayList<>(epochZero());
    byte[] tip = SyntheticByronChain.hashOf(chain.get(chain.size() - 1));
    chain.add(main(0, 19, tip, 4, INITIAL, null, List.of(), spend(110, 1_000_000)));
    try (ImmutableDb db = new ImmutableDb(dir.resolve("chain.db"))) {
      ChainStore store = store(db, dir);
      ProtocolException e = assertThrows(ProtocolException.class, () -> store.applyAndStore(chain));
      assertTrue(e.getMessage().contains("TxValidationTxTooLarge"), e.getMessage());
    }
  }
}
