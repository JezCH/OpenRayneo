# 项目工作约定

- 项目架构以 `.arch/` 为核心，先用 `arch-grower` CLI `focus` 查看当前节点，再按节点与契约开展工作；`export-ui --out .arch/dashboard.html` 刷新看板。不要直接读写 `.arch/graph.json` 绕过技能的局部视图与更新机制。
- `.arch/ground_truth.md` 保存已确认约束、当前实现和未解问题；更新对应条目，替换已过时的状态。`.arch/graveyard.md` 只保留有用的废弃决策，影子快照通过 CLI 维护。
- 常规文档仅维护根 `README.md`、`docs/runbook.md`、`docs/protocol.md`、`docs/record-sync-contract.md`。API 技能和 DSH 插件保留自身必需的分发说明。不要再新增逐轮实施报告、诊断报告、开发日志、清理报告或重复架构图；调试结论归架构事实，必要指标留匿名JSON。
- 稳定结论归入架构事实／既有合同；必要的可复现数据放已忽略的 `analysis/`，阶段性排错代码结束后清理。原始逆向证据、模型、用户录音和签名资料分别保留，不把临时日志当作当前架构事实。
- Python 使用 `uv run python`，不用系统 Python / pip 安装依赖。删除使用 `trash` 或平台回收站 API，不用 `rm`；同盘移动到回收站的大小与磁盘实际释放量分开记录。
- 除非用户明确要求 CI 自动化测试，不新增常驻程序测试或 CI。出现问题后可编写定向临时复现，阶段结束移出测试代码；运行与改动有关的现有检查。
- 开发阶段直接暴露问题，避免非必要校验、过多 try/catch 和 hash 校验。保留用户已有未提交工作，Git 历史重写需要明确授权。
- 主Git跟踪 `.arch` 的六个核心文件（SEED、graph、ground_truth、graveyard、grounding、dashboard），作为普通文件提交；`.arch/.git`仅作本机影子快照，保留并忽略，不添加为submodule。构建／分析数据、下载模型、签名资料和环境缓存不纳入基线。
- 克隆已有项目后直接 `focus`，不要再次 `init` 重建已有图。影子库在后续 `commit-node` 时本地初始化；新克隆的旧影子标签没有对应历史，历史基线通过主Git回溯。
- computer use / browser use 一律委派子代理。用户要求许愿式编程时，交付前由独立代理 code review，修复发现的问题。
- 回答优先结论与证据；确需使用“不代表／不说明”类边界表述前，先给最可能的两种解释，并说明该边界的具体原因。

## Outcome-driven execution (wearable fork)

- Select work by the user's actual outcome and the earliest unresolved dependency, not by PR count, code volume, or ease of testing. Read the latest main, relevant existing contracts, open overlapping work, and observed device evidence before changing code. Preserve existing approved feature scope and constraints.
- Prefer a complete input-to-result vertical slice. Keep implementation, required CI, main integration, release, installation, physical HUD, and repeated real-world use distinct. A successful phone write or mocked test does not establish physical-device success. Carry a code change through the existing review and merge gates; never mark the user problem resolved on code evidence alone.
- When a critical path is blocked by device access, missing provider contracts, or permissions, identify the specific missing evidence and the smallest discriminating experiment. Continue genuinely independent high-value work; do not substitute repeated diagnostics or peripheral polish for the blocked outcome. Stop adding diagnostics when existing evidence already determines the next action.
- Parallel work is encouraged on disjoint resources. Coordinate one integration owner for shared transport/session/HUD/AI/release contracts; check current base and overlapping changes before merging. Freeze selected source heads during integration; when an accumulated draft is blocked, stop adding features and finish existing coherent slices first. Do not repeatedly synchronize unrelated drafts or restart a frozen candidate for unrelated backlog drift. Reuse completed evidence while its inputs and acceptance scope are unchanged; reopen on material change, expiry, contradiction or mandatory checks. Prefer deterministic change checks to model polling; report only actionable deltas. Do not bypass required checks or introduce new infrastructure, recurring jobs, costs, or permissions without approval.
- Use existing tests and the minimum sufficient targeted verification. Preserve observed working behavior and compare against a known version for regressions. Group physical-device checks into useful integrated releases, rather than requiring repetitive user installs for unrelated changes. Preserve data and existing signing/package/firmware boundaries; never circumvent OS approval requirements.
- Keep durable technical facts in existing canonical files and link to exact commits/checks. Load only task-relevant context; replace superseded rules rather than accumulating them. Turn repeated corrections into the smallest existing code, skill or contract fix, not another report. A historical record is not the current baseline.
- Keep the default UI function-, state-, and action-first: show useful controls, selected values, actual readiness and concise actionable errors, not prose restating labels or implementation. Preserve all supported actions, discoverability and search aliases; put optional technical explanations and usage examples in existing collapsed detail surfaces. Never hide consent, privacy/cost consequences, destructive actions, safety-critical limitations, or distinctions between requested, sent, confirmed and physically observed outcomes behind optional help. Check newly added UI against this rule rather than adding a permanent Note for every feature.

## Review and integration gates

- Preserve mandatory checks, branch protections, approvals, independent review of substantive changes (reviewer distinct from author), and physical acceptance. The user's prohibition on consuming Work/Codex quota remains in force unless the user explicitly changes it. Prefer existing CI and deterministic checks during draft iteration; use an authorized independent reviewer that does not consume prohibited quota for stable, CI-checked risk scopes. Do not trigger Codex reviews, paid retries, additional spending, forced merges or new recurring jobs. If a necessary independent review is unavailable, record the specific blocker and continue independent authorized work; never count skipped, stale, quota-failed or author-only checks as independent approval.
- For PR batching, CI scope, review or merging, first read `.agents/skills/wearable-outcome/references/integration.md` and the relevant part of the wearable-outcome skill. Enumerate all PR states/pages, including closed-unmerged and non-main; freeze exact heads, check conflicts and ancestry, use existing required checks and one authorized independent reviewer, merge the approved batch with a merge commit, then prove inclusion in main. Never auto-close or delete source branches, bypass gates, or imply deferred work is complete.

## On-demand workflow

- For external feature absorption, device failure or recurring development corrections, read `.agents/skills/wearable-outcome/SKILL.md` only when relevant. It supplements existing contracts; it does not authorize a new task, provider, cost or release. Prefer a verified procedure over repeating the same investigation.
- For UI/UX, visual state, accessibility or HUD presentation changes, read `.agents/skills/edith-design/SKILL.md` before editing and apply its actual-render acceptance; retain the existing Optical/POLAR system.
