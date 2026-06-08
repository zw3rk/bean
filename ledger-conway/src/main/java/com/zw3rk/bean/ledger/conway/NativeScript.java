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
import com.zw3rk.bean.crypto.Blake2b;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;

/**
 * A Conway native (timelock/multisig) script — the phase-1 scripts that the
 * ledger evaluates directly (Plutus scripts are phase-2, deferred). Per
 * conway.cddl {@code native_script}:
 *
 * <pre>
 *   script_pubkey      = (0, addr_keyhash)
 *   script_all         = (1, [* native_script])
 *   script_any         = (2, [* native_script])
 *   script_n_of_k      = (3, n, [* native_script])
 *   invalid_before     = (4, slot)   ; requires tx validity start &gt;= slot
 *   invalid_hereafter  = (5, slot)   ; requires tx validity end   &lt;= slot
 * </pre>
 *
 * <p>The script hash (its address credential) is {@code Blake2b-224(0x00 ‖
 * scriptCbor)} — the {@code 0x00} tag distinguishes native scripts from the
 * Plutus language versions (verified against cardano-ledger {@code hashScript}).
 */
public sealed interface NativeScript {

  record Signature(byte[] keyHash) implements NativeScript {}

  record All(List<NativeScript> scripts) implements NativeScript {}

  record Any(List<NativeScript> scripts) implements NativeScript {}

  record MOf(int required, List<NativeScript> scripts) implements NativeScript {}

  record InvalidBefore(long slot) implements NativeScript {}

  record InvalidHereafter(long slot) implements NativeScript {}

  /**
   * Whether this script is satisfied by the given set of signer key-hashes
   * (hex-encoded) and the transaction's validity interval. A timelock requires
   * the corresponding interval bound to be present and tight enough; an absent
   * bound cannot satisfy it (cardano-ledger {@code evalTimelock}).
   */
  default boolean satisfied(
      Set<String> signerKeyHashHex, OptionalLong validityStart, OptionalLong validityEnd) {
    return switch (this) {
      case Signature s -> signerKeyHashHex.contains(HexFormat.of().formatHex(s.keyHash()));
      case All a -> a.scripts().stream().allMatch(x -> x.satisfied(signerKeyHashHex, validityStart, validityEnd));
      case Any a -> a.scripts().stream().anyMatch(x -> x.satisfied(signerKeyHashHex, validityStart, validityEnd));
      case MOf m ->
          m.scripts().stream().filter(x -> x.satisfied(signerKeyHashHex, validityStart, validityEnd)).count()
              >= m.required();
      // invalid_before slot: tx is invalid before `slot`, so its start must be >= slot.
      case InvalidBefore b -> validityStart.isPresent() && b.slot() <= validityStart.getAsLong();
      // invalid_hereafter slot: tx is invalid at/after `slot`, so its end must be <= slot.
      case InvalidHereafter h -> validityEnd.isPresent() && validityEnd.getAsLong() <= h.slot();
    };
  }

  /** The native-script hash (address credential): {@code Blake2b-224(0x00 ‖ scriptCbor)}. */
  static byte[] hashOf(byte[] scriptCbor) {
    byte[] tagged = new byte[scriptCbor.length + 1];
    tagged[0] = 0x00; // native-script language tag
    System.arraycopy(scriptCbor, 0, tagged, 1, scriptCbor.length);
    return Blake2b.hash224(tagged);
  }

  /** Decode a native script from its CBOR {@code [tag, ...]} array. */
  static NativeScript decode(byte[] scriptCbor) {
    return decode(new CborReader(MemorySegment.ofArray(scriptCbor)));
  }

  /** Decode a native script from a reader positioned at its {@code [tag, ...]} array. */
  static NativeScript decode(CborReader r) {
    r.readArrayHeader();
    int tag = (int) r.readUInt();
    return switch (tag) {
      case 0 -> new Signature(r.readByteString().toArray(ValueLayout.JAVA_BYTE));
      case 1 -> new All(decodeList(r));
      case 2 -> new Any(decodeList(r));
      case 3 -> {
        int required = (int) r.readUInt();
        List<NativeScript> scripts = decodeList(r);
        // Reject a threshold outside [0, #scripts]: a negative n would be trivially satisfied
        // (count >= n always holds), an oversized n never (LOW review finding).
        if (required < 0 || required > scripts.size()) {
          throw new IllegalStateException(
              "native_script n_of_k: required " + required + " out of [0, " + scripts.size() + "]");
        }
        yield new MOf(required, scripts);
      }
      case 4 -> new InvalidBefore(r.readUInt());
      case 5 -> new InvalidHereafter(r.readUInt());
      default -> throw new IllegalStateException("unknown native_script tag " + tag);
    };
  }

  private static List<NativeScript> decodeList(CborReader r) {
    if (r.peekMajorType() == 6) {
      r.readTag(); // tolerate an optional set tag (258)
    }
    List<NativeScript> scripts = new ArrayList<>();
    long n = r.readArrayHeader();
    if (n < 0) {
      while (!r.tryReadBreak()) {
        scripts.add(decode(r));
      }
    } else {
      for (long i = 0; i < n; i++) {
        scripts.add(decode(r));
      }
    }
    return scripts;
  }
}
