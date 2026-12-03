# 已验证现实事实与硬约束 (Ground Truth)

- [GT-01] (已验证) 用户明确：目前无法自定义眼镜本身的功能；OpenRayneo的主要目的是引出眼镜已有官方功能，再做二次处理。 -> 架构约束：以现有官方功能及已验证接入路径为能力边界；伴侣软件负责能力接入、输出获取、基础二次处理与对外开放。不得假设可修改眼镜固件、增加设备原生功能或存在尚未证实的官方输出。此前增量交付、任务管理等决策均在这个边界内解释。
- [GT-02] (已验证) 用户确认手机本机已有Agent软件，OpenRayneo沿用现有方式暴露本地API即可供其接入。 -> 架构约束：手机原生助手采用本机API与本机Agent对接；Agent负责对话理解、回复及其自身模型或网络服务。OpenRayneo无需为此另建远程Agent实时接入路径。
- [GT-03] 用户已授权按已确认架构开发，可委派子代理并行。图中早期“仅规划／后续实施”是原决策阶段描述；当前实现见下方快照及代码。solid表示决策已确定，构建、接口验证和实际质量分别记录。保留用户已有未提交工作。
- [GT-04] (已验证) 用户明确更新说话人处理策略：眼镜双通道输入的通道1默认属于本人，只对通道2做声纹匹配和说话人分段；全天智记默认回传混合声音，需要对完整混合音频运行说话人处理。 -> 架构约束：双通道必须保留并消费两路：本人通道走ASR与固定本人归属，环境通道走ASR与声纹/分段；按真实输入模式区分全天智记混合单声道，禁止把所有单声道输入默认当本人。音频落盘、延迟补齐、转写来源、时间锚点和Agent交付保持通道出处与旧资料兼容。
- [GT-05] 原生“小雷小雷”连续交互复用本机Agent对话。录音记录、任务、wakeID／SID和Agent会话身份分别管理，回复核对当前轮次；显式“新建对话”轮换身份，取消仅影响归属请求。
- [GT-06] 用户明确要求Mac每次原生capture自动保存最近一轮完整WAV，直接用于比对。独立于ASR确认流，无arm／等待窗口或额外60秒保存截断；下一完整轮成功后旧音频Trash，异常轮保留上一有效latest并区分captureID。
- [GT-07] 用户明确以`.arch/`为项目核心文档，只保留少量操作与合同说明。常规文档收敛到根README、运行指南、核心协议和同步契约；更新现有事实／节点，停止新增逐轮报告和重复架构图。六个核心文件由主Git按普通文件跟踪，`.arch/.git`影子库仅本机保留并忽略。

## 当前实现与未解决问题

更新：2026-11-17。本节替换当前状态，不追加逐轮流水。

| 范围 | 当前事实 |
| --- | --- |
| 平台职责 | 双端独立接眼镜。Mac面向本机Agent、工作流及测试，全天输入主要作实验；手机面向日常与全天记录。语义决策／通用回复归外部Agent，伴侣保留基础音频、ASR、记录及内建总结。 |
| 记录 | 全天时间线＋总结；其他入口独立时间／内容／总结，统一日月日程。原音频、样本偏移与墙钟锚点保留；资源不足优先保存再补处理，历史纠正保留来源。2026-12-02起加密记录逐个文件开启：解密或格式失败的文件先试`*.enc.bak`上一保存，再原字节移入`conversations/quarantine/`；纯I/O失败留在原地下次重试；全部记录同时失败视为密钥不一致、不移动任何文件。恢复状态在手机首页与系统状态「记录保管」显示，单个损坏文件不再阻止服务启动。 |
| 同步 | 手机源权威、Mac持久副本／离线派生，文字／人物／总结默认补齐，原音按需。手机独立LAN入口8767及sync token；设备／Agent接口回环。精确字段见[同步契约](../docs/record-sync-contract.md)。 |
| Agent任务队列 | 加密`agent-outbox.enc`单独开启（与A11同规）：解密或格式失败先试`agent-outbox.enc.bak`上一保存，再原字节移入`conversations/outbox-quarantine/`；纯I/O失败留在原地且本进程不写入，避免用空队列覆盖唯一副本；记录库报告密钥不一致时不移动任何文件。字段不全的行不终止恢复，原样回写保留。保存时已结算行保留最近64、未决行（unknown或答案未交付）保留最近128，有限界；超限后迟到的结果仍由回执结算，绝不重放、绝不算作取消。系统状态「AI 작업 대기열」显示恢复情况。 新建持久任务与领取均必须保存回执；领取先写回执再写加密队列，任一失败不交付任务正文。旧的queued快照若已有领取或终态回执不得再次执行。瞬时问答／提示不写持久任务文件，不因它损坏而停止。本机直连（direct）回合结束后在内存行里保留答案，供用户在诊断报告中明确导出“显式 AI 任务记录”；该行从不落盘，带记忆附件、无历史记录与被动提示的回合一律不保留。导出时“已回答”“按策略未保留”“失败”三种状态分别写明，不再出现空的 `A:` 行。 |
| 原生Agent | Android36起＋DSH0.1.8按phone／conversation key／preset持久绑定，跨wake续历史；当前37沿用。30项隔离真实DSH SDK检查覆盖历史、冷重启、取消归属和失败不重放。 |
| 模型工具提示（2026-12-03） | 固定允许列表28项不变。每次请求由`ToolCatalogIndex`从当前发言决定可用工具：常驻5项只读状态工具＋本句点名的工具；「组被召回但无具体工具命中」时整组保留（与旧合同相同），无法归类的发言只带常驻5项。措辞数据＝每工具的韩英别名，以及「主语＋动词」组合（韩语中宾语与动词常被分隔）；另有城市名索引供城市搜索工具使用。定义按目录声明顺序输出，policy与常驻5项构成所有请求共有的字节前缀（Groq前缀缓存）。28项全集约4,851 token→典型请求1,019~1,326 token（整组回退最坏2,020，2026-12-04按当前`POLICY`复测），单个工具回合在8,000 token/分内可完成（全集不可）。模型提出被延后的工具时，按名字把该工具及其后续工具加入一次，绝不扩大允许列表；历史／参考数据不参与判定。独立JVM与MockWebServer流程测试通过；实机与真实免费账号未验收。 |
| 语音导航意图（2026-12-04） | 语音导航命令的韩语读法只在一处：`NavigationIntentPolicy`（NFKC＋空白压缩＋句末标点归一，命令词按实际ASR写法索引：`길안해`/`길안네`/`걸어서 안내`/`도보 안내`/`데려다줘`/`가는 길 찾아줘`），组召回(`ToolSchemaScope.scopeFor`)、工具目录措辞(`ToolCatalogIndex`的`native_navigation_start`)、本地确定性开始(`NativeDirectNavigationPolicy.explicitRequest/eligible`)与选中模型审批/回执(`SelectedToolApproval`、`SelectedModelToolTransport.decode`)读同一份。`Intent.navigational`只是可准入（可能带上导航工具），`Intent.startRequest`才要求受限开始语法＋本句自述目的地＋无否定/引用/说明/状态/他机/非步行模式；地点取用户原文跨度（保留空格），不做整句编辑距离纠错、不把`홍라`改成`청라`、不把`여기를 길`当地点。v1886的`버거킹청라점까지도보로길안해줘`现在本地即可解析为目的地`버거킹청라점`·WALK且计划为`core+device 6/28`（此前仅CORE 5/28）。普通对话（`사용법 안내해줘`、`할 일 안내해줘`）不召回DEVICE、不增token。工具回合中模型只给文字而未调用导航工具时，回答前明确写“안경 길 안내는 시작되지 않았습니다·목적지 …”，不以模型措辞代替实际回执。独立JVM与MockWebServer流程测试通过；真实设备语音、真实ASR与顺序HUD未验收。 |
| 诊断窗口（2026-12-04） | `DiagnosticTimeline`保留最近400条、每类别40条。超过总上限时按重要度淘汰而不是无条件丢最旧行：用户标记观察4 > 链路／导航结构边界3（`link-lifecycle`·`link-ingress`·`link-peer`·`link-phase`·`native-gate`·`hint-result`·`voice-delivery`·`route-provider`·`navigation-result`·`link-spp`失败或连接成功·`link-decoder` issue·`wire-*` type=1） > 导航进度／字幕时延2 > 重复状态快照1；同等级淘汰最旧行。每次淘汰按类别计数并随`events`一起持久化，`DiagnosticTrace.export()`与持久化读取（服务不可用时）在最前输出固定词汇`[Diagnostic window] limit=… perCategory=… retained=… oldest=… dropped=… (…); a missing event may have been dropped by this bound, not never emitted`。只有`dropped=0`时，窗口内缺失的事件才能读作「未发生」。JVM示例7项通过；Android构建、实机诊断报告待验收。 |
| Fork后续事项 | 手机记录详情可显式选取最多20段原文（每段400字符）请求已有DSH无工具hint提取候选。候选不等于授权；用户逐项确认标题与时间后才使用已有待办／日程写入及回读。加密记录保留专用followup:派生项、源版本、已尝试／确认／未知状态；写前持久化，禁止自动重放及外部注解覆盖专用ID。独立策略与模拟记录测试通过；Android构建、实际模型提取质量和设备回读另行验收。既有直接Agent工具权限不变。 |
| Fork全天提示 | 新增独立ProactiveHintPolicy；当前全天语音走已有DSH hint（无工具），语义判断仍由外部模型完成。发话后60秒失效，待领提示合并为最新一条，显式任务优先，提示队列不持久化。同一记录30秒内重复正文不显示，旧序号或不再拥有显示权的结果不显示。native／realtime／历史补齐路径保持原有行为。独立JVM策略与模拟relay测试通过；Android构建和实机效果分别验收。 |
| 手机ASR | `asrEngine`三选（未设置默认`stream`，未设置语言提示默认`ko`，显式选择的机内引擎保留）：2026-12-02起删除Bailian/DashScope云端通道（`ConversationASR`删除，语音不再发往中国服务器），存储的`cloud`落到`stream`并在设置页提示；设备内`SenseVoice`与`LocalASR`多语字幕路径保留。原生wake把中间结果以0x0d type5 `final:false`推给眼镜。实机日志：回答后眼镜在播完时发type11续轮；旧流程回答前先发2 rc2关收音，故答中说话无效。现眼镜workMode=1（连接时自动读设置）时不关收音，回答后立即开下一轮（只发2 rc1不发9 rc1），答中原生麦克风（48k）10ms电平连续≥`bargeInMinMs`（默认250ms）超过`bargeInLevelDb`（默认-30dBFS）即发9 rc1打断（不等ASR），另首个中间／最终文字（≥2字且不在答案文本中）也打断，答中峰值电平写入日志供校准，未打断则等type11再发9 rc1；无AEC时回声误触发待实机确认；`stream`=HF下载的韩语流式zipformer（int8 encoder/joiner＋fp32 decoder，端点0.8s；媒体字幕在该路径上使用三层结束判定——VAD静默≥自适应阈值(0.6~1.3s)＋句尾、同假设6次稳定、模型端点仅作提示——并在段落边界重送最后0.5秒音频后去除重复前缀）；`local`=SenseVoice整句＋语言提示过滤（韩文文本不因语种标签丢弃）。`nemotron`=Nemotron 3.5多语流式0.6B 560ms int8（sherpa≥1.13.3，stream option `language`：单一提示ko-KR／en-US，否则auto；4线程；应用内从HF第三方镜像下载，官方仅tar.bz2）。本地模型优先读取用户复制到`/sdcard/OpenRayneo/models/<官方归档目录名>/`的文件（需MANAGE_EXTERNAL_STORAGE，重装保留）；有该权限时应用内下载也直接写入该目录，已在应用内的副本可一键移出（核对大小后删内部副本），否则下载到应用内部。本地各引擎均先过内置GTCRN流式降噪；`asrKeepLoaded`（默认开）时所选本地模型在服务启动／保存设置后预加载并常驻，其余模型立即释放，关闭则空闲60s释放。实时双路：每20ms若ch1比ch2高≥`selfVoiceMarginDb`（默认6dB）且ch1>-50dBFS，视为本人说话，ch2静音并保持`selfVoiceHoldMs`（默认300ms；判定下限`selfVoiceFloorDb`默认-50dBFS，三项均在语音设置滑块调整）（判比值不判绝对音量，外部大声时两路同升不触发），录音原样、backfill同样适用。全天A3的vpuMask／vadMask按每20ms帧闸门实时ASR／speaker输入（前200ms后500ms，原音不闸门，`glassesVoiceGate`可关）；原生type3无mask，轮起止清空待用flag；实时翻译遇stream改用已安装SenseVoice或Nemotron；未安装时提示准备本地模型，不再自动回退云端。mask语义与降噪对识别率的影响待实机确认。 |
| 声道与身份 | ORPCM1旧mono／ORPCM2双路兼容；真实双路ch1默认本人、ch2完整speaker，native／AON mono全量处理。Opus编码路数与物理来源分别看待。 |
| 人物修正 | Android37显式绑定归并来源匿名，历史ID保留；候选仅过滤与已命名人物同model、完全相同的匿名重复参考。短段保留、重叠仅标实际交集。 |
| 原生导航发送时效 | 实际SPP提交前验证当前live write ticket及原始观测3秒TTL；PNG fragment使用实际渲染观测而非最新GPS时间，status query使用当前真实观测。START/END仅当前probe及既有15秒/5秒排队期限内发送。关闭／超时不重放旧包，拒绝发送走现有失败／结束路径，不宣称已撤销开始的物理写入或完成真实路线供应。 |
| 天气刷新 | 首页当前天气独立先发送；详情先读当前Dashboard，仅请求实际注册城市及用户明确待添加项的天气，peer请求不新增。网络查询后再次读取完整身份向量，缺失城市／配置变化时不发送缩短列表，ACK后仍复核ID；UI自动/手动网络请求在独立worker，不占用串行设备请求队列。 |
| Mac分析 | 离线连续PCM整段SDK聚类，保持SDK成员关系；实时仍用原8秒VAD批次。最新原生会话流式WAV＋latest索引，导出含只读`matchingDiagnostics`标量，无原始向量。 |
| 当前产物 | Mac `.build/speaker-match-diagnostics/OpenRayneoBridge.app`（同签名Debug）；Android CI构建versionCode=1000+GITHUB_RUN_NUMBER（本地37）、BuildConfig.GIT_COMMIT显示于设置、versionName=1.(run-23).0逐次递增并用于Nextcloud文件名（本地1.2.0-beta.4），DSH0.1.8。上一Mac自动保存候选、Android36 release作回退，路径见[运行指南](../docs/runbook.md)。 |
| 天气（Android，2026-12-03） | 详细天气与手机端城市搜索/绑定彻底解耦：首页`current_weather_update`与详细卡`weather_update`（单卡）均按手机当前定位生成，Android端无城市选择UI。发送顺序保持#236：首页先发，不等Dashboard回读与详情预报；详情卡身份取`dashboard_config`的`widgets_data.weather.location_ids`首个已注册ID（原stock已验证显示路径），向量为空时注册本应用固定ID`current`，发送后重读身份向量确认卡片是否被采用（未采用不写入本地缓存、不算完成）。文本由`WeatherWire`按stock字段顺序与时间顺序拼装。`StockWeatherCityPlan`及城市绑定/槽位/pendingAdd已删除。Agent工具`weather_get`只返回指定城市预报，不改动眼镜内容。构建/单元测试与真机显示分别验收。 |
| 加密设置并发 | `AppSettings`同一命名空间在本进程共享`SettingsTransaction`锁；读／替换／读改写在同一锁内，未变更不重写。共享设置的UI、原生会话标识、Codex线程、Agent和记录同步令牌只改自己拥有的键；UI在锁外校验服务状态，再在锁内检查相关键是否变化，避免过时全量覆盖。Codex连接结果只接受相同端点／令牌／工作目录。独立命名空间保留整表替换与原有AES-GCM/Keystore格式，默认值仍只在读取时补齐。进程内事务，不宣称跨进程或SharedPreferences写失败后的断电回滚。 |
| 媒体翻译草稿 | 仅翻译媒体模式在实际再次解码得到相同假设时额外传递一次证据供LocalAgreement-2，缓存结果重复窗口不计；新分段清空。未显示草稿时源假设纠正可重建共识；已显示的承诺不撤回。冲突目标草稿保持上一显示，不拼接旧前缀与新整句，不将旧译文配新原文；最终整句校正及模型选择不变。 |
| 媒体PCM进度 | 初次正数PCM后仍由主线程每秒检查实际读取时间；连续15秒无正数PCM则通过现有会话停止路径退出ASR/HUD及有界服务清理，普通静音PCM仍算进度，零长度读取不算。Projection/Shizuku共用，不自动重启或更换权限来源。 |
| 手机ASR模型文件 | APK内置语音模型的私有展开文件在每次实际装载前按签名包manifest的长度和SHA-256验证，不再由revision标志和长度跳过；坏文件仅从内置资源修复，用户复制／下载原件不覆盖。显式移到共享目录时按原件哈希确认所有目标，冲突时两份保留，全部校验成功后才释放内部副本。独立下载的实验模型仍待上游固定版本文件哈希核验，不能宣称已完成A14全部内容。 |
| EDITH直接AI路由 | `DshRelay`的短期hint传输不等于推理类型；`TaskClassifier.direct`按本机请求来源、purpose、实际工具执行器及完整请求长度选择REALTIME_HINT／CONVERSATION／TOOL_TASK／SUMMARY_MEMORY／LONG_TEXT与lane。诊断probe只测试用户选定连接（不进行配额替换）；一般请求保留既有记忆同意、免费／非中国供应链及仅配额失败切换规则。备用配置须匹配模型别名和实际供应商，工具／结构化提取备用模型须有相应能力。主模型仍为用户选定项，不新增供应商或费用；实际账号免费额度及HUD待设备验收。 |
| SPP阻塞写入 | 串行IO worker实际开始business或transport ACK写入时启动15秒main-loop deadline；完成或异常取消；只有仍属于当前generation/socket且未完成的操作触发既有SPP失败恢复，Android BluetoothSocket.close中止阻塞操作。队列等待不计入此限制；超时不重发、不宣称未发生对端效果。 |
| 手机显示发送所有权 | `GlassesDisplay`使用已有`RayneoConnection.sendFrame`发送前guard：开始／布局／内容／关闭均捕获当前session epoch，暂停另失效旧内容epoch，关闭／失败／reset使旧排队帧及回调失效。保留真实peer终止和原有超时，不把取消排队当作撤销已经开始的socket写入，也不重放旧帧。 原生语音助手0x0d控制及答案使用同一guard机制，真实wake／type8／有效type11下一轮／本机stop／decline／disconnect使旧轮次失效，final ASR／答案仅废弃未发的partial；LifeLog开关及轮次控制保持原合同。 |
| 验证范围 | 构建／签名、存储／API／同步及定点生产类检查完成，独立审查已闭环。声音模型、真实持续吞吐、功耗及各固件硬件行为按实际输入继续验收。 |
| Fork Android 安装路径（2026-11-26） | 用户选择 #144 为新的 validation 签名基线，applicationId=com.openrayneo.android.validation，versionCode=1144，证书SHA-256 ed9341632021ba4129608624a86309155b8373f01ec9b16dff2e5863eb440965。PR48/49/50 已合入 main，#144 APK构建通过，但与旧validation安装冲突，实际新安装和数据保留尚未验收。旧包不可擅自卸载或清数据；正式包com.openrayneo.android保持原签名策略。更新仅允许同证书且更高versionCode；应用内下载和PackageInstaller已实现，公开Releases和连续真机更新未验收。普通main/PR仅编译，显式main dispatch或当前main的validation-package分支生成artifact；公开范围获准后才使用validation-publish或dispatch的发布开关。 |
| 应用内自更新安装（2026-12-03） | validation 自安装在持有 REQUEST_INSTALL_PACKAGES、APK targetSdk 36 且为自身更新时以 `USER_ACTION_NOT_REQUIRED` 提交，不再重复弹出系统“更新／取消”确认；`setRequestUpdateOwnership` 仅在初次安装生效（更新时为 no-op）且需 ENFORCE_UPDATE_OWNERSHIP，因此不请求。平台或 OEM 仍要求用户操作的路径保留 `STATUS_PENDING_USER_ACTION` 手动确认。安装阶段只由 `PackageInstaller.SessionCallback`（本会话 `onProgressChanged` 的复制字节、`onFinished` 的提交结果）和应用实测字节驱动：验证→复制→安装→完成；安装阶段无真实百分比时显示不确定进度，不用计时器或伪造百分比。进程重启后 `restore()` 一次性确认运行版本并清理会话，残留会话报告为未确认而非成功。 |

| Fork Android 韩语功能（2026-11-25） | PR #23 独立本地字幕已合入，Android #52／main #53构建成功。PR #24（main 3c6a7ba）手机系统语音输入默认ko-KR、保留可选英文／中文；本地韩语数字命令、语言／历史人物与记忆标签显示、韩文Smart Follow字符边界及韩语导航文本解析；国内地图仅显式选择的实验性系统navigation通知，方向与距离严格匹配，冲突拒绝，15秒过期，不保证实际各应用通知格式。保留原协议`zh-CN`页面设置及设备报告语言白名单，不发送未经确认的韩语固件唤醒词／AI语言值；官方AI权限、韩语固件TTS、字体和硬件表现未验证。74项定点JVM断言及Android #54双APK构建、签名、DSH打包与安装包组装通过；用户设备未安装，固定签名仍未设置。 |

**当前主问题：真人声纹漏认与单人误分组。** 已保存真实59.64秒native输入，用户确认仅本人讲话，结果5段／3组、最高匹配0.624（其余0.602／0.399），当前门槛0.70。6份登记参考留一互验有2份仅0.659／0.674；同一native录音A／B互cos0.641。短句特征不稳与登记／匹配标准不协调已有实证，登记ch1与native mono收音差异的独立贡献待验证；当前模型／门槛／档案未因此调整。

本机匿名指标与模型条件集中在`analysis/speaker-debug-2026-11-16/case.json`，公开四人对照音频在其`samples/`；原始本人WAV仍由App的latest策略维护。后续用这些已确认同人及异人样本标定，先核人声／噪声筛选与短句聚合，避免只凭“登记成功”判断可识别。

**其他已知边界：** 官方账户／官方云上传下载／HTTP代理为停用分支；跨设备声纹向量同步未实现，Mac与手机声纹参考独立。Android原生离线录音导入、真实全天后台存活及耗电仍有端侧验收差距。窗口焦点会同步前台标记，但曾发生的唤醒恢复尚无单一因果结论；保留正常连接后先查事件，不盲写AI配置或重复配对。

## 实现与证据入口

- `Sources/OpenRayneoBridge/`：设备接入、记录副本、原生助手、声音分析与桌面API；`Sources/AssistantCore/`：助手引擎。
- `android/app/src/main/java/com/openrayneo/android/`：手机服务、音频／人物／记录、API与同步；`integrations/dsh-go/`：外部Agent适配。
- [核心协议](../docs/protocol.md)维护消息／连接合同及原始逆向索引；[运行指南](../docs/runbook.md)维护构建、安装、故障恢复；[API技能](../.agents/skills/openrayneo-api/SKILL.md)维护精确HTTP参数。
- 唯一旧源差分仍在Ubuntu `openrayneo-lab`归档；`analysis/`保留原始逆向证据、模型实验源和本机指标，构建产物与用户Library资料分别管理。协议／CLI的已发送、设备确认与佩戴可见效果分别核验。
