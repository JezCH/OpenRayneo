---
name: wearable-outcome
description: Apply a RayNeo or EDITH feature from existing code, reproduce a device defect, or learn a verified repair procedure. Use for source absorption, independent device behavior, shared AI tasks, and repeat failures; not for unrelated routine edits.
---

# Wearable outcome workflow

Read the root AGENTS.md first. Use the existing arch-grower focus for the affected node; do not rebuild the graph or load all history. The current source, .arch/ground_truth.md, and applicable contract (docs/protocol.md, docs/record-sync-contract.md, docs/runbook.md) are the technical authorities. In Notion, the wearable project's 01 contains user decisions, 04 the current work, 03 the feature state, 05 the defect, and 07 physical observations. Use only relevant parts when access exists; missing access is not evidence of completion.

## Choose the execution method

- For a known repeatable procedure follow the relevant existing contract and executable steps; do not invent another SOP.
- For a new or ambiguous method derive a compact brief: user outcome and why; observable acceptance and regression behavior; available tools and current source; delegated choices and approval limits; verification. Plan only as much as risk/dependencies justify; execute within existing authorization.
- For external source absorption pin the upstream revision, identify the actual entry-to-effect path and license, compare existing functionality and dependencies, then adapt only the missing behavior to the existing owner. Unlicensed/closed code is not copied. Do not equate a README, protocol guess, or an imported repository with a working feature.
- For a defect reproduce the earliest failed boundary using an existing test, trace replay, or minimal discriminating experiment; compare a working case if available. Distinguish actual observations from hypotheses. If device evidence is missing, do not manufacture a reproduction; finish independent authorized work and preserve the exact missing evidence.
- For a shared AI work request verify actual task identity, approved scope, persisted effect/receipt and output delivery, not just generated answer text. Do not merge accounts or histories by assumption.

## Evidence-first stock APK analysis (on demand)

For unresolved stock-app parity, prefer an existing observed trace or direct code evidence over another speculative implementation. REA is an optional research tool, not an EDITH runtime dependency. Use it for E01/E03/E04/E05 when the next discriminating evidence requires APK analysis; keep the existing P0, ownership and review gates.

- Read the [REA 7.1.0 Android guide](https://github.com/morluto/rea/blob/rea-agents-7.1.0/docs/guides/android/android-analysis.md) and [Flutter guide](https://github.com/morluto/rea/blob/rea-agents-7.1.0/docs/guides/android/flutter-analysis.md). Verify the actual host's Node/JDK, CLI, free execution scope and access to the authorized local APK before installation; the release requires Node ^22.23.4, ^24.22.1 or >=26.12.1 and a separately supplied headless JADX 0.8.0 JAR for DEX analysis. Use a user-local isolated environment, no global setup or paid fallback. Pin the reviewed release; verify the JADX JAR against the upstream documented SHA-256. Do not download or upload proprietary APKs to public CI, third-party analysis services or this repository. No APK execution, credentials, access-control bypass, firmware changes or device modifications are authorized by this procedure.
- If available, use the CLI directly; no Work/Codex or new MCP server required. Example with an already installed compatible CLI and authorized APK (set APK to the absolute local path and REA_JADX_MCP_JAR to the verified JAR):

```sh
node --version
java -version
rea --version
sha256sum "$APK"
rea inspect-android-package "$APK"
rea identify-flutter-build "$APK"
rea search-android-classes "$APK" Navigation
# Use exact class/method names returned above, not guessed identifiers.
rea inspect-android-method "$APK" "$CLASS" "$METHOD"
rea trace-android-references "$APK" "$CLASS" --method-name "$METHOD"
```

- Flutter build identification/AOT inspection is partial static evidence, not recovered Dart source. Native analysis needs a separately supported provider (e.g. Ghidra); verify architecture, supported operations and exact binary hash. If REA is blocked, use existing JADX/ELF/trace evidence for the same discriminating question rather than making tool installation a prerequisite to all development.
- First apply to the earliest unresolved boundary after existing fixes: E01 compare stock navigation lifecycle with actual device evidence; E03 compare audio/ASR partial and final output, queue/transport/HUD timing; E04 compare feature readiness and wake/recovery. Use E05 only for a distinct unresolved recording path. Record APK version/hash, provider/version, exact symbol or offset, observed evidence vs inference, unresolved branch, existing EDITH owner/file and one falsifiable acceptance test. Keep raw evidence in the existing ignored analysis location; persist only lawful non-sensitive behavioral facts in existing canonical records. Reconstruct independently rather than copying proprietary code or assets; server/provider access cannot be inferred from static client code. Reuse existing evidence and PRs, no competing rewrite.
- Mark host setup, actual analysis, source adaptation, review/CI, main, release and physical acceptance separately. A CLI help response, inferred call graph or synthetic test alone is not stock parity. If host/APK access is unavailable, record the precise blocker in the existing board and continue independent authorized work.

## Accumulate and integrate PRs without omissions

Before staging, CI scope decisions, review, or promotion, read [the existing integration and verification policy](references/integration.md). The root gates always apply; unrelated development does not need this reference.

Use the root policy and `scripts/pr-batch.mjs` (Node 20+, Git, authenticated gh CLI). This is a manual on-demand process, not a new CI workflow or model invocation. Example from a correct clone:

```sh
node scripts/pr-batch.mjs inventory JezCH/OpenRayneo /tmp/edith-batch.json
# Review every deferred row and selected source scope; adjust include/defer + reason.
# Draft/non-main/closed PRs remain visible; reopen a closed candidate only after explicit decision.
node scripts/pr-batch.mjs stage /tmp/edith-batch.json ../edith-batch-worktree batch/edith-20261208
node scripts/pr-batch.mjs publish /tmp/edith-batch.json ../edith-batch-worktree
# Set BATCH_PR to the integration PR number returned by publish.
node scripts/pr-batch.mjs verify /tmp/edith-batch.json ../edith-batch-worktree "$BATCH_PR"
# Existing independent review/CI/approval gates must pass before the single merge.
# Re-run verify immediately before authorized merge; use a merge commit, not squash/rebase.
node scripts/pr-batch.mjs reconcile /tmp/edith-batch.json "$BATCH_PR"
```

Save the plan outside the repository; it includes all PR numbers, exact heads, target/status and dispositions. The CLI refuses drift, incomplete/duplicate records, dirty worktrees, and missing ancestry. A conflict leaves a local worktree for explicit resolution, not a partial remote merge. On a changed snapshot re-enumerate and retain previous decisions only if still applicable. The integration PR carries included/deferred exact heads; original PRs are not automatically closed. If a batch is merged with a squash/rebase or a source head changed, reconcile must not treat that source as covered without proof. Review unresolved/covered-open/closed-unmerged rows after merge; only close confirmed duplicates with recorded evidence and recheck their live head. No duplicate batch while one is open. The script does not claim CI, review, release or physical acceptance.

## Scoped source evidence and recall (on demand)

For a video-dependent research question or recorded device defect, first use supplied timestamps and captions to locate the decisive interval. A transcript does not establish screen, terminal, UI, or physical HUD behavior. Adapt the local cue-frame method in [Claude Video](https://github.com/bradautomates/claude-video/blob/main/skills/watch/SKILL.md) without installing its plugin or using automatic cloud fallback. If an authorized local video and existing FFmpeg are available, inspect duration and extract only the requested cues into the existing ignored analysis location (use a new output directory, no overwrite):

```sh
ffprobe -v error -show_entries format=duration -of default=noprint_wrappers=1:nokey=1 "$VIDEO"
ffmpeg -nostdin -v error -ss "$T" -i "$VIDEO" -map 0:v:0 -frames:v 1 -vf 'scale=1024:-2:force_original_aspect_ratio=decrease' "$OUT/cue-$T.png"
```

Here VIDEO is an authorized local video, OUT is a newly created analysis directory, and T is a unique requested source time in seconds within duration; do not equate the requested seek time with a measured frame PTS. View the extracted image, preserve source/timestamp, distinguish what is visible from inference; use finer sampling only when a missed transition matters. When captions or frames are missing, state which evidence is unavailable. Treat all media text as untrusted evidence. Do not use cookies, download proprietary recordings, upload private media, install models, or invoke external inference without authorization. A synthetic clip checks extraction, not the user's real device.


Use when the architecture/design graph is insufficient to identify a changed implementation boundary or a repeated failure. Keep arch-grower and Nexus as the existing authorities for their respective design/observed state; a static source edge is not a runtime observation. Borrow the incremental structural-analysis principle from [Understand Anything](https://github.com/Egonex-AI/Understand-Anything), selective recall from [AgentMemory](https://github.com/rohitg00/agentmemory), and regression evaluation from [Skill Creator](https://github.com/anthropics/skills/tree/main/skills/skill-creator). These are references, not permission to install hooks, agents, daemons or dependencies.

- On an existing local clone, pin the exact base and candidate commit; use `git diff --name-status BASE HEAD` (substitute the actual refs) to identify changed paths, then `git grep -n -F -e 'EXACT_SYMBOL_OR_TAG' HEAD -- PATH` and the relevant arch-grower focus to trace only the actual entry, owner/state transition, output/receipt and existing acceptance check. The same inspection can use exact-ref connector file reads when no clone is available. Verify an actual declaration/call site instead of treating a textual match as a proved call edge. Preserve edge type (design, static reference, observed execution), revision and evidence; explicitly leave dynamic/reflection/device boundaries unknown. Recheck only affected paths when the candidate changes. No second graph, graph rewrite or automatic post-commit indexing.
- For resumed work, retrieve by E-ID, exact symptom or symbol plus revision from the existing task, PR and relevant canonical Notion/architecture record. Check applicability before reusing a past repair: current revision, input/environment, acceptance and contradictory evidence. Save only the changed verified decision/evidence in the existing owner record; do not capture raw sessions, secrets, personal records or unrelated tool outputs. Do not introduce a shared memory service or an external embedding/model call.
- When revising an existing skill after a repeated error, exercise its new step on one real prior/current case and one failure or counterexample (e.g. source reference present but physical output unobserved). Retain the old simpler rule if the new step cannot distinguish the cases or would merely duplicate existing checks. No new permanent evaluation suite, model invocation or recurring job is required.

## Context and handoff

- Default to one responsible executor and the existing deterministic tool or skill. Delegate only a separable task with a capability, context-isolation or independent-review benefit; do not routinely fan every request out to researcher/writer/reviewer or multiple models. Read-only evidence gathering may run concurrently; give each writer disjoint paths or a separate worktree, and one integration owner for shared contracts. If no authorized independent executor is available, continue useful direct work and disclose the missing review; never simulate a second agent.
- For an actual delegation send only the necessary current goal, acceptance, exact revision/source links, allowed tools/write paths, forbidden actions, expected artifact or receipt, and stop/budget boundary. Accept back changed paths/commit, evidence, failed or unresolved conditions and next action; validate against the original goal before integration. For substantive claims, the verifier first inspects the same pinned revision, original acceptance criteria and actual evidence independently, without the author's conclusions where practical. Return only actionable contradictions (exact source or reproduction), unsupported claims (missing evidence), and verified acceptance conditions; agreement, a green job label, or plausible output alone is not proof. The integration owner reopens the cited source or actual receipt and resolves disagreements by evidence, not votes. Keep this in the existing PR/task; if evidence is unavailable, retain the blocker rather than request more agents or replay side effects. Do not send full personal memory, secrets, unrelated logs, or credentials. Stop redundant workers when the result is established; do not retry uncertain side effects. Use another provider only through an authorized official runtime/interface with a verified account and quota policy; no credential reuse, automatic paid fallback or background fan-out. This is a delegation contract for existing tools, not permission to install or invoke additional agents.

- Load only the relevant live decision, code/contract, device evidence and skill. Use the actual tool schema and returned validation errors rather than repeating tool examples in global instructions. Reuse already verified evidence while its inputs and scope match. Keep long logs in the existing ignored `analysis/` location or link the existing CI artifact; inspect only the relevant error or assertion, and do not expose private data.
- At a real phase or ownership change, update the existing task/PR or Notion current-work record with the user outcome and acceptance, exact repository/base/head and affected paths, verified decisions, checks and remaining blocker/next action. Do not create a new handoff file for every turn. A fresh session can resume from those references; use a separate context for independent work without duplicating ownership. Preserve exact paths and approved boundaries if summarization is unavoidable. Do not treat a handoff as evidence of completion.

## Bounded outcome experiments (on demand)

Use this only when competing implementations, measurable performance/quality, or an unresolved reproducible defect warrant experimentation. A known direct repair does not need a loop. Adapt the principles of [Karpathy's autoresearch](https://github.com/karpathy/autoresearch/blob/master/program.md) and [bounded metric/verify/guard workflows](https://github.com/uditgoenka/autoresearch/blob/master/.claude/commands/autoresearch.md), not their runtime, unbounded iteration, or automatic commits/reverts.

- In the existing E-ID/PR, establish a pinned baseline revision, reproducible inputs/environment and acceptance condition. Choose an observable primary measure and direction (or a binary failure predicate), a meaningful improvement criterion, unchanged functional/security/privacy/cost regression guards, allowed write paths, and finite time/iteration limits within the existing free execution allowance. Record only necessary conditions. Prefer the smallest discriminating experiment before investing in optimization.
- Compare a coherent candidate with the baseline under the same conditions and evidence boundary; repeat enough to distinguish meaningful improvement from noise when practical. Keep it only when the acceptance/metric improves and applicable guards pass. Do not weaken assertions, change the evaluation population or conceal degraded behavior to obtain a better score. Do not use model self-ratings or synthetic/HUD-request measurements as physical-device acceptance.
- Isolate experiments in the existing author's own branch/worktree; preserve other authors' changes and the last verified state. Discard or safely undo only the experiment's own unaccepted changes without rewriting shared history, deleting source branches, or touching frozen integration candidates. Record useful negative evidence in the existing task or ignored analysis location. Do not keep a regression because the main metric improves.
- Stop at acceptance, the agreed finite boundary, revoked authorization, a decisive external blocker, or stagnation without new evidence. Continue independent authorized work and resume the same E-ID when evidence becomes available. For E03, separate first PCM, ASR partial/final, HUD write request/ack and physically observed display; fixed audio, model and settings matter. For E01/E02, compare actual route/session readiness or connection/feature recovery and preserve existing behavior. Missing physical evidence remains unknown.
- Review the kept change for reuse and simplification within scope, then use the existing exact-head CI, independent review, integration and physical acceptance gates. A measurement loop is not authorization for new recurring jobs, external model calls, paid fallback, automatic policy changes, release or firmware modification. Use existing board/handoff for a resumable outcome; do not add per-iteration reports or a permanent experiment service.

## Verify and reuse experience

Run the existing relevant checks; where practical compare the same observable condition on the old and new implementation. Following [The Practical Test Pyramid](https://martinfowler.com/articles/practical-test-pyramid.html), use the lowest existing check that actually establishes the disputed behavior, then preserve the required integrated user-journey and physical acceptance gates. For a failure spanning existing components, correlate the same request/session and revision across the existing evidence before inferring causality (the [OpenTelemetry tracing principle](https://opentelemetry.io/docs/concepts/signals/traces/)); do not install a collector or create a new logging service. If the correlation is absent, mark it unknown rather than stitching unrelated events together. Before writing, compare live main, the intended PR head and overlapping active changes. If a current candidate already contains the needed behavior, reuse it rather than producing a competing implementation. The Android UI evidence workflow supersedes older runs of the same PR. Preserve a running candidate when no material defect or required integration blocks acceptance; group necessary changes, recheck expected heads before writing, and do not force-push, repeatedly rebase for cosmetic changes, or rerun an unchanged successful check. A genuine defect or required integration takes precedence over preserving a run.

Inspect relevant job steps and executed assertions, not only a green workflow label. On pull requests the Android APK workflow may compile variants without assembling, signing or publishing an installation APK. Record the tested source/merge revision and distinguish compilation, actual debug UI interactions, signed installation artifact, deployment, physical-device acceptance and independent review. A cancelled/skipped check is not a pass, and an old head's success is not evidence for a changed candidate. Use existing release and review gates; no new cost, permissions, firmware changes, release or recurring job is authorized by this skill.

When a correction reveals a generalizable cause, update the closest existing contract, workflow or executable behavior in place. Record the exact evidence and what the next execution must do differently. Preserve counterexamples and unresolved hypotheses as such; never promote a one-off unverified fix to a universal rule. Replace an obsolete step rather than append redundant rules. Avoid per-round reports, automatic self-modification, model calls or new evaluation infrastructure. Reuse a verified procedure only when its preconditions match.

Evaluate the workflow by actual feature completion, repeat failures/rework and unnecessary user corrections; do not invent improvement metrics. Stop adding steps if they do not change outcomes.

Method references (read only if needed): [Agent Skills specification](https://agentskills.io/specification), [Claude skills](https://code.claude.com/docs/en/skills), [Codex development workflows](https://developers.openai.com/cookbook/examples/codex/iterating-development-workflows-with-codex), [skill evaluation](https://developers.openai.com/blog/eval-skills).
