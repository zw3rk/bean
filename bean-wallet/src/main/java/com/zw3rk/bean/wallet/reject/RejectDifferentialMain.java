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
package com.zw3rk.bean.wallet.reject;

import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionClient;
import com.zw3rk.bean.network.protocols.localtxsubmission.LocalTxSubmissionMessage;
import com.zw3rk.bean.wallet.node.BeanConnection;
import java.nio.file.Path;
import java.util.HexFormat;

/**
 * The reject-side <b>differential</b> (HE-D6). Submits each {@link RejectVectors} manufactured-
 * invalid transaction to a stock {@code cardano-node}'s N2C {@code LocalTxSubmission} socket and
 * confirms the node <b>rejects</b> it — pinning bean's reject set to the reference node's, not
 * bean's opinion. A monitor soak only proves the accept side (bean accepts what the chain accepted);
 * this proves the reject side against the canonical implementation.
 *
 * <p>An {@code AcceptTx} for a manufactured-invalid tx is a fail-open differential gap and exits
 * non-zero. The node's {@code RejectTx} reason (the era {@code ApplyTxErr} CBOR) is printed so the
 * verdict class can be compared to the vector's expected {@code PredicateFailure}.
 *
 * <pre>{@code
 * gradle :bean-wallet:rejectDiff -PrejectArgs="--socket /path/to/node.socket --magic 2"
 * }</pre>
 *
 * Run on the host where the stock node's socket lives (e.g. darwin-3). Magic: Preview=2, Preprod=1,
 * Mainnet=764824073.
 */
public final class RejectDifferentialMain {

  private RejectDifferentialMain() {}

  public static void main(String[] args) throws Exception {
    Path socket = null;
    long magic = 2; // Preview
    for (int i = 0; i + 1 < args.length; i += 2) {
      switch (args[i]) {
        case "--socket" -> socket = Path.of(args[i + 1]);
        case "--magic" -> magic = Long.parseLong(args[i + 1]);
        default -> throw new IllegalArgumentException("unknown argument: " + args[i]);
      }
    }
    if (socket == null) {
      System.err.println(
          "usage: rejectDiff --socket <stock-node-n2c-socket> [--magic <n>]\n"
              + "  magic: Preview=2, Preprod=1, Mainnet=764824073");
      System.exit(2);
      return;
    }

    HexFormat hex = HexFormat.of();
    int ruleRejected = 0; // node returned MsgRejectTx (a ledger-rule verdict)
    int wireRejected = 0; // node tore down the channel (decode/wire refusal — still a rejection)
    int accepted = 0; // node accepted a manufactured-invalid tx (fail-open gap)
    System.out.printf("🚫 reject-differential vs stock node %s (magic %d)%n%n", socket, magic);
    for (RejectVectors.Vector v : RejectVectors.all()) {
      try (BeanConnection conn = BeanConnection.connect(socket, magic)) {
        LocalTxSubmissionMessage msg;
        try {
          msg = LocalTxSubmissionClient.submit(conn.submitChannel(), v.genTx());
        } catch (RuntimeException teardown) {
          // The node closed the LocalTxSubmission channel instead of returning a verdict: it
          // refused the tx at the wire/decode layer (a DecoderFailure on a malformed tx, e.g. an
          // invalid address header). That is still "the node rejects it" — bean's CBOR/address
          // decoder rejects the same bytes — just not a ledger-rule verdict. One wire-malformed
          // vector must not abort the whole differential, so classify and continue.
          wireRejected++;
          System.out.printf(
              "  ✓ %-28s rejected at the wire (node closed channel: %s)%n",
              v.name(), teardown.getMessage());
          continue;
        }
        LocalTxSubmissionClient.done(conn.submitChannel());
        if (msg instanceof LocalTxSubmissionMessage.RejectTx r) {
          ruleRejected++;
          System.out.printf(
              "  ✓ %-28s rejected (expected %s); node verdict=%s%n",
              v.name(), v.expectedNodeVerdict(), hex.formatHex(r.reason()));
        } else {
          accepted++;
          System.out.printf(
              "  ✗ %-28s ACCEPTED — fail-open differential gap (expected %s)%n",
              v.name(), v.expectedNodeVerdict());
        }
      }
    }

    int rejected = ruleRejected + wireRejected;
    System.out.printf(
        "%n%d/%d rejected by the node (%d rule-verdict, %d wire)%s%n",
        rejected,
        rejected + accepted,
        ruleRejected,
        wireRejected,
        accepted == 0 ? " ✓" : "  ✗ " + accepted + " ACCEPTED");
    if (accepted != 0) {
      System.exit(1);
    }
  }
}
