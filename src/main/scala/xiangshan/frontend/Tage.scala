/***************************************************************************************
* Copyright (c) 2020-2021 Institute of Computing Technology, Chinese Academy of Sciences
* Copyright (c) 2020-2021 Peng Cheng Laboratory
*
* XiangShan is licensed under Mulan PSL v2.
* You can use this software according to the terms and conditions of the Mulan PSL v2.
* You may obtain a copy of Mulan PSL v2 at:
*          http://license.coscl.org.cn/MulanPSL2
*
* THIS SOFTWARE IS PROVIDED ON AN "AS IS" BASIS, WITHOUT WARRANTIES OF ANY KIND,
* EITHER EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO NON-INFRINGEMENT,
* MERCHANTABILITY OR FIT FOR A PARTICULAR PURPOSE.
*
* See the Mulan PSL v2 for more details.
*
*
* Acknowledgement
*
* This implementation is inspired by several key papers:
* [1] Pierre Michaud. "[A PPM-like, tag-based branch predictor.](https://inria.hal.science/hal-03406188)" The Journal
* of Instruction-Level Parallelism (JILP) 7: 10. 2005.
* [2] André Seznec, and Pierre Michaud. "[A case for (partially) tagged geometric history length branch prediction.]
* (https://inria.hal.science/hal-03408381)" The Journal of Instruction-Level Parallelism (JILP) 8: 23. 2006.
* [3] André Seznec. "[A 256 kbits l-tage branch predictor.](http://www.irisa.fr/caps/people/seznec/L-TAGE.pdf)" The
* Journal of Instruction-Level Parallelism (JILP) Special Issue: The Second Championship Branch Prediction Competition
* (CBP) 9: 1-6. 2007.
***************************************************************************************/

package xiangshan.frontend

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import scala.{Tuple2 => &}
import scala.math.min
import utility._
import utility.mbist.MbistPipeline
import utility.sram.FoldedSRAMTemplate
import utility.sram.SRAMConflictBehavior
import xiangshan._


// =================================================================================
// 0. 文件导读：TAGE / TAGE-SC（Statistical Corrector）条件分支预测器
// =================================================================================
//
// “从外到内”理解本文件，可以按 4 层来看：
// - **(A) BasePredictor 视角（系统级）**：
//   - `class Tage` 是一个 `BasePredictor`，作为 BPU 组合预测器中的一个子预测器。
//   - 它读取 `BasePredictorIO.in`（携带 PC / 全局历史 ghist / 折叠历史 folded_hist / 之前阶段预测 resp_in），
//     在流水线阶段（s1/s2）给出每个分支槽位的 taken 预测，并把训练所需的 `meta` 写到 `io.out.last_stage_meta`。
//   - `class Tage_SC` 通过 `extends Tage with HasSC` 把 `SC.scala` 的 Statistical Corrector 叠加在 Tage 之上，
//     可能在更晚一级（通常是 s3）**覆盖** Tage 的 taken 预测。
//
// - **(B) 结构级（模块框图）**：
//   - `TageBTable`：base predictor（2-bit bimodal counter table），当没有任何 tag 表命中时作为备选预测；
//   - `TageTable`×N：多个不同历史长度的 tag 表（TAGE 的核心），每表存 tag/ctr/valid，并带 u-bit 表；
//   - `useAltOnNaCtrs`：UAoNA(use-alt-on-new/allocation) 选择倾向计数器（在 provider 弱置信时是否更偏向 alt/base）；
//   - `tick`/`u`：TAGE 经典“tick 驱动的 u-bit 衰减/清零”机制，控制表项替换与分配压力；
//   - （可选）`SC.scala`：统计修正器，累加多张 SC 表 + provider 强度，判断是否足够“有把握”覆盖预测。
//
// - **(C) 流水线级（预测→选择→输出→训练）**：
//   - **预测读**：s0 发起，`TageTable`/`TageBTable` 在 s1 返回并完成 tag compare / provider 选择；
//   - **输出**：在 s2（以及可能的 s3）把最终 taken 写回 `io.out.s{2,3}.full_pred.br_taken_mask`；
//   - **训练写**：Commit 阶段通过 `io.update` 回灌：更新 ctr/u、必要时分配新项、更新 UAoNA、tick & reset_u。
//
// - **(D) 细节级（实现关键点）**：
//   - **hash / folded history**：索引与 tag 由 PC（unhashed_idx）与折叠历史异或得到；
//   - **多分支槽位（numBr）**：同一 basic block 内多个分支，通过 “logical <-> physical” 置换避免相关性；
//   - **单端口 SRAM 冲突**：读写同 bank 时返回可能无效，用 `resp_invalid_by_write/conflict` 规避；
//   - **写旁路（WrBypass）**：更新与下一次读可能紧邻，用 bypass 保证读到最新 ctr；
//   - **silent update 消除**：饱和到边界且继续同向更新会被抑制，减少写入、降低冲突。
//
// 建议阅读顺序（从外到内）：
//   1) `Tage`：如何接入 `BasePredictorIO`、如何选择 provider/alt/base、如何形成 meta、如何训练更新；
//   2) `TageMeta`：meta 里保存了什么、为什么能支持 Commit 阶段训练；
//   3) `TageTable`：索引/tag/hash、banking/冲突处理、u-bit、写旁路与 silent update；
//   4) `TageBTable`：base 2-bit 表与分支槽位置换（unshuffle）；
//   5) `SC.scala`：`HasSC` 如何在 Tage 上叠加统计修正（见 `class Tage_SC`）。
//

trait TageParams extends HasBPUConst with HasXSParameter {
  // println(BankTageTableInfos)
  // TAGE tag 表数量（不同历史长度/不同规模的表，配置见 TageTableInfos）
  val TageNTables = TageTableInfos.size
  // val BankTageNTables = BankTageTableInfos.map(_.size) // Number of tage tables
  // val UBitPeriod = 256
  // tag 表预测计数器位宽（一般 3-bit，取最高位为 taken 方向）
  val TageCtrBits = 3
  // tick 计数器位宽：用于驱动周期性 reset_u（u-bit 清零/衰减）
  val TickWidth   = 7

  val USE_ALT_ON_NA_WIDTH = 4
  val NUM_USE_ALT_ON_NA   = 128
  // use_alt_on_na：TAGE 经典机制之一
  // - 当 provider “弱置信”（unconf）且 alt 与 provider 预测不同，
  //   该计数器学习：在这种场景下应该更相信 alt/base 还是 provider。
  def use_alt_idx(pc: UInt) = (pc >> instOffsetBits)(log2Ceil(NUM_USE_ALT_ON_NA) - 1, 0)

  val TotalBits = TageTableInfos.map {
    case (s, h, t) => {
      // 每个表项位数：valid(1) + tag(t) + ctr(TageCtrBits) + u(1)
      s * (1 + t + TageCtrBits + 1)
    }
  }.reduce(_ + _)

  // “弱置信”判定：ctr 处于两侧中间值（例如 3-bit 时 3/4）
  // - posUnconf：弱 taken（MSB=1 且接近翻转边界）
  // - negUnconf：弱 not-taken
  def posUnconf(ctr: UInt) = ctr === (1 << (ctr.getWidth - 1)).U
  def negUnconf(ctr: UInt) = ctr === ((1 << (ctr.getWidth - 1)) - 1).U

  def unconf(ctr: UInt) = posUnconf(ctr) || negUnconf(ctr)

  // numBr 槽位的“置换/反置换”：
  // - 目的：同一 basic block 内多个分支共享同一 idx 时，打散到不同“物理槽位”降低相关性；
  // - unhashed_idx 的低位（unshuffle bits）与 br_lidx 做 XOR 得到 br_pidx（物理槽位）；
  // - 读写时需要在 logical <-> physical 之间转换。
  val unshuffleBitWidth = log2Ceil(numBr)
  def get_unshuffle_bits(idx: UInt) = idx(unshuffleBitWidth - 1, 0)
  // xor hashes are reversable
  def get_phy_br_idx(unhashed_idx: UInt, br_lidx: Int) = get_unshuffle_bits(unhashed_idx) ^ br_lidx.U(log2Ceil(numBr).W)
  def get_lgc_br_idx(unhashed_idx: UInt, br_pidx: UInt) = get_unshuffle_bits(unhashed_idx) ^ br_pidx

}

trait HasFoldedHistory {
  val histLen: Int
  // 折叠历史（folded history）：
  // - 把很长的 global history 压缩到较短位宽（l bits），通常通过分块 XOR；
  // - 对 TAGE/SC 来说，folded history 参与 index/tag 的 hash，既利用长历史又控制硬件规模。
  def compute_folded_hist(hist: UInt, l: Int)(histLen: Int) =
    if (histLen > 0) {
      val nChunks     = (histLen + l - 1) / l
      val hist_chunks = (0 until nChunks) map { i => hist(min((i + 1) * l, histLen) - 1, i * l) }
      ParallelXOR(hist_chunks)
    } else 0.U
  val compute_folded_ghist = compute_folded_hist(_: UInt, _: Int)(histLen)
}

abstract class TageBundle(implicit p: Parameters)
    extends XSBundle with TageParams with BPUUtils

abstract class TageModule(implicit p: Parameters)
    extends XSModule with TageParams with BPUUtils {}

class TageReq(implicit p: Parameters) extends TageBundle {
  // 预测请求：PC + 全局历史 + 折叠历史
  val pc          = UInt(VAddrBits.W)                            // fetch/basic-block 起始 PC
  val ghist       = UInt(HistoryLength.W)                        // 原始全局历史（主要用于 debug/一致性检查）
  val folded_hist = new AllFoldedHistories(foldedGHistInfos)     // 预先计算好的多种折叠历史
}

class TageResp_meta(implicit p: Parameters) extends TageBundle with TageParams {
  // 单张表的最小响应：计数器 + u 位（u=1 表示“有用”，更不容易被替换）
  val ctr = UInt(TageCtrBits.W)
  val u   = Bool()
}

class TageResp(implicit p: Parameters) extends TageResp_meta {
  // 额外字段：是否弱置信（用于 use_alt_on_na 逻辑）
  val unconf = Bool()
}

class TageUpdate(implicit p: Parameters) extends TageBundle {
  // Commit/训练阶段输入：
  val pc    = UInt(VAddrBits.W)          // 训练用 PC（注意：通常是 fetch PC，而不是单条指令 PC）
  val ghist = UInt(HistoryLength.W)      // 训练时对应的全局历史

  // --- 更新 tag/ctr 的选择信号（按 logical 分支槽位）---
  val mask    = Vec(numBr, Bool())                 // 哪些槽位需要更新（valid 且满足时序/优先级条件）
  val takens  = Vec(numBr, Bool())                 // 真值 taken（commit 结果）
  val alloc   = Vec(numBr, Bool())                 // 是否“分配新项”（在某张表写入新 entry）
  val oldCtrs = Vec(numBr, UInt(TageCtrBits.W))    // provider 的旧 ctr（用于增量更新）

  // --- 更新 u 位（按 logical 槽位）---
  val uMask   = Vec(numBr, Bool())                 // 哪些槽位需要更新 u
  val us      = Vec(numBr, Bool())                 // 新 u 值（常见：正确则置 1，否则置 0 或不更新）
  val reset_u = Vec(numBr, Bool())                 // tick 触发时，对相关表执行 u 清零（extraReset）
}

class TageMeta(implicit p: Parameters)
    extends TageBundle with HasSCParameter {
  // 传递到 commit 的 meta：用于“告诉训练逻辑当时是谁做出了预测，以及用的是什么信息”
  // 这是 TAGE/SC 能在 commit 阶段正确更新的关键：预测阶段的 provider/alt/base 选择、ctr/u 等都要保存下来。
  val providers     = Vec(numBr, ValidUndirectioned(UInt(log2Ceil(TageNTables).W)))
  val providerResps = Vec(numBr, new TageResp_meta)
  // val altProviders = Vec(numBr, ValidUndirectioned(UInt(log2Ceil(TageNTables).W)))
  // val altProviderResps = Vec(numBr, new TageResp)
  val altUsed       = Vec(numBr, Bool())
  val basecnts      = Vec(numBr, UInt(2.W))
  val allocates     = Vec(numBr, UInt(TageNTables.W))

  // SC 需要在预测阶段拿到每张 SC 表的 ctr（或其聚合），并在 update 阶段用旧值增量训练
  // 这里用 Option 是因为 FPGA/某些配置可能禁用 SC 或禁用部分调试信息。
  val scMeta        = if (EnableSC) Some(new SCMeta(SCNTables)) else None
  val pred_cycle    = if (!env.FPGAPlatform) Some(UInt(64.W)) else None
  val use_alt_on_na = if (!env.FPGAPlatform) Some(Vec(numBr, Bool())) else None

  def altPreds      = basecnts.map(_(1))
  def allocateValid = allocates.map(_.orR)
  def altDiffers(i: Int) = basecnts(i)(1) =/= providerResps(i).ctr(TageCtrBits - 1)
  def takens(i:     Int) = Mux(altUsed(i), basecnts(i)(1), providerResps(i).ctr(TageCtrBits - 1))
}

trait TBTParams extends HasXSParameter with TageParams {
  // Base Table（bimodal）参数
  val BtSize        = 2048 // base 表项数（逻辑深度）
  val bypassEntries = 8    // 写旁路队列深度（避免“写后紧邻读”读到旧值）
}

class TageBTable(implicit p: Parameters) extends XSModule with TBTParams {
  // =================================================================================
  // 1. TageBTable：Base predictor（2-bit bimodal counter table）
  // =================================================================================
  // - **什么时候用**：当 tag 表没有命中（或者上层逻辑决定使用 alt/base）时，提供方向预测；
  // - **存什么**：每个 entry 是一个 2-bit 饱和计数器；
  // - **多分支槽位**：同一 basic block 内的多个分支槽位通过 logical<->physical 置换映射到不同 way；
  // - **实现注意**：单端口 SRAM 读写冲突会使读结果无效；用 WrBypass 解决“写后紧邻读”的一致性问题。
  val io = IO(new Bundle {
    val req           = Flipped(DecoupledIO(UInt(VAddrBits.W))) // s0_pc
    val s1_cnt        = Output(Vec(numBr, UInt(2.W)))
    val s1_resp_valid = Output(Bool())
    val update_mask   = Input(Vec(TageBanks, Bool()))
    val update_pc     = Input(UInt(VAddrBits.W))
    val update_cnt    = Input(Vec(numBr, UInt(2.W)))
    val update_takens = Input(Vec(TageBanks, Bool()))
    // val update  = Input(new TageUpdate)
  })

  val bimAddr = new TableAddr(log2Up(BtSize), instOffsetBits)

  // Physical SRAM Size
  // 逻辑深度 BtSize 会被折叠到物理 SRAM 深度 SRAMSize，并通过 foldWidth 展开
  val SRAMSize  = 512
  val nBanks    = 2
  val foldWidth = BtSize / SRAMSize / nBanks

  val bankIdxWidth = log2Ceil(nBanks)
  def get_bank_mask(idx: UInt) = VecInit((0 until nBanks).map(idx(bankIdxWidth - 1, 0) === _.U))
  def get_bank_idx(idx:  UInt) = idx >> bankIdxWidth

  val bt = Seq.fill(nBanks)(Module(
    new FoldedSRAMTemplate(
      UInt(2.W),
      setSplit = 2,
      waySplit = 1,
      dataSplit = 1,
      set = BtSize / nBanks,
      width = foldWidth,
      way = numBr,
      shouldReset = false,
      singlePort = true,
      holdRead = true,
      withClockGate = true,
      hasMbist = hasMbist,
      hasSramCtl = hasSramCtl
    )
  ))

  // Power-on reset：初始化为 weak taken（2'b10），冷启动更激进，后续靠训练收敛
  val doing_reset = RegInit(true.B)
  val resetRow    = RegInit(0.U(log2Ceil(BtSize / nBanks).W))
  resetRow := resetRow + doing_reset
  when(resetRow === (BtSize / nBanks - 1).U) {
    doing_reset := false.B
  }


  // Require power-on reset done before handling any request
  io.req.ready := !doing_reset

  // ------------------------------
  // 1.1 预测读路径（s0 发起，s1 返回）
  // ------------------------------
  val s0_pc   = io.req.bits
  val s0_fire = io.req.valid
  val s0_idx  = bimAddr.getIdx(s0_pc)
  val s0_bank_req_1h: Vec[Bool] = get_bank_mask(s0_idx)
  val s0_bank_idx            = get_bank_idx(s0_idx)
  val s0_invalid_by_conflict = Mux1H(s0_bank_req_1h, bt.map(_.io.w.req.valid))

  for (b <- 0 until nBanks) {
    bt(b).io.r.req.valid       := s0_fire && s0_bank_req_1h(b)
    bt(b).io.r.req.bits.setIdx := s0_bank_idx
  }

  val s1_resp_invalid_by_conflict = RegEnable(s0_invalid_by_conflict, s0_fire)
  val s1_bank_req_1h              = RegEnable(s0_bank_req_1h, s0_fire)
  val s1_idx                      = RegEnable(s0_idx, s0_fire)
  val s1_resps                    = bt.map(_.io.r.resp.data)
  val s1_read                     = Mux1H(s1_bank_req_1h, s1_resps)

  // SRAM 读出的 way 顺序是“物理槽位”，这里用 XOR 置换映射回“逻辑槽位”
  val per_br_ctr = VecInit((0 until numBr).map(i => Mux1H(UIntToOH(get_phy_br_idx(s1_idx, i), numBr), s1_read)))
  io.s1_cnt        := per_br_ctr
  io.s1_resp_valid := !s1_resp_invalid_by_conflict

  // ------------------------------
  // 1.2 训练写路径（Commit/update）
  // ------------------------------
  val u_idx = bimAddr.getIdx(io.update_pc)
  val u_bank_req_1h: Vec[Bool] = get_bank_mask(u_idx)
  val u_bank_idx = get_bank_idx(u_idx)

  // newCtrs：以“物理槽位”为下标的待写入计数器（最终写回 SRAM 的 numBr-way）
  val newCtrs = Wire(Vec(numBr, UInt(2.W))) // physical bridx

  // WrBypass：避免“刚写入但 SRAM 读还没看到”的时序窗口
  val wrbypass = Module(new WrBypass(UInt(2.W), bypassEntries, log2Up(BtSize), numWays = numBr)) // logical bridx
  wrbypass.io.wen       := io.update_mask.reduce(_ || _)
  wrbypass.io.write_idx := u_idx
  wrbypass.io.write_way_mask.map(_ := io.update_mask)
  for (li <- 0 until numBr) {
    val br_pidx = get_phy_br_idx(u_idx, li)
    wrbypass.io.write_data(li) := newCtrs(br_pidx)
  }

  val oldCtrs =
    VecInit((0 until numBr).map { pi =>
      val br_lidx = get_lgc_br_idx(u_idx, pi.U(log2Ceil(numBr).W))
      Mux(
        wrbypass.io.hit && wrbypass.io.hit_data(br_lidx).valid,
        wrbypass.io.hit_data(br_lidx).bits,
        io.update_cnt(br_lidx)
      )
    })

  def satUpdate(old: UInt, len: Int, taken: Bool): UInt = {
    val oldSatTaken    = old === ((1 << len) - 1).U
    val oldSatNotTaken = old === 0.U
    Mux(oldSatTaken && taken, ((1 << len) - 1).U, Mux(oldSatNotTaken && !taken, 0.U, Mux(taken, old + 1.U, old - 1.U)))
  }

  val newTakens = io.update_takens
  newCtrs := VecInit((0 until numBr).map { pi =>
    val br_lidx = get_lgc_br_idx(u_idx, pi.U(log2Ceil(numBr).W))
    satUpdate(oldCtrs(pi), 2, newTakens(br_lidx))
  })

  // updateWayMask：最终写入 SRAM 的 waymask（对齐到物理槽位）
  val updateWayMask = VecInit((0 until numBr).map(pi =>
    (0 until numBr).map(li =>
      io.update_mask(li) && get_phy_br_idx(u_idx, li) === pi.U
    ).reduce(_ || _)
  )).asUInt
  for (b <- 0 until nBanks) {
    bt(b).io.w.apply(
      valid = (io.update_mask.reduce(_ || _) && u_bank_req_1h(b)) || doing_reset,
      data = Mux(doing_reset, VecInit(Seq.fill(numBr)(2.U(2.W))), newCtrs), // Weak taken
      setIdx = Mux(doing_reset, resetRow, u_bank_idx),
      waymask = Mux(doing_reset, Fill(numBr, 1.U(1.W)).asUInt, updateWayMask)
    )
  }
  XSPerfAccumulate(f"tage_base_table_bank_conflict", s0_invalid_by_conflict && s0_fire)

}

class TageTable(
    val nRows:    Int,
    val histLen:  Int,
    val tagLen:   Int,
    val tableIdx: Int
)(implicit p: Parameters)
    extends TageModule with HasFoldedHistory {
  // =================================================================================
  // 2. TageTable：单张 TAGE tag 表（含 tag/ctr/valid + u-bit）
  // =================================================================================
  // - **输入**：PC + folded_hist（以及 ghist 仅用于一致性检查）；
  // - **输出**：对每个分支槽位给出 `Valid(TageResp)`：
  //   - valid=命中；bits.ctr=方向强度；bits.u=有用位；bits.unconf=弱置信标志；
  // - **更新**：Commit 阶段根据 `mask/alloc/takens/oldCtrs/uMask/us/reset_u` 更新 ctr/tag/u；
  // - **实现注意**：单端口 SRAM 读写冲突无效化、WrBypass、silent update 消除。
  val io = IO(new Bundle() {
    val req    = Flipped(DecoupledIO(new TageReq))
    val resps  = Output(Vec(numBr, Valid(new TageResp)))
    val update = Input(new TageUpdate)
  })

  class TageEntry() extends TageBundle {
    val valid = Bool()
    val tag   = UInt(tagLen.W)
    val ctr   = UInt(TageCtrBits.W)
  }

  // Physical SRAM size
  val bankSRAMSize = 512
  val uSRAMSize    = 256
  require(nRows % bankSRAMSize == 0)
  require(isPow2(numBr))
  val nRowsPerBr    = nRows / numBr
  val nBanks        = 4 // Tage banks
  val bankSize      = nRowsPerBr / nBanks
  val bankFoldWidth = if (bankSize >= bankSRAMSize) bankSize / bankSRAMSize else 1
  val uFoldedWidth  = nRowsPerBr / uSRAMSize
  if (bankSize < bankSRAMSize) {
    println(f"warning: tage table $tableIdx has small sram depth of $bankSize")
  }
  val bankIdxWidth = log2Ceil(nBanks)
  def get_bank_mask(idx: UInt) = VecInit((0 until nBanks).map(idx(bankIdxWidth - 1, 0) === _.U))
  def get_bank_idx(idx:  UInt) = idx >> bankIdxWidth

  // bypass entries for tage update
  val perBankWrbypassEntries = 8

  val idxFhInfo    = (histLen, min(log2Ceil(nRowsPerBr), histLen))
  val tagFhInfo    = (histLen, min(histLen, tagLen))
  val altTagFhInfo = (histLen, min(histLen, tagLen - 1))
  val allFhInfos   = Seq(idxFhInfo, tagFhInfo, altTagFhInfo)

  def getFoldedHistoryInfo = allFhInfos.filter(_._1 > 0).toSet
  def compute_tag_and_hash(unhashed_idx: UInt, allFh: AllFoldedHistories) = {
    val idx_fh     = allFh.getHistWithInfo(idxFhInfo).folded_hist
    val tag_fh     = allFh.getHistWithInfo(tagFhInfo).folded_hist
    val alt_tag_fh = allFh.getHistWithInfo(altTagFhInfo).folded_hist
    // require(idx_fh.getWidth == log2Ceil(nRows))
    // idx：PC 与 idx_fh 异或；tag：PC 与两种 tag fh 组合异或（alt_tag_fh 左移 1 提供额外混淆）
    val idx = (unhashed_idx ^ idx_fh)(log2Ceil(nRowsPerBr) - 1, 0)
    val tag = (unhashed_idx ^ tag_fh ^ (alt_tag_fh << 1))(tagLen - 1, 0)
    (idx, tag)
  }

  def inc_ctr(ctr: UInt, taken: Bool): UInt = satUpdate(ctr, TageCtrBits, taken)

  if (EnableGHistDiff) {
    val idx_history = compute_folded_ghist(io.req.bits.ghist, log2Ceil(nRowsPerBr))
    val idx_fh      = io.req.bits.folded_hist.getHistWithInfo(idxFhInfo)
    XSError(
      idx_history =/= idx_fh.folded_hist,
      p"tage table $tableIdx has different fh," +
        p" ghist: ${Binary(idx_history)}, fh: ${Binary(idx_fh.folded_hist)}\n"
    )
  }
  // pc 是 basic block 起始地址（对齐到 instOffsetBits）
  // def getUnhashedIdx(pc: UInt) = pc >> (instOffsetBits+log2Ceil(TageBanks))
  def getUnhashedIdx(pc: UInt): UInt = pc >> instOffsetBits

  // val s1_pc = io.req.bits.pc
  val req_unhashed_idx = getUnhashedIdx(io.req.bits.pc)

  val us = Module(new FoldedSRAMTemplate(
    Bool(),
    // 逻辑行数：nRows / numBr
    set = nRowsPerBr,
    // 物理折叠宽度：nRowsPerBr / uSRAMSize
    // u 位单独放在一个小 SRAM 里，方便实现 tick 机制的批量复位
    width = uFoldedWidth,
    way = numBr,
    shouldReset = true,
    extraReset = true,
    holdRead = true,
    singlePort = true,
    withClockGate = true,
    hasMbist = hasMbist,
    hasSramCtl = hasSramCtl
  ))
  us.extra_reset.get := io.update.reset_u.reduce(_ || _) && io.update.mask.reduce(_ || _)

  val table_banks = Seq.fill(nBanks)(
    Module(new FoldedSRAMTemplate(
      new TageEntry,
      set = bankSize,
      width = bankFoldWidth,
      way = numBr,
      shouldReset = true,
      holdRead = true,
      singlePort = true,
      withClockGate = true,
      hasMbist = hasMbist,
      hasSramCtl = hasSramCtl
    ))
  )

  val (s0_idx, s0_tag) = compute_tag_and_hash(req_unhashed_idx, io.req.bits.folded_hist)
  val s0_bank_req_1h   = get_bank_mask(s0_idx)

  for (b <- 0 until nBanks) {
    table_banks(b).io.r.req.valid       := io.req.fire && s0_bank_req_1h(b)
    table_banks(b).io.r.req.bits.setIdx := get_bank_idx(s0_idx)
  }

  us.io.r.req.valid       := io.req.fire
  us.io.r.req.bits.setIdx := s0_idx

  val s1_unhashed_idx               = RegEnable(req_unhashed_idx, io.req.fire)
  val s1_idx                        = RegEnable(s0_idx, io.req.fire)
  val s1_tag                        = RegEnable(s0_tag, io.req.fire)
  val s1_pc                         = RegEnable(io.req.bits.pc, io.req.fire)
  val s1_bank_req_1h                = RegEnable(s0_bank_req_1h, io.req.fire)
  val s1_bank_has_write_on_this_req = RegEnable(VecInit(table_banks.map(_.io.w.req.valid)), io.req.valid)

  // 单端口 SRAM：同一周期若 bank 上有写，会使本次读结果不可靠（实现上直接判 invalid）
  val resp_invalid_by_write = Wire(Bool())

  val tables_r = table_banks.map(_.io.r.resp.data)                               // s1
  val unconfs  = tables_r.map(r => VecInit(r.map(e => WireInit(unconf(e.ctr))))) // do unconf cal in parallel
  val hits =
    tables_r.map(r =>
      VecInit(r.map(e => e.tag === s1_tag && e.valid && !resp_invalid_by_write))
    ) // do tag compare in parallel

  val resp_selected   = Mux1H(s1_bank_req_1h, tables_r)
  val unconf_selected = Mux1H(s1_bank_req_1h, unconfs)
  val hit_selected    = Mux1H(s1_bank_req_1h, hits)
  resp_invalid_by_write := Mux1H(s1_bank_req_1h, s1_bank_has_write_on_this_req)

  val per_br_resp =
    VecInit((0 until numBr).map(i => Mux1H(UIntToOH(get_phy_br_idx(s1_unhashed_idx, i), numBr), resp_selected)))
  val per_br_unconf =
    VecInit((0 until numBr).map(i => Mux1H(UIntToOH(get_phy_br_idx(s1_unhashed_idx, i), numBr), unconf_selected)))
  val per_br_hit =
    VecInit((0 until numBr).map(i => Mux1H(UIntToOH(get_phy_br_idx(s1_unhashed_idx, i), numBr), hit_selected)))
  val per_br_u =
    VecInit((0 until numBr).map(i => Mux1H(UIntToOH(get_phy_br_idx(s1_unhashed_idx, i), numBr), us.io.r.resp.data)))

  for (i <- 0 until numBr) {
    io.resps(i).valid       := per_br_hit(i)
    io.resps(i).bits.ctr    := per_br_resp(i).ctr
    io.resps(i).bits.u      := per_br_u(i)
    io.resps(i).bits.unconf := per_br_unconf(i)
  }

  // ------------------------------
  // 2.2 训练写路径：先用 update.pc/ghist 重新计算 idx/tag，再决定写哪个 bank/way
  // ------------------------------
  // Use fetchpc to compute hash
  val update_folded_hist = WireInit(0.U.asTypeOf(new AllFoldedHistories(foldedGHistInfos)))
  update_folded_hist.getHistWithInfo(idxFhInfo).folded_hist := compute_folded_ghist(
    io.update.ghist,
    log2Ceil(nRowsPerBr)
  )
  update_folded_hist.getHistWithInfo(tagFhInfo).folded_hist    := compute_folded_ghist(io.update.ghist, tagLen)
  update_folded_hist.getHistWithInfo(altTagFhInfo).folded_hist := compute_folded_ghist(io.update.ghist, tagLen - 1)

  val per_bank_update_wdata = Wire(Vec(nBanks, Vec(numBr, new TageEntry))) // corresponds to physical branches

  val update_unhashed_idx      = getUnhashedIdx(io.update.pc)
  val (update_idx, update_tag) = compute_tag_and_hash(update_unhashed_idx, update_folded_hist)
  val update_req_bank_1h       = get_bank_mask(update_idx)
  val update_idx_in_bank       = get_bank_idx(update_idx)

  val per_bank_not_silent_update = Wire(Vec(nBanks, Vec(numBr, Bool()))) // corresponds to physical branches
  val per_bank_update_way_mask =
    VecInit((0 until nBanks).map(b =>
      VecInit((0 until numBr).map { pi =>
        // whether any of the logical branches updates on each slot
        Seq.tabulate(numBr)(li =>
          get_phy_br_idx(update_unhashed_idx, li) === pi.U &&
            io.update.mask(li)
        ).reduce(_ || _) && per_bank_not_silent_update(b)(pi)
      }).asUInt
    ))

  // val silent_update_from_wrbypass = Wire(Bool())

  for (b <- 0 until nBanks) {
    table_banks(b).io.w.apply(
      valid = per_bank_update_way_mask(b).orR && update_req_bank_1h(b),
      data = per_bank_update_wdata(b),
      setIdx = update_idx_in_bank,
      waymask = per_bank_update_way_mask(b)
    )
  }

  // Power-on reset
  val powerOnResetState = RegInit(true.B)
  when(us.io.r.req.ready && table_banks.map(_.io.r.req.ready).reduce(_ && _)) {
    // When all the SRAM first reach ready state, we consider power-on reset is done
    powerOnResetState := false.B
  }
  // Do not use table banks io.r.req.ready directly
  // All the us & table_banks are single port SRAM, ready := !wen
  // We do not want write request block the whole BPU pipeline
  io.req.ready := !powerOnResetState

  val bank_conflict = (0 until nBanks).map(b => table_banks(b).io.w.req.valid && s0_bank_req_1h(b)).reduce(_ || _)
  XSPerfAccumulate(f"tage_table_bank_conflict", bank_conflict)

  val update_u_idx = update_idx
  val update_u_way_mask = VecInit((0 until numBr).map { pi =>
    Seq.tabulate(numBr)(li =>
      get_phy_br_idx(update_unhashed_idx, li) === pi.U &&
        io.update.uMask(li)
    ).reduce(_ || _)
  }).asUInt

  val update_u_wdata = VecInit((0 until numBr).map(pi =>
    Mux1H(Seq.tabulate(numBr)(li =>
      (get_phy_br_idx(update_unhashed_idx, li) === pi.U, io.update.us(li))
    ))
  ))

  us.io.w.apply(
    io.update.mask.reduce(_ || _) && io.update.uMask.reduce(_ || _),
    update_u_wdata,
    update_u_idx,
    update_u_way_mask
  )

  // remove silent updates：当 ctr 已经饱和且继续同向更新时，写入是“无意义”的（silent）
  def silentUpdate(ctr: UInt, taken: Bool) =
    ctr.andR && taken || !ctr.orR && !taken

  val bank_wrbypasses = Seq.fill(nBanks)(Seq.fill(numBr)(
    Module(new WrBypass(UInt(TageCtrBits.W), perBankWrbypassEntries, log2Ceil(bankSize)))
  )) // let it corresponds to logical brIdx

  for (b <- 0 until nBanks) {
    val not_silent_update = per_bank_not_silent_update(b)
    for (pi <- 0 until numBr) { // physical brIdx
      val update_wdata = per_bank_update_wdata(b)(pi)
      val br_lidx      = get_lgc_br_idx(update_unhashed_idx, pi.U(log2Ceil(numBr).W))
      // WrBypass：同一 idx/way 的 ctr 刚写入但 SRAM 尚未可见时，从 bypass 读最新值
      val wrbypass_io         = Mux1H(UIntToOH(br_lidx, numBr), bank_wrbypasses(b).map(_.io))
      val wrbypass_hit        = wrbypass_io.hit
      val wrbypass_ctr        = wrbypass_io.hit_data(0).bits
      val wrbypass_data_valid = wrbypass_hit && wrbypass_io.hit_data(0).valid
      update_wdata.ctr :=
        Mux(
          io.update.alloc(br_lidx),
          Mux(io.update.takens(br_lidx), 4.U, 3.U),
          Mux(
            wrbypass_data_valid,
            inc_ctr(wrbypass_ctr, io.update.takens(br_lidx)),
            inc_ctr(io.update.oldCtrs(br_lidx), io.update.takens(br_lidx))
          )
        )
      not_silent_update(pi) :=
        Mux(
          wrbypass_data_valid,
          !silentUpdate(wrbypass_ctr, io.update.takens(br_lidx)),
          !silentUpdate(io.update.oldCtrs(br_lidx), io.update.takens(br_lidx))
        ) ||
          io.update.alloc(br_lidx)

      update_wdata.valid := true.B
      update_wdata.tag   := update_tag
    }

    for (li <- 0 until numBr) {
      val wrbypass = bank_wrbypasses(b)(li)
      val br_pidx  = get_phy_br_idx(update_unhashed_idx, li)
      wrbypass.io.wen           := io.update.mask(li) && update_req_bank_1h(b)
      wrbypass.io.write_idx     := get_bank_idx(update_idx)
      wrbypass.io.write_data(0) := Mux1H(UIntToOH(br_pidx, numBr), per_bank_update_wdata(b)).ctr
    }
  }

  for (i <- 0 until numBr) {
    for (b <- 0 until nBanks) {
      val wrbypass = bank_wrbypasses(b)(i)
      XSPerfAccumulate(
        f"tage_table_bank_${b}_wrbypass_enq_$i",
        io.update.mask(i) && update_req_bank_1h(b) && !wrbypass.io.hit
      )
      XSPerfAccumulate(
        f"tage_table_bank_${b}_wrbypass_hit_$i",
        io.update.mask(i) && update_req_bank_1h(b) && wrbypass.io.hit
      )
    }
  }

  for (b <- 0 until nBanks) {
    val not_silent_update = per_bank_not_silent_update(b)
    XSPerfAccumulate(
      f"tage_table_bank_${b}_real_updates",
      io.update.mask.reduce(_ || _) && update_req_bank_1h(b) && not_silent_update.reduce(_ || _)
    )
    XSPerfAccumulate(
      f"tage_table_bank_${b}_silent_updates_eliminated",
      io.update.mask.reduce(_ || _) && update_req_bank_1h(b) && !not_silent_update.reduce(_ || _)
    )
  }

  XSPerfAccumulate("tage_table_hits", PopCount(io.resps.map(_.valid)))

  for (b <- 0 until nBanks) {
    XSPerfAccumulate(f"tage_table_bank_${b}_update_req", io.update.mask.reduce(_ || _) && update_req_bank_1h(b))
    for (i <- 0 until numBr) {
      val li   = i
      val pidx = get_phy_br_idx(update_unhashed_idx, li)
      XSPerfAccumulate(
        f"tage_table_bank_${b}_br_li_${li}_updated",
        table_banks(b).io.w.req.valid && table_banks(b).io.w.req.bits.waymask.get(pidx)
      )
      val pi = i
      XSPerfAccumulate(
        f"tage_table_bank_${b}_br_pi_${pi}_updated",
        table_banks(b).io.w.req.valid && table_banks(b).io.w.req.bits.waymask.get(pi)
      )
    }
  }

  val u  = io.update
  val b  = PriorityEncoder(u.mask)
  val ub = PriorityEncoder(u.uMask)
  XSDebug(
    io.req.fire,
    p"tableReq: pc=0x${Hexadecimal(io.req.bits.pc)}, " +
      p"idx=$s0_idx, tag=$s0_tag\n"
  )
  for (i <- 0 until numBr) {
    XSDebug(
      RegNext(io.req.fire) && per_br_hit(i),
      p"TageTableResp_br_$i: idx=$s1_idx, hit:${per_br_hit(i)}, " +
        p"ctr:${io.resps(i).bits.ctr}, u:${io.resps(i).bits.u}\n"
    )
    XSDebug(
      io.update.mask(i),
      p"update Table_br_$i: pc:${Hexadecimal(u.pc)}}, " +
        p"taken:${u.takens(i)}, alloc:${u.alloc(i)}, oldCtrs:${u.oldCtrs(i)}\n"
    )
    val bank = OHToUInt(update_req_bank_1h.asUInt, nBanks)
    val pi   = get_phy_br_idx(update_unhashed_idx, i)
    XSDebug(
      io.update.mask(i),
      p"update Table_$i: writing tag:$update_tag, " +
        p"ctr: ${per_bank_update_wdata(bank)(pi).ctr} in idx ${update_idx}\n"
    )
    XSDebug(RegNext(io.req.fire) && !per_br_hit(i), p"TageTableResp_$i: not hit!\n")
  }

  // ------------------------------Debug-------------------------------------
  val valids = RegInit(VecInit(Seq.fill(nRowsPerBr)(false.B)))
  when(io.update.mask.reduce(_ || _))(valids(update_idx) := true.B)
  XSDebug("Table usage:------------------------\n")
  XSDebug("%d out of %d rows are valid\n", PopCount(valids), nRowsPerBr.U)

}

abstract class BaseTage(implicit p: Parameters) extends BasePredictor with TageParams with BPUUtils {}

class FakeTage(implicit p: Parameters) extends BaseTage {
  io.out <> 0.U.asTypeOf(DecoupledIO(new BasePredictorOutput))

  // io.s0_ready := true.B
  io.s1_ready := true.B
  io.s2_ready := true.B
}

class Tage(implicit p: Parameters) extends BaseTage {

  // =================================================================================
  // 3. Tage：把多个 TageTable + BaseTable 组织成一个 BasePredictor
  // =================================================================================
  // 预测阶段：
  // - s0：并行向所有 tag 表和 base 表发起读；
  // - s1：收集命中信息，选 provider（最长历史命中），并决定是否使用 alt/base；
  // - s2：在 `io.ctrl.tage_enable` 打开时，把最终 taken 写入 `io.out.s2.full_pred.br_taken_mask`；
  // 训练阶段（Commit）：
  // - 读取 `io.update.bits.meta`（即预测时的 `TageMeta`），更新 ctr/u、必要时分配新项、tick 驱动 reset_u。
  val resp_meta          = Wire(new TageMeta)
  override val meta_size = resp_meta.getWidth
  val tables = TageTableInfos.zipWithIndex.map {
    case ((nRows, histLen, tagLen), i) => {
      val t = Module(new TageTable(nRows, histLen, tagLen, i))
      t.io.req.valid            := io.s0_fire(1)
      t.io.req.bits.pc          := s0_pc_dup(1)
      t.io.req.bits.folded_hist := io.in.bits.folded_hist(1)
      t.io.req.bits.ghist       := io.in.bits.ghist
      t
    }
  }
  val bt = Module(new TageBTable)
  bt.io.req.valid := io.s0_fire(1)
  bt.io.req.bits  := s0_pc_dup(1)
  private val mbistPl           = MbistPipeline.PlaceMbistPipeline(1, "MbistPipeTage", hasMbist)
  val bankTickCtrDistanceToTops = Seq.fill(numBr)(RegInit(((1 << TickWidth) - 1).U(TickWidth.W)))
  val bankTickCtrs              = Seq.fill(numBr)(RegInit(0.U(TickWidth.W)))
  val useAltOnNaCtrs = RegInit(
    VecInit(Seq.fill(numBr)(
      VecInit(Seq.fill(NUM_USE_ALT_ON_NA)((1 << (USE_ALT_ON_NA_WIDTH - 1)).U(USE_ALT_ON_NA_WIDTH.W)))
    ))
  )

  val tage_fh_info                  = tables.map(_.getFoldedHistoryInfo).reduce(_ ++ _).toSet
  override def getFoldedHistoryInfo = Some(tage_fh_info)

  val s1_resps = VecInit(tables.map(_.io.resps))

  // val s1_bim = io.in.bits.resp_in(0).s1.full_pred
  // val s2_bim = RegEnable(s1_bim, io.s1_fire)

  val debug_pc_s0 = s0_pc_dup(1)
  val debug_pc_s1 = RegEnable(s0_pc_dup(1), io.s0_fire(1))
  val debug_pc_s2 = RegEnable(debug_pc_s1, io.s1_fire(1))

  val s1_provideds     = Wire(Vec(numBr, Bool()))
  val s1_providers     = Wire(Vec(numBr, UInt(log2Ceil(TageNTables).W)))
  val s1_providerResps = Wire(Vec(numBr, new TageResp))
  // val s1_altProvideds     = Wire(Vec(numBr, Bool()))
  // val s1_altProviders     = Wire(Vec(numBr, UInt(log2Ceil(TageNTables).W)))
  // val s1_altProviderResps = Wire(Vec(numBr, new TageResp))
  val s1_altUsed    = Wire(Vec(numBr, Bool()))
  val s1_tageTakens = Wire(Vec(numBr, Bool()))
  val s1_basecnts   = Wire(Vec(numBr, UInt(2.W)))
  val s1_useAltOnNa = Wire(Vec(numBr, Bool()))

  val s2_provideds     = RegEnable(s1_provideds, io.s1_fire(1))
  val s2_providers     = RegEnable(s1_providers, io.s1_fire(1))
  val s2_providerResps = RegEnable(s1_providerResps, io.s1_fire(1))
  // val s2_altProvideds     = RegEnable(s1_altProvideds, io.s1_fire)
  // val s2_altProviders     = RegEnable(s1_altProviders, io.s1_fire)
  // val s2_altProviderResps = RegEnable(s1_altProviderResps, io.s1_fire)
  val s2_altUsed        = RegEnable(s1_altUsed, io.s1_fire(1))
  val s2_tageTakens_dup = io.s1_fire.map(f => RegEnable(s1_tageTakens, f))
  val s2_basecnts       = RegEnable(s1_basecnts, io.s1_fire(1))
  val s2_useAltOnNa     = RegEnable(s1_useAltOnNa, io.s1_fire(1))

  io.out                 := io.in.bits.resp_in(0)
  io.out.last_stage_meta := resp_meta.asUInt

  val resp_s2 = io.out.s2

  // Update logic
  val u_valid = RegNext(io.update.valid, init = false.B)
  val update  = Wire(new BranchPredictionUpdate)
  update := RegEnable(io.update.bits, io.update.valid)

  // The pc register has been moved outside of predictor, pc field of update bundle and other update data are not in the same stage
  // so io.update.bits.pc is used directly here
  val update_pc = io.update.bits.pc

  // To improve Clock Gating Efficiency
  val u_valids_for_cge =
    VecInit((0 until TageBanks).map(w =>
      io.update.bits.ftb_entry.brValids(w) && io.update.valid
    )) // io.update.bits.ftb_entry.always_taken has timing issues(FTQEntryGen)
  val u_meta     = io.update.bits.meta.asTypeOf(new TageMeta)
  val updateMeta = Wire(new TageMeta)
  update.meta := updateMeta.asUInt
  updateMeta  := RegEnable(u_meta, io.update.valid)
  for (i <- 0 until numBr) {
    updateMeta.providers(i).bits := RegEnable(
      u_meta.providers(i).bits,
      u_meta.providers(i).valid && u_valids_for_cge(i)
    )
    updateMeta.providerResps(i) := RegEnable(
      u_meta.providerResps(i),
      u_meta.providers(i).valid && u_valids_for_cge(i)
    )
    updateMeta.altUsed(i) := RegEnable(u_meta.altUsed(i), u_valids_for_cge(i))
    updateMeta.allocates(i) := RegEnable(
      u_meta.allocates(i),
      io.update.valid // not using mispred_mask, because mispred_mask timing is bad
    )
  }
  if (EnableSC) {
    for (w <- 0 until TageBanks) {
      updateMeta.scMeta.get.scPreds(w) := RegEnable(
        u_meta.scMeta.get.scPreds(w),
        u_valids_for_cge(w) && u_meta.providers(w).valid
      )
      updateMeta.scMeta.get.ctrs(w) := RegEnable(
        u_meta.scMeta.get.ctrs(w),
        u_valids_for_cge(w) && u_meta.providers(w).valid
      )
    }
  }
  update.ghist := RegEnable(io.update.bits.ghist, io.update.valid) // TODO: CGE

  // updateValids：哪些分支槽位在本次 commit 需要训练
  // - `brValids(w)`：该槽位确实是分支；
  // - `!strong_bias(w)`：强偏置分支可能不训练（减少噪声/资源）；
  // - `PriorityEncoder(update.br_taken_mask) < w`：保证同一 basic block 内按“最早 taken”裁剪后续槽位训练。
  val updateValids = VecInit((0 until TageBanks).map(w =>
    update.ftb_entry.brValids(w) && u_valid && !update.ftb_entry.strong_bias(w) &&
      !(PriorityEncoder(update.br_taken_mask) < w.U)
  ))

  val updateMask    = WireInit(0.U.asTypeOf(Vec(numBr, Vec(TageNTables, Bool()))))
  val updateUMask   = WireInit(0.U.asTypeOf(Vec(numBr, Vec(TageNTables, Bool()))))
  val updateResetU  = WireInit(0.U.asTypeOf(Vec(numBr, Bool()))) // per predictor
  val updateTakens  = Wire(Vec(numBr, Vec(TageNTables, Bool())))
  val updateAlloc   = WireInit(0.U.asTypeOf(Vec(numBr, Vec(TageNTables, Bool()))))
  val updateOldCtrs = Wire(Vec(numBr, Vec(TageNTables, UInt(TageCtrBits.W))))
  val updateU       = Wire(Vec(numBr, Vec(TageNTables, Bool())))
  val updatebcnt    = Wire(Vec(TageBanks, UInt(2.W)))
  val baseupdate    = WireInit(0.U.asTypeOf(Vec(TageBanks, Bool())))
  val bUpdateTakens = Wire(Vec(TageBanks, Bool()))
  updateTakens  := DontCare
  updateOldCtrs := DontCare
  updateU       := DontCare

  val updateMisPreds = update.mispred_mask

  class TageTableInfo(implicit p: Parameters) extends XSBundle {
    val resp              = new TageResp
    val tableIdx          = UInt(log2Ceil(TageNTables).W)
    val use_alt_on_unconf = Bool()
  }
  // access tag tables and output meta info

  for (i <- 0 until numBr) {
    val useAltCtr  = Mux1H(UIntToOH(use_alt_idx(s1_pc_dup(0)), NUM_USE_ALT_ON_NA), useAltOnNaCtrs(i))
    val useAltOnNa = useAltCtr(USE_ALT_ON_NA_WIDTH - 1) // highest bit

    // provider 选择：在所有 tag 表命中中选“最长历史”的那张（reverse + ParallelPriorityMux）
    val s1_per_br_resp = VecInit(s1_resps.map(_(i)))
    val inputRes = s1_per_br_resp.zipWithIndex.map {
      case (r, idx) => {
        val tableInfo = Wire(new TageTableInfo)
        tableInfo.resp              := r.bits
        tableInfo.use_alt_on_unconf := r.bits.unconf && useAltOnNa
        tableInfo.tableIdx          := idx.U(log2Ceil(TageNTables).W)
        (r.valid, tableInfo)
      }
    }
    val providerInfo = ParallelPriorityMux(inputRes.reverse)
    val provided     = inputRes.map(_._1).reduce(_ || _)
    // val altProvided = selectedInfo.hasTwo
    // val providerInfo = selectedInfo
    // val altProviderInfo = selectedInfo.second
    s1_provideds(i)     := provided
    s1_providers(i)     := providerInfo.tableIdx
    s1_providerResps(i) := providerInfo.resp
    // s1_altProvideds(i)   := altProvided
    // s1_altProviders(i)   := altProviderInfo.tableIdx
    // s1_altProviderResps(i) := altProviderInfo.resp

    resp_meta.providers(i).valid := RegEnable(s2_provideds(i), io.s2_fire(1))
    resp_meta.providers(i).bits  := RegEnable(s2_providers(i), io.s2_fire(1))
    resp_meta.providerResps(i)   := RegEnable(s2_providerResps(i), io.s2_fire(1))
    // resp_meta.altProviders(i).valid := RegEnable(s2_altProvideds(i), io.s2_fire)
    // resp_meta.altProviders(i).bits  := RegEnable(s2_altProviders(i), io.s2_fire)
    // resp_meta.altProviderResps(i)   := RegEnable(s2_altProviderResps(i), io.s2_fire)
    resp_meta.pred_cycle.map(_ := RegEnable(GTimer(), io.s2_fire(1)))
    resp_meta.use_alt_on_na.map(_(i) := RegEnable(s2_useAltOnNa(i), io.s2_fire(1)))

    // allocatableSlots：该分支槽位可以用于“分配新项”的表集合
    // - 条件 1：该表对本次查询 miss（!r.valid）
    // - 条件 2：该表当前 entry 的 u=0（不太“有用”，允许被替换/写入）
    // - 条件 3：只考虑比 provider 更长历史的表（~LowerMask(...)）
    // Create a mask fo tables which did not hit our query, and also contain useless entries
    // and also uses a longer history than the provider
    val allocatableSlots =
      RegEnable(
        VecInit(s1_per_br_resp.map(r => !r.valid && !r.bits.u)).asUInt &
          ~(LowerMask(UIntToOH(s1_providers(i)), TageNTables) &
            Fill(TageNTables, s1_provideds(i).asUInt)),
        io.s1_fire(1)
      )

    resp_meta.allocates(i) := RegEnable(allocatableSlots, io.s2_fire(1))

    val s1_bimCtr      = bt.io.s1_cnt(i)
    val s1_bimCtrValid = bt.io.s1_resp_valid
    // altUsed：两种情况会选择 alt/base
    // - 没有任何 tag 表命中（provided=0）：使用 base 表；
    // - provider 弱置信且 UAoNA 倾向使用 alt：使用 base 表（当前实现中 altPred 来自 basecnt）
    s1_altUsed(i) := !provided || providerInfo.use_alt_on_unconf
    val s1_taken_mask = io.in.bits.resp_in(0).s1.full_pred(0).br_taken_mask(i)
    s1_tageTakens(i) :=
      Mux(s1_altUsed(i), Mux(s1_bimCtrValid, s1_bimCtr(1), s1_taken_mask), providerInfo.resp.ctr(TageCtrBits - 1))
    s1_basecnts(i) := Mux(
      s1_bimCtrValid,
      s1_bimCtr,
      Mux(s1_taken_mask, 2.U(2.W), 1.U(2.W))
    ) // if bim not valid, Cat(s1_taken_mask,0.U(1.W))
    s1_useAltOnNa(i) := providerInfo.use_alt_on_unconf

    resp_meta.altUsed(i)  := RegEnable(s2_altUsed(i), io.s2_fire(1))
    resp_meta.basecnts(i) := RegEnable(s2_basecnts(i), io.s2_fire(1))

    val tage_enable_dup = dup(RegNext(io.ctrl.tage_enable))
    for (tage_enable & fp & s2_tageTakens <- tage_enable_dup zip resp_s2.full_pred zip s2_tageTakens_dup) {
      when(tage_enable) {
        fp.br_taken_mask(i) := s2_tageTakens(i)
      }
    }

    // ---------------- update logics below ------------------//
    val hasUpdate     = updateValids(i)
    val updateMispred = updateMisPreds(i)
    val updateTaken   = hasUpdate && update.br_taken_mask(i)

    val updateProvided        = updateMeta.providers(i).valid
    val updateProvider        = updateMeta.providers(i).bits
    val updateProviderResp    = updateMeta.providerResps(i)
    val updateProviderCorrect = updateProviderResp.ctr(TageCtrBits - 1) === updateTaken
    val updateUseAlt          = updateMeta.altUsed(i)
    val updateAltDiffers      = updateMeta.altDiffers(i)
    val updateAltIdx          = use_alt_idx(update_pc)
    val updateUseAltCtr       = Mux1H(UIntToOH(updateAltIdx, NUM_USE_ALT_ON_NA), useAltOnNaCtrs(i))
    val updateAltPred         = updateMeta.altPreds(i)
    val updateAltCorrect      = updateAltPred === updateTaken

    val updateProviderWeakTaken    = posUnconf(updateProviderResp.ctr)
    val updateProviderWeaknotTaken = negUnconf(updateProviderResp.ctr)
    val updateProviderWeak         = unconf(updateProviderResp.ctr)

    // UAoNA 更新：只在“provider 弱置信 && alt 与 provider 不同”的场景学习倾向
    when(hasUpdate) {
      when(updateProvided && updateProviderWeak && updateAltDiffers) {
        val newCtr = satUpdate(updateUseAltCtr, USE_ALT_ON_NA_WIDTH, updateAltCorrect)
        useAltOnNaCtrs(i)(updateAltIdx) := newCtr
      }
    }

    XSPerfAccumulate(f"tage_bank_${i}_use_alt_pred", hasUpdate && updateUseAlt)
    XSPerfAccumulate(f"tage_bank_${i}_alt_correct", hasUpdate && updateUseAlt && updateAltCorrect)
    XSPerfAccumulate(f"tage_bank_${i}_alt_wrong", hasUpdate && updateUseAlt && !updateAltCorrect)
    XSPerfAccumulate(f"tage_bank_${i}_alt_differs", hasUpdate && updateAltDiffers)
    XSPerfAccumulate(
      f"tage_bank_${i}_use_alt_on_na_ctr_updated",
      hasUpdate && updateAltDiffers && updateProvided && updateProviderWeak
    )
    XSPerfAccumulate(
      f"tage_bank_${i}_use_alt_on_na_ctr_inc",
      hasUpdate && updateAltDiffers && updateProvided && updateProviderWeak && updateAltCorrect
    )
    XSPerfAccumulate(
      f"tage_bank_${i}_use_alt_on_na_ctr_dec",
      hasUpdate && updateAltDiffers && updateProvided && updateProviderWeak && !updateAltCorrect
    )

    XSPerfAccumulate(f"tage_bank_${i}_na", hasUpdate && updateProvided && updateProviderWeak)
    XSPerfAccumulate(
      f"tage_bank_${i}_use_na_correct",
      hasUpdate && updateProvided && updateProviderWeak && !updateUseAlt && !updateMispred
    )
    XSPerfAccumulate(
      f"tage_bank_${i}_use_na_wrong",
      hasUpdate && updateProvided && updateProviderWeak && !updateUseAlt && updateMispred
    )

    updateMeta.use_alt_on_na.map(uaon => XSPerfAccumulate(f"tage_bank_${i}_use_alt_on_na", hasUpdate && uaon(i)))

    // 更新 provider（ctr/u）
    when(hasUpdate) {
      when(updateProvided) {
        updateMask(i)(updateProvider)    := true.B
        updateUMask(i)(updateProvider)   := updateAltDiffers
        updateU(i)(updateProvider)       := updateProviderCorrect
        updateTakens(i)(updateProvider)  := updateTaken
        updateOldCtrs(i)(updateProvider) := updateProviderResp.ctr
        updateAlloc(i)(updateProvider)   := false.B
      }
    }

    // update base table if used base table to predict
    baseupdate(i)    := hasUpdate && updateUseAlt
    updatebcnt(i)    := updateMeta.basecnts(i)
    bUpdateTakens(i) := updateTaken

    // 分配（allocate）：当 mispred 且不是“用 alt 且 provider 正确”的特殊情况时，尝试在更长历史表分配新项
    val needToAllocate  = hasUpdate && updateMispred && !(updateUseAlt && updateProviderCorrect && updateProvided)
    val allocatableMask = updateMeta.allocates(i)
    val canAllocate     = updateMeta.allocateValid(i)

    val allocLFSR = random.LFSR(width = 15)(TageNTables - 1, 0)
    val longerHistoryTableMask =
      ~(LowerMask(UIntToOH(updateProvider), TageNTables) & Fill(TageNTables, updateProvided.asUInt))
    val canAllocMask     = allocatableMask & longerHistoryTableMask
    val allocFailureMask = ~allocatableMask & longerHistoryTableMask
    // tick 更新：用“可分配槽位 vs 分配失败槽位”的对比来驱动 tick 往正/负饱和
    // - tick 到正饱和时触发 reset_u：对该 bank 的 u 位做一次清理，为未来分配腾空间
    val tickInc          = PopCount(allocFailureMask) > PopCount(canAllocMask)
    val tickDec          = PopCount(canAllocMask) > PopCount(allocFailureMask)
    val tickIncVal       = PopCount(allocFailureMask) - PopCount(canAllocMask)
    val tickDecVal       = PopCount(canAllocMask) - PopCount(allocFailureMask)
    val tickToPosSat     = tickIncVal >= bankTickCtrDistanceToTops(i) && tickInc
    val tickToNegSat     = tickDecVal >= bankTickCtrs(i) && tickDec

    val firstEntry  = PriorityEncoder(canAllocMask)
    val maskedEntry = PriorityEncoder(canAllocMask & allocLFSR)
    val allocate    = Mux(canAllocMask(maskedEntry), maskedEntry, firstEntry)

    when(needToAllocate) {
      // val allocate = updateMeta.allocates(i).bits
      when(tickInc) {
        when(tickToPosSat) {
          bankTickCtrs(i)              := ((1 << TickWidth) - 1).U
          bankTickCtrDistanceToTops(i) := 0.U
        }.otherwise {
          bankTickCtrs(i)              := bankTickCtrs(i) + tickIncVal
          bankTickCtrDistanceToTops(i) := bankTickCtrDistanceToTops(i) - tickIncVal
        }
      }.elsewhen(tickDec) {
        when(tickToNegSat) {
          bankTickCtrs(i)              := 0.U
          bankTickCtrDistanceToTops(i) := ((1 << TickWidth) - 1).U
        }.otherwise {
          bankTickCtrs(i)              := bankTickCtrs(i) - tickDecVal
          bankTickCtrDistanceToTops(i) := bankTickCtrDistanceToTops(i) + tickDecVal
        }
      }
      when(canAllocate) {
        updateMask(i)(allocate)   := true.B
        updateTakens(i)(allocate) := updateTaken
        updateAlloc(i)(allocate)  := true.B
        updateUMask(i)(allocate)  := true.B
        updateU(i)(allocate)      := false.B
      }
      when(bankTickCtrs(i) === ((1 << TickWidth) - 1).U) {
        bankTickCtrs(i)              := 0.U
        bankTickCtrDistanceToTops(i) := ((1 << TickWidth) - 1).U
        updateResetU(i)              := true.B
      }
    }
    XSPerfAccumulate(f"tage_bank_${i}_update_allocate_failure", needToAllocate && !canAllocate)
    XSPerfAccumulate(f"tage_bank_${i}_update_allocate_success", needToAllocate && canAllocate)
    XSPerfAccumulate(s"tage_bank_${i}_mispred", hasUpdate && updateMispred)
    XSPerfAccumulate(s"tage_bank_${i}_reset_u", updateResetU(i))
    for (t <- 0 to TageNTables) {
      XSPerfAccumulate(f"tage_bank_${i}_tick_inc_${t}", needToAllocate && tickInc && tickIncVal === t.U)
      XSPerfAccumulate(f"tage_bank_${i}_tick_dec_${t}", needToAllocate && tickDec && tickDecVal === t.U)
    }
  }

  // realWens：每张表是否真的有任何槽位需要写（用于时钟门控/减少无效 RegEnable）
  val realWens = updateMask.transpose.map(v => v.reduce(_ | _))
  for (w <- 0 until TageBanks) {
    for (i <- 0 until TageNTables) {
      val realWen = realWens(i)
      tables(i).io.update.reset_u(w) := RegNext(updateResetU(w))
      tables(i).io.update.mask(w)    := RegNext(updateMask(w)(i))
      tables(i).io.update.takens(w)  := RegEnable(updateTakens(w)(i), realWen)
      tables(i).io.update.alloc(w)   := RegEnable(updateAlloc(w)(i), realWen)
      tables(i).io.update.oldCtrs(w) := RegEnable(updateOldCtrs(w)(i), realWen)

      tables(i).io.update.uMask(w) := RegEnable(updateUMask(w)(i), realWen)
      tables(i).io.update.us(w)    := RegEnable(updateU(w)(i), realWen)
      // use fetch pc instead of instruction pc
      tables(i).io.update.pc    := RegEnable(update_pc, realWen)
      tables(i).io.update.ghist := RegEnable(update.ghist, realWen)
    }
  }
  bt.io.update_mask   := RegNext(baseupdate)
  bt.io.update_cnt    := RegEnable(updatebcnt, baseupdate.reduce(_ | _))
  bt.io.update_pc     := RegEnable(update_pc, baseupdate.reduce(_ | _))
  bt.io.update_takens := RegEnable(bUpdateTakens, baseupdate.reduce(_ | _))

  // all should be ready for req
  io.s1_ready := tables.map(_.io.req.ready).reduce(_ && _) && bt.io.req.ready
  XSPerfAccumulate(f"tage_write_blocks_read", !io.s1_ready)

  def pred_perf(name:   String, cnt: UInt) = XSPerfAccumulate(s"${name}_at_pred", cnt)
  def commit_perf(name: String, cnt: UInt) = XSPerfAccumulate(s"${name}_at_commit", cnt)
  def tage_perf(name: String, pred_cnt: UInt, commit_cnt: UInt) = {
    pred_perf(name, pred_cnt)
    commit_perf(name, commit_cnt)
  }

  // Debug and perf info
  for (b <- 0 until TageBanks) {
    val updateProvided = updateMeta.providers(b).valid
    val updateProvider = updateMeta.providers(b).bits
    for (i <- 0 until TageNTables) {
      val pred_i_provided =
        s2_provideds(b) && s2_providers(b) === i.U
      val commit_i_provided =
        updateProvided && updateProvider === i.U && updateValids(b)
      tage_perf(
        s"bank_${b}_tage_table_${i}_provided",
        PopCount(pred_i_provided),
        PopCount(commit_i_provided)
      )
    }
    tage_perf(
      s"bank_${b}_tage_use_bim",
      PopCount(!s2_provideds(b)),
      PopCount(!updateProvided && updateValids(b))
    )
    def unconf(providerCtr: UInt) = providerCtr === 3.U || providerCtr === 4.U
    tage_perf(
      s"bank_${b}_tage_use_altpred",
      PopCount(s2_provideds(b) && unconf(s2_providerResps(b).ctr)),
      PopCount(updateProvided &&
        unconf(updateMeta.providerResps(b).ctr) && updateValids(b))
    )
    tage_perf(
      s"bank_${b}_tage_provided",
      PopCount(s2_provideds(b)),
      PopCount(updateProvided && updateValids(b))
    )
  }

  for (b <- 0 until TageBanks) {
    val m = updateMeta
    // val bri = u.metas(b)
    XSDebug(
      updateValids(b),
      "update(%d): pc=%x, cycle=%d, taken:%b, misPred:%d, bimctr:%d, pvdr(%d):%d, altDiff:%d, pvdrU:%d, pvdrCtr:%d, alloc:%b\n",
      b.U,
      update_pc,
      0.U,
      update.br_taken_mask(b),
      update.mispred_mask(b),
      0.U,
      m.providers(b).valid,
      m.providers(b).bits,
      m.altDiffers(b),
      m.providerResps(b).u,
      m.providerResps(b).ctr,
      m.allocates(b)
    )
  }
  val s2_resps = RegEnable(s1_resps, io.s1_fire(1))
  XSDebug("req: v=%d, pc=0x%x\n", io.s0_fire(1), s0_pc_dup(1))
  XSDebug("s1_fire:%d, resp: pc=%x\n", io.s1_fire(1), debug_pc_s1)
  XSDebug(
    "s2_fireOnLastCycle: resp: pc=%x, target=%x, hits=%b, takens=%b\n",
    debug_pc_s2,
    io.out.s2.getTarget(1),
    s2_provideds.asUInt,
    s2_tageTakens_dup(0).asUInt
  )

  for (b <- 0 until TageBanks) {
    for (i <- 0 until TageNTables) {
      XSDebug(
        "bank(%d)_tage_table(%d): valid:%b, resp_ctr:%d, resp_us:%d\n",
        b.U,
        i.U,
        s2_resps(i)(b).valid,
        s2_resps(i)(b).bits.ctr,
        s2_resps(i)(b).bits.u
      )
    }
  }
  // XSDebug(io.update.valid && updateIsBr, p"update: sc: ${updateSCMeta}\n")
  // XSDebug(true.B, p"scThres: use(${useThreshold}), update(${updateThreshold})\n")
}

class Tage_SC(implicit p: Parameters) extends Tage with HasSC {}
