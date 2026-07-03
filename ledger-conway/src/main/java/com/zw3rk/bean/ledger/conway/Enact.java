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
package com.zw3rk.bean.ledger.conway;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.Governance.ProtocolVersion;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * ENACT — apply a ratified governance action to the served Conway {@code PParams}, producing the
 * new pparams bytes a client reads over N2C {@code GetCurrentPParams}. Increment 5/6 of the
 * live-pparams enactment milestone ({@code lode/plan/conway-governance-pparam-enactment.md}).
 *
 * <p>bean serves the pparams as the Conway {@code PParams} <b>positional array</b> (verbatim from
 * the snapshot — {@link SnapshotLoader#rawProtocolParams}), whose field order is the {@code
 * ConwayPParams} record order (cardano-ledger {@code Conway/PParams.hs}): idx 0 {@code minFeeA} …
 * idx 11 {@code tau}, idx <b>12 {@code protocolVersion}</b>, idx 13 {@code minPoolCost} … idx 30
 * {@code minFeeRefScriptCostPerByte}.
 *
 * <ul>
 *   <li>A <b>{@code ParameterChange}</b> overlays its {@code protocol_param_update} map onto the
 *       array: each present field replaces the array element at its position. The update map keys
 *       are 0–11 and 16–33 (there is no key for the non-updatable {@code protocolVersion}); the
 *       key→position map is therefore {@code key ≤ 11 → key} and {@code key 16..33 → key − 3}.
 *   <li>A <b>{@code HardForkInitiation}</b> replaces idx 12 with the new {@code [major, minor]}.
 * </ul>
 *
 * Unchanged fields keep their exact original bytes (the elements are copied verbatim), so the
 * result stays byte-stable except where the action changes it. This is a pure transformation; what
 * drives it (which actions ratified, at the epoch boundary) is the RATIFY rule + the live wiring.
 *
 * <p><b>Pre-Conway update proposals (T5.4-B).</b> A from-genesis replay also enacts the older
 * Shelley..Babbage {@code update} mechanism, whose {@code protocol_param_update} map has a
 * <em>different</em> key set (cardano-ledger CDDL): an <b>updatable</b> {@code protocolVersion} at
 * key 14 and the since-removed {@code d} (key 12), {@code extraEntropy} (13) and {@code
 * minUTxOValue} (15). {@link #applyPreConwayUpdate} overlays those keys onto the <em>same</em> bean
 * Conway array via {@link #arrayIndexForPreConwayUpdateKey}: key 0..11 verbatim, key 14 → idx 12,
 * key 16..24 → idx (key−3). Key 12 ({@code d}) is not a served array field but drives the
 * protocol's decentralisation schedule, so it is surfaced separately in {@link
 * PreConwayUpdateResult} (for T5.4-F); keys 13 and 15 are dropped (not served).
 */
public final class Enact {

  private Enact() {}

  /** The positional index of {@code protocolVersion} in the Conway PParams array. */
  public static final int PROTOCOL_VERSION_INDEX = 12;

  /**
   * The PParams positional-array index a {@code protocol_param_update} map key maps to, or {@code
   * -1} for keys that do not correspond to an updatable parameter (12–15, which the non-updatable
   * {@code protocolVersion} occupies in the array, and anything out of range).
   */
  public static int arrayIndexForUpdateKey(long key) {
    if (key >= 0 && key <= 11) {
      return (int) key;
    }
    if (key >= 16 && key <= 33) {
      return (int) key - 3; // shift past the 12–15 gap (idx 12 = protocolVersion)
    }
    return -1;
  }

  /** Overlay a {@code protocol_param_update} map onto the served PParams positional array. */
  public static byte[] applyParameterChange(byte[] pparamsArray, byte[] protocolParamUpdate) {
    List<byte[]> fields = decodeArrayItems(pparamsArray);
    CborReader r = new CborReader(MemorySegment.ofArray(protocolParamUpdate));
    long n = r.readMapHeader();
    boolean indefinite = n < 0;
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      long key = r.readUInt();
      byte[] value = raw(r.readRawItem());
      int idx = arrayIndexForUpdateKey(key);
      if (idx >= 0 && idx < fields.size()) {
        fields.set(idx, value);
      }
    }
    return encodeArray(fields);
  }

  // --- pre-Conway (Shelley..Babbage) update-proposal overlay (T5.4-B) ----------------------------

  /** Pre-Conway {@code protocol_param_update} key for the decentralisation constant {@code d}. */
  public static final int PRECONWAY_DECENTRALISATION_KEY = 12;

  /** Pre-Conway update key for {@code extraEntropy} (a nonce) — not a served PParams field. */
  public static final int PRECONWAY_EXTRA_ENTROPY_KEY = 13;

  /** Pre-Conway update key for {@code protocolVersion} ({@code [major, minor]}) — updatable. */
  public static final int PRECONWAY_PROTOCOL_VERSION_KEY = 14;

  /** Pre-Conway update key for {@code minUTxOValue} (Shelley/Alonzo) — not a served field. */
  public static final int PRECONWAY_MIN_UTXO_VALUE_KEY = 15;

  /**
   * The bean Conway PParams array index a <em>pre-Conway</em> ({@code Shelley..Babbage}) {@code
   * protocol_param_update} map key maps to, or {@code -1} for keys that are not written to the
   * served array.
   *
   * <p>Unlike {@link #arrayIndexForUpdateKey} (Conway), the pre-Conway {@code protocolVersion} is
   * <b>updatable</b>: key 14 → idx 12 (this drives hard-fork detection in T5.4-F). Keys 16..24 map
   * exactly as in Conway (idx key−3). Keys 12 ({@code d}), 13 ({@code extraEntropy}) and 15 ({@code
   * minUTxOValue}) return {@code -1}: {@code d} is surfaced out-of-band (see {@link
   * #applyPreConwayUpdate}); the other two are not fields bean serves.
   */
  public static int arrayIndexForPreConwayUpdateKey(int key) {
    if (key >= 0 && key <= 11) {
      return key; // shelley scalars, verbatim
    }
    if (key == PRECONWAY_PROTOCOL_VERSION_KEY) {
      return PROTOCOL_VERSION_INDEX; // 14 → idx 12: protocolVersion IS updatable pre-Conway
    }
    if (key >= 16 && key <= 24) {
      return key - 3; // 16→13 (minPoolCost) … 24→21 (maxCollateralInputs) — same as Conway
    }
    // key 12 (d — surfaced separately), 13 (extraEntropy), 15 (minUTxOValue), out of range.
    return -1;
  }

  /**
   * Result of overlaying a pre-Conway update: the new served PParams array plus the
   * decentralisation constant {@code d} (update key 12) when present. {@code d} is not a served
   * array field, but the enactment layer (T5.4-F) needs it to feed the protocol's decentralisation
   * schedule, so it is carried here as its verbatim raw CBOR value bytes ({@link Optional#empty()}
   * when the update did not set {@code d}).
   *
   * <p>The {@code byte[]} inputs are defensively cloned by the compact constructor. The accessors
   * return the internal arrays <b>by reference</b> (not a copy) — callers must not mutate them.
   */
  public record PreConwayUpdateResult(byte[] pparamsArray, Optional<byte[]> decentralisationParam) {
    public PreConwayUpdateResult {
      pparamsArray = pparamsArray.clone();
      decentralisationParam = decentralisationParam.map(byte[]::clone);
    }
  }

  /**
   * Overlay a <em>pre-Conway</em> {@code protocol_param_update} onto the served Conway PParams
   * positional array.
   *
   * <p>The update is taken as the survey §1 model shape — {present int key → verbatim raw CBOR
   * value bytes} — so this overlay is independent of how the proposal was decoded (T5.4-A owns the
   * decoder; at integration the caller passes {@code update.presentFields()} or equivalent). Each
   * present key overwrites the array element at {@link #arrayIndexForPreConwayUpdateKey}; unchanged
   * elements keep their exact original bytes. The decentralisation constant {@code d} (key 12) is
   * routed to {@link PreConwayUpdateResult#decentralisationParam()} instead of the array; keys 13
   * and 15 (not served) are dropped.
   */
  public static PreConwayUpdateResult applyPreConwayUpdate(
      byte[] pparamsArray, Map<Integer, byte[]> presentFields) {
    List<byte[]> fields = decodeArrayItems(pparamsArray);
    byte[] decentralisation = null;
    for (Map.Entry<Integer, byte[]> entry : presentFields.entrySet()) {
      int key = entry.getKey();
      byte[] value = entry.getValue();
      if (key == PRECONWAY_DECENTRALISATION_KEY) {
        decentralisation = value; // d — surfaced for T5.4-F, never written to the array
        continue;
      }
      int idx = arrayIndexForPreConwayUpdateKey(key);
      if (idx >= 0 && idx < fields.size()) {
        fields.set(idx, value);
      }
      // keys 13 (extraEntropy), 15 (minUTxOValue) and out-of-range map to -1: intentionally
      // dropped.
    }
    return new PreConwayUpdateResult(encodeArray(fields), Optional.ofNullable(decentralisation));
  }

  /**
   * The protocol version currently in the served PParams array (idx 12, {@code [major, minor]}).
   */
  public static ProtocolVersion protocolVersionOf(byte[] pparamsArray) {
    CborReader r = new CborReader(MemorySegment.ofArray(pparamsArray));
    r.readArrayHeader();
    for (int i = 0; i < PROTOCOL_VERSION_INDEX; i++) {
      r.skipValue();
    }
    r.readArrayHeader(); // protocol_version = [major, minor]
    return new ProtocolVersion(r.readUInt(), r.readUInt());
  }

  /**
   * Replace the protocol version (idx 12) — the effect of enacting a {@code HardForkInitiation}.
   */
  public static byte[] applyHardFork(byte[] pparamsArray, ProtocolVersion version) {
    List<byte[]> fields = decodeArrayItems(pparamsArray);
    if (fields.size() <= PROTOCOL_VERSION_INDEX) {
      throw new IllegalStateException(
          "pparams array has no protocolVersion field (only " + fields.size() + " fields)");
    }
    fields.set(
        PROTOCOL_VERSION_INDEX,
        new CborWriter()
            .writeArrayHeader(2)
            .writeUInt(version.major())
            .writeUInt(version.minor())
            .toByteArray());
    return encodeArray(fields);
  }

  /** Decode a definite/indefinite CBOR array into its elements' verbatim bytes. */
  private static List<byte[]> decodeArrayItems(byte[] array) {
    CborReader r = new CborReader(MemorySegment.ofArray(array));
    long n = r.readArrayHeader();
    boolean indefinite = n < 0;
    List<byte[]> items = new ArrayList<>(indefinite ? 32 : (int) n);
    for (long i = 0; indefinite ? !r.tryReadBreak() : i < n; i++) {
      items.add(raw(r.readRawItem()));
    }
    return items;
  }

  /** Re-encode the elements as a definite-length CBOR array. */
  private static byte[] encodeArray(List<byte[]> items) {
    CborWriter w = new CborWriter().writeArrayHeader(items.size());
    for (byte[] item : items) {
      w.writeEncoded(item);
    }
    return w.toByteArray();
  }

  private static byte[] raw(MemorySegment seg) {
    return seg.toArray(ValueLayout.JAVA_BYTE);
  }
}
