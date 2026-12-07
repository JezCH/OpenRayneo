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
- Parallel work is encouraged on disjoint resources. Coordinate one integration owner for shared transport/session/HUD/AI/release contracts; check current base and overlapping changes before merging. Do not bypass required checks or introduce new infrastructure, recurring jobs, costs, or permissions without approval.
- Use existing tests and the minimum sufficient targeted verification. Preserve observed working behavior and compare against a known version for regressions. Group physical-device checks into useful integrated releases, rather than requiring repetitive user installs for unrelated changes. Preserve data and existing signing/package/firmware boundaries; never circumvent OS approval requirements.
- Keep durable technical facts in existing canonical files and link to exact commits/checks. Update only changed user outcomes and blockers in the project records; do not create redundant reports or duplicate status snapshots. A historical record is not the current baseline.
- Keep the default UI function-, state-, and action-first: show useful controls, selected values, actual readiness and concise actionable errors, not prose restating labels or implementation. Preserve all supported actions, discoverability and search aliases; put optional technical explanations and usage examples in existing collapsed detail surfaces. Never hide consent, privacy/cost consequences, destructive actions, safety-critical limitations, or distinctions between requested, sent, confirmed and physically observed outcomes behind optional help. Check newly added UI against this rule rather than adding a permanent Note for every feature.

## On-demand workflow

- For external feature absorption, device failure or recurring development corrections, read `.agents/skills/wearable-outcome/SKILL.md` only when relevant. It supplements existing contracts; it does not authorize a new task, provider, cost or release. Prefer a verified procedure over repeating the same investigation.

## EDITH design system and anti-slop acceptance

- Use the existing Optical/POLAR Compose system, not a new visual theme: `CompanionTheme.kt` is the canonical day/night semantic palette, typography and interaction metrics; `OpticalComponents.kt` is the shared control, status, artwork and motion vocabulary. Reuse ToolButton, ToolOutlinedButton, OpticalSearchField, OpticalPanel, OpticalStateLine, OpticalAiStatus and existing dialog/selection components when their semantics match. Extend the shared component first when a genuinely new reusable state is needed. Do not import another design system or alter brand, font, logo, or palette without a separately justified decision.
- No screen-local arbitrary colors, type sizes, radii, spacing or animation values when an existing semantic role/metric fits. Explicit artwork geometry, data visualization and measured responsive layout exceptions are allowed; keep them local and explain the reason. Preserve contrast, 48dp minimum targets, visible keyboard focus, font scaling, real action feedback and reduced-motion support. Use one clear task hierarchy, quiet information planes, restrained optical geometry; avoid generic gradients, decorative English eyebrows/italics, repeated rounded cards, gratuitous glow or fake telemetry. Existing meaningful optical material artwork is not prohibited.
- Use only verified data and available licensed/local assets; no invented numbers, source/usage claims, placeholder image URLs, fake progress or readiness. Distinguish setup, unavailable, waiting, approval, actual response, action completion and physical HUD confirmation. Keep user-facing Korean concise, concrete and action-first. Never disguise independently routed sessions as a unified conversation.
- Before scaling a design change, implement one representative real route and check actual rendered Android captures in existing verification infrastructure: normal, narrow/large font, relevant loading/empty/error/disconnected/approval states and light/dark; exercise actual controls, back/IME and focus where affected. Compare existing approved baselines, fix concrete clipping/overlap/affordance defects before propagation. Token counts are diagnostic only; semantic correctness and user task completion dominate. Reuse existing CI/capture scripts, do not introduce a new pipeline. If rendering/device evidence is unavailable, record the limitation and do not call visual or physical-device acceptance complete.
