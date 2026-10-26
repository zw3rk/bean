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

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborSegments;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.diagnostics.checkpoint.ParamHistorySidecarStore;
import com.zw3rk.bean.ledger.conway.LedgerPoint;
import com.zw3rk.bean.ledger.conway.ProtocolParams;
import com.zw3rk.bean.ledger.conway.SnapshotLoader;
import com.zw3rk.bean.network.protocols.Point;
import com.zw3rk.bean.node.genesis.DijkstraGenesis.LeiosGenesisParams;
import com.zw3rk.bean.node.leios.EnactedParamHistory;
import com.zw3rk.bean.node.leios.LeiosParamsSchedule;
import java.lang.foreign.MemorySegment;
import java.nio.file.Path;
import java.util.Optional;

/**
 * PARAM-RESTORE (phase 2): how the governed-parameter schedules ({@link LeiosParamsSchedule},
 * {@link RefScriptCapSchedule}) start on a boot that does not refold the whole chain.
 *
 * <ul>
 *   <li><b>Snapshot base.</b> The served array of the snapshot holds the parameters in force
 *       during the snapshot's epoch. The Leios keys 40-48 (indices 37-45) and the two reference
 *       script caps (indices 31-32) become the schedules' base, instead of the genesis file. An
 *       array too short to carry the Leios keys (Conway-length) keeps the genesis and says so.
 *   <li><b>Checkpoint history.</b> A TRUST resume skips the blocks between the snapshot and the
 *       settled point, so the enactments in them are not re-crossed. Their history comes from the
 *       sidecar written with the checkpoint ({@link ParamHistorySidecarStore}); {@code
 *       LedgerCheckpointResume.validate} has already refused the resume if it is not there.
 * </ul>
 *
 * Both are applied before the RATIFY monitor's sink is installed and before the follow starts. A
 * payload that cannot be applied throws: the checkpoint was accepted, so the node must not go on
 * with schedules it knows are wrong (it was sha256-checked, so this is a format bug, not damage).
 */
final class ParamRestore {

  private static final System.Logger LOG = System.getLogger(ParamRestore.class.getName());

  private ParamRestore() {}

  /**
   * What {@link #apply} did.
   *
   * @param arrayCarriedLeiosKeys the snapshot's array held the Leios keys, and they are the base
   * @param historyRestored the checkpoint's enacted history was restored
   */
  record Seeded(boolean arrayCarriedLeiosKeys, boolean historyRestored) {
    static final Seeded NONE = new Seeded(false, false);
  }

  /**
   * Seed both schedules from the snapshot array of {@code snapshotStateBytes} (taken in {@code
   * baseEpoch}) and, on a TRUST resume, restore the history stored for {@code settledPoint}.
   *
   * @param snapshotStateBytes the snapshot state, or {@code null} on a from-genesis boot (nothing
   *     is done: the refold rebuilds the schedules)
   * @param settledPoint the TRUST-resumed checkpoint's settled point, or {@code null}
   */
  static Seeded apply(
      LeiosParamsSchedule leios,
      RefScriptCapSchedule caps,
      byte[] snapshotStateBytes,
      long baseEpoch,
      Path dbDir,
      LedgerPoint settledPoint) {
    if (snapshotStateBytes == null || (leios == null && caps == null)) {
      return Seeded.NONE;
    }
    boolean leiosKeys = false;
    byte[] array = SnapshotLoader.rawProtocolParams(snapshotStateBytes);
    // The checkpoint's enacted history is read BEFORE the base is seeded: a base above the W42 wire
    // ceiling takes its last valid EB limits from the entries at or below its epoch, and those
    // entries are in the sidecar (LeiosParamsSchedule#seedBase). An unreadable sidecar is left to
    // the restore below, which names the file.
    ParamHistorySidecarStore.Probe sidecar = null;
    EnactedParamHistory leiosHistory = null;
    if (settledPoint != null && dbDir != null) {
      sidecar =
          ParamHistorySidecarStore.probe(
              dbDir, new Point(settledPoint.slot(), settledPoint.hash()));
      if (sidecar.present() && leios != null) {
        try {
          leiosHistory = decodePayload(sidecar.payload().get())[0];
        } catch (RuntimeException unreadable) {
          leiosHistory = null;
        }
      }
    }
    if (leios != null) {
      Optional<SnapshotLoader.LeiosArrayParams> fromArray = Optional.empty();
      try {
        fromArray = SnapshotLoader.leiosParamsOf(array);
      } catch (RuntimeException corrupt) {
        // A long-enough array whose Leios entries are not the right types is corrupt. Refuse the
        // boot rather than run on genesis values behind a log line.
        throw new IllegalStateException(
            "PARAM-RESTORE: the snapshot's parameter array carries malformed Leios entries",
            corrupt);
      }
      if (fromArray.isPresent()) {
        leios.seedBase(
            baseEpoch,
            toGenesisParams(fromArray.get()),
            previousLeiosParams(snapshotStateBytes)
                .map(ParamRestore::toGenesisParams)
                .orElse(null),
            leiosHistory);
        leiosKeys = true;
      } else {
        LOG.log(
            System.Logger.Level.INFO,
            "PARAM-RESTORE: the snapshot's parameter array has no Leios keys (too short);"
                + " the governed Leios parameters start from the dijkstra genesis file");
      }
    }
    if (caps != null) {
      ProtocolParams pp = SnapshotLoader.protocolParamsFromArray(array);
      long perBlock = pp.maxRefScriptSizePerBlock();
      long perTx = pp.maxRefScriptSizePerTx();
      if (perBlock != ProtocolParams.MAX_REF_SCRIPT_SIZE_PER_BLOCK_UNSET
          && perTx != ProtocolParams.MAX_REF_SCRIPT_SIZE_PER_TX_UNSET) {
        caps.seedBase(baseEpoch, new RefScriptCapSchedule.Caps(perBlock, perTx));
      }
    }
    boolean restored = false;
    if (settledPoint != null && dbDir != null) {
      ParamHistorySidecarStore.Probe probe = sidecar;
      if (probe.present()) {
        try {
          restore(leios, caps, probe.payload().get());
        } catch (RuntimeException unusable) {
          // validate checked the payload before the overlay was kept, so this is a bug or a race
          // with the file. Say which file, and how to get the node going.
          throw new IllegalStateException(
              "PARAM-RESTORE: "
                  + ParamHistorySidecarStore.defaultPath(dbDir)
                  + " passed its sha256 but cannot be applied ("
                  + unusable
                  + "). Delete that file (and ledger-checkpoint beside it); the node then refuses"
                  + " the resume, folds afresh and writes a new one.",
              unusable);
        }
        restored = true;
      }
      // Absent only if validate was told not to need it (no Leios schedule): nothing to restore.
    }
    return new Seeded(leiosKeys, restored);
  }

  /**
   * The Leios keys of the snapshot's previous-epoch array, or empty when the state has none or it
   * is too short or malformed (the current array then answers below the snapshot's epoch, and the
   * PARAM-RESTORE line says so).
   */
  static Optional<SnapshotLoader.LeiosArrayParams> previousLeiosParams(byte[] snapshotStateBytes) {
    try {
      return SnapshotLoader.rawPreviousProtocolParams(snapshotStateBytes)
          .flatMap(SnapshotLoader::leiosParamsOf);
    } catch (RuntimeException unreadable) {
      LOG.log(
          System.Logger.Level.WARNING,
          "PARAM-RESTORE: the snapshot's previous parameter array cannot be read for its Leios keys"
              + " ("
              + unreadable
              + "); the current array answers for the epochs below the snapshot's");
      return Optional.empty();
    }
  }

  /**
   * The payload check {@code LedgerCheckpointResume.validate} runs on the sidecar before the
   * overlay is kept: the payload decodes and each history folds on a dry run of the schedule (the
   * genesis-file base, as the snapshot has not seeded it yet). Null when it is usable, else why
   * not.
   */
  static ParamHistorySidecarStore.PayloadCheck payloadCheck(
      LeiosParamsSchedule leios, RefScriptCapSchedule caps) {
    return payload -> {
      try {
        check(leios, caps, payload);
        return null;
      } catch (RuntimeException unusable) {
        return "the payload cannot be applied: " + unusable;
      }
    };
  }

  private static void check(LeiosParamsSchedule leios, RefScriptCapSchedule caps, byte[] payload) {
    EnactedParamHistory[] decoded = decodePayload(payload);
    if (leios != null && decoded[0] != null) {
      leios.checkRestore(decoded[0]);
    }
    if (caps != null && decoded[1] != null) {
      caps.checkRestore(decoded[1]);
    }
  }

  /** Whether a TRUST resume of this boot needs the parameter history ({@code validate}). */
  static boolean historyRequired(LeiosParamsSchedule leios) {
    return leios != null;
  }

  static LeiosGenesisParams toGenesisParams(SnapshotLoader.LeiosArrayParams a) {
    return new LeiosGenesisParams(
        a.announcementPeriodMs(),
        a.votePeriodMs(),
        a.diffusionPeriodMs(),
        a.committeeSize(),
        a.quorumThreshold(),
        a.maxEndorserBlockReferencesSize(),
        a.maxEndorserBlockTxsSize(),
        a.maxEndorserBlockExecutionUnitsMemory(),
        a.maxEndorserBlockExecutionUnitsSteps(),
        a.maxRefScriptSizePerEndorserBlock());
  }

  /**
   * The sidecar payload for a checkpoint settled in {@code epoch}: {@code [leios|null, caps|null]},
   * each an {@link EnactedParamHistory} cut at {@code epoch}.
   */
  static byte[] encodePayload(LeiosParamsSchedule leios, RefScriptCapSchedule caps, long epoch) {
    CborWriter w = new CborWriter().writeArrayHeader(2);
    if (leios == null) {
      w.writeNull();
    } else {
      w.writeBytes(leios.snapshotHistory(epoch).encode());
    }
    if (caps == null) {
      w.writeNull();
    } else {
      w.writeBytes(caps.snapshotHistory(epoch).encode());
    }
    return w.toByteArray();
  }

  /**
   * Restore each schedule from {@code payload}.
   *
   * @throws IllegalArgumentException when the payload is not what {@link #encodePayload} writes
   */
  static void restore(LeiosParamsSchedule leios, RefScriptCapSchedule caps, byte[] payload) {
    EnactedParamHistory[] decoded = decodePayload(payload);
    EnactedParamHistory leiosHistory = decoded[0];
    EnactedParamHistory capsHistory = decoded[1];
    // Both decode before either is restored; each restore is itself atomic.
    if (leios != null && leiosHistory != null) {
      leios.restore(leiosHistory);
    }
    if (caps != null && capsHistory != null) {
      caps.restore(capsHistory);
    }
  }

  /** {@code [leios|null, caps|null]} of the payload; each null when the writer had no schedule. */
  private static EnactedParamHistory[] decodePayload(byte[] payload) {
    EnactedParamHistory leiosHistory;
    EnactedParamHistory capsHistory;
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(payload));
      if (r.readArrayHeader() != 2) {
        throw new IllegalArgumentException("parameter-history payload must have two entries");
      }
      leiosHistory = readHistory(r);
      capsHistory = readHistory(r);
      if (r.hasRemaining()) {
        throw new IllegalArgumentException("trailing bytes after the parameter-history payload");
      }
    } catch (IllegalArgumentException e) {
      throw e;
    } catch (RuntimeException e) {
      throw new IllegalArgumentException("not a parameter-history payload: " + e, e);
    }
    return new EnactedParamHistory[] {leiosHistory, capsHistory};
  }

  private static EnactedParamHistory readHistory(CborReader r) {
    if (r.peekMajorType() == 7) {
      r.readNull();
      return null;
    }
    return EnactedParamHistory.decode(CborSegments.bytes(r.readByteString()));
  }
}
