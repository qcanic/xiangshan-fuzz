# 香山 TAGE-SC 讲解文档（总-分 + 从外到内，结合源码可跟读）

> 官方设计文档参考：[香山主预测器 TAGE-SC](https://docs.xiangshan.cc/projects/design/zh-cn/latest/frontend/BPU/TAGE-SC/)

本文目标：**后天你可以“对着这份文档”完整讲清楚 TAGE-SC**（听众不必提前读代码，也能跟上；懂 Chisel 的同学还能对照源码落点）。

代码入口：
- `XiangShan/src/main/scala/xiangshan/frontend/Tage.scala`
- `XiangShan/src/main/scala/xiangshan/frontend/SC.scala`

---

## 讲解路线（建议照着讲）

- **5 分钟（总）**：讲清 **它是什么、在 BPU 里干什么、接口是什么、输出如何影响取指**。
- **20–40 分钟（分）**：从外到内：
  - `Tage_SC`（TAGE+SC 组合）→ `Tage`（组织多个表）→ `TageTable`（tag 表）/`TageBTable`（base 表）→ 训练与替换（meta/allocate/tick/UAoNA）→ `HasSC`（阈值覆盖与训练）。
- **最后 5 分钟（FAQ）**：回答“为什么不在执行时训练/重定向？”、“为什么可能同一地址重复错？”、“如何通过 CSR 关掉某部分？”。

### 开场白（你可以直接照着念）

> 大家好，今天我讲香山南湖的主条件分支预测器 **TAGE-SC**。  
> 我会先用 5 分钟讲清楚：它做什么、在 BPU 里处于什么位置、接口长什么样、输出怎么影响取指。  
> 然后我们从外到内下钻：先看顶层 `Tage_SC` 怎么把 TAGE 和 SC 叠在一起，再看 `Tage` 怎么组织多张表并在 s2 输出方向，最后看训练（commit 回灌）如何更新/分配/替换，以及 SC 什么时候覆盖。  
> 我讲的每个结论都会落到源码的一小段代码上，保证可验证、可复现。

### “听众最常卡住的三个点”（提前预告）

> 你可以提前把这 3 句话说出来，让初学者更安心：
> - **S0~S3 只是预测流水级**（每级≈1 拍），**训练不在预测拍做**，而是在提交后 `io.update` 回灌。
> - **provider** 就是“命中表里历史最长的那张”；**alt/base** 是“当 provider 不存在或不可信时的后备”。
> - **meta** 是“训练凭证”：commit 时必须知道“当时是谁预测的、旧值是什么、可分配候选有哪些”。

---

## S0/S1/S2/S3 速记表（讲课用一页对照）

> 这四个符号是 **BPU 预测流水级**（每级≈1 拍）的约定命名：同一批预测请求从 S0 进入，按 `s0_fire→s1_fire→s2_fire→s3_fire` 推进。  
> 注意：**训练（commit 的 `io.update`）不属于 S0~S3**，它是另一路在提交后回灌。

| 阶段 | 这一拍“做什么”（一句话） | TAGE 在做什么 | SC 在做什么 | 关键代码落点（你投屏时怎么找） |
|---|---|---|---|---|
| **S0** | **发起查询**：准备索引并向 SRAM 发读请求 | 并行向 `TageTable×N` + `TageBTable` 发起读（TAGE 常用 `dup lane=1`） | 并行向 `SCTable×M` 发起读（SC 常用 `dup lane=3`） | `BPU.scala`：`BasePredictor` 里 `s0_pc_dup -> s1_pc_dup`；`Tage.scala`：`t.io.req.valid := io.s0_fire(1)` / `bt.io.req.valid := io.s0_fire(1)`；`SC.scala`：`req.valid := io.s0_fire(3)` |
| **S1** | **读出+命中判断**：拿到 SRAM 数据做处理 | `TageTable` 做 tag compare 形成 per-slot hit/ctr/u/unconf；顶层选择 provider（最长历史命中）并决定是否退回 base | `SCTable` 读出 ctr（两套：对应 TAGE 的 pred=NT/T）并为后续求和准备 | `Tage.scala`：`ParallelPriorityMux(inputRes.reverse)`（provider 选择）、`s1_altUsed/s1_tageTakens`；`TageTable` 内 `hits`（含 `resp_invalid_by_write`） |
| **S2** | **输出主预测**：写入本级最终方向并输出 meta | 受 `tage_enable` 控制，把最终 taken 写入 `io.out.s2.full_pred.br_taken_mask`；同时输出 `last_stage_meta`（供 commit 训练回灌） | 计算 `scSum + tagePvdr`、与阈值比较（`sumAboveThreshold`），决定下一拍是否覆盖 | `Tage.scala`：`fp.br_taken_mask(i) := s2_tageTakens(i)`；`SC.scala`：`s2_sumAboveThresholds` / `s2_pred` |
| **S3** | **更晚覆盖**：慢一级的预测器可改写结果 | 通常不再改变方向（TAGE 主要在 s2 生效） | 受 `sc_enable` 控制，可能覆盖 `io.out.s3.full_pred.br_taken_mask`（更“慢但更准”） | `SC.scala`：`when(sc_enable) { fp.br_taken_mask(w) := s3_pred }` |

讲课小抄（非常常见的追问）：
- **为什么同一地址可能“刚纠正又错”？** 因为重定向后历史不同/索引不同，命中表项与之前可能完全不同。
- **为什么不在执行时训练？** 错误路径上的执行结果可能不可靠，提交后训练避免污染（见文档第 5 章）。

### 1 分钟“串讲版”（你可以直接照着念）

> “我们把一次分支预测看成 4 拍：S0 发起查表，S1 读出并做命中判断，S2 输出 TAGE 的主方向并带上 meta，S3 由 SC 再看一眼是否需要覆盖。”  
> “注意训练不在 S0~S3 内，它发生在提交后，通过 `io.update` 回灌：用 meta 找回当时的 provider/旧计数器，再做更新/分配/替换。”  
> “因此今天只要抓住两条主线：**预测主线（S0→S3）** 和 **训练主线（commit update）**，就能完整理解 TAGE-SC。”

---

## 术语速查（初学者必看，讲课也可当“第一页”）

> 如果听众没做过分支预测，这一节建议你投屏 1 分钟扫一遍。

- **预测块 / basic block（这里的含义）**：TAGE 用的是“取指块的起始 PC”（代码里常叫 `pc`），一次最多同时预测 `numBr` 条条件分支。
- **slot / 槽位（`numBr`）**：同一预测块内最多几条分支。南湖默认 `numBr=2`，所以常看到“两个槽位/两个 bank”。
- **taken / not-taken**：方向预测（是否跳转）。
- **ctr（饱和计数器）**：用来表示“偏向 taken 还是 not-taken”。  
  - TAGE 的 ctr 常为 3-bit，**最高位**作为方向；中间值附近表示“弱置信”（`unconf`）。
- **tag（标签）**：用来降低 aliasing（不同分支映射到同一表项）。
- **provider**：多张 tag 表都可能命中时，选“历史长度最长”的那张作为主预测来源。
- **base（T0）**：不带 tag 的基础表（bimodal），tag 表 miss 或 provider 弱置信退回时使用。
- **u-bit（usefulness）**：表项“是否有用”的位。u=1 更不容易被分配覆盖；u=0 更容易被当作空位。
- **allocate（分配新项）**：误预测时，尝试在更长历史表里写入新项以提高后续准确率。
- **tick / reset_u**：分配压力大时触发一次 u-bit 清理，让“长期积累的 u=1”释放出可分配空间。
- **WrBypass（写旁路/写缓存）**：避免“连续更新读到旧值”，保证训练的 ctr 更新基于最新值。
- **SC（统计校正器）**：用统计量判断 TAGE 是否不可靠，必要时在更晚一级覆盖方向。

---

## 新手必懂的两条主线：预测主线（S0→S3）与训练主线（commit update）

> 这节不讲细节实现，只讲“数据怎么流”。你先把这两条主线背下来，再去看后面的源码段落会顺很多。

### 1) 预测主线：一次预测到底发生了什么？

把一次预测想成“老师给你一张答题卡（`resp_in`），TAGE-SC 在上面填‘这两条分支跳不跳’”：

- **输入是什么？**
  - `PC`：本预测块的起始地址（你可以理解成“这包指令的起点”）
  - `folded_hist`：当前的分支历史压缩指纹
- **TAGE 做什么？**
  - **查表**：同时查 base 表（T0）和多张 tag 表（T1~Tn）
  - **选 provider**：命中表里选历史最长者（最“懂”这条分支的那张）
  - **决定是否退回 base**：如果全 miss 或 provider 弱置信且 UAoNA 认为 base 更可靠，就用 base
  - **输出方向**：在 S2 写 `io.out.s2.full_pred.br_taken_mask`
- **SC 做什么？**
  - **判断是否覆盖**：在 S2 计算统计量与阈值；若足够自信，在 S3 覆盖 `io.out.s3.full_pred.br_taken_mask`

你需要记住的最简版本：
- **S2：TAGE 给出主方向**
- **S3：SC 可能改方向**

### 2) 训练主线：为什么训练在 commit 之后？怎么训练？

训练入口是 `io.update`（commit 回灌），它和 S0~S3 是并行的另一条路：

- **为什么不在执行时训练？**  
  错误路径上的执行结果可能本身不可靠；提交后训练能避免污染预测器（官方文档也强调这一点）。

- **commit 时你有哪些信息？**
  - 真实结果：`br_taken_mask`（正确答案）、`mispred_mask`（有没有错）
  - 结构信息：`ftb_entry.brValids/strong_bias`（哪些槽位需要训练）
  - 预测快照：`meta`（当时 provider 是谁、旧 ctr/u 是多少、可分配候选有哪些）

- **训练大致做什么？**
  - **更新 provider**：用真实 taken 对 provider 的 `ctr` 饱和加减；按规则更新 u-bit
  - **必要时 allocate**：误预测时，在更长历史表里尝试写入新项（前提：有可分配槽位）
  - **分配压力大时 reset_u**：tick 饱和触发一次 u-bit 清理，释放可分配空间
  - **UAoNA 学习**：只在 provider 弱置信且与 base/alt 分歧时，学习“弱置信时该信谁”

### 3) 自测：你是否已经“理解到可以继续往下读”？

如果你能回答下面 6 个问题，就可以开始看后面“从外到内”的源码段落了：
- **Q1**：TAGE 在哪一级输出方向？SC 在哪一级可能覆盖？
- **Q2**：provider 是怎么定义的？
- **Q3**：base 表什么时候会被用到？
- **Q4**：为什么必须保存 meta？
- **Q5**：为什么训练要在 commit 后，而不是执行时？
- **Q6**：tick/reset_u 的直觉是什么？

---

## 总：模块核心功能、整体框图、输入输出接口（从系统视角）

### 1) 核心功能（你对外怎么描述）

**TAGE-SC 是香山（南湖）条件分支方向预测的主预测器（APD）。**

- **TAGE**：用多张不同历史长度的“带 tag 的方向表”挖掘长历史相关性；命中时选最长历史表（provider）输出方向。
- **SC（Statistical Corrector）**：当统计量表明 TAGE 可能不可靠时，**在更晚一级覆盖/反转**最终方向。

输出结果直接影响：
- 前端取指是否沿 fall-through 继续，还是走预测分支目标；
- 若预测错，会触发重定向，造成流水线泡泡（性能损失）。

> 口播建议（30 秒版本）：
> - “TAGE-SC 解决的问题就是：**尽可能早、尽可能准地回答‘这个分支跳不跳’**。”
> - “TAGE 负责利用长历史；SC 负责在 TAGE 不可靠时做统计纠错。”

### 2) 在整个 BPU 中的作用（你怎么把它放进全局）

香山前端把各预测器统一抽象为 `BasePredictor`。TAGE-SC 本身就是一个 `BasePredictor`，被组合进 BPU（通常由 Composer 组合 uFTB/FTB/ITTAGE/RAS 等）。

**关键理解**：
- TAGE-SC 是“覆盖式预测器”：它在自己的流水级把 `io.out.s2/s3.full_pred.br_taken_mask` 写成自己认为更准确的结果。
- 训练不在预测当拍做，而是在 Commit 后通过 `io.update` 回灌（避免错误路径污染）。

> 简要一句话即可：**Composer 负责连接/开关/拼 meta；我们讲 TAGE-SC 只需要记住它是 BasePredictor 的一个组件。**

> 口播建议（1 分钟版本）：
> - “BPU 里有多个预测器按流水级覆盖写结果，TAGE-SC 是条件分支方向的主力。”
> - “它把结果写进 `io.out.s2/s3.full_pred`，后续取指按这个方向走；错了就重定向。”
> - “训练在 commit 后进行，预测时产生的 meta 会被带到 commit 再回灌。”

### 3) 整体框图（讲解版）

```
                 +---------------------------+
                 |        BasePredictor      |
PC/Hist -------->|  (pipeline s0/s1/s2/s3)  |-----> full_pred (taken mask)
Update(commit) ->|  meta 保存/回读用于训练     |
                 +-------------+-------------+
                               |
                               v
     +---------------------- TAGE-SC ----------------------+
     |                                                     |
     |  TAGE:                                              |
     |    +-----------+     +---------------------------+  |
     |    | TageBTable|     | TageTable x TageNTables   |  |
     |    | base 2b   |<--->| (tag/ctr/valid + u-bit)   |  |
     |    +-----------+     +---------------------------+  |
     |          \                 /                          |
     |           \ provider选最长 /                           |
     |            +-------------+                            |
     |            | alt/base决策 |----> s2: tage taken        |
     |            +-------------+                            |
     |                                                     |
     |  SC(可选):                                           |
     |    SCTable x M -> sum/threshold -> s3 覆盖方向         |
     +-----------------------------------------------------+
```

### 4) 输入输出接口（最重要：你要讲清楚“接线”和“时序”）

#### 4.1 预测阶段输入（来自 `BasePredictorInput`）

- `s0_pc`: fetch/basic-block 起始 PC（多路复制 `numDup`）
- `folded_hist`: 折叠历史（多种位宽，供不同表 hash）
- `ghist`: 原始全局历史（调试/一致性检查/训练复算）
- `resp_in`: 上游预测结果（TAGE-SC 在其基础上覆盖字段）

> 新手提示：你可以把 `resp_in` 理解成“上一层已经填好的一张预测答卷”，TAGE-SC 只改它负责的那几列（例如方向 br_taken_mask）。

#### 4.2 训练阶段输入（Commit 回灌）

- `io.update`: `Valid[BranchPredictionUpdate]`
  - `br_taken_mask`: 真实 taken
  - `mispred_mask`: 是否误预测
  - `ftb_entry.brValids/strong_bias/...`: 哪些槽位是分支、哪些不训练
  - `meta`: 预测时保存的 meta（Commit 时取回用于训练）

> 新手提示：**`meta` = 预测时的“快照”**。没有它，commit 时你不知道该更新哪张表、哪一项，也不知道旧 ctr/u 是多少。

#### 4.3 输出

- `io.out.s2.full_pred.br_taken_mask`: TAGE 在 s2 写入最终方向（受 `tage_enable` 控制）
- `io.out.s3.full_pred.br_taken_mask`: SC 可能在 s3 覆盖方向（受 `sc_enable` 控制）
- `io.out.last_stage_meta`: 预测时保存的 meta（Commit 时回灌）

#### 4.4 控制开关（讲课常见问题：怎么开关 TAGE/SC？）

- `io.ctrl.tage_enable`: 允许 TAGE 在 s2 覆盖写入 `br_taken_mask`
- `io.ctrl.sc_enable`: 允许 SC 在 s3 覆盖写入 `br_taken_mask`

> 讲课提示：这些 enable 常由软件通过自定义 CSR `sbpctl` 控制（默认通常全开）。你只需告诉听众“可以通过 CSR 关掉某部分做对比实验”，不必展开 Composer。

#### 4.5 代码落点：BasePredictor 的 stage/dup 语义

文件：`XiangShan/src/main/scala/xiangshan/frontend/BPU.scala`

```scala
class BasePredictorInput(implicit p: Parameters) extends XSBundle with HasBPUConst {
  def nInputs = 1

  // 同一拍复制多路 PC：不同预测器/不同 stage 可能使用不同 lane
  val s0_pc = Vec(numDup, UInt(VAddrBits.W))

  // 折叠历史：预先算好一组 (histLen, foldedLen) -> folded_hist
  // TAGE/SC 在表内只“取用”，避免预测路径做大量 XOR
  val folded_hist    = Vec(numDup, new AllFoldedHistories(foldedGHistInfos))
  val s1_folded_hist = Vec(numDup, new AllFoldedHistories(foldedGHistInfos))

  // 原始全局历史（主要用于一致性检查或训练复算）
  val ghist          = UInt(HistoryLength.W)

  // 覆盖式组合：resp_in(0) 是上一预测器的输出，本预测器可以修改其中字段
  val resp_in = Vec(nInputs, new BranchPredictionResp)
}
```

### （可选）你怎么解释 `numDup`（初学者经常问）

> “`numDup` 不是多发射，它是‘同一拍复制多路信号’：有的预测器需要更早用 PC，有的需要更晚用 PC；为了时序和布线，把 PC/折叠历史复制多份分别走不同 lane。TAGE 常用 lane=1，SC 常用 lane=3，这在代码里能直接看到。”

---

## 分：工作流程 + 构造 + 数据结构 + 初始化/更新/替换（从外到内）

下面按“你在 IDE 里如何点开代码”的顺序讲：`Tage_SC` → `Tage` → `TageTable`/`TageBTable` → 训练与替换 → `HasSC`。

### 从外到内导航（你投屏时的操作建议）

- **第一屏（顶层入口）**：打开 `Tage.scala`，搜索 `class Tage_SC`、`class Tage`。
- **第二屏（预测核心）**：在 `class Tage` 里搜索 `ParallelPriorityMux`（provider 选择）和 `s1_tageTakens`（最终方向）。
- **第三屏（tag 表内部）**：打开 `TageTable`，搜索 `compute_tag_and_hash`（索引/tag）、`hits`（命中判定）、`extra_reset`（u 清理）、`silentUpdate`（无效写消除）。
- **第四屏（SC 覆盖）**：打开 `SC.scala`，搜索 `aboveThreshold` 与 `fp.br_taken_mask`。

> 讲课提示：每次只让听众盯一个屏幕；“先讲概念→再指代码→再回到概念总结一句”。不要一上来贴大段代码。

---

## 0) 可配置参数：先把“表有几张/多大/多长历史”说清楚

### 0.1 TAGE 一共几张表？

- **tag 表张数**：`TageNTables = TageTableInfos.size`
- **base 表**：`TageBTable`（相当于 T0，不计入 `TageNTables`）

默认南湖参数（4 张 tag 表）：

文件：`XiangShan/src/main/scala/xiangshan/Parameters.scala`

```scala
// TageTableInfos: Seq[(nRows, histLen, tagLen)]
// - nRows: 表项总数（后续会按 numBr 分摊到每个分支槽位）
// - histLen: 使用的全局历史长度（越靠后越长、优先级越高）
// - tagLen: tag 位宽（partial tagging）
TageTableInfos =
  Seq((4096,   8, 8),   // T1
      (4096,  13, 8),   // T2
      (4096,  32, 8),   // T3
      (4096, 119, 8))   // T4
```

> 提醒：`Configs.scala` 可能覆盖该配置，因此讲课时先确认你用的具体配置。

---

## 1) 顶层：`class Tage_SC`（“把 SC 叠加在 Tage 上”）

源码里 `Tage_SC` 非常短：
- `class Tage_SC extends Tage with HasSC`

讲法：
- **TAGE** 在 s2 给出“主预测方向”
- **SC** 在更晚一级（s3）可能覆盖
- 两者共享同一套 commit 更新入口 `io.update`（meta 中也包含 SC 训练需要的信息）

---

## 2) 次顶层：`class Tage`（组织多个表，输出预测与 meta，发起训练）

### 2.1 构造：实例化 tag 表 + base 表

文件：`XiangShan/src/main/scala/xiangshan/frontend/Tage.scala`

```scala
// tables：按 TageTableInfos 配置实例化多张 tag 表
val tables = TageTableInfos.zipWithIndex.map { case ((nRows, histLen, tagLen), i) =>
  val t = Module(new TageTable(nRows, histLen, tagLen, i))
  // s0 并行发起请求：所有表同拍读
  t.io.req.valid            := io.s0_fire(1)              // 该预测器使用 dup lane=1
  t.io.req.bits.pc          := s0_pc_dup(1)               // basic-block 起始 PC
  t.io.req.bits.folded_hist := io.in.bits.folded_hist(1)  // 预计算折叠历史
  t.io.req.bits.ghist       := io.in.bits.ghist           // 用于一致性检查
  t
}

// bt：base 表（T0）
val bt = Module(new TageBTable)
bt.io.req.valid := io.s0_fire(1)
bt.io.req.bits  := s0_pc_dup(1)
```

讲法关键词：
- **并行读**：所有表同拍发起，s1 返回命中信息
- **不同历史长度**：由 `TageTableInfos` 定义；“越长历史越优先”

### 2.2 预测流程：provider 选择 + alt/base 决策 + 最终方向输出

这段是你讲解时最核心的一段（建议投屏/逐行讲）。

#### 2.2.1 你在讲这一段时的“口播模板”

> “现在我们站在 S1：所有表的读结果都回来了。每个槽位会看到：哪些表命中、命中表的 ctr/u、以及它是不是弱置信。”  
> “第一步：在命中表里选 provider——也就是历史长度最长的那张；这是 TAGE 的核心思想。”  
> “第二步：如果没有 provider（全 miss），或者 provider 太不自信（弱置信）并且 UAoNA 学出来更该相信 base，那我们退回 base。”  
> “第三步：把最终 taken 写到输出里。TAGE 的方向就是 ctr 的最高位，base 也是 ctr 的最高位。”

文件：`XiangShan/src/main/scala/xiangshan/frontend/Tage.scala`

```scala
// UAoNA(use-alt-on-NA) 的索引：用 pc 的低位选 1/128 项
val useAltCtr  = Mux1H(UIntToOH(use_alt_idx(s1_pc_dup(0)), NUM_USE_ALT_ON_NA), useAltOnNaCtrs(i))
val useAltOnNa = useAltCtr(USE_ALT_ON_NA_WIDTH - 1) // MSB=1 表示“弱置信时更偏向 base/alt”

// 收集每张 tag 表对该槽位的响应（Valid 表示命中）
val s1_per_br_resp = VecInit(s1_resps.map(_(i)))

// 把响应包装成 tableInfo：带上“表号”“是否弱置信”“是否建议用 alt/base”
val inputRes = s1_per_br_resp.zipWithIndex.map { case (r, idx) =>
  val tableInfo = Wire(new TageTableInfo)
  tableInfo.resp              := r.bits
  tableInfo.use_alt_on_unconf := r.bits.unconf && useAltOnNa // 弱置信 + 历史学习倾向 -> 用 base
  tableInfo.tableIdx          := idx.U(log2Ceil(TageNTables).W)
  (r.valid, tableInfo)
}

// provider 选择：reverse 让“更长历史的表”优先（典型配置里 index 越大 history 越长）
val providerInfo = ParallelPriorityMux(inputRes.reverse)
val provided     = inputRes.map(_._1).reduce(_ || _) // 是否存在任意命中

// altUsed：两种情况退回 base
// 1) 没有 provider（全 miss）
// 2) provider 弱置信且 UAoNA 倾向用 base/alt
s1_altUsed(i) := !provided || providerInfo.use_alt_on_unconf

// 最终 taken：若用 base，则取 base 2-bit ctr 的最高位；否则取 provider ctr 的最高位
s1_tageTakens(i) :=
  Mux(s1_altUsed(i),
    Mux(s1_bimCtrValid, s1_bimCtr(1), s1_taken_mask /*base 不可用时退回上游*/),
    providerInfo.resp.ctr(TageCtrBits - 1)
  )
```

#### 2.2.1A 关键代码逻辑讲解（逐行串起来）

把这段代码当成“**决策树**”，按 5 步讲最清楚：

- **Step 1：先读 UAoNA（弱置信时偏向谁）**
  - `use_alt_idx(...)`：用 PC 的低位把地址分桶（128 桶），每桶一个 4-bit 计数器。
  - `useAltOnNa = MSB(useAltCtr)`：最高位作为开关：1 表示“在弱置信场景更倾向退回 base/alt”，0 表示更倾向信 provider。

- **Step 2：收集每张 tag 表的命中/输出**
  - `s1_per_br_resp` 是一个向量：第 k 项就是第 k 张 tag 表对槽位 i 的响应。
  - `r.valid` 表示命中（注意：TageTable 内部会把“读写冲突”的读当成 miss，所以这里的 valid 已经隐含了冲突处理）。

- **Step 3：provider 选择（命中表里选历史最长）**
  - `ParallelPriorityMux(inputRes.reverse)`：`reverse` 的意义是让“表号更大（通常 histLen 更长）”的命中优先级更高。
  - `providerInfo` 最终包含：`tableIdx` + `resp(ctr/u/unconf)` + `use_alt_on_unconf`。

- **Step 4：决定是否退回 base（s1_altUsed）**
  - `!provided`：全 miss → 必须用 base。
  - `providerInfo.use_alt_on_unconf`：provider 弱置信且 UAoNA 倾向退回 base → 用 base（这是香山里对经典 altpred 的工程简化）。

- **Step 5：给出最终方向（s1_tageTakens）**
  - 若退回 base：取 `base 2-bit ctr` 的最高位（`s1_bimCtr(1)`）。
  - 否则：取 `provider ctr` 的最高位（`providerInfo.resp.ctr(MSB)`）。

> 初学者常见误解：**“unconf 就是预测错”**。不是的，`unconf` 只是“置信弱”，它只是影响“要不要退回 base”以及后续训练 UAoNA 的样本选择。

讲解要点：
- **provider 的定义**：命中表中“历史长度最长”的那张
- **alt/base 的意义**：当 provider 不存在或不可信时，退回更鲁棒/更简单的预测（这里用 base）
- **UAoNA 的学习对象**：只在“provider 弱置信且与 alt/base 预测不同”的场景训练它

#### 2.2.2 板书/投屏提示（帮助听众跟上）

- **板书 1（概念）**：`provider = argmax(histLen) among hits`
- **板书 2（决策）**：
  - `if (!provided) use base`
  - `else if (provider_unconf && useAltOnNa) use base`
  - `else use provider`
- **投屏关键词**：`ParallelPriorityMux`、`unconf`、`s1_altUsed`、`s1_tageTakens`

### 2.3 meta：为什么必须保存？保存什么？

一句话：**Commit 时需要知道“当时谁预测的、用的旧值是什么、可分配候选有哪些”，否则训练无法对准表项。**

在 `Tage.scala` 中，`TageMeta`（providers/providerResps/altUsed/basecnts/allocates/scMeta/…）就是为此存在。

#### 2.3.1 代码落点：`TageMeta` 的字段（建议你讲这张“meta = 训练凭证”）

文件：`XiangShan/src/main/scala/xiangshan/frontend/Tage.scala`

```scala
class TageMeta(implicit p: Parameters) extends TageBundle with HasSCParameter {
  // providers(i)：该槽位在预测时是否命中某张 tag 表；命中则记录 provider 的表号
  val providers     = Vec(numBr, ValidUndirectioned(UInt(log2Ceil(TageNTables).W)))
  // providerResps(i)：provider 的旧 ctr/u（commit 更新 ctr/u 时要用）
  val providerResps = Vec(numBr, new TageResp_meta)

  // altUsed(i)：预测时最终是否退回 base（tag miss 或 provider 弱置信且 UAoNA 选择 base）
  val altUsed       = Vec(numBr, Bool())
  // basecnts(i)：base 表 2-bit ctr（当 altUsed 时输出与训练都依赖它）
  val basecnts      = Vec(numBr, UInt(2.W))

  // allocates(i)：预测时计算好的“可分配表集合”掩码（commit 时据此决定 allocate 到哪张表）
  val allocates     = Vec(numBr, UInt(TageNTables.W))

  // scMeta：若启用 SC，预测时保存 SC 所需旧值（SC 更新也需要“旧 ctr”）
  val scMeta        = if (EnableSC) Some(new SCMeta(SCNTables)) else None
  // pred_cycle/use_alt_on_na：仅用于非 FPGA 的调试/统计（讲课可略过）
  val pred_cycle    = if (!env.FPGAPlatform) Some(UInt(64.W)) else None
  val use_alt_on_na = if (!env.FPGAPlatform) Some(Vec(numBr, Bool())) else None
}
```

#### 2.3.2 你怎么讲 meta（听众通常第一次会懵）

> “预测阶段只负责‘给结果’，但训练要负责‘改表’。要改表必须知道：当时命中的是哪张表（provider），当时读到的旧值是什么（旧 ctr/u），以及误预测时哪些表允许分配新项（allocates mask）。”  
> “这些信息如果不保存，commit 回来时你只剩一个 PC 和 taken，根本不知道该改哪一项，所以 meta 就是训练凭证。”

---

## 3) 下钻：`class TageTable`（tag 表：hash / bank / u-bit / bypass / update）

你讲 `TageTable`，建议按 4 个问题展开：
1) 怎么算 index/tag？  
2) SRAM 怎么组织（bank/单端口冲突怎么办）？  
3) u-bit 是什么？为什么要 reset_u？  
4) update 时 ctr/u/alloc 怎么写？写旁路怎么保证一致性？

### 3.1 hash：index/tag 的真实实现

文件：`XiangShan/src/main/scala/xiangshan/frontend/Tage.scala`

```scala
// unhashed_idx = pc >> instOffsetBits：去掉指令对齐低位
def getUnhashedIdx(pc: UInt): UInt = pc >> instOffsetBits

// 用折叠历史做 hash 得到 idx/tag
def compute_tag_and_hash(unhashed_idx: UInt, allFh: AllFoldedHistories) = {
  // idx_fh: 用于 index 的 folded history（位宽通常是 log2(表深度)）
  val idx_fh     = allFh.getHistWithInfo(idxFhInfo).folded_hist
  // tag_fh / alt_tag_fh: 两份不同位宽 folded history，用来构造 tag，降低 aliasing
  val tag_fh     = allFh.getHistWithInfo(tagFhInfo).folded_hist
  val alt_tag_fh = allFh.getHistWithInfo(altTagFhInfo).folded_hist

  // index：PC 与 idx_fh XOR 后裁剪到所需位宽
  val idx = (unhashed_idx ^ idx_fh)(log2Ceil(nRowsPerBr) - 1, 0)
  // tag：PC 与两份 tag folded XOR，其中第二份左移 1 增加扰动
  val tag = (unhashed_idx ^ tag_fh ^ (alt_tag_fh << 1))(tagLen - 1, 0)
  (idx, tag)
}
```

#### 3.1.1 关键代码逻辑讲解（为什么这样 hash）

这段 hash 的目标只有一个：**减少 aliasing（不同分支/不同历史撞到同一项）**。

- **为什么 `pc >> instOffsetBits`？**  
  PC 的低位是对齐位（例如 2/4 字节对齐），拿来索引只会浪费位宽，还会让不同指令落到同一项。

- **为什么 index 里 XOR `idx_fh`？**  
  仅用 PC 索引会让“同一 PC 在不同历史上下文”都落到同一项。把折叠历史 XOR 进去，相当于把上下文编码到索引里。

- **为什么 tag 用两份 folded_hist，还要 `<< 1`？**  
  tag 是“身份证”。两份不同位宽的折叠历史组合能提供更多扰动；`<< 1` 让两份信息在 bit 位置上错开，进一步降低偶然碰撞。

### 3.2 banking + 单端口冲突处理：为什么“冲突时当作 miss”

tag 表用单端口 SRAM；同周期有写会让读不可靠。实现选择：
- **不阻塞读**（不拉低 ready），但
- **读结果在该周期判 invalid**：命中判断里加 `!resp_invalid_by_write`

这会牺牲一点准确率，但避免 BPU pipeline 因写阻塞而大幅掉性能（官方文档也有类似描述）。

#### 3.2.1 代码落点：读写同 bank 冲突时，命中判定强制为 false

文件：`XiangShan/src/main/scala/xiangshan/frontend/Tage.scala`（`class TageTable`）

```scala
// s1_bank_has_write_on_this_req：记录本次读请求所在 bank 在同周期是否也在写
val s1_bank_has_write_on_this_req =
  RegEnable(VecInit(table_banks.map(_.io.w.req.valid)), io.req.valid)

// 单端口冲突标志：若该 bank 同周期有写，本次读结果不可靠
val resp_invalid_by_write = Wire(Bool())
resp_invalid_by_write := Mux1H(s1_bank_req_1h, s1_bank_has_write_on_this_req)

// hits：tag compare + valid + “本次读未被写冲突污染”
val hits = tables_r.map { r =>
  VecInit(r.map(e => e.tag === s1_tag && e.valid && !resp_invalid_by_write))
}
```

#### 3.2.2 你怎么把“冲突当 miss”讲得不吓人

> “这里做了一个工程取舍：单端口 SRAM 同拍读写会不可靠。我们宁可这一拍把它当成 miss，也不愿意让整个 BPU 因为写阻塞读而停下来。准确率可能掉一点点，但吞吐和时序收益很大。”

### 3.3 u-bit（usefulness）与 reset_u（tick 驱动清理）

u-bit 的角色：
- u=1：该表项“有用”，不应该轻易被分配逻辑当作空位覆盖
- u=0：更容易被当作可分配槽位

tick/reset_u 的直觉：
> 分配压力大 → 很多表项 u 都是 1 → 没地方写新项 → tick 饱和 → 触发一次 u 清理 → 重新“腾出”可分配空间。

#### 3.3.1 代码落点：u-bit 存储与 reset_u（extra_reset）

文件：`XiangShan/src/main/scala/xiangshan/frontend/Tage.scala`（`class TageTable`）

```scala
// u-bit 单独一张 SRAM：每个 entry 一个 Bool（按 numBr-way 存）
val us = Module(new FoldedSRAMTemplate(
  Bool(),
  set = nRowsPerBr,
  width = uFoldedWidth,
  way = numBr,
  shouldReset = true,
  extraReset = true,     // 允许通过 extra_reset 触发“全局 u 清理”
  holdRead = true,
  singlePort = true,
  withClockGate = true,
  hasMbist = hasMbist,
  hasSramCtl = hasSramCtl
))

// reset_u 来自顶层 tick 饱和信号：只要该次 update 有效，就触发 extra_reset
us.extra_reset.get := io.update.reset_u.reduce(_ || _) && io.update.mask.reduce(_ || _)
```

#### 3.3.2 你怎么讲 u-bit（最推荐的直觉）

> “u-bit 不是用来预测方向的，它是用来决定‘这项值不值得留’的。”  
> “当表里几乎全是 u=1 时，误预测需要分配新项就会很困难，所以 tick 饱和触发一次 u 清零，相当于‘大扫除’，重新给分配腾空间。”

### 3.4 WrBypass + silent update：为什么要“写缓存”与“消除无效写”

你讲这部分时可以这样组织：
- **WrBypass**：解决“commit 训练相邻两次更新拿不到最新 ctr”的一致性问题；
- **silent update**：当 ctr 已饱和且新值等于旧值时，不必写 SRAM（减少冲突与功耗）。

#### 3.4.1 代码落点：silent update 判定

文件：`XiangShan/src/main/scala/xiangshan/frontend/Tage.scala`（`class TageTable`）

```scala
// silent update：当 ctr 已到边界并继续同向更新，写入不会改变任何位
def silentUpdate(ctr: UInt, taken: Bool) =
  ctr.andR && taken || !ctr.orR && !taken
```

#### 3.4.2 口播：WrBypass/silent update 各解决什么问题

> “WrBypass 解决一致性：连续两次训练更新如果读到旧值，会把 ctr 更新错；旁路保证用最新值做增量更新。”  
> “silent update 解决冲突/功耗：饱和了还往同方向加减其实不会变，不写可以减少端口冲突，提高 s1_ready。”

---

## 4) 下钻：`class TageBTable`（base 表：2-bit bimodal + bypass + reset）

讲法只需要抓住三点：
- base 表是 **tag miss / alt** 时的后备方向
- 2-bit 饱和计数器，最高位输出方向
- 有 reset（weak taken）与写旁路（WrBypass）保证更新一致性

#### 4.1 代码落点：base 表上电 reset（weak taken）

文件：`XiangShan/src/main/scala/xiangshan/frontend/Tage.scala`（`class TageBTable`）

```scala
// Power-on reset to weak taken（2'b10）
val doing_reset = RegInit(true.B)
val resetRow    = RegInit(0.U(log2Ceil(BtSize / nBanks).W))
resetRow := resetRow + doing_reset
when(resetRow === (BtSize / nBanks - 1).U) {
  doing_reset := false.B
}

// reset 完成前不接收请求（避免读到未初始化的 SRAM）
io.req.ready := !doing_reset
```

#### 4.2 口播：为什么 base 默认 weak taken？

> “很多前端会把冷启动偏向 taken 作为保守策略：因为预测不跳会更容易产生取指断点/空泡；当然这只是经验取舍，系统会很快被训练收敛。”

---

## 5) 训练与替换（Commit）：你必须讲清楚的“工程化细节”

### 5.1 为什么“提交后训练”，而不是执行时训练？

官方解释的核心点（讲课可直接引用）：
> 错误路径上的执行结果可能本身是错误的；如果用它训练会污染预测器。  
因此香山选择在预测块指令提交后统一训练。

#### 5.1.1 口播：给初学者的更直白版本

> “预测错的时候，后面很多指令其实都在错误路径上执行，它们的结果可能不该被相信。等提交（commit）后再训练，保证训练用的是真实、确定的结果。”

### 5.2 updateValids：哪些槽位会训练？

文件：`XiangShan/src/main/scala/xiangshan/frontend/Tage.scala`

```scala
val updateValids = VecInit((0 until TageBanks).map(w =>
  update.ftb_entry.brValids(w) &&            // 1) 该槽位确实是分支
  u_valid &&                                 // 2) update 信号打一拍稳定
  !update.ftb_entry.strong_bias(w) &&         // 3) 强偏置分支不训练（减少噪声/开销）
  !(PriorityEncoder(update.br_taken_mask) < w.U) // 4) 按最早 taken 裁剪后续槽位训练
))
```

### 5.3 provider 更新：ctr/u 如何更新？

要点（你讲逻辑即可，不必展开所有信号）：
- provider 的 ctr 按真实 taken 做饱和加减
- u-bit 的更新通常依赖 provider/alt 是否分歧（“有用性”判定）

### 5.4 allocate：何时分配新项？分配到哪张表？如何替换？

文件：`XiangShan/src/main/scala/xiangshan/frontend/Tage.scala`（节选）

```scala
// 需要分配：mispred 且排除“用 alt 但 provider 实际正确”的特殊情况
val needToAllocate  = hasUpdate && updateMispred && !(updateUseAlt && updateProviderCorrect && updateProvided)

// allocatableMask：预测时记录的“可分配表集合”（miss 且 u=0 且比 provider 更长历史）
val allocatableMask = updateMeta.allocates(i)
val canAllocate     = updateMeta.allocateValid(i) // 是否存在任意可分配位

// 只在“更长历史表”中分配：避免分配到 provider 及更短历史表
val longerHistoryTableMask =
  ~(LowerMask(UIntToOH(updateProvider), TageNTables) & Fill(TageNTables, updateProvided.asUInt))
val canAllocMask     = allocatableMask & longerHistoryTableMask
val allocFailureMask = ~allocatableMask & longerHistoryTableMask

// 用 LFSR 随机 mask，避免总是落到同一张表（提升表项分布与学习效果）
val allocLFSR = random.LFSR(width = 15)(TageNTables - 1, 0)
val allocate  = Mux(canAllocMask(maskedEntry), maskedEntry, firstEntry)

when(needToAllocate) {
  when(canAllocate) {
    // 对 allocate 选中的表：写入新项（alloc=1），ctr 初始化为弱态，u 初始化为 0
    updateMask(i)(allocate)   := true.B
    updateTakens(i)(allocate) := updateTaken
    updateAlloc(i)(allocate)  := true.B
    updateUMask(i)(allocate)  := true.B
    updateU(i)(allocate)      := false.B
  }
}
```

#### 5.4.2 关键代码逻辑讲解（allocate 决策怎么理解）

把 allocate 想成“**误预测后的补课机制**”：

- **何时需要分配（needToAllocate）？**  
  大多数情况下误预测都尝试分配；但如果是“预测时退回 base 导致错，而 provider 其实是对的”，就不要分配新项（避免把表搞乱）。

- **为什么只在更长历史表里分配？**  
  provider 已经是“当前能命中的最长历史”。误预测说明要更细的上下文，所以只在更长历史表里尝试写新项。

- **allocatableMask/allocates 为什么来自 meta？**  
  这是预测阶段就算好的“可分配集合”（miss 且 u=0），保存到 meta 后 commit 直接用，既省时序也保证与预测当时一致。

- **LFSR 随机是为了什么？**  
  多张表都可分配时，如果总选固定表会形成热点；随机 mask 让新项分布更均匀，长期准确率更好。

#### 5.4.1 你怎么讲 allocate（不要陷入细节）

> “误预测通常说明现有表项不够表达这个分支的行为，于是我们尝试在更长历史表里分配一个新项，让它未来有机会命中更细的上下文。”  
> “分配只考虑：比 provider 更长历史、并且 u=0 的空位；如果没有空位，就靠 tick/reset_u 逐步释放。”

### 5.5 tick/reset_u：分配压力的自适应释放

要点：
- 统计“失败 vs 成功”的差来推动 tick
- tick 饱和时触发 `reset_u`，在 `TageTable` 内清理 u-bit

### 5.6 UAoNA（use_alt_on_na）：弱置信时“信谁”的动态学习

讲法一句话：
> 只在 **provider 弱置信** 且 **provider 与 base/alt 方向不同** 时，训练一个小计数器，学习“这种场景更应该信谁”。

#### 5.6.1 代码落点：UAoNA 的更新条件与饱和更新

文件：`XiangShan/src/main/scala/xiangshan/frontend/Tage.scala`（`class Tage`，commit 更新逻辑）

```scala
// updateProviderWeak：provider ctr 处于弱置信（例如 3-bit 时 3/4）
val updateProviderWeak = unconf(updateProviderResp.ctr)

when(hasUpdate) {
  // 仅在 provider 存在 + 弱置信 + alt 与 provider 预测不同 时更新 UAoNA
  when(updateProvided && updateProviderWeak && updateAltDiffers) {
    // updateAltCorrect：alt/base 预测是否正确（以真实 taken 为准）
    val newCtr = satUpdate(updateUseAltCtr, USE_ALT_ON_NA_WIDTH, updateAltCorrect)
    useAltOnNaCtrs(i)(updateAltIdx) := newCtr
  }
}
```

#### 5.6.2 口播：UAoNA 的一句话

> “UAoNA 是在教系统：当 provider ‘摇摆不定’时，应该更倾向相信 provider 还是相信 base。它只在最需要决策的那些样本上学习，所以很省资源。”

---

## 6) SC（统计校正器）：覆盖条件、阈值、训练

你讲 SC 建议抓 3 个问题：
1) SC 的输入是什么（来自哪里）？  
2) 何时覆盖 TAGE？（阈值判定）  
3) 何时训练 SC？训练什么？（perceptron 风格有符号饱和计数器）

文件：`XiangShan/src/main/scala/xiangshan/frontend/SC.scala`（节选）

```scala
// 阈值判定：scSum 与 tagePvdr 加和后，若“超过阈值且同号”，认为 SC 有足够把握
def aboveThreshold(scSum: SInt, tagePvdr: SInt, threshold: UInt): Bool = {
  val signedThres = threshold.zext
  val totalSum    = scSum +& tagePvdr
  (scSum > signedThres - tagePvdr) && pos(totalSum) ||
  (scSum < -signedThres - tagePvdr) && neg(totalSum)
}

// 只有当 TAGE 有 provider 且超过阈值时，才用 SC 预测；否则退回 TAGE
val s2_pred =
  Mux(s2_provideds(w) && s2_sumAboveThresholds(s2_chooseBit),
    s2_scPreds(s2_chooseBit),
    s2_tageTakens_dup(3)(w))

// s3 覆盖写回点（受 sc_enable 控制）
when(sc_enable) {
  fp.br_taken_mask(w) := s3_pred
}
```

#### 6.0 关键代码逻辑讲解（SC 为什么“有时覆盖、有时不覆盖”）

初学者最容易把 SC 理解成“反转器”，但它其实是“**带置信度门控的覆盖器**”：

- **`scSum` 是什么？**  
  多张 SC 表的计数器加和，代表“统计偏向”的合力。

- **`tagePvdr` 是什么？**  
  把 TAGE provider 的 ctr 做中心化后参与加和，等价于“把 TAGE 的置信度也算进来”。

- **为什么 `aboveThreshold` 里要看 `totalSum` 的符号？**  
  `totalSum >= 0` 表示整体倾向 taken，`< 0` 表示倾向 not-taken；符号就是 SC 想输出的方向。

- **为什么必须超过阈值才覆盖？**  
  阈值代表“自信度门槛”。没超过就退回 TAGE，避免 SC 过度干预。

- **为什么 `s2_pred` 里还要求 `s2_provideds(w)`？**  
  只有当 TAGE 有 provider（确实命中历史表）时，SC 才认为上下文足够明确；否则直接用 TAGE/base 的结果更稳。

#### 6.1 训练触发（讲法）：什么时候更新 SC 表？

在实现里，SC 通常在以下场景触发更新：
- **SC 预测错**（`scPred =/= taken`）：必须更新；
- **SC 不够有把握但预测对**（`!sumAboveThreshold`）：也会更新（让统计量逐步更自信）。

对应代码（逻辑摘录）在 `SC.scala` 的 update 部分，可在讲课时用“触发条件”口述即可，不必逐行展开。

### 讲完收尾：1 分钟 FAQ（建议你照着讲）

- **Q：为什么 SC 只有在 TAGE 有 provider 时才覆盖？**  
  **A：** provider 代表“至少有一张历史表命中”，此时 TAGE 的上下文信息更完整；SC 的统计量与 provider 强度结合更可靠。
- **Q：为什么冲突当 miss 不会导致大量错误？**  
  **A：** 这是少量周期发生的工程取舍；当成 miss 只是临时退回 base/上游，不会把错误数据当真命中。
- **Q：怎么做对比实验？**  
  **A：** 用 `sbpctl` 关掉 `TAGE_ENABLE/SC_ENABLE`，观察 IPC/重定向次数等指标变化（文档中已说明 enable 的含义）。

---

## 附：槽位置换（logical <-> physical）——为什么同一块两条分支要“打散”

同一预测块最多两条分支（`numBr=2`），它们共享相同 index（同一 basic block 起始 PC + 同一历史）。
实现通过 XOR 把两个槽位映射到不同“物理 way”，减少相关性/冲突：

文件：`XiangShan/src/main/scala/xiangshan/frontend/Tage.scala`

```scala
val unshuffleBitWidth = log2Ceil(numBr)
def get_unshuffle_bits(idx: UInt) = idx(unshuffleBitWidth - 1, 0)

// 逻辑槽位 li -> 物理槽位 pi（XOR 打散）
def get_phy_br_idx(unhashed_idx: UInt, br_lidx: Int) =
  get_unshuffle_bits(unhashed_idx) ^ br_lidx.U(log2Ceil(numBr).W)

// 物理槽位 pi -> 逻辑槽位 li（XOR 可逆）
def get_lgc_br_idx(unhashed_idx: UInt, br_pidx: UInt) =
  get_unshuffle_bits(unhashed_idx) ^ br_pidx
```


