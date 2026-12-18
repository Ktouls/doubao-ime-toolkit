# 简单鹤音形挂载 · 简码保留版（豆包输入法 · LSPosed 模块）

## 最新版：`feat/comma2-cn3`（与远程现有版本的区别）

> 本分支为**独立试验分支，不合并**进 `main` / `single-only` / `xhyx`；现有版本保持原样。
> 以下只列最终差异（不含中间迭代过程）。

### 新功能：输入态「逗号键选第 2 / 中英键选第 3」

- 当处于**中文 26 键板**（双拼）且仍有预编辑/候选时，在**逗号键**位置覆盖一个「2」按钮、**中英切换键**位置覆盖一个「3」按钮；点击分别上屏当前候选栏第 2 / 第 3 个候选，随即隐藏。
- 按钮**直接盖在原生键上**（不依赖原生按键事件，也不改原生逗号/中英键本身）：位置、大小按底排键实测矩形计算，并随「键盘高度调节」自动缩放（顶 = 0.745×h + 56、底 = h − 20，四周多盖 3px）。
- **外观与字母键一致**：
  - 底色 / 按下色 / 文字色跟豆包 skin 深浅色：
    - 浅色：`#FFFFFFFF` / `#FFBDC2C8` / `#FF000000`
    - 深色：`#FF737373` / `#FF4D4D4D` / `#FFF8F8F8`（由 skin 的半透明白叠 `#3D3D3D` 合成的不透明实色）
  - 字体：`KeyboardView.getQiheiTypeface()`（qihei），字重 380；字号 `0.076956 × 键盘高`（随键盘高度缩放）。
  - 圆角：`0.112 × 按钮高`；无阴影。
  - 按压反馈：复用豆包 `KeyboardJni.PlayKeyClick(KeySound.KEYBOARD, KeyVibrate.STANDARD)`，跟随键盘声音/震动设置。
- **仅在中文 26 板显示**：用 `KeyboardJni.getCurrentKbdType()` 判断（`kPinyin26 = 0`）；切数字 / 符号 / 英文等板式一律隐藏（即使候选栏/组合态还在）。
- **隐藏时机**：提交上屏（`executeCommit` / `DoCommit` / `commitText`）、输入框切换（`ImeService` 的 `onStartInput` / `onFinishInput` / `onStartInputView` / `onFinishInputView`）、展开更多候选栏（`notifyMoreCandidateSnapshot`）、键盘可见性变化/重建、删除键上滑清空（`hasPreedit()` 为 false 兜底）、键盘收起；另有 300ms 看门狗按状态重贴或隐藏，深浅色切换/键盘重建后自动改挂到当前 `KeyboardView` 的 parent。
- **长编码也有效**：编码超过 4 码（模块不再注入、交给豆包原生候选）时，仍用候选栏原始快照 `barCode / barWords` 提供第 2 / 第 3 候选。
- **日志默认开启**：`cfgDebug = true`（忽略 `jdh_config` 的 `debug=0`），继续双目录写 `Download/jdh_he_日期.log` 与豆包 `files/jdh_he_日期.log`，每日清理。

## v3.8 更新（豆包 1.5.8 适配 + 功能键显示修复）

- 适配豆包输入法 **1.5.8**（versionCode 100508018）：空格上屏改走 `KeyboardJni.executeCommit`，新增 `commitForSpace` 布防。
- 防串码保护窗 `stale_guard_ms` 默认下调至 **100ms**，打快时空格更跟手；可在 `/sdcard/Download/jdh_config` 覆盖（设 `0` 完全关闭）。
- 编码比较前规范化单引号，兼容豆包 `da'j` 这类带音节分隔符的编码。
- **修复候选栏功能键（手写找字）图标与文字错位、白框串位**：同步渲染类型数组 `args[7]` 与首选高亮标志 `args[10]`，手图标、功能键文字、白框三者对齐。
- 三个版本签名不变（`c98b2032…`），可互相覆盖安装。

### 日志版（资产名带 `-log`）

- **日志默认全开**（`debug=1` 内置，忽略 `jdh_config` 的 `debug=0`）；记录候选快照、点击、上屏、空格替换、失效原因等，适合反馈"候选与上屏不一致"类 bug。
- 同时写入两处，均为**每日一清**（旧的 `jdh_he*.log` 自动删除）：
  - `/storage/emulated/0/Download/jdh_he_日期.log`（Android 10+ 通过 MediaStore 写入，无需存储权限）
  - `/storage/emulated/0/Android/data/com.bytedance.android.doubaoime/files/jdh_he_日期.log`
- **无 root 可用**：NPatch 内置或普通 LSPosed 安装均可写入（写的是豆包自己的目录）。
- 反馈时把当天对应的 `jdh_he_日期.log` 发出即可。

---


把 **简单鹤（jde）** 的音形码挂到 **豆包输入法** 自带的小鹤双拼候选栏上。
简单鹤的候选排在前面，豆包自己的候选**原样顺延在后、一个都不删**；
长句拼音完整交还豆包，不动它的整句与智能联想。

**一简 / 二简 / 三简全部保留**（简单鹤的简码体系不动）。
四码分两种：该码**有单字**就只挂单字与符号（词交给豆包）；该码**没有单字**才保留词。
四码首选若是单字，不分常用生僻，一律固定第 2，豆包首选占第 1。

- 适用：豆包输入法 `com.bytedance.android.doubaoime`（实测 1.5.7）
- 环境：Android 8.0+，LSPosed / NPatch 内置
- 许可证：GPL-3.0（词库派生自 GPL-3.0 上游方案）

## 两个版本，怎么选

同一套代码，两个分支，**只有四码处理不同**。

| | 简码保留版（本分支） | 完整版 |
|---|---|---|
| 分支 | `single-only` | `main` |
| 版本 | **3.7** | **3.7** |
| 一简 / 二简 / 三简 | 全留 | 全留 |
| 四码：单字与符号 | 挂 | 挂 |
| 四码：该码有单字 | 只挂单字与符号，**词不挂** | 全挂 |
| 四码：该码无单字 | **保留词**（否则整码丢空） | 全挂 |
| 四码候选位次 | 首选是单字时，该字固定第 2、豆包首选第 1 | **不动**，原顺序 |
| 编码 / 候选项 | 137,228 / 203,255 | 137,228 / 217,805 |
| 词库 / APK | 2.3 MB / 1.29 MB | 2.4 MB / 1.36 MB |
| 适合 | **日常用**：四码打单字更准 | 原汁原味，词也在候选栏第一屏 |

- [下载 简码保留版 3.7](https://github.com/Ktouls/simplehe-doubao-ime/releases/download/v3.7-single/SimpleHe-DoubaoIME-3.7-single.apk)（本页）
- [下载 完整版 3.7](https://github.com/Ktouls/simplehe-doubao-ime/releases/download/v3.7-full/SimpleHe-DoubaoIME-3.7-full.apk)

两个版本签名相同（`c98b2032…`），可以互相覆盖安装，也可以按需来回切换。

## 候选顺序

**一简 / 二简 / 三简**：简单鹤原样置顶，不做任何筛选 —— 这是方案的核心。

**四码**：分两种情况。

- 该码**有单字** → 只挂单字与符号，词不挂，交给豆包。简单鹤首选若是**单个汉字**，不分常用还是生僻，一律固定在**第 2 位**，豆包首选占第 1 —— 手机打四码字远少于打四码词，位置统一比"判断它常不常用"更省心。
- 该码**没有任何单字** → 保留原样的词（`smuh → 什么时候`），否则这个四码就整个丢空。

```
jde   →  简单鹤                      三简，不动
jd    →  简单 见到 觉得               二简，不动
csn   →  悰 䈡 + 豆包整句候选          三码全留
uiqk  →  事情 鲥 实情                 四码单字：豆包「事情」第 1，鲥 固定第 2
bcu   →  豆包首选 包                  常用字不特殊，照样第 2
hvld  →  豆包首选 䏨                  有单字 → 词剔除，只剩生僻单字
smuh  →  什么时候                    无单字 → 词保留，豆包候选顺延
oyy   →  ① Ⅰ ㊀ （一） -1            符号不触发让位，仍在最前
jdh   →  豆包自己的候选               四码多字词已剔除
```

两版在 `hvld` 上的差别：

```
简码保留版（本包）  →  豆包首选 䏨            （该码有单字，词被剔除）
完整版              →  回来 会来 䏨 豆包候选…  （原样，词保留、位次不动）
```

---

## 一、它做了什么

只有三个 Hook 点。

| Hook | 作用 |
|---|---|
| `KeyboardJni.notifyCandidateBarSnapshot` | 候选栏：把该码下简单鹤的候选排在最前，豆包候选顺延 |
| `KeyboardJni.DoFunctionKey` / `DoCommit` | 空格：上屏简单鹤首选 |
| `KeyboardJni.onCandidateBarItemButtonUp` + `InputConnectionWrapper.commitText` | 点击：让上屏的字等于你点的那一格 |

### 为什么需要这些 Hook

豆包有几个细节，靠猜会一直做错，反编译 dex/smali 才能确定：

**1. 候选快照 37 个参数，编码和模式都在里面**

```
notifyCandidateBarSnapshot(J I [String [String [String [String String [I ... Z J I)V
```

| 下标 | 含义 |
|---|---|
| 2 | 候选词数组（显示用） |
| 6 | 当前编码串 |
| 8 | 候选 ID（与 arg2 等长） |
| 10 | 候选类型 |
| 18 | 偏移数组（长度通常是 `min(arg2,arg8,arg10)+1`） |
| 27 | `KeyboardInputMode`，`3` = 小鹤双拼 |

`args[27] == 3` 就是"现在是小鹤双拼"，每次刷新都带过来。
用它判断模式，不必反射 `SettingsConfigNext`、也不必读文件。

**2. 点击上屏走 native，改字符串没用**

```java
public native void onCandidateBarItemButtonUp(int, int, int, String, String, String, String, int, int, boolean, boolean);
```

真正的取词和上屏在 `libkeyboard.so`，它**按引擎自己的候选 ID** 取词。
Java 侧我们塞进 `args[2]` 的词、改过的 `expectedText`，对它只是标签。

所以"改标签"这条路原理上不通 —— 空格能成（走 `DoCommit`，Java 方法），
点候选不成，就是这个原因。

**3. `args[1]` 就是被点的格索引**

真机日志（`CLICKUP`）：

```
点第 1 格：[0]0 [1]0 [2]0 [3]"我"   [5]"w"
点第 2 格：[0]0 [1]1 [2]1 [3]"从你" [5]"csn"
点第 3 格：[0]0 [1]2 [2]2 [3]"达"   [5]"da"
```

有了索引，就不必用词去猜"用户点的是哪一格"。

### 点击对齐的做法

1. 候选快照时记录整屏 `shown[]`（我们画上去的每格文本）和当时的编码；
2. 点击抬起时，读 `args[1]` 作为格索引 → 目标词 = `shown[index]`；
3. **校验 `画面编码 == 当前编码`**，不符就不干预；
4. 在 `DoCommit`（Java 记账）和 `InputConnectionWrapper.commitText`
   （真正落到输入框）两处，把"豆包准备上屏的那个词"换成目标词。

5. 注入格（我们自己画上去的那几格）是"假候选"，ID / 类型都借用豆包自己的候选。
   借哪个有讲究：**必须借"普通词类型"（`type == 1`）的候选**，所以代码里扫第一个
   `types[i] == 1` 作为种子。借到推荐图标、用户词、工具项这类 `type`，豆包会把这一格
   当成"可操作候选项"，单击就弹「固定首位」气泡而不上屏（3.6 修的正是这个）。

第 3 步是 2.4 补上的关键校验。之前漏了它，`mwufme`（简单鹤无此码）会取到
上一帧 `mwuf` 的画面，把豆包的「没什么」替换成「美神」。

---

## 二、安装

### LSPosed

1. 安装 `apksigner` 签过的模块 APK；
2. LSPosed 里启用，作用域勾 `com.bytedance.android.doubaoime`；
3. **强停**豆包，重新打开，切到小鹤双拼。

### NPatch 内置

1. 把模块 APK 放进 NPatch 的模块列表，内置到豆包；
2. 安装内置产物，强停重开。

### 自己打包的人注意（Android 11+）

`targetSdk >= 30` 的 APK，`resources.arsc` 必须以 **STORED（未压缩）+ 4 字节对齐** 存放，
否则解析阶段就报 `INSTALL_PARSE_FAILED_RESOURCES_ARSC_COMPRESSED`，表现为"文件不被识别成安装包、
系统安装器不弹界面"。`tools/repack.py` 从 3.6 起自动处理并校验这一点。

模块没有桌面图标、没有管理页，这是有意的（纯挂载，不占地方）。

---

## 三、配置

放 `/sdcard/Download/jdh_config`，改完**强停豆包重开**生效。
不存在时用默认值。

```ini
enable=1              # 总开关
min_exact_len=1       # 介入的最小码长，1 = 一简码也介入
merge_all=1           # 全塞：简单鹤在前，豆包顺延
max_total=24          # 单码候选上限（个别符号码有 89 个，必须封顶）
merge_prefix=0        # 没精确命中时用较短码顶上，默认关
click_fix=1           # 点击对齐
click_ttl_ms=2500
space_override=1      # 空格上屏简单鹤首选
space_ttl_ms=1500
stale_guard_ms=800    # 快照新鲜度保护：输入刚变、候选栏还没刷新时，空格交还豆包；0=关闭
typeface_cache=1      # MIUI 字体回退缓存：不开会因每次重绘重建 FontCollection 而掉帧；0=关闭
debug=0               # 默认 0（只写 INIT/ERR），排查问题可改 1
```

1.x 的两个老开关仍然有效：`jdh_enable` 首行 `0` 关闭；`jdh_mode` 仅作记录。

日志：`/sdcard/Download/jdh_he.log`

| 标签 | 含义 |
|---|---|
| `EXACT` | 候选合并结果 |
| `CLICK` | 点击的格索引、显示词、引擎词 |
| `CLICKUP` | 不干预的原因 |
| `CLICKFIX` / `COMMITFIX` | 上屏对齐了 |
| `SPACEPUT` | 空格替换了 |
| `TAP` | 点击判定打点：格索引、按住时长、系统长按阈值、该格 `id`/`type`；超阈值会标注 |
| `CLICKMISS` | 点击后上屏的文本与「显示格」「引擎词」都不符（对齐盲区） |
| `LONGSKIP` | 超长码交还豆包（带双拼切分，供分析） |

`EXACT` 里的 `注入格种子=格N` 表示注入格借用了第 N 格的 ID/类型；
`TAP` 里的 `type` 若等于 1 才是普通词。遇到"单击弹出固定首位"，先看这两行。

---

## 四、词库

词库**不在仓库里**（它是上游码表的衍生物）。用脚本从 Rime 方案目录生成：

```bash
python3 tools/gen_dict_single.py /path/to/rime-JDhe-CyIME assets/jdh_dict_multi.txt
# 输出：137,228 码 / 203,255 候选项 / 2.33 MB
```

规则：

- 只从 `jde.dict.yaml`（主码表）+ `jde_ext.dict.yaml`（扩展字集）取词条；
- **码长 ≤ 3（一简/二简/三简）全部保留**，不做任何筛选；
- **码长 = 4，且该码有汉字单字**：只保留汉字单字（U+4E00–9FFF / U+3400–4DBF）与符号，含汉字的多字词剔除；
- **码长 = 4，且该码没有任何单字**：原样保留（词也挂上），否则这个四码会整个丢空；
- 编码限小写字母 1~4 位；
- 同码内去重、保持 yaml **文件行序**（行序就是简单鹤的候选顺序，不能重排）。

被剔除的内容（这是本分支的核心区别）：

| 类别 | 例子 | 处理 |
|---|---|---|

| 快捷词 | `jd → 简单 见到 觉得`、`jde → 简单鹤` | 整码剔除 |
| 多字词候选 | `aabo → 阿伯 阿` 只留 `阿` | 剔除非单字候选 |
| 码长为 4 的多字词 | `jdh → 接电话 简单鹤 …` | 整码剔除 |

同码有多个汉字时（如 `a → 啊 爱`）全部保留，仍按简单鹤顺序排列——
这是简单鹤的回退字逻辑，属于单字范畴。

需要完整版（含快捷符号/快捷词）请用 `main` 分支的 `tools/gen_dict.py`。

`jde.dict.yaml` 191,096 行全是 2 列（没有权重列），**行序就是排序**，
不能重排 —— 这一点必须原样保留。

生成后放到 `assets/jdh_dict_multi.txt`，再打包。

---

## 五、构建

```bash
export ANDROID_SDK_ROOT=/path/to/android-sdk   # 需要 build-tools + platform android.jar
bash build.sh
```

流程：`aapt2 compile` → `aapt2 link` → `javac` → `d8` → 塞 assets → `zipalign` → `apksigner`。

`libs/api82.jar` 是 Xposed API，**只在编译期用，不能进 dex**（否则触发 Xposed 两铁律）。
`build.sh` 末尾会检查 dex 里没有 `de/robv/android/xposed` 类定义。

### 没有 aapt2 的机器

`tools/repack.py` 是备选路线：以一个已签名的旧 APK 为壳，替换 `classes.dex`
与 `assets/`，等长改写 AXML 里的 versionName，再 zipalign + apksigner。
适用于只改代码、不改资源的迭代（例如 aapt2 是 x86_64 二进制、跑在 arm64 设备上
会 `Exec format error` 的情况）。

签名：仓库**不含任何 keystore**。自己生成一个，覆盖安装需要与之前签名一致
（升级才不用卸载）。

```bash
keytool -genkeypair -v -keystore debug.keystore -alias jdh \
  -keyalg RSA -keysize 2048 -validity 10000 \
  -storepass android -keypass android -dname "CN=JDH, OU=Dev, O=Dev, C=CN"
```

---

## 六、已知限制

**长句中途用形码筛选：不做。**

双拼每个音节在字符串里是定长 2 字母（`wo|zd|ce|ui|yi|xx` = 我在测试一下），
简单鹤的"音节 + 形码"是 2 + 2 = 4 字母。于是

```
"1 个音节 + 2 形码" 与 "2 个音节" 在字符串上完全相同
cs|na  ==  csn|a
```

没有分隔符就无法可靠区分。硬做就是靠猜，猜错会把豆包的长句结果改坏，
所以这一档先不做。

`LONGSKIP` 会记录每个不同超长码的样本（带双拼切分，上限 60 条），
攒够数据再决定是否做"末段 4 码优先"的启发式。

**不做 PC 版的这些特性：**

| PC 版 | 为什么不做 |
|---|---|
| 辅助码提示 | 豆包候选只有"词 + 注释"两个视觉位，注释还要跟候选类型竞争 |
| 字根拆分 `[扌斥]` | 需要 OpenCC 滤镜 + `ChaiPUA` 字体，豆包候选栏字体不可控，会出方框 |
| `⌃` 简快码提示 | 占豆包的注释位 |
| `//` 造词 | 要写豆包的用户词典，只会污染它的自学习 |
| 反引号反查 / 部件拆字 | 需要 Rime 的 `recognizer` 和独立词典，豆包没有对应通道 |
| 固词 / 置顶造词 | 那是 Rime 的候选重排，豆包排序是整句概率模型 |

一句话：**在豆包候选栏里能自然表达的，只有"哪些词排前面"。**

---

## 七、版本历史

| 版本 | 关键改动 |
|---|---|
| 1.0–1.2 | 只写候选数组第 0 格；空格用 1200ms 时间窗；模式靠反射 + 读 `/sdcard` |
| 2.0 | 只改第 0 格，其余交还豆包（过度保守） |
| 2.1 | 全塞：简单鹤 + 豆包顺延；改用 `args[27]` 判模式；词库后台加载 |
| 2.2 | 触摸按下时冻结画面，用配对表对齐上屏 |
| 2.3 | 确认点击走 native；用 `args[1]` 格索引；在 `commitText` 上对齐 |
| 2.4 | **修跨编码误替换**：所有放手路径作废画面，点击前校验编码一致 |
| 2.5 | **修非汉字原生候选漏替换**：记录豆包原生第 0 格，修复 `of`/`or`/`oa`/`on` 快捷符号与 `sm`（`SM`）空格/点击不上屏简单鹤首选的问题，并在 `commitText` 补空格兜底 |
| 2.6 | **性能优化**：`HeLog` 改为后台单线程异步写盘并默认关闭过程日志；`merge()` 去除 `HashSet`/`ArrayList` 热路径分配；词库改为单遍手写切分加载、消除启动 `NPE` 并跳过后台子进程 |
| 2.7 | **深层优化与加固**：词库改为 `int[]` 编码索引 + 单一 `byte[]` 池（仅 3 个常驻数组、~3.2MB 内存，消除 ~50 万堆对象 GC 负担）；修复去重后 `args[3]`/`args[4]` 辅助串错位；精确 Hook 5 参 `DoCommit`；跨码清理残留状态并收窄尾格；仅放行输入法主进程 |
| 2.8 | 修长句分段选词错位：点击候选后若未触发上屏且剩余编码缩短，自动锁定分段选词态并将后续尾段全程交还豆包，直至整句上屏或清空编码 |
| 2.9 | 修 `oyy` 丢候选：`gen_dict.py` 的「清理 ① 占位」曾误删 `oyy` 的正规 `①`；新增 `RESTORE` 表只补回 `oyy`，四码冗余位保持删除 |
| 3.0 | 单字版分支：只挂汉字单字，剔除快捷符号/快捷词/多字词 |
| 3.1 | 生僻字让位于常用词：四码若含扩展生僻字，则主表候选一并挂上、生僻字垫底 |
| 3.2 | 四码生僻字自动让位：判断首选是否生僻字（GB2312 一级 3755 常用字为界），生僻则豆包首选占第 1、简单鹤字排第 2 |
| 3.3 | 四码单字一律让位：取消常用字判断，首选只要是汉字单字（不分常用/生僻）就固定排第 2；删去 `common_chars.txt` |
| 3.4 | 四码不再挂词：词库生成侧剔除四码全部含汉字多字词，四码只剩单个汉字与符号。候选项 77,916 → 67,208 |
| 3.5 | **四码无单字则保留词**：该码没有任何单字时（如 `smuh → 什么时候`）候选原样保留，不再整码丢空；有单字的四码仍只留单字与符号。候选项 67,208 → 203,255 |
| 3.6 | 修「单击注入候选弹出固定首位」：注入格改为借用第一个普通词类型（`type == 1`）候选的 ID/类型，不再借末位（末位可能是推荐图标、用户词、工具项，豆包会把那格当操作项）。新增 `TAP` / `CLICKMISS` 打点、`INIT` 打印系统长按阈值。同时修打包：`resources.arsc` 改为 STORED + 4 字节对齐，Android 11+ 不再装不上 |
| **3.7** | **修扩展区汉字不被当单字**：`𫵷`、`𨭉` 这类扩展 B 区及以上的字在 Java 里占 2 个 char，`isHanChar` 原来用 `length()==1` 判断，把它们当成非单字 → 首选是这类字时**不触发让位**、字赖在第 1 位。改为按 `codePointCount` 判断并纳入扩展 B–H。词库脚本 `is_han` 同步放宽，48 个"只有扩展区单字"的四码之前被误判成"无单字"、把词留下了，现已正确剔词 |

---

## 八、许可证与致谢

- 本项目：**GPL-3.0**（因为分发的词库派生自 GPL-3.0 的上游方案）
- 码表作者：**简单**
- 上游方案：[rimeinn/rime-JDhe](https://github.com/rimeinn/rime-JDhe)（GPL-3.0）
- 安卓适配版：[Ktouls/rime-JDhe-CyIME](https://github.com/Ktouls/rime-JDhe-CyIME)
- PC 参考：[Fun10165/rime-JDhe-win](https://github.com/Fun10165/rime-JDhe-win)
- 豆包输入法：字节跳动，本项目与官方无关

逆向与 Hook 仅用于个人输入习惯的本地适配，不分发豆包任何代码或资源。