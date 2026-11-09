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
package com.zw3rk.bean.ledger.conway.api;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Addresses;
import com.zw3rk.bean.ledger.conway.Credential;
import com.zw3rk.bean.ledger.conway.Governance.GovActionId;
import com.zw3rk.bean.ledger.conway.IncrementalStake;
import com.zw3rk.bean.ledger.conway.RatifyRules.GovRelation;
import com.zw3rk.bean.ledger.conway.Transaction;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.ChainIdentity;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.Configuration;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.Frontier;
import com.zw3rk.bean.ledger.conway.api.LedgerAccountingProvider.Point;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Field-level CBOR codec helpers for {@link LedgerAccountingProvider}'s checkpoint payload.
 *
 * <p>These are pure, order-preserving readers and writers for the individual fields that make up
 * the accounting provider's on-disk checkpoint. They carry no logic of their own beyond the exact
 * byte layout; the outer framing (magic, version, checksum) lives in {@link
 * LedgerAccountingCheckpointCodec}, and the payload arity/ordering is owned by {@link
 * LedgerAccountingProvider#checkpoint()} and its restore counterpart.
 */
final class LedgerAccountingProviderCheckpointCodec {

  private LedgerAccountingProviderCheckpointCodec() {}

  static void writeIdentity(CborWriter w, ChainIdentity identity) {
    w.writeArrayHeader(4)
        .writeText(identity.network())
        .writeUInt(identity.networkId())
        .writeUInt(identity.networkMagic())
        .writeBytes(identity.genesisHash());
  }

  static ChainIdentity readIdentity(CborReader r) {
    LedgerAccountingProvider.requireArray(r, 4, "chain identity");
    return new ChainIdentity(
        r.readTextString(),
        Math.toIntExact(r.readUInt()),
        r.readUInt(),
        CborSegments.bytes(r.readByteString()));
  }

  static void writeConfiguration(CborWriter w, Configuration configuration) {
    w.writeArrayHeader(4)
        .writeUInt(configuration.maxLovelaceSupply())
        .writeUInt(configuration.slotCoefficientInverse())
        .writeUInt(configuration.epochLength())
        .writeUInt(configuration.maxRollbackDepth());
  }

  static Configuration readConfiguration(CborReader r) {
    LedgerAccountingProvider.requireArray(r, 4, "accounting configuration");
    return new Configuration(
        r.readUInt(), r.readUInt(), r.readUInt(), Math.toIntExact(r.readUInt()));
  }

  static void writeFrontier(CborWriter w, Frontier frontier) {
    if (frontier.atOrigin()) {
      w.writeArrayHeader(0);
    } else {
      w.writeArrayHeader(2);
      writePoint(w, frontier.point().orElseThrow());
      w.writeUInt(frontier.blockNo().orElseThrow());
    }
  }

  static Frontier readFrontier(CborReader r) {
    long size = r.readArrayHeader();
    if (size == 0) {
      return Frontier.origin();
    }
    if (size != 2) {
      throw new IllegalStateException("frontier expected 0 or 2 values, got " + size);
    }
    return Frontier.at(readPoint(r), r.readUInt());
  }

  static void writePoint(CborWriter w, Point point) {
    w.writeArrayHeader(2).writeUInt(point.slot()).writeBytes(point.hash());
  }

  private static Point readPoint(CborReader r) {
    LedgerAccountingProvider.requireArray(r, 2, "point");
    return new Point(r.readUInt(), CborSegments.bytes(r.readByteString()));
  }

  static void writeOptionalBytes(CborWriter w, byte[] value) {
    if (value == null) {
      w.writeArrayHeader(0);
    } else {
      w.writeArrayHeader(1).writeBytes(value);
    }
  }

  static byte[] readOptionalBytes(CborReader r) {
    long size = r.readArrayHeader();
    if (size == 0) {
      return null;
    }
    if (size != 1) {
      throw new IllegalStateException("optional bytes expected 0 or 1 values, got " + size);
    }
    return CborSegments.bytes(r.readByteString());
  }

  static void writeStringLongMap(CborWriter w, Map<String, Long> values) {
    List<String> keys =
        values.keySet().stream().sorted(LedgerAccountingProvider.STRING_ORDER).toList();
    w.writeMapHeader(keys.size());
    for (String key : keys) {
      w.writeText(key).writeUInt(values.get(key));
    }
  }

  static Map<String, Long> readStringLongMap(CborReader r, String label) {
    long count = r.readMapHeader();
    Map<String, Long> out = new LinkedHashMap<>(capacity(count));
    String previous = null;
    for (long i = 0; i < count; i++) {
      String key = r.readTextString();
      if (previous != null && previous.compareTo(key) >= 0) {
        throw new IllegalStateException(label + " keys are not in strict byte order");
      }
      if (out.put(key, r.readUInt()) != null) {
        throw new IllegalStateException(label + " contains duplicate key " + key);
      }
      previous = key;
    }
    return out;
  }

  static void writeCredentialLongMap(CborWriter w, Map<Credential, Long> values) {
    List<Credential> keys =
        values.keySet().stream().sorted(LedgerAccountingProvider.CREDENTIAL_ORDER).toList();
    w.writeMapHeader(keys.size());
    for (Credential credential : keys) {
      writeCredential(w, credential);
      w.writeUInt(values.get(credential));
    }
  }

  static Map<Credential, Long> readCredentialLongMap(CborReader r) {
    long count = r.readMapHeader();
    Map<Credential, Long> out = new LinkedHashMap<>(capacity(count));
    Credential previous = null;
    for (long i = 0; i < count; i++) {
      Credential credential = readCredential(r);
      if (previous != null
          && LedgerAccountingProvider.CREDENTIAL_ORDER.compare(previous, credential) >= 0) {
        throw new IllegalStateException("live-stake credentials are not in strict order");
      }
      if (out.put(credential, r.readUInt()) != null) {
        throw new IllegalStateException("duplicate live-stake credential");
      }
      previous = credential;
    }
    return out;
  }

  static void writeLiveIndex(
      CborWriter w, Map<Transaction.Input, IncrementalStake.StakeRef> values) {
    List<Transaction.Input> keys =
        values.keySet().stream().sorted(LedgerAccountingProvider.INPUT_ORDER).toList();
    w.writeMapHeader(keys.size());
    for (Transaction.Input input : keys) {
      w.writeArrayHeader(2).writeBytes(input.txId()).writeUInt(input.index());
      IncrementalStake.StakeRef value = values.get(input);
      w.writeArrayHeader(2);
      writeCredential(w, value.credential());
      w.writeUInt(value.coin());
    }
  }

  static final Comparator<Addresses.StakePointer> POINTER_ORDER =
      Comparator.comparingLong(Addresses.StakePointer::slot)
          .thenComparingInt(Addresses.StakePointer::txIx)
          .thenComparingInt(Addresses.StakePointer::certIx);

  /** The live-stake index with the incremental pointer-address stake (T6). */
  record DecodedLiveIndex(
      Map<Transaction.Input, IncrementalStake.StakeRef> index,
      Map<Addresses.StakePointer, Long> byPointer,
      Map<Transaction.Input, IncrementalStake.PointerStakeRef> pointerIndex) {}

  static void writeLiveIndex(
      CborWriter w,
      Map<Transaction.Input, IncrementalStake.StakeRef> values,
      Map<Addresses.StakePointer, Long> byPointer,
      Map<Transaction.Input, IncrementalStake.PointerStakeRef> pointerIndex) {
    if (byPointer.isEmpty() && pointerIndex.isEmpty()) {
      writeLiveIndex(w, values);
      return;
    }
    w.writeArrayHeader(3);
    writeLiveIndex(w, values);
    writePointerLongMap(w, byPointer);
    writePointerIndex(w, pointerIndex);
  }

  static void writePointerLongMap(CborWriter w, Map<Addresses.StakePointer, Long> values) {
    List<Addresses.StakePointer> keys = values.keySet().stream().sorted(POINTER_ORDER).toList();
    w.writeMapHeader(keys.size());
    for (Addresses.StakePointer key : keys) {
      w.writeArrayHeader(3).writeUInt(key.slot()).writeUInt(key.txIx()).writeUInt(key.certIx());
      w.writeUInt(values.get(key));
    }
  }

  static Map<Addresses.StakePointer, Long> readPointerLongMap(CborReader r) {
    long count = r.readMapHeader();
    Map<Addresses.StakePointer, Long> out = new LinkedHashMap<>(capacity(count));
    Addresses.StakePointer previous = null;
    for (long i = 0; i < count; i++) {
      LedgerAccountingProvider.requireArray(r, 3, "live-stake pointer");
      long slot = r.readUInt();
      long txIx = r.readUInt();
      long certIx = r.readUInt();
      if ((txIx & ~0xffff_ffffL) != 0 || (certIx & ~0xffff_ffffL) != 0) {
        throw new IllegalStateException(
            "live-stake pointer index out of uint32 range: txIx " + txIx + ", certIx " + certIx);
      }
      Addresses.StakePointer pointer = new Addresses.StakePointer(slot, (int) txIx, (int) certIx);
      if (previous != null && POINTER_ORDER.compare(previous, pointer) >= 0) {
        throw new IllegalStateException("live-stake pointers are not in strict order");
      }
      if (out.put(pointer, r.readUInt()) != null) {
        throw new IllegalStateException("duplicate live-stake pointer");
      }
      previous = pointer;
    }
    return out;
  }

  static void writePointerIndex(
      CborWriter w, Map<Transaction.Input, IncrementalStake.PointerStakeRef> values) {
    List<Transaction.Input> keys =
        values.keySet().stream().sorted(LedgerAccountingProvider.INPUT_ORDER).toList();
    w.writeMapHeader(keys.size());
    for (Transaction.Input input : keys) {
      w.writeArrayHeader(2).writeBytes(input.txId()).writeUInt(input.index());
      w.writeArrayHeader(2);
      IncrementalStake.PointerStakeRef value = values.get(input);
      Addresses.StakePointer pointer = value.pointer();
      w.writeArrayHeader(3)
          .writeUInt(pointer.slot())
          .writeUInt(pointer.txIx())
          .writeUInt(pointer.certIx());
      w.writeUInt(value.coin());
    }
  }

  static Map<Transaction.Input, IncrementalStake.PointerStakeRef> readPointerIndex(CborReader r) {
    long count = r.readMapHeader();
    Map<Transaction.Input, IncrementalStake.PointerStakeRef> out =
        new LinkedHashMap<>(capacity(count));
    Transaction.Input previous = null;
    for (long i = 0; i < count; i++) {
      LedgerAccountingProvider.requireArray(r, 2, "live-stake pointer-stake input");
      Transaction.Input input =
          new Transaction.Input(CborSegments.bytes(r.readByteString()), r.readUInt());
      if (previous != null && LedgerAccountingProvider.INPUT_ORDER.compare(previous, input) >= 0) {
        throw new IllegalStateException("live-stake pointer-stake inputs are not in strict order");
      }
      LedgerAccountingProvider.requireArray(r, 2, "live-stake pointer-stake value");
      LedgerAccountingProvider.requireArray(r, 3, "live-stake pointer-stake pointer");
      long slot = r.readUInt();
      long txIx = r.readUInt();
      long certIx = r.readUInt();
      if ((txIx & ~0xffff_ffffL) != 0 || (certIx & ~0xffff_ffffL) != 0) {
        throw new IllegalStateException(
            "live-stake pointer-stake index out of uint32 range: txIx "
                + txIx
                + ", certIx "
                + certIx);
      }
      IncrementalStake.PointerStakeRef value =
          new IncrementalStake.PointerStakeRef(
              new Addresses.StakePointer(slot, (int) txIx, (int) certIx), r.readUInt());
      if (out.put(input, value) != null) {
        throw new IllegalStateException("duplicate live-stake pointer-stake input");
      }
      previous = input;
    }
    return out;
  }

  static DecodedLiveIndex readLiveIndexAndPointerStake(CborReader r) {
    if (r.peekMajorType() == 4) {
      LedgerAccountingProvider.requireArray(r, 3, "live-stake index and pointer stake");
      return new DecodedLiveIndex(readLiveIndex(r), readPointerLongMap(r), readPointerIndex(r));
    }
    return new DecodedLiveIndex(readLiveIndex(r), Map.of(), Map.of());
  }

  static Map<Transaction.Input, IncrementalStake.StakeRef> readLiveIndex(CborReader r) {
    long count = r.readMapHeader();
    Map<Transaction.Input, IncrementalStake.StakeRef> out = new LinkedHashMap<>(capacity(count));
    Transaction.Input previous = null;
    for (long i = 0; i < count; i++) {
      LedgerAccountingProvider.requireArray(r, 2, "live-stake input");
      Transaction.Input input =
          new Transaction.Input(CborSegments.bytes(r.readByteString()), r.readUInt());
      if (previous != null && LedgerAccountingProvider.INPUT_ORDER.compare(previous, input) >= 0) {
        throw new IllegalStateException("live-stake inputs are not in strict order");
      }
      LedgerAccountingProvider.requireArray(r, 2, "live-stake value");
      IncrementalStake.StakeRef value =
          new IncrementalStake.StakeRef(readCredential(r), r.readUInt());
      if (out.put(input, value) != null) {
        throw new IllegalStateException("duplicate live-stake input");
      }
      previous = input;
    }
    return out;
  }

  static void writeInputLongMap(CborWriter w, Map<Transaction.Input, Long> values) {
    List<Transaction.Input> keys =
        values.keySet().stream().sorted(LedgerAccountingProvider.INPUT_ORDER).toList();
    w.writeMapHeader(keys.size());
    for (Transaction.Input input : keys) {
      w.writeArrayHeader(2).writeBytes(input.txId()).writeUInt(input.index());
      w.writeUInt(values.get(input));
    }
  }

  static Map<Transaction.Input, Long> readInputLongMap(CborReader r, String label) {
    long count = r.readMapHeader();
    Map<Transaction.Input, Long> out = new LinkedHashMap<>(capacity(count));
    Transaction.Input previous = null;
    for (long i = 0; i < count; i++) {
      LedgerAccountingProvider.requireArray(r, 2, label + " input");
      Transaction.Input input =
          new Transaction.Input(CborSegments.bytes(r.readByteString()), r.readUInt());
      if (previous != null && LedgerAccountingProvider.INPUT_ORDER.compare(previous, input) >= 0) {
        throw new IllegalStateException(label + " inputs are not in strict order");
      }
      if (out.put(input, r.readUInt()) != null) {
        throw new IllegalStateException(label + " contains a duplicate input");
      }
      previous = input;
    }
    return out;
  }

  private static void writeCredential(CborWriter w, Credential credential) {
    w.writeArrayHeader(2).writeBool(credential.isScript()).writeBytes(credential.hashReadOnly());
  }

  private static Credential readCredential(CborReader r) {
    LedgerAccountingProvider.requireArray(r, 2, "credential");
    return new Credential(r.readBool(), CborSegments.bytes(r.readByteString()));
  }

  static void writeRelation(CborWriter w, GovRelation relation) {
    w.writeArrayHeader(4);
    writeOptionalActionId(w, relation.committee());
    writeOptionalActionId(w, relation.constitution());
    writeOptionalActionId(w, relation.hardFork());
    writeOptionalActionId(w, relation.pparams());
  }

  static GovRelation readRelation(CborReader r) {
    LedgerAccountingProvider.requireArray(r, 4, "enacted-action relation");
    return new GovRelation(
        readOptionalActionId(r),
        readOptionalActionId(r),
        readOptionalActionId(r),
        readOptionalActionId(r));
  }

  private static void writeOptionalActionId(CborWriter w, Optional<GovActionId> value) {
    if (value.isEmpty()) {
      w.writeArrayHeader(0);
    } else {
      w.writeArrayHeader(1);
      writeActionId(w, value.orElseThrow());
    }
  }

  private static Optional<GovActionId> readOptionalActionId(CborReader r) {
    long size = r.readArrayHeader();
    if (size == 0) {
      return Optional.empty();
    }
    if (size != 1) {
      throw new IllegalStateException("optional action id expected 0 or 1 values, got " + size);
    }
    return Optional.of(readActionId(r));
  }

  private static void writeActionId(CborWriter w, GovActionId value) {
    w.writeArrayHeader(2).writeBytes(value.txId()).writeUInt(value.index());
  }

  private static GovActionId readActionId(CborReader r) {
    LedgerAccountingProvider.requireArray(r, 2, "action id");
    return new GovActionId(CborSegments.bytes(r.readByteString()), Math.toIntExact(r.readUInt()));
  }

  private static int capacity(long count) {
    if (count > Integer.MAX_VALUE) {
      throw new IllegalStateException("checkpoint collection is too large: " + count);
    }
    // ZD136: the declared count is attacker-controlled (the checksum does not authenticate), so it
    // may not size the table: 10^9 entries meant a multi-GiB allocation before the first put. A
    // clamped table grows on demand and a short body still fails at its first missing item.
    return (int) Math.max(16L, Math.min(count, 32_768L) * 2L);
  }
}
