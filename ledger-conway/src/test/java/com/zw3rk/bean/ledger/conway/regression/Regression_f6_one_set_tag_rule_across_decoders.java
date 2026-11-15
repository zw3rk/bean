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

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.ledger.conway.ConwayTx;
import com.zw3rk.bean.ledger.conway.DelegationCerts;
import com.zw3rk.bean.ledger.conway.Governance;
import java.util.Arrays;
import java.util.List;
import java.util.function.Consumer;
import org.junit.jupiter.api.Test;

/**
 * Regression for <b>finding F6</b> — one set-tag rule, applied by <em>every</em> Conway decoder
 * that reads a {@code set<…>} off the wire, because there is now one combinator
 * ({@code ConwayCbor.forEachSetItem}) rather than a per-decoder copy of the same two lines.
 *
 * <p>{@link Regression_ar2_23_governance_set_tag_258} pins the rule itself — the tag is optional,
 * but a tag other than 258 fails the decode ({@code allowTag setTag}, cardano-ledger-binary {@code
 * Decoding/Decoder.hs:1357-1364}) — and it was written because one decoder's private copy of the
 * iterator swallowed <em>any</em> tag, so bean admitted governance transactions the node rejects at
 * deserialisation. That was a <b>duplication</b> bug: the fix had been applied to the other fifteen
 * sites a release earlier and simply never reached the copy.
 *
 * <p>This file guards the property that makes the class extinct rather than the instance: the four
 * decoders reachable from a wire transaction body — {@code transaction_body} inputs (key 0),
 * {@code witness_set} vkey witnesses (key 0), {@code proposal_procedures} (key 20) and {@code
 * certificates} (key 4) — must all answer the same three inputs the same way. They can only drift
 * apart again by re-introducing a second copy of the iterator.
 *
 * <p><b>Teeth:</b> change {@code ConwayCbor.forEachSetItem} to consume the tag with {@code
 * r.readTag()} instead of {@code requireSetTag258(r)} and every negative below stops failing; drop
 * the {@code peekMajorType() == 6} guard and every positive-with-tag case starts failing.
 */
final class Regression_f6_one_set_tag_rule_across_decoders {

  /** Each wire decoder, as "feed me a body whose set carries this tag (or none)". */
  private static List<Decoder> decoders() {
    return List.of(
        new Decoder("transaction_body inputs (key 0)", b -> ConwayTx.decodeBody(bodyInputs(b))),
        new Decoder("witness_set vkeywitness (key 0)", b -> ConwayTx.decodeWitnessSet(vkeys(b))),
        new Decoder("proposal_procedures (key 20)", b -> Governance.fromTxBody(proposals(b))),
        new Decoder("certificates (key 4)", b -> DelegationCerts.fromTxBody(certificates(b))));
  }

  // ---- (−) a tag other than 258 fails the decode, in every decoder -----------

  @Test
  void everyWireSetDecoderRejectsANonSetTag() {
    for (Decoder d : decoders()) {
      // 259 is a real IANA tag ("map/dict"), so this is a well-formed item the node still refuses.
      assertThrows(
          IllegalStateException.class,
          () -> d.decode(SetTag.other(259)),
          d.what + " must reject a set tag other than 258");
    }
  }

  // ---- (+) 258, and no tag at all, both decode -------------------------------

  @Test
  void everyWireSetDecoderAcceptsTag258AndNoTag() {
    for (Decoder d : decoders()) {
      assertDoesNotThrow(() -> d.decode(SetTag.SET_258), d.what + " must accept the set tag 258");
      assertDoesNotThrow(
          () -> d.decode(SetTag.NONE), d.what + " must accept a bare list (the tag is optional)");
    }
  }

  // ---- (+) the rule is the same rule, not four coincidences ------------------

  @Test
  void theFourDecodersAgreeOnEveryTag() {
    for (long tag : new long[] {0, 30, 121, 257, 259, 1000}) {
      List<Boolean> accepted =
          decoders().stream().map(d -> d.accepts(SetTag.other(tag))).distinct().toList();
      assertEquals(
          List.of(false),
          accepted,
          "tag " + tag + " must be rejected by every wire set decoder, uniformly");
    }
    assertEquals(
        List.of(true),
        decoders().stream().map(d -> d.accepts(SetTag.SET_258)).distinct().toList(),
        "tag 258 must be accepted by every wire set decoder, uniformly");
  }

  // ---- fixtures ---------------------------------------------------------------

  /** The tag (if any) written immediately before a {@code set<…>}'s array header. */
  private record SetTag(boolean present, long tag) {
    static final SetTag NONE = new SetTag(false, 0);
    static final SetTag SET_258 = new SetTag(true, 258);

    static SetTag other(long tag) {
      return new SetTag(true, tag);
    }

    CborWriter writeTo(CborWriter w) {
      return present ? w.writeTag(tag) : w;
    }
  }

  private static final class Decoder {
    private final String what;
    private final Consumer<SetTag> decode;

    Decoder(String what, Consumer<SetTag> decode) {
      this.what = what;
      this.decode = decode;
    }

    void decode(SetTag tag) {
      decode.accept(tag);
    }

    boolean accepts(SetTag tag) {
      try {
        decode.accept(tag);
        return true;
      } catch (RuntimeException rejected) {
        return false;
      }
    }
  }

  /** {@code transaction_body} = {0: set&lt;transaction_input&gt;, 1: [output], 2: fee}. */
  private static byte[] bodyInputs(SetTag tag) {
    CborWriter w = new CborWriter().writeMapHeader(3).writeUInt(0);
    return tag.writeTo(w)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0xA1))
        .writeUInt(0) // [tx_id, index]
        .writeUInt(1)
        .writeArrayHeader(1)
        .writeMapHeader(2)
        .writeUInt(0)
        .writeBytes(com.zw3rk.bean.testkit.TestAddresses.uniform(0x60))
        .writeUInt(1)
        .writeUInt(1_000_000L)
        .writeUInt(2)
        .writeUInt(170_000L)
        .toByteArray();
  }

  /** {@code witness_set} = {0: set&lt;vkeywitness&gt;}. */
  private static byte[] vkeys(SetTag tag) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(0);
    return tag.writeTo(w)
        .writeArrayHeader(1)
        .writeArrayHeader(2)
        .writeBytes(filled(32, 0x11))
        .writeBytes(filled(64, 0x22))
        .toByteArray();
  }

  /** {@code transaction_body} = {20: nonempty_oset&lt;proposal_procedure&gt;}. */
  private static byte[] proposals(SetTag tag) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(20);
    return tag.writeTo(w)
        .writeArrayHeader(1)
        .writeArrayHeader(4) // [deposit, reward_account, gov_action, anchor]
        .writeUInt(1_000_000L)
        .writeBytes(filled(29, 0xE0))
        .writeArrayHeader(1)
        .writeUInt(6) // gov_action = info_action
        .writeNull() // anchor / nil
        .toByteArray();
  }

  /** {@code transaction_body} = {4: nonempty_oset&lt;certificate&gt;} with one vote delegation. */
  private static byte[] certificates(SetTag tag) {
    CborWriter w = new CborWriter().writeMapHeader(1).writeUInt(4);
    return tag.writeTo(w)
        .writeArrayHeader(1)
        .writeArrayHeader(3) // (9, stake_credential, drep)
        .writeUInt(9)
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(filled(28, 0x51))
        .writeArrayHeader(2)
        .writeUInt(0)
        .writeBytes(filled(28, 0xD1))
        .toByteArray();
  }

  private static byte[] filled(int n, int b) {
    byte[] a = new byte[n];
    Arrays.fill(a, (byte) b);
    return a;
  }
}
