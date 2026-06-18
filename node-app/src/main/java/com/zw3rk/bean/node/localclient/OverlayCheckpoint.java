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
package com.zw3rk.bean.node.localclient;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.Transaction;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * On-disk persistence of {@link SnapshotUtxo}'s post-snapshot overlay — the {@code created}/{@code
 * spent} diff against a snapshot base, plus the chain point it is current at. Checkpointing this
 * lets a restart resume near the followed tip rather than re-applying every block from the
 * snapshot. The format is a CBOR {@code [version, base, current, created, spent]} array, written
 * atomically (temp file + fsync + rename) so a power loss can never leave a half-written
 * checkpoint.
 *
 * <p>Pure I/O + codec, extracted from {@code SnapshotUtxo} so the overlay's serve/apply state
 * machine no longer also owns its disk format.
 */
final class OverlayCheckpoint {

  private OverlayCheckpoint() {}

  /** The overlay state restored from a checkpoint that matched the expected base point. */
  record State(
      LedgerPoint current,
      Map<Transaction.Input, byte[]> created,
      Set<Transaction.Input> spent) {}

  /**
   * Write {@code [version, base, current, created, spent]} atomically. A {@code null} {@code
   * current} is stored as {@code base} (the overlay is still at its base point).
   */
  static void write(
      Path file,
      LedgerPoint base,
      LedgerPoint current,
      Map<Transaction.Input, byte[]> created,
      Set<Transaction.Input> spent) {
    CborWriter w = new CborWriter().writeArrayHeader(5);
    w.writeUInt(1); // format version
    writePoint(w, base);
    writePoint(w, current == null ? base : current);
    w.writeMapHeader(created.size());
    created.forEach((in, out) -> writeInput(w, in).writeBytes(out));
    w.writeArrayHeader(spent.size());
    for (Transaction.Input in : spent) {
      writeInput(w, in);
    }
    try {
      Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
      Files.write(tmp, w.toByteArray());
      // STOR-11: fsync the temp file's data before the atomic rename, so a power loss cannot leave
      // a present-but-zero/partial checkpoint (which load() would then have to discard on restart).
      try (FileChannel ch = FileChannel.open(tmp, StandardOpenOption.WRITE)) {
        ch.force(true);
      }
      Files.move(
          tmp, file, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
    } catch (IOException e) {
      throw new UncheckedIOException("persisting UTxO overlay " + file + " failed", e);
    }
  }

  /**
   * Reload a checkpoint iff it was built on {@code expectedBase}. Returns empty when the file is for
   * a different snapshot (base mismatch) or is corrupt/torn — in both cases the caller rebuilds the
   * overlay from the snapshot base.
   *
   * <p>STOR-8: a corrupt/unreadable checkpoint (truncated bytes → {@link IOException}, or garbled
   * CBOR → {@code CborException}/{@code RuntimeException} from a crash mid-write) must NOT crash
   * startup; it is swallowed here and surfaced as an empty result.
   */
  static Optional<State> load(Path file, LedgerPoint expectedBase) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(Files.readAllBytes(file)));
      r.readArrayHeader(); // [version, base, current, created, spent]
      r.readUInt(); // version
      LedgerPoint base = readPoint(r);
      LedgerPoint current = readPoint(r);
      if (!base.equals(expectedBase)) {
        return Optional.empty(); // a different snapshot — ignore, rebuild from expectedBase
      }
      Map<Transaction.Input, byte[]> created = new HashMap<>();
      long n = r.readMapHeader();
      for (long i = 0; i < n; i++) {
        Transaction.Input in = readInput(r);
        created.put(in, r.readByteString().toArray(ValueLayout.JAVA_BYTE));
      }
      Set<Transaction.Input> spent = new HashSet<>();
      long s = r.readArrayHeader();
      for (long i = 0; i < s; i++) {
        spent.add(readInput(r));
      }
      return Optional.of(new State(current, created, spent));
    } catch (IOException | RuntimeException e) {
      return Optional.empty(); // discard any partial state; the caller rebuilds from the base
    }
  }

  private static CborWriter writePoint(CborWriter w, LedgerPoint p) {
    return w.writeArrayHeader(2).writeUInt(p.slot()).writeBytes(p.hash());
  }

  private static LedgerPoint readPoint(CborReader r) {
    r.readArrayHeader();
    long slot = r.readUInt();
    return new LedgerPoint(slot, r.readByteString().toArray(ValueLayout.JAVA_BYTE));
  }

  private static CborWriter writeInput(CborWriter w, Transaction.Input in) {
    return w.writeArrayHeader(2).writeBytes(in.txId()).writeUInt(in.index());
  }

  private static Transaction.Input readInput(CborReader r) {
    r.readArrayHeader();
    byte[] txid = r.readByteString().toArray(ValueLayout.JAVA_BYTE);
    return new Transaction.Input(txid, r.readUInt());
  }
}
