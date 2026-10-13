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
package com.zw3rk.bean.ledger.conway.regression;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.MemPackTxOut;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.UtxoEntry;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.api.io.TempDir;

/**
 * P31: the staking {@code Credential} of a compact ada-only snapshot output (MemPack {@code TxOut}
 * tags 2 and 3) starts with a constructor tag, and only 0 and 1 name a constructor.
 *
 * <p>The rule, cardano-ledger {@code a8202cd7f3}. {@code MemPack (Credential kr)} unpacks tag 0 as
 * {@code ScriptHashObj}, tag 1 as {@code KeyHashObj}, and fails every other tag with {@code
 * unknownTagM} ({@code libs/cardano-ledger-core/src/Cardano/Ledger/Credential.hs:113-117}). The two
 * compact constructors {@code TxOut_AddrHash28_AdaOnly} and {@code
 * TxOut_AddrHash28_AdaOnly_DataHash32} unpack that credential as their first field ({@code
 * eras/babbage/impl/src/Cardano/Ledger/Babbage/TxOut.hs:210-211}), and Conway's {@code TxOut} is
 * that type ({@code eras/conway/impl/src/Cardano/Ledger/Conway/TxOut.hs:37}). The tag {@code
 * cardano-ledger-conway-1.22.1.0}, which the relays run, has the same rule ({@code
 * Credential.hs:107-111}, {@code Babbage/TxOut.hs:207-208}).
 *
 * <p>{@code MemPackTxOut} read the tag as "0 is a script, anything else is a key", so a value the
 * reference unpacker fails was loaded as an output with a key staking credential. Every value here
 * is built by hand, field by field.
 */
final class Regression_p31_mempack_stake_credential_tag {

  @TempDir Path dir;

  private static final int TESTNET = 0;

  private static final byte[] STAKE_HASH = counting(0xA0, 28);
  private static final byte[] PAYMENT_HASH = counting(0x10, 28);
  private static final byte[] DATA_HASH = counting(0x40, 32);

  /** 2,000,000 lovelace. */
  private static final long COIN = 2_000_000L;

  /**
   * {@link #COIN} as a MemPack {@code VarLen}: base 128, big-endian, the high bit of a byte meaning
   * "more follows". 2,000,000 is {@code 1111010 0001001 0000000}.
   */
  private static final byte[] COIN_VARLEN = {(byte) 0xFA, (byte) 0x89, 0x00};

  private static byte[] counting(int first, int length) {
    byte[] out = new byte[length];
    for (int i = 0; i < length; i++) {
      out[i] = (byte) (first + i);
    }
    return out;
  }

  /**
   * A compact ada-only output: the {@code TxOut} tag (2, or 3 with a trailing {@code DataHash32}),
   * the staking {@code Credential} (its tag, then the 28-byte hash), the {@code Addr28Extra}, and
   * the {@code CompactForm Coin} (tag 0, then a {@code VarLen}). Every {@code Word64} is in the
   * writer's little-endian order.
   */
  private static byte[] compactOutput(int txOutTag, int stakeTag) {
    int length = 1 + 1 + 28 + 32 + 1 + COIN_VARLEN.length + (txOutTag == 3 ? 32 : 0);
    ByteBuffer out = ByteBuffer.allocate(length).order(ByteOrder.LITTLE_ENDIAN);
    out.put((byte) txOutTag);
    out.put((byte) stakeTag);
    out.put(STAKE_HASH);
    // Addr28Extra: words 0-2 are payment-hash bytes 0-23 read big-endian. Word 3 holds bytes 24-27
    // in its high half; its bit 0 says the payment credential is a key hash, and its bit 1
    // (mainnet) stays clear.
    ByteBuffer payment = ByteBuffer.wrap(PAYMENT_HASH); // big-endian reads
    out.putLong(payment.getLong(0));
    out.putLong(payment.getLong(8));
    out.putLong(payment.getLong(16));
    out.putLong(((long) payment.getInt(24) << 32) | 1L);
    out.put((byte) 0); // CompactForm Coin tag
    out.put(COIN_VARLEN);
    if (txOutTag == 3) {
      // DataHash32: four words, each eight hash bytes read big-endian.
      ByteBuffer dataHash = ByteBuffer.wrap(DATA_HASH);
      for (int word = 0; word < 4; word++) {
        out.putLong(dataHash.getLong(8 * word));
      }
    }
    return out.array();
  }

  /** The CIP-19 base address the valid outputs stand for: testnet, key payment credential. */
  private static byte[] baseAddress(boolean stakeIsScript) {
    byte[] address = new byte[57];
    address[0] = (byte) (stakeIsScript ? 0x20 : 0x00);
    System.arraycopy(PAYMENT_HASH, 0, address, 1, 28);
    System.arraycopy(STAKE_HASH, 0, address, 29, 28);
    return address;
  }

  /** A 34-byte MemPack {@code TxIn} key: the 32-byte tx id, then the big-endian index. */
  private static byte[] txInKey(int idByte, int index) {
    byte[] key = new byte[34];
    Arrays.fill(key, 0, 32, (byte) idByte);
    key[32] = (byte) (index >>> 8);
    key[33] = (byte) index;
    return key;
  }

  /** A UTxO-HD {@code tvar} file: {@code array(1)} wrapping {@code {TxIn => TxOut}}. */
  private Path writeTables(String name, Map<byte[], byte[]> entries) throws IOException {
    CborWriter w = new CborWriter().writeArrayHeader(1).writeMapHeader(entries.size());
    entries.forEach((key, value) -> w.writeBytes(key).writeBytes(value));
    Path file = dir.resolve(name);
    Files.write(file, w.toByteArray());
    return file;
  }

  private static void assertRefused(Executable call, int stakeTag, String where) {
    IllegalStateException refusal = assertThrows(IllegalStateException.class, call, where);
    assertTrue(
        refusal.getMessage().contains("Credential tag " + stakeTag),
        where + " is refused for its staking credential tag, was: " + refusal.getMessage());
  }

  /**
   * A staking credential tag that names no constructor fails the unpack ({@code Credential.hs:117},
   * {@code unknownTagM}) on each of the three ways a caller reads the output.
   */
  @Test
  void aStakingCredentialTagThatNamesNoConstructorIsRefused() {
    for (int txOutTag : new int[] {2, 3}) {
      for (int stakeTag : new int[] {2, 3, 0x7F, 0x80, 0xFF}) {
        MemorySegment value = MemorySegment.ofArray(compactOutput(txOutTag, stakeTag));
        String where = "TxOut tag " + txOutTag + ", staking credential tag " + stakeTag;
        assertRefused(
            () -> MemPackTxOut.addressOf(value, TESTNET), stakeTag, where + ": addressOf");
        assertRefused(
            () -> MemPackTxOut.toConwayTxOut(value, TESTNET), stakeTag, where + ": toConwayTxOut");
        assertRefused(
            () -> MemPackTxOut.toUtxoEntry(value, TESTNET), stakeTag, where + ": toUtxoEntry");
      }
    }
  }

  /**
   * The snapshot loader reads the {@code tables} map through that decoder, so a table holding such
   * an output is refused as a whole: the output is not put in the UTxO and not handed to a visitor.
   */
  @Test
  void aSnapshotTableHoldingSuchAnOutputIsNotLoaded() throws IOException {
    for (int txOutTag : new int[] {2, 3}) {
      Map<byte[], byte[]> entries = new LinkedHashMap<>();
      entries.put(txInKey(0xAA, 0), compactOutput(txOutTag, 1));
      entries.put(txInKey(0xBB, 1), compactOutput(txOutTag, 2));
      Path tables = writeTables("tvar-refused-" + txOutTag, entries);
      String where = "a table with a TxOut tag " + txOutTag + " output";

      assertRefused(() -> SnapshotLoader.loadUtxo(tables, TESTNET), 2, where + ": loadUtxo");

      List<Transaction.Input> visited = new ArrayList<>();
      assertRefused(
          () -> SnapshotLoader.forEachUtxo(tables, TESTNET, (in, addr, e) -> visited.add(in)),
          2,
          where + ": forEachUtxo");
      assertFalse(
          visited.contains(new Transaction.Input(filled(0xBB), 1)),
          where + ": the refused output never reaches the visitor");
    }
  }

  /**
   * The valid neighbour: tag 1 ({@code KeyHashObj}, {@code Credential.hs:116}) and tag 0 ({@code
   * ScriptHashObj}, {@code Credential.hs:115}) still load, and give the exact base address, coin,
   * credentials and datum hash.
   */
  @Test
  void aKeyOrScriptStakingCredentialStillLoads() throws IOException {
    Map<byte[], byte[]> entries = new LinkedHashMap<>();
    int id = 0xC0;
    for (int txOutTag : new int[] {2, 3}) {
      for (int stakeTag : new int[] {0, 1}) {
        boolean stakeIsScript = stakeTag == 0;
        byte[] packed = compactOutput(txOutTag, stakeTag);
        MemorySegment value = MemorySegment.ofArray(packed);
        String where = "TxOut tag " + txOutTag + ", staking credential tag " + stakeTag;

        assertArrayEquals(
            baseAddress(stakeIsScript), MemPackTxOut.addressOf(value, TESTNET), where);

        UtxoEntry entry = MemPackTxOut.toUtxoEntry(value, TESTNET);
        assertEquals(COIN, entry.coin(), where);
        assertEquals(stakeIsScript, entry.stakingCredential().isScript(), where);
        assertArrayEquals(STAKE_HASH, entry.stakingCredential().hash(), where);
        assertFalse(entry.paymentCredential().isScript(), where);
        assertArrayEquals(PAYMENT_HASH, entry.paymentCredential().hash(), where);
        if (txOutTag == 3) {
          assertArrayEquals(DATA_HASH, entry.datum().hash(), where);
        } else {
          assertNull(entry.datum(), where);
        }
        entries.put(txInKey(id++, 0), packed);
      }
    }

    Path tables = writeTables("tvar-valid", entries);
    Map<Transaction.Input, UtxoEntry> utxo = SnapshotLoader.loadUtxo(tables, TESTNET);
    assertEquals(4, utxo.size(), "all four valid outputs are in the UTxO");
    List<byte[]> addresses = new ArrayList<>();
    long visited =
        SnapshotLoader.forEachUtxo(tables, TESTNET, (in, addr, e) -> addresses.add(addr));
    assertEquals(4, visited, "all four valid outputs reach the visitor");
    assertEquals(
        2,
        addresses.stream().filter(a -> (a[0] & 0x20) != 0).count(),
        "the two script-staked outputs carry the stake-script header bit");
  }

  private static byte[] filled(int value) {
    byte[] out = new byte[32];
    Arrays.fill(out, (byte) value);
    return out;
  }
}
