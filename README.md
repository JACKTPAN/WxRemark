# 微信好友日期备注 (WxRemark)

LSPosed 模块：根据添加好友的时间自动给微信好友备注追加日期，
还能按添加年月自动分标签组，并把备注没有日期后缀的好友单独分一个「无日期后缀」标签。模块界面里有「添加日期」「删除日期」
「按月份分标签」「删除月份标签」四个按钮。

- **适配目标：微信 8.0.81**（versionCode 3240）。官方添加时间字段
  `rcontact.createTime` 已由 Pan 真机日志确认（1.1 探测 SELECTED，
  901/903 个好友命中，日精度，`updated=901, sourceOfficial=901, errors=0`），
  1.2 写死优先使用该字段，候选探测保留为兜底，个别好友无官方值时
  回退最早消息/好友请求时间近似。
- 包名 `io.github.jacktpan.wxremark`（2.17 起，原 `com.pan.wxremark`），版本 **2.17 (versionCode 28)**，与 1.0~2.1
  同一签名，可直接覆盖升级。双入口：经典 Xposed API 82（legacy）+
  libxposed API 102（`META-INF/xposed/`），兼容 LSPosed / Vector。
  minSdk 26。目标环境：REDMI K80 Pro / 澎湃 4.0.4.0 / LSPosed（1.9 起模块 App 不需要 root 授权）。

## 四个按钮（主入口）

打开模块 App（桌面图标「微信好友日期备注」，或 LSPosed 里点模块设置），
界面顶部显示当前状态（日期开关、月份标签开关、上次处理数量），
下面四个大按钮。日期和标签是**两个独立开关**，互不影响：

- **添加日期**：给全部好友备注加官方添加日期后缀
  （备注为空 → `昵称 YYYY-MM-DD`；已有备注 → `原备注 YYYY-MM-DD`；
  已带日期不重复加，日期不同只更新后缀），并开启周期扫描
  （约每 10 分钟），新好友自动补上。
- **删除日期**：**只去掉备注末尾的日期后缀**（`YYYY-MM-DD` 或
  `YYYY-MM`），备注名字原样保留，没有后缀的不动，不恢复备份、
  不动其他字段；同时停用添加。微信服务器同步可能把部分备注恢复
  成带日期版本（Pan 反馈：删完有些好友日期还在、有些已删），
  1.6 加了**日期守护**：删除模式下每 60 秒检查正常好友备注，
  被同步恢复的日期后缀立即再删（日志 `date-watchdog removed=N`，
  无变化不记日志，界面顶部显示最近守护结果）；另外保守改写同步
  写入 `rcontact` 的 `conRemark`（只去掉日期后缀，其他字段照常
  写，不整行拦截）。所以点删除后**等一分钟**再强停微信重开抽查
  几个好友。注意：删除模式下你手动改备注若带 `YYYY-MM-DD` /
  `YYYY-MM` 后缀，也会被守护持续清除。想恢复添加，再点
  「添加日期」即可（添加模式靠原有约 10 分钟周期扫描保持一致）。

- **按月份分标签**：按添加年月自动建标签并把好友分进去，精确到月份。
  标签名形如 `2026-04`（2026 年 4 月添加的好友都在这个标签里），
  依据官方添加时间 `rcontact.createTime`。已有同名标签直接复用，
  没有才新建；你原有的标签不动，好友只会多一个月份标签；
  重复点不会重复建、不会重复加。开启后周期扫描会给新好友自动分。
  **2.0 新增**：同时再建一个「无日期后缀」标签，把备注没有
  `YYYY-MM-DD` 日期后缀的正常好友（与月份标签同一好友筛选，
  没有添加时间的好友也算）单独分进去；带日期后缀的不放进去。
  备注变化后自动同步成员：加了日期后缀自动移出、删了日期后缀
  自动移入（点添加/删除日期后立即同步，手动改备注或同步改备注
  由每分钟标签守护检查增减）。该名字由模块管理：已有同名标签
  会被复用并同步成员。即使暂时没有成员，标签也会建出来。
- **删除月份标签**：配套撤销。只删名字形如 `2026-04` 的月份标签
  和「无日期后缀」标签——从好友身上摘掉并删除标签本身，
  你原有的标签一个不碰；同时停用自动分标签。
  想恢复再点「按月份分标签」。

只处理正常好友（`rcontact.type & 2 = 2`），排除群聊、公众号、
企业微信、系统账号和自己。

### 按钮怎么把指令传给微信（1.9 无 root 广播通道）

1.8 真机截图：模块 App 获取不到 root 权限（Magisk 没给授权，
su 退出码看着正常但命令实际失败），界面提示发送失败。
Pan 要求做不要 root 的版本，1.9 全程不用 su、不弹 root 授权：

- **指令**：点按钮，模块 App 直接发广播
  `com.pan.wxremark.COMMAND`（`setPackage com.tencent.mm`，
  extra 带动作 add/remove/label_add/label_remove 和时间戳）给
  **本空间**微信；微信进程内 Hook 动态注册的接收器收到立即执行
  并记日志 `button broadcast received: action=..`，数据库未捕获
  时先排队、捕获后补执行。点按钮前先打开一次对应空间的微信，
  让模块捕获数据库并注册接收器。
- **结果回报**：微信进程执行完广播回发
  `com.pan.wxremark.RESULT`（extra 动作+处理数量+时间），
  模块 App 界面动态注册接收器，顶部显示最近执行结果；
  界面不再读微信日志文件。ContentProvider 保留为辅助通道。
- **分身微信**：无 root 时广播只能到本空间微信。主空间点按钮
  只管主微信；**分身空间里也装一份模块 App**（LSPosed 主/分身
  双开保持现状，作用域不用改），打开分身里的模块 App 点按钮，
  管分身微信。两个空间各点各的，界面提示也会写清这一点。
- 微信进程自己在自己 files 目录写的标记文件（停用添加、
  标签启用等）不受影响，照常保留；模块 App 不再写微信目录。

执行完**强停微信重开**，备注和标签显示最准（月份标签在
通讯录 → 标签看）。分/删月份标签后模块会清 `ContactLabelCache`
缓存表促使微信重建标签缓存，标签页还不刷新就强停微信重开。

若点按钮没反应：确认对应空间微信已打开、LSPosed 已启用本模块
并勾选微信、给模块 App 开自启动关电池优化、别强行停止/冻结
模块 App 和微信；日志在各微信 `files/wxremark.log`，看有没有
`button broadcast received` 和 `... done:` 行。

## 本地改库，不同步（重要）

模块在微信进程内 Hook WCDB 捕获 `EnMicroMsg.db` 后直接改本地库
（备注 `rcontact.conRemark`、标签 `ContactLabel` 表 +
`rcontact.contactLabelIds`）。这是**本地修改**：不同步服务器、
不同步其他设备；微信重装/换机/清数据后恢复服务器原样
（对应开关开着时模块会在扫描时重新加上；关着不会）。

月份标签要特别注意：本地新建的标签**不同步服务器**，微信的标签同步
会把本地标签删掉——Pan 真机日志已确认：137 个月份标签建好后，
同步把标签总数从 169 删回 32（好友身上的标签 ID 还残留），过一会
又删，所以标签页经常看不到，看起来像没触发，其实功能都执行了。

1.5 为此加了**标签守护**：月份标签启用时，模块每 60 秒轻量检查
月份标签是否齐全，缺失就立即自动重建（优先复用好友
`contactLabelIds` 里残留的旧 ID，推断不出才新分配并同步更新好友
引用；齐全时不写库、不记日志；重建时日志记一行
`label-watchdog recreated=N retagged=M monthLabels=K`，界面顶部
也会显示当前月份标签数量）。另外保守拦截同步删除：只拦「删除目标
全部是月份/无日期后缀标签」的 `ContactLabel` 删除，你原有标签的删除、整表
清空式同步一律放行，靠守护在一分钟内恢复。

所以标签页**偶尔短暂消失属正常**：等一分钟（守护重建）或重开
微信再看。新建标签的 ID 本地分配，仍**可能和服务器以后分配的 ID
撞上**；守护重建是幂等的，不会重复建标签。

## 安装步骤

1. 安装 `WxRemark-2.2.apk`（装过旧版的直接覆盖升级；无 root，
   分身空间也装一份模块 App）；
2. LSPosed / Vector 中主空间和分身空间都启用「微信好友日期备注」
   （已双开的保持双开，作用域不用再改）；
3. 主微信和分身微信各强停后重新打开一次（让新模块代码进进程、
   捕获数据库）；
4. 打开模块 App，点想要的按钮（添加/删除日期、按月份分标签/
   删除月份标签），等约 5 秒，强停微信重开查看备注和标签
   （通讯录 → 标签，应有 `YYYY-MM` 月份标签和「无日期后缀」标签）。
   界面顶部显示最近执行结果（分标签结果含无日期后缀人数）。

## 备份 / 日志 / 文件触发兜底

文件都在各微信数据目录 `/data/user/<用户id>/com.tencent.mm/files/`
（主空间 0，系统分身 999，工作模式分区如 997/998）：

- `wxremark_backup.json`：第一次添加日期前备份的原备注（不覆盖）；
- `wxremark_backup_before_remove.json`：删除日期前备份的当前备注
  （已存在时另存带时间戳文件；绝不覆盖原始备份）；
- `wxremark_backup_before_label.json`：按月份分标签前备份的
  `ContactLabel` 全表 + 好友 `contactLabelIds`（备份失败则中止不改库；
  已存在时另存带时间戳文件）；
- `wxremark_backup_before_remove_label.json`：删除月份标签前的同样备份；
- `wxremark_label_enabled.txt`：月份标签已启用的本地标记；
- `wxremark.log`：日志（`button command received`、
  `scan done: updated=..`、`remove-date done: removed=..`、
  `label-month done: labelsCreated=.. friendsTagged=.. cacheCleared=..
  monthLabels=.. noDateMembers=.. noDateAdded=.. noDateRemoved=..`、
  `remove-label done: labelsRemoved=.. friendsUntagged=.. cacheCleared=..`、
  `label-watchdog recreated=.. retagged=.. monthLabels=.. noDateMembers=.. noDateAdded=.. noDateRemoved=..`（守护重建/无日期后缀成员同步）、
  `date-watchdog removed=..`（日期守护再删被同步恢复的后缀）、
  `date-watchdog rewrote sync conRemark writes: n=..`（改写同步写入）、
  `label-watchdog blocked sync delete of month labels: n=..`（拦截同步删除）、
  `ContactLabelCache cleared: rows=..`）；
- `wxremark_schema.log`：1.1 的表结构诊断（只含列名与统计）。

文件触发保留为兜底（用 root 文件管理器在微信 `files` 目录新建空文件，
微信运行中约 5 秒执行，或强停重开微信）：

- `wxremark_remove_date.txt`：只删除日期后缀，执行后自动生成
  `wxremark_disable.txt` 停用添加，触发文件改名为
  `wxremark_remove_date.done.<时间戳>.txt`（只执行一次）；
- `wxremark_add_date.txt`：删除停用标记并立即添加日期；
- `wxremark_restore.txt`：按 `wxremark_backup.json` 恢复到
  第一次修改前的原备注（只执行一次；注意这和「删除日期」不同，
  恢复会把备注变回最初的样子）；
- `wxremark_disable.txt`：停用添加扫描；删掉它并点「添加日期」
  即可恢复添加；
- `wxremark_label_month.txt`：按月份分标签并启用自动分；
- `wxremark_remove_label.txt`：删除月份标签并停用自动分。

## 构建

手工构建（无 Gradle）：`bash build.sh`
（javac + d8 + aapt + zipalign + apksigner；经典 Xposed API 用本地
`stub/` 编译，stub 不打进 APK；libxposed API 102 入口编译需要
`libs/libxposed-api-102.jar`——该 jar 是二进制、未随源码仓库推送，
构建前请自行获取官方 libxposed api 102 jar 放到 `libs/` 下，
仅编译期依赖、不打进 APK。签名用本地自生成 keystore
`signing.keystore`（未随仓库推送，首次构建自动生成；覆盖升级需用
同一签名，keystore 密码通过环境变量 `WXREMARK_KS_PASS` 传入）。）

## 验证状态

1.1 已真机验证：微信 8.0.81，`rcontact.createTime` 为官方添加时间，
901 个好友备注全部更新、0 错误。
1.3 已真机执行（Pan 日志）：添加日期扫描 `unchanged=901`（备注早已
带日期），按月份分标签 `labelsCreated=137 friendsTagged=901
errors=0`，即标签已建好分好；但 Provider 回报报
`Unknown authority com.pan.wxremark.provider`，界面状态没更新，
标签页也未确认刷新显示。
1.4 针对这两点修复：指令以 root 文件触发为主、Provider 为辅且失败
只记一次；界面状态改读微信日志解析最近执行结果；分/删标签后清
`ContactLabelCache`。1.4 已通过构建验证（见交付报告），但
**未真机实测**。Pan 装上确认：① 点「按月份分标签」→ 打开微信等
5 秒 → 强停微信重开 → 通讯录 → 标签里应有 `YYYY-MM` 标签且好友
已分入；② 回模块界面，顶部应显示日志里的最近执行结果和处理数量；
③ 日志应有 `file trigger: label_add`、
`ContactLabelCache cleared: rows=..`、
`label-month done: ... cacheCleared=..`，且不再每次刷
`report err: Unknown authority`。
1.5 针对真机日志确认的「同步反复删本地月份标签
（169→32）」加标签守护（60 秒检查自动重建 + 保守拦截只删月份
标签的同步删除），界面显示当前月份标签数量。1.5 已通过构建
验证，但**未真机实测**。Pan 装上确认：覆盖安装后打开模块 App
点「按月份分标签」，打开微信等 5 秒，强停重开看通讯录 → 标签
应有 `YYYY-MM` 标签；之后标签页偶尔消失等一分钟应自动回来；
日志看 `label-watchdog recreated=.. monthLabels=..` 或
`label-watchdog blocked sync delete...`，界面顶部显示当前月份
标签数量。labelID 与服务器分配冲突风险同前（见上）。

1.6 针对 Pan 反馈「点删除日期后有些好友备注日期还在、有些已删」
加日期守护：删除模式每 60 秒再删被服务器同步恢复的日期后缀，
并保守改写同步写入的 `conRemark`（只去后缀）；界面显示日期守护
最近结果。月份标签在删除日期后保留属正常（两个独立开关）。
1.6 已通过构建验证，但**未真机实测**。Pan 装上确认：覆盖安装
后点「删除日期」→ 打开微信等一分钟（守护跑一轮）→ 强停微信
重开 → 抽查几个好友资料，备注日期应全部去掉、月份标签还在；
日志看 `date-watchdog removed=..`（无被恢复后缀时不记日志）。

1.7 针对真机日志「点删除日期、触发文件已写入，但微信侧只有添加
扫描、没有 file trigger: remove」做冗余修复：旧 poll 线程先同步查
Provider 再看触发文件，模块 App 被冻结/强停时 binder 查询可能挂住
整个 poll（连守护一起）。1.7 改为：文件触发最先查；周期 scanOnce
开头也查全部触发文件（任一线程活着就能执行）；Provider 查询放
独立线程加 2 秒超时；日期/标签守护拆独立线程；poll 每 5 分钟
心跳日志 `poll alive: mode=.. triggers=remove=..,add=..,...`
（心跳停了说明 poll 卡住，看最后一行状态定位）。按钮 root 写
触发文件后 chmod 666 + chown 回微信 uid + restorecon 并回读
验证，全部成功才提示「已写入并验证」，失败明确提示授权 root，
不再假报；同时清掉相反动作的残留触发文件。删除模式下周期扫描
绝不做添加扫描（只分标签/守护）。1.7 已通过构建验证，但
**未真机实测**。Pan 装上确认：覆盖安装 → 重启手机或强停微信
重开 → 点「删除日期」看提示「触发文件已写入并验证」→ 打开微信
等一分钟 → 强停重开抽查备注日期应去掉；日志应有
`file trigger: remove`、`remove-date done: removed=..`，之后只有
`poll alive` 心跳、不再有添加模式 `scan done`。

1.8 针对真机日志「01:46 点删除日期、触发文件 su 验证已写入，但
poll 心跳 triggers=remove=false，微信进程看不见 root 写的文件」
改广播主通道：微信进程动态注册 `com.pan.wxremark.COMMAND`
接收器（RECEIVER_EXPORTED），收到立即执行、日志
`button broadcast received`，同一次点击多份广播按 action+时间戳
去重，数据库未捕获时排队补执行。分身支持：Pan 已 LSPosed 双开，
问题只在指令通道；按钮 root 枚举 `/data/user/*` 的微信目录逐个
`am broadcast --user` + 逐目录写触发文件（chcon --reference 参照
wxremark.log 上下文）。界面读日志改 su 读全部用户日志并显示失败
原因。1.8 已通过构建验证，但**未真机实测**。Pan 装上确认：
覆盖安装 → 主/分身微信各强停重开一次 → 点「删除日期」看提示
「指令已广播到 N 个微信空间」→ 打开微信等 5 秒 → 强停重开抽查
备注日期去掉、月份标签还在；分身微信同样抽查；日志应有
`button broadcast received: action=remove` 和
`remove-date done: removed=..`。

2.0 新增「无日期后缀」标签分组：月份标签启用时另建该标签，收备注
没有 `YYYY-MM-DD` 后缀的正常好友；守护每分钟检查成员与备注是否
一致并增减，同步删除该标签会被保守拦截、删掉后自动重建；
删除月份标签时一并删除。保留 1.9 无 root 广播通道。2.0 已通过
构建验证，但**未真机实测**。Pan 装上确认：覆盖安装 → 打开微信
一次 → 模块 App 点「按月份分标签」等 5 秒 → 强停微信重开 →
通讯录 → 标签应有月份标签和「无日期后缀」，点进去应是备注没有
日期后缀的好友；再点「删除日期」等一分钟，「无日期后缀」人数
应变多；点「添加日期」后应变少。日志看
`label-month done: ... noDateMembers=..`。

2.1 修 998 分身空间不生效：主空间/999 系统分身可用、998（MiApp XSpace
第三个分身）legacy 入口不注入且无日志，而 998 里 API 102 模块正常。
改动：① 新增 libxposed API 102 入口 `MainHook102`
（`META-INF/xposed/java_init.list` + `module.prop` + `scope.list`），
与 legacy 入口共用同一套 Hook 逻辑，静态标志防同一进程重复注入，
Hook 安装抽象为 legacy `XposedBridge` / API 102 `XposedInterface.hook`
两实现；② 早期日志：入口一进来就写
`appInfo.dataDir/files/wxremark.log`（998 下应为
`/data/user/998/com.tencent.mm/files/wxremark.log`），记录
entry/package/process/dataDir/uid，数据库捕获前也有文件——有文件
说明已注入、没文件说明框架没注入；③ 进程判断放宽：只跳过
`包名:子进程`，分身进程名与包名不一致时放行；④
`Application.onCreate` 后重试 WCDB hook 并注册广播接收器。
保留 2.0 全部功能与无 root 广播通道。2.1 已通过构建验证，但
**未真机实测**。Pan 在 998 确认：把 2.1 装到 998 空间（覆盖 1.9），
LSPosed 里 998 作用域保持勾选微信，强停 998 微信重开，等 30 秒看
`/data/user/998/com.tencent.mm/files/wxremark.log` 是否生成、里面
`entry=` 是 api102 还是 legacy、有没有 `captured EnMicroMsg.db`；
然后打开 998 里的模块 App 点按钮抽查。主空间/999 同样覆盖升级
抽查一次，确认没被双入口影响（日志应只有一份 loaded，另一入口
显示 `duplicate entry ignored` 或不出现）。

2.2 继续修 998 工作模式分区不生效：2.1 已装 998、LSPosed 显示
API 102 且作用域已勾微信、重启后仍无日志，而 998 里其他 API 102
模块正常。排查发现最可能根因：2.1 核心类 `MainHook` 与 API 102
入口仍引用 legacy `de.robv` 类（`XC_MethodHook` 等），API 102 注入时
框架可能不提供 legacy 类，核心类加载/验证失败导致入口静默死亡、
连早期日志都写不出。2.2 改动：① 核心逻辑与 API 102 入口彻底
去除 legacy 引用（自有 `HookParam`），legacy 入口独立为
`MainHookLegacy`（`assets/xposed_init` 指向它），API 102 框架下
永不加载；② API 102 三个回调 `onModuleLoaded` / `onPackageLoaded` /
`onPackageReady` 都尝试 init，防重复但允许后续回调带更好
ClassLoader 重试 WCDB hook；③ 早期日志多路径兜底：
`dataDir/files`、`/data/user/<userId>/com.tencent.mm/files`、
`/storage/emulated/<userId>/Android/data/com.tencent.mm/files`
（userId=uid/100000），任一能写就写，另有 logcat。保留全部功能
与无 root 广播。2.2 未真机实测。Pan 确认：2.2 装到 998 覆盖 2.1，
强停 998 微信重开等 30 秒，看
`/storage/emulated/998/Android/data/com.tencent.mm/files/wxremark.log`
（或内部目录同名文件）是否生成、entry= 哪一行、有没有
`captured EnMicroMsg.db`，再打开 998 模块 App 点按钮抽查；
主空间/999 同样覆盖抽查。

## 当前状态（2.2，真机）

- **主空间与 999 系统分身可用**：添加/删除日期、按月份分标签、
  无日期后缀分组、日期/标签守护均已真机执行。
- **998 工作模式分区未解决**：2.2 已能注入 998 微信（API 102
  入口、WCDB 方法 Hook 成功、广播指令能收到），但数据库实例
  一直未捕获（日志无 `captured EnMicroMsg.db`，指令排队
  `broadcast queued until db captured`），所以 998 里点按钮
  不执行。997/998 为 MiApp 工作模式分区，999 为系统分身。

## 2.3 (998 数据库捕获修复, 未真机实测)

针对 2026-12-31 998 日志: API 102 注入、WCDB 方法 Hook、广播接收
都成功, 但始终无 `captured EnMicroMsg.db`, 指令一直
`broadcast queued until db captured`, 且微信进程多次重启后队列丢失。

- Hook 按 ClassLoader identity 去重而非全局布尔: onPackageLoaded 的
  defaultClassLoader 先 Hook 成功后, onPackageReady /
  Application.onCreate 的正式 ClassLoader 仍会再 Hook, 避免挂在
  没人调用的那份 WCDB 类上;
- 捕获兜底扩到构造器 + `rawQuery`/`query`/`compileStatement`/
  `beginTransaction*` (thisObject 即实例), 打开时机错过、只读不写
  也能捕获;
- 路径判断大小写不敏感; 路径对不上时查一次 `rcontact` 表兜底
  认库, 并记录被拒候选路径与每种方法首次命中 (`wcdb hit ...`),
  下次日志能直接区分"回调没触发"还是"被过滤挡掉";
- 待执行指令改多条队列并落盘 `wxremark_pending.txt`, 进程重启
  不丢, 捕获后顺序补执行;
- 已捕获实例的热路径直接返回, 不再每次写库都反射 `getPath`。

Pan 确认: 2.3 装到 998 覆盖 2.2, 强停 998 微信重开并进入主界面
等 30 秒, 看日志应有 `wcdb hit ...` 与 `captured EnMicroMsg.db`;
再点「添加日期」, 应执行而不是排队。若仍无 `wcdb hit`, 说明微信
主进程根本没走 WCDB Java 层 (或账号未登录进主界面); 若有 hit
但 candidate rejected, 把那行 path 发回。

## Zygisk 版 (zygisk/)

不依赖 LSPosed 的 Zygisk 注入版，与 LSPosed 版共用 `MainHook` 核心逻辑：
native 层注入 `com.tencent.mm` 进程，加载 dex 后用 Pine 做 Java 方法 Hook，
KernelSU WebUI 提供操作界面（空间扫描、注入空间选择、添加/删除日期、月份标签、日志）。

构建：`bash zygisk/build-zygisk.sh`（需 JDK、Android SDK/NDK、Pine AAR，见脚本注释）。
刷入需 KernelSU + Zygisk 实现（如 ZygiskSU/Zygisk Next），与 LSPosed 版不要同时启用。

已知问题：主空间微信可能卡死（排查中）；998 空间若有 tinker 热补丁，
补丁代码绕过 WCDB Java 类，两个版本都无法捕获账号库，需禁用补丁。
