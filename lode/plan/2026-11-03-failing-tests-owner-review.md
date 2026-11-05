# Owner review request: 19 pre-existing suite failures (2026-11-03)

The full `:node-app:test` gate shows 19 failures (6300 tests) outside the
workbench-substitution work. Each is triaged below with the exact failing
assertion, the evidence, and the decision needed. Nothing here was changed:
no assertion was rewritten to fit in-flight design. Please disposition each
row (fix prod, update test, or confirm intended) and reply; the substitution
track will re-run the gate on your signal.

Verified out of scope for the reporter: fresh-JVM isolation re-pro on
ws78/e2/f_deferred/j4/closures/replay; stack-scan of every failure shows zero
frames from `LocliTraceHookup`, `ProducerWiring`, `MultiPeerFollower`,
`MempoolTxConsumer`, `FullNodeMain`, `BootConfigStage`, `NetworkTarget`.
(One failure WAS the reporter's own — WS78 on the new trace thread — fixed
with `NodeFatal.HANDLER`, 20→19.)

## NDC-2 count-vs-throw wiring (7 failures, one shared fixture)

`Regression_ndc2_gate_b_counts_script_well_formedness` (1),
`Regression_ndc2_fix4_well_formed_count_only_flag` (2),
`Regression_ndc2_hierarchy_well_formedness_is_counted` (2),
`Regression_ndc2_deferred_rules_lists_script_well_formedness` (1),
`Regression_f_deferred_the_banner_is_derived_not_hand_listed` (1).
All share fixture `MalformedReferenceScripts[ca3087a1…]`: the tests expect
count-not-throw, production `raiseIfMalformed` throws
(`ScriptWellFormedness.java:237` via `LedgerValidator.requireScriptsWellFormed`).
Question: which posture counts vs throws (flag wiring), and should the banner
row for "script well-formedness (block path)" carry the switch (currently
drops out when armed; its own commit says a proposed edit in
`test-edits/ndc4-committee/01` never landed)?

## Governance deposit/boundary pparams (2)

`Regression_ws30_freeze_liveness:160`,
`Regression_l_a4r_ahead_later_boundary:118`. A proposal paying the decided
deposit is rejected with `maxTxSize 0` (size 22). Question: the
freeze-liveness pparams source when governance has no enacted maxTxSize.

## Enforcement posture and taxonomy (2)

`Regression_e2…:123` — V2-spend refusal expects "missing spending datum" but
`SCRIPT_WELL_FORMED` fires first with `blockEnforce=false`. Question: gate
order / switch posture for datum-less V2 spends.
`Regression_j4…:260` — hierarchy judge meets redeemer tag 6 ("unknown").
Question: tag-6 taxonomy (judge vs defer).

## Leios composite budgets and replay (8)

Closure `split`/`stall_unbudgeted`/`scoped` (6): fold counts off by one in
both directions (expected 0/1, got 1/2) across σ/UTxO-stall composite
budgets; files carry uncommitted edits. `Regression_parallel_replay…` (2):
parallel-replayed RB folds twice, not once. Question: composite-budget fold
semantics and replay-dedup intent.
