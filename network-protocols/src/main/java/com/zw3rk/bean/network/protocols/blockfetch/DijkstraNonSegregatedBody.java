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
package com.zw3rk.bean.network.protocols.blockfetch;

import com.zw3rk.bean.cbor.CborReader;
import com.zw3rk.bean.cbor.CborWriter;
import com.zw3rk.bean.crypto.Blake2b;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.atomic.LongAdder;

/**
 * The one canonical serializer + {@code block_body_hash} for a CIP-176 <b>non-segregated</b>
 * Dijkstra ranking-block body — shared by the <b>produce</b> path (the forge assembles it) and the
 * <b>verify</b> path ({@link BlockView} recomputes it), so the two <em>always agree</em>.
 *
 * <pre>
 *   block_body = [ invalid_transactions : invalid_transactions / nil
 *                , transactions         : [* transaction]
 *                , leios_certificate    : leios_certificate / nil
 *                , peras_certificate    : peras_certificate / nil ]
 * </pre>
 *
 * <h2>Two conventions for the {@code transactions} array framing — and why this is a switch</h2>
 *
 * <p>The block body's {@code transactions} field can be CBOR-encoded two ways, and they hash
 * differently:
 *
 * <ul>
 *   <li><b>{@link Framing#DEFINITE}</b> — a definite-length array ({@code 0x99 <hi> <lo>} for 330
 *       txs). For magic-164 block 67555 (330 transactions) this yields a <b>66007</b>-byte preimage
 *       hashing to {@code 18246303…c47} — the value that block's header actually commits, and the
 *       framing the <b>progressing</b> chain (top block 67776, built on 67555) accepts.
 *   <li><b>{@link Framing#ENCODE_SEQ}</b> — cardano-ledger's {@code encodeSeq} ({@code
 *       variableListLenEncoding}, {@code lengthThreshold = 23}): a <em>definite</em> array for ≤ 23
 *       transactions, else an <em>indefinite</em> array ({@code 0x9f … 0xff}). For 330 txs this is
 *       indefinite — a <b>66006</b>-byte preimage hashing to {@code 510373…f5}.
 * </ul>
 *
 * <p>The two differ by exactly <b>one byte</b>: definite {@code 0x99 01 4a} (3 bytes) vs indefinite
 * {@code 0x9f} + break {@code 0xff} (2 bytes), for a &gt;23-tx block.
 *
 * <p><b>The convention is genuinely MIXED on the live chain — so VERIFY is ACCEPT-EITHER.</b> The
 * magic-164 chain carries <em>both</em> conventions at once: bean forges <b>definite</b>-committed
 * blocks, while the Haskell node forges <b>indefinite</b>-committed ones (its {@code
 * encodeSeq}/verbatim {@code MemoBytes} rule — {@code Dijkstra/BlockBody/Internal.hs}). A single
 * fixed framing therefore <em>cannot</em> verify the whole chain: canonicalising every wire body to
 * definite accepts bean's blocks (and definite-committed blocks reframed indefinite on the wire,
 * e.g. block 67555 → {@code 18246303…}) but rejects an indefinite-committed block whose header
 * commits the verbatim hash (e.g. block 66035 → {@code 510373…}), which definite canonicalisation
 * can never reproduce.
 *
 * <p>{@link #bodyHashMatches} is the DEFAULT verify: the committed header hash is valid iff it
 * equals {@code Blake2b256} of EITHER the <b>verbatim</b> received body OR the
 * <b>definite-rewritten</b> body — mirroring ouroboros-consensus {@code 93a137b61} (nfrisby's
 * {@code LeiosWibble}: hash verbatim first; only on a mismatch apply {@code makeTxSeqDefinite} and
 * retry; accept if either matches). {@link Framing#DEFINITE}/{@link Framing#ENCODE_SEQ} remain as
 * single-mode <em>tighteners</em> for after the cross-implementation convention converges; until
 * then verify stays accept-either so bean follows a mixed chain.
 *
 * <p><b>Security:</b> the two framings encode the <em>identical</em> transactions — accept-either
 * tolerates only the CBOR array-length convention, never differing tx content. The committed hash
 * still pins the tx content under exactly one framing; a body carrying different transactions
 * matches neither and is rejected (see {@code genuinelyInvalidBodyIsStillRejected}).
 *
 * <p><b>Default {@link #FRAMING}: {@link Framing#DEFINITE}</b> — the <em>produce</em>/serve framing
 * (bean's forge). It is not a verify decision (verify is accept-either); it only fixes how bean
 * emits and heals a body: {@link #bodyMatchingCommitment} preserves an indefinite-committed body
 * verbatim (never breaks 66035's class) and heals a definite-committed body reframed indefinite
 * back to definite (67555's class), so a forwarded body always hashes to its header.
 *
 * <p>{@link #canonicalize(byte[])} re-serialises an on-wire body's {@code transactions} array to
 * {@link #FRAMING}, splicing every other field and each transaction in <b>verbatim</b> (a phase-2
 * transaction may carry non-canonical interior CBOR that must hash exactly).
 *
 * <p>Contrast the Alonzo→Conway and segregated Leios ranking block, which commit {@code Blake2b256(
 * ‖ Blake2b256(segmentᵢ) )} over separate witness segments — a different construction ({@link
 * BlockView#computedBodyHash()} branches on the shape).
 *
 * <p><b>Heal telemetry (w35-readiness action 3).</b> prototype-2026w35 removed the on-arrival
 * repair this heal mirrors upstream ({@code ouroboros-consensus} {@code 37ebad8}, "Undo the
 * LeiosWibble"), so bean is now more lenient than the network it talks to. Both call sites that
 * accept/emit the healed (definite-rewrite) framing — {@link #bodyHashMatches} (ingress) and {@link
 * #bodyMatchingCommitment} (egress, via {@link BlockView#canonicalBareBlock}) — tick {@link
 * #healFiredCount()} and log one INFO line through {@link #recordHeal} whenever the heal actually
 * fires, so an operator can tell whether the class is still live post-rollout. Telemetry only: it
 * never changes which bodies are accepted, rejected, or served.
 *
 * <p>Reference: {@code lode/research/dijkstra/nonsegregated-bodyhash.md}.
 */
public final class DijkstraNonSegregatedBody {

  private DijkstraNonSegregatedBody() {}

  private static final System.Logger LOG =
      System.getLogger(DijkstraNonSegregatedBody.class.getName());

  /**
   * How many times the definite-rewrite heal has fired (process-wide) — i.e. a received body did
   * NOT hash to its committed framing verbatim, but the {@link Framing#DEFINITE} rewrite did. See
   * {@link #recordHeal}. w35-readiness action 3: upstream removed the on-arrival "LeiosWibble"
   * repair this heal mirrors ({@code ouroboros-consensus} {@code 37ebad8}, "Undo the LeiosWibble"),
   * so bean is now more lenient than the network — this counter is how an operator learns whether
   * the heal ever fires post-rollout. Telemetry only: never consulted by {@link #bodyHashMatches}
   * or {@link #bodyMatchingCommitment} to decide anything.
   */
  private static final LongAdder HEAL_FIRED = new LongAdder();

  /** Process-wide count of {@link #recordHeal} firings so far. Exposed for tests/telemetry. */
  public static long healFiredCount() {
    return HEAL_FIRED.sum();
  }

  /**
   * Record one heal firing: {@code site} names the call site ({@code "verify"} for the ingress
   * accept-either check in {@link #bodyHashMatches}, {@code "serve"} for the egress rewrite in
   * {@link #bodyMatchingCommitment}), {@code committedHash} is the header's {@code block_body_hash}
   * the healed body now matches. One counter tick, one INFO line — never a WARNING/ERROR, since the
   * heal is (by design) a successful, expected accept, not a fault.
   */
  private static void recordHeal(String site, byte[] committedHash) {
    HEAL_FIRED.increment();
    LOG.log(
        System.Logger.Level.INFO,
        "LEIOS NONSEG BODY HEAL ("
            + site
            + "): a received body did not hash to its committed framing verbatim; the"
            + " definite-tx-array rewrite matched block_body_hash="
            + HexFormat.of().formatHex(committedHash)
            + " (see DijkstraNonSegregatedBody javadoc — the w34/w35 mixed-convention class)");
  }

  /**
   * The number of top-level fields in a {@code prototype-2026w35} non-segregated {@code block_body}
   * array — {@code [invalid_transactions/nil, [* transaction], leios_certificate/nil,
   * peras_certificate/nil]}.
   */
  public static final int BODY_FIELDS = 4;

  /**
   * The number of top-level fields in a {@code prototype-2026w36} {@code block_body} — {@code [[*
   * block_transaction], leios_certificate/nil, peras_certificate/nil]}. {@code
   * invalid_transactions} is gone: its information now rides on each transaction as a trailing
   * {@code bool} (cardano-ledger {@code 1587f21a7d1306dc590c2749a5c66232ef66aad0}, {@code
   * eras/dijkstra/impl/cddl/data/dijkstra.cddl:109-113}).
   *
   * <p>The hash MECHANISM is unchanged — {@code Blake2b256} over the flat body bytes — but the
   * preimage's shape is not, so every routine here reads the arity it was handed and splices the
   * matching field list. The two arities cannot be confused with one another, which is why no
   * configured generation is consulted anywhere in this class.
   */
  public static final int W36_BODY_FIELDS = 3;

  /** CBOR null (0xF6) — a {@code StrictMaybe} that is {@code Nothing} / an absent field. */
  private static final byte CBOR_NULL = (byte) 0xF6;

  /** How the {@code transactions} array is framed in the {@code block_body_hash} preimage. */
  public enum Framing {
    /**
     * Always a definite-length array. bean's forge; the framing the live magic-164 chain accepts.
     */
    DEFINITE,
    /**
     * cardano-ledger {@code encodeSeq} / {@code variableListLenEncoding}: definite for ≤ {@link
     * #ENCODE_SEQ_DEFINITE_MAX} transactions, else indefinite ({@code 0x9f … 0xff}).
     */
    ENCODE_SEQ
  }

  /** {@code encodeSeq}'s definite/indefinite threshold ({@code lengthThreshold = 23} upstream). */
  public static final int ENCODE_SEQ_DEFINITE_MAX = 23;

  /**
   * THE convention switch — both produce and verify route through it, so they can never disagree.
   *
   * <p><b>Default {@link Framing#DEFINITE}</b>: current-network-empirical (unsticks a bean producer
   * on the live magic-164 chain — block 67555's {@code 18246303} header). This is NOT asserted
   * spec-correct; the non-segregated Dijkstra body-hash is under active cross-implementation
   * resolution. Flip this ONE constant (and re-baseline goldens) to align bean when the coordinated
   * convention lands.
   */
  public static final Framing FRAMING = Framing.DEFINITE;

  /**
   * The pure framing decision (package-visible for testing both switch positions without mutating
   * the global {@link #FRAMING}): {@link Framing#DEFINITE} is never indefinite; {@link
   * Framing#ENCODE_SEQ} is indefinite exactly when {@code txCount} exceeds {@link
   * #ENCODE_SEQ_DEFINITE_MAX}.
   */
  static boolean usesIndefiniteTxArray(Framing framing, int txCount) {
    return switch (framing) {
      case DEFINITE -> false;
      case ENCODE_SEQ -> txCount > ENCODE_SEQ_DEFINITE_MAX;
    };
  }

  /**
   * Serialise the canonical (hash-committed) {@code block_body} from its parts using the default
   * {@link #FRAMING} (definite) — THE produce path's body serializer and the byte layout bean's
   * forge commits the {@code block_body_hash} over.
   */
  public static byte[] serialize(
      Optional<byte[]> invalidTransactions,
      List<byte[]> transactions,
      Optional<byte[]> leiosCertificate,
      Optional<byte[]> perasCertificate) {
    return serialize(
        FRAMING, invalidTransactions, transactions, leiosCertificate, perasCertificate);
  }

  /**
   * Serialise the {@code block_body} from its parts with an <b>explicit</b> {@code framing} — a
   * 4-field array whose {@code transactions} field is framed per {@code framing}. Each part is
   * spliced in verbatim (no re-encode). An empty {@link Optional} encodes the field as CBOR {@code
   * null}. The explicit framing lets the accept-either verify compute the {@link Framing#DEFINITE}
   * candidate independently of the global {@link #FRAMING} switch.
   */
  public static byte[] serialize(
      Framing framing,
      Optional<byte[]> invalidTransactions,
      List<byte[]> transactions,
      Optional<byte[]> leiosCertificate,
      Optional<byte[]> perasCertificate) {
    CborWriter w = new CborWriter().writeArrayHeader(BODY_FIELDS);
    writeStrictMaybe(w, invalidTransactions);
    writeTransactions(framing, w, transactions);
    writeStrictMaybe(w, leiosCertificate);
    writeStrictMaybe(w, perasCertificate);
    return w.toByteArray();
  }

  /**
   * Serialise a {@code prototype-2026w36} {@code block_body} — {@code [[* block_transaction],
   * leios_certificate/nil, peras_certificate/nil]} — using the default {@link #FRAMING}. Each
   * {@code block_transaction} already carries its own trailing {@code is_valid}, so there is no
   * {@code invalid_transactions} field to write; passing one would be a w35 body.
   */
  public static byte[] serializeW36(
      List<byte[]> transactions,
      Optional<byte[]> leiosCertificate,
      Optional<byte[]> perasCertificate) {
    return serializeW36(FRAMING, transactions, leiosCertificate, perasCertificate);
  }

  /**
   * {@link #serializeW36(List, Optional, Optional)} with an explicit {@code transactions} framing.
   */
  public static byte[] serializeW36(
      Framing framing,
      List<byte[]> transactions,
      Optional<byte[]> leiosCertificate,
      Optional<byte[]> perasCertificate) {
    CborWriter w = new CborWriter().writeArrayHeader(W36_BODY_FIELDS);
    writeTransactions(framing, w, transactions);
    writeStrictMaybe(w, leiosCertificate);
    writeStrictMaybe(w, perasCertificate);
    return w.toByteArray();
  }

  /** Write the {@code transactions} array with the {@code framing}-selected length framing. */
  private static void writeTransactions(Framing framing, CborWriter w, List<byte[]> transactions) {
    if (usesIndefiniteTxArray(framing, transactions.size())) {
      w.beginIndefiniteArray();
      for (byte[] tx : transactions) {
        w.writeEncoded(tx);
      }
      w.writeBreak();
    } else {
      w.writeArrayHeader(transactions.size());
      for (byte[] tx : transactions) {
        w.writeEncoded(tx);
      }
    }
  }

  /**
   * Re-serialise an on-wire {@code block_body}'s {@code transactions} array to the default {@link
   * #FRAMING} (definite), preserving every other field and each transaction verbatim. See {@link
   * #canonicalize(Framing, byte[])}.
   */
  public static byte[] canonicalize(byte[] wireBody) {
    return canonicalize(FRAMING, wireBody);
  }

  /**
   * Re-serialise an on-wire {@code block_body} into a hash preimage with the {@code transactions}
   * array re-framed to {@code framing} (whatever framing the wire used), all other fields and every
   * transaction preserved verbatim. Returns the input unchanged (fail-closed) if the bytes are not
   * the 4-field non-segregated shape, so an unrecognised body is never silently normalised into a
   * plausible-but-wrong preimage — it will simply fail the hash check.
   */
  public static byte[] canonicalize(Framing framing, byte[] wireBody) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(wireBody));
      long fields = r.readArrayHeader();
      if (fields != BODY_FIELDS && fields != W36_BODY_FIELDS) {
        // Neither generation's shape (including an indefinite outer array, which carries no arity
        // at all and so cannot select a grammar) — hash verbatim, fail closed. The body then simply
        // fails its hash check instead of being normalised into a plausible-but-wrong preimage.
        return wireBody;
      }
      if (fields == W36_BODY_FIELDS) {
        List<byte[]> txs = readTransactions(r);
        Optional<byte[]> leios = readStrictMaybe(r);
        Optional<byte[]> peras = readStrictMaybe(r);
        return serializeW36(framing, txs, leios, peras);
      }
      Optional<byte[]> invalid = readStrictMaybe(r);
      List<byte[]> txs = readTransactions(r);
      Optional<byte[]> leios = readStrictMaybe(r);
      Optional<byte[]> peras = readStrictMaybe(r);
      return serialize(framing, invalid, txs, leios, peras);
    } catch (RuntimeException malformed) {
      // A body whose arity matches a grammar but whose fields do not — hash verbatim, exactly as
      // for an unrecognised arity. This is a hash preimage, not a validator: the caller's job is to
      // compare it with the header's commitment, and an exception here would turn a clean
      // "block_body_hash mismatch" rejection into a fetch-path failure.
      return wireBody;
    }
  }

  /**
   * The default-{@link #FRAMING} (definite) {@code block_body_hash} for a non-segregated Dijkstra
   * body: {@code Blake2b256(canonicalize(wireBody))}. This is the produce/serve framing's hash and
   * the {@link Framing#DEFINITE} candidate of {@link #bodyHashMatches}; it is NOT a verify verdict
   * on its own (verify is accept-either — see {@link #bodyHashMatches}).
   */
  public static byte[] bodyHash(byte[] wireBody) {
    return Blake2b.hash256(canonicalize(wireBody));
  }

  /**
   * ACCEPT-EITHER body-hash verify (the DEFAULT for an incoming non-segregated Dijkstra body) — the
   * committed header {@code block_body_hash} is valid iff it equals {@code Blake2b256} of EITHER
   *
   * <ul>
   *   <li>(a) the <b>verbatim</b> received body — the as-received framing; an indefinite tx array
   *       is the Haskell node's {@code encodeSeq} form (block 66035's class), OR
   *   <li>(b) the <b>definite-rewritten</b> body — the tx array re-framed definite; bean's forge
   *       framing, and the healing target for a definite-committed body whose wire tx-seq was
   *       reframed indefinite (block 67555's class).
   * </ul>
   *
   * <p>Verbatim is tried FIRST — mirroring ouroboros-consensus {@code 93a137b61} (nfrisby): the
   * normal decode accepts a verbatim-matching body; only a verbatim MISMATCH triggers {@code
   * makeTxSeqDefinite}'s rewrite-and-retry. The definite candidate is computed with an explicit
   * {@link Framing#DEFINITE} so accept-either is stable even if {@link #FRAMING} is later flipped
   * to a single-mode tightener.
   *
   * <p><b>Security:</b> (a) and (b) encode the identical transactions, so accept-either tolerates
   * only the CBOR array-length convention, never differing tx content — a body with different
   * transactions matches neither and is rejected.
   */
  public static boolean bodyHashMatches(byte[] wireBody, byte[] committedHash) {
    if (Arrays.equals(Blake2b.hash256(wireBody), committedHash)) {
      return true; // (a) verbatim — as received (possibly indefinite)
    }
    byte[] definite = canonicalize(Framing.DEFINITE, wireBody);
    // Only meaningful if canonicalisation actually changed the framing; a byte-identical result is
    // already covered by the verbatim check above (and an unrecognised shape returns the input).
    boolean healed =
        !Arrays.equals(definite, wireBody)
            && Arrays.equals(Blake2b.hash256(definite), committedHash); // (b) definite-rewrite
    if (healed) {
      // Telemetry only (w35-readiness action 3) — does not change the accept verdict above.
      recordHeal("verify", committedHash);
    }
    return healed;
  }

  /**
   * The two facts upstream checks beside the body hash. {@code blockMatchesHeader}
   * (ouroboros-consensus {@code 840e789b} {@code Shelley/Ledger/Block.hs:224-236}) requires the
   * header cert bit to equal the body's certificate, and {@code not (bodyContainsCert &&
   * bodyContainsTxs)}. The body hash does not cover either claim. The comment there: "A CertRB
   * carries a certificate instead of transactions, never both."
   *
   * @param certificate the body carries a Leios certificate
   * @param transactions the body's transaction list is non-empty
   */
  public record LeiosEnvelope(boolean certificate, boolean transactions) {}

  /**
   * Certificate and transaction facts for a non-segregated body. Empty when {@code wireBody} is not
   * a 3-field (w36) or 4-field (w35) body, or those fields do not parse. A certificate of CBOR nil
   * or the legacy empty array is absent, matching {@code DijkstraBlock.strictMaybe}, so a peer that
   * still emits {@code []} is not a CertRB.
   */
  public static Optional<LeiosEnvelope> leiosEnvelope(byte[] wireBody) {
    try {
      CborReader r = new CborReader(MemorySegment.ofArray(wireBody));
      long fields = r.readArrayHeader();
      if (fields != BODY_FIELDS && fields != W36_BODY_FIELDS) {
        return Optional.empty();
      }
      if (fields == BODY_FIELDS) {
        readStrictMaybe(r);
      }
      boolean transactions = !readTransactions(r).isEmpty();
      boolean certificate = certificatePresent(readStrictMaybe(r).orElse(null));
      return Optional.of(new LeiosEnvelope(certificate, transactions));
    } catch (RuntimeException malformed) {
      return Optional.empty();
    }
  }

  /**
   * Whether {@code item} is a present Leios certificate. Nil and the one-byte empty array are
   * absent.
   */
  static boolean certificatePresent(byte[] item) {
    return item != null && !(item.length == 1 && (item[0] == CBOR_NULL || item[0] == (byte) 0x80));
  }

  /** True when {@code cbor} is an array that contains at least one element. */
  static boolean nonEmptyArray(byte[] cbor) {
    CborReader r = new CborReader(MemorySegment.ofArray(cbor));
    long n = r.readArrayHeader();
    if (n == 0) {
      return false;
    }
    if (n > 0) {
      return true;
    }
    return !r.tryReadBreak();
  }

  /**
   * SERVE/STORE counterpart to {@link #bodyHashMatches}: return the {@code block_body} framing that
   * hashes to the committed header hash so a forwarded/stored body always matches its header —
   *
   * <ul>
   *   <li><b>verbatim</b> if the received bytes already match — do NOT rewrite (that would break an
   *       indefinite-committed block like 66035, the very block we just accepted);
   *   <li>the <b>definite-rewrite</b> if THAT matches — heal a definite-committed body whose wire
   *       tx-seq was reframed indefinite (like 67555) back to the framing its header committed;
   *   <li>the <b>verbatim</b> bytes unchanged otherwise — fail-closed: neither framing reconciles,
   *       so a downstream verifier rejects it and bean never fabricates a plausible-but-wrong body.
   * </ul>
   *
   * <p>Exactly nfrisby's {@code LeiosWibble} shape: only the genuine mishapen candidate is
   * rewritten to definite; every already-matching block (and every unreconcilable one) is left
   * untouched, and the header — the block's identity — is never modified.
   */
  public static byte[] bodyMatchingCommitment(byte[] wireBody, byte[] committedHash) {
    byte[] committed = committedFraming(wireBody, committedHash);
    if (committed != wireBody) {
      // Telemetry only (w35-readiness action 3) — does not change which bytes are returned.
      recordHeal("serve", committedHash);
    }
    return committed;
  }

  /**
   * D-BSIZE: the length of {@link #bodyMatchingCommitment} — the size of the body bytes the header
   * committed, which is what upstream's BBODY compares with the declared {@code block_body_size}.
   * Upstream measures and hashes the same memoized bytes ({@code blockBodySize} and {@code
   * hashBlockBody}, cardano-ledger {@code d93c6546} {@code
   * Dijkstra/BlockBody/Internal.hs:118-119}), so for a body committed verbatim this is the received
   * length; for a body only the definite rewrite reconciles (67555's class) it is the rewrite's
   * length, which is what upstream measured while its {@code LeiosWibble} repair fed the ledger the
   * rewritten bytes. Unlike {@link #bodyMatchingCommitment} it records no heal: measuring is not
   * serving.
   */
  public static int committedBodyLength(byte[] wireBody, byte[] committedHash) {
    return committedFraming(wireBody, committedHash).length;
  }

  /**
   * The framing {@code committedHash} commits: {@code wireBody} itself when it matches verbatim
   * (66035's class — never rewritten), the definite rewrite when only that matches (67555's class),
   * else {@code wireBody} unchanged (fail closed: neither reconciles). Side-effect free.
   */
  private static byte[] committedFraming(byte[] wireBody, byte[] committedHash) {
    if (Arrays.equals(Blake2b.hash256(wireBody), committedHash)) {
      return wireBody;
    }
    byte[] definite = canonicalize(Framing.DEFINITE, wireBody);
    if (!Arrays.equals(definite, wireBody)
        && Arrays.equals(Blake2b.hash256(definite), committedHash)) {
      return definite;
    }
    return wireBody;
  }

  /**
   * Read a {@code transactions} array (definite or indefinite) as a list of raw transaction bytes.
   */
  private static List<byte[]> readTransactions(CborReader r) {
    long count = r.readArrayHeader();
    List<byte[]> txs = new ArrayList<>();
    if (count == -1) { // indefinite: 0x9f … 0xff
      while (!r.tryReadBreak()) {
        txs.add(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
      }
    } else {
      for (long i = 0; i < count; i++) {
        txs.add(r.readRawItem().toArray(ValueLayout.JAVA_BYTE));
      }
    }
    return txs;
  }

  /**
   * Read a {@code StrictMaybe}: CBOR {@code null} (0xF6) → {@link Optional#empty()}; any other item
   * → its raw CBOR bytes (read whole so a multi-byte present value is preserved).
   */
  private static Optional<byte[]> readStrictMaybe(CborReader r) {
    byte[] item = r.readRawItem().toArray(ValueLayout.JAVA_BYTE);
    if (item.length == 1 && item[0] == CBOR_NULL) {
      return Optional.empty();
    }
    return Optional.of(item);
  }

  /** Write a {@code StrictMaybe}: empty → CBOR {@code null}; present → its raw bytes verbatim. */
  private static void writeStrictMaybe(CborWriter w, Optional<byte[]> field) {
    if (field.isEmpty()) {
      w.writeNull();
    } else {
      w.writeEncoded(field.get());
    }
  }
}
