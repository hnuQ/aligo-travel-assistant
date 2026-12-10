# 答辩 PPT 大纲 · 基于 AgentScope 2.0-Java 的智能差旅助手

> 用途：作为 PPT 分页大纲 / 口播稿使用。每页含「标题」「一句话」「讲解要点/配图来源」。正文配图可截取自首页 index.html 或 tech.html 的 Mermaid 渲染。

---

## P0 封面
- **标题**：一句话差旅 → 多智能体协作卡片化回答（基于 AgentScope 2.0-Java）
- **副题**：意图识别 · 快慢车道 · ReAct 编排 · Trace 可观测 · RAG
- **配图**：无，或加一张差旅场景图
- **口播**：今天分享一个基于 AgentScope 2.0-Java 的多智能体智能差旅助手，复刻阿里商旅多智能体架构。

## P1 背景与痛点
- **标题**：为什么单 Agent 承接不了企业差旅？
- **三个痛点**：① 流程割裂（跨Agent无编排）；② 意图模糊（口语多意图混排）；③ 黑盒（识别错了难定位）。
- **一句话**：需要"多智能体 + 意图识别 + 上下文工程 + 全程可观测"的组合方案。

## P2 技术选型（先查 API 再动手）
- **标题**：哪些用 AgentScope 框架，哪些自研？
- **表格**：ReActAgent / streamEvents / Toolkit / Middleware / Model → 框架；编排 / 意图 / FlowTracer / RAG / 审批持久化 → 自研。
- **一句话**：能复用的框架能力一律复用 AgentScope；只写文章特有的"编排+观测"。
- **配图**：index.html 第二节的架构图. 但此处用文字表格.

## P3 系统架构图
- **标题**：系统分层架构一览
- **配图**：首页"二、项目架构图"（Mermaid flowchart TB）
- **讲解**：浏览器 → ChatController(SSE) → OrchestratorService → IntentClassifier → 快慢车道 → SubAgentFactory → ReActAgent → 工具 → 存储；全程 FlowTracer 观测。

## P4 核心流程时序图
- **标题**：一句话如何被拆解与串起
- **配图**：首页"三、核心流程图"（sequenceDiagram）
- **讲解**：单意图快车道直达；多意图慢车道 main_plan 编排 → 逐子意图 → Handoffs 接管 → 工具返回 _card 卡片 → 汇总回流 → SSE 事件流(think/text/card/done)。

## P5 核心类图
- **标题**：代码结构一览（按图索骥）
- **配图**：首页"四、类图"（classDiagram）
- **讲解**：OrchestratorService 为主干，IntentClassifier / SubAgentFactory / FlowTracer / SessionMemoryManager / ScriptDirector 是其协作者。

## P6 关键技术1 - 意图识别与快慢车道
- **标题**：规则命中 → 快车道；长句 → 慢车道
- **内容**：句首锚定 Pattern 命中固定话术 → conf=1.0 直达；否则 null → 慢车道两段式（显式推理 + JSON 决策）+ query 改写；approvalQuery 短路修复"只查得出上海"bug。

## P7 关键技术2 - 上下文工程
- **标题**：动态 Prompt 状态机 + 三表记忆 + 最小权限
- **内容**：COLLECT→PLAN→BOOK→DONE；SessionMemoryManager 三表；MemoryStack 出入栈；MemorySharingPolicy 最小权限。

## P8 关键技术3 - 全程可观测与调试助手
- **标题**：火焰图 / 流程图 / Prompt 快照 / 评测闭环
- **内容**：FlowTracer start/end 记毫秒+token；MemoryStack 保证父子链；TaskCollector 发布订阅推 task_update；意图评测 v2=100% vs v1=70%。
- **配图**：debug.html 火焰图/流程图。

## P9 技术4 - 卡片协议 + 审批持久化 + RAG
- **标题**：_card 契约 · approvals.json · KnowledgeBase
- **内容**：@Tool 返回 _card JSON → TaskPrintHook 抽卡 → 前端 renderCard；ApprovalTool synchronized 落盘；KnowledgeBaseService 模拟 MaxKB。

## P10 三大真实 Bug（加分）
- **标题**：复盘：踩过的坑
- **①** 只查得出上海 = 意图误判 + 默认兜底 → 加 approvalQuery 短路；**②** 审批重启丢 = 内存 Map → 文件持久化；**③** 前端多一个 } 卡片全不渲染 → node --check 定位。

## P11 项目亮点
- **标题**：为什么这不是普通 Demo
- **结合文章架构**：框架内聚只做编排 / 快慢车道 / Handoffs+Routing / 上下文工程 / RAG / 可观测闭环 / 双模式模型 / 工程健壮性 / 输出层卡片 / 思考链发布订阅——10 条亮点（对应《Agent面试八股文》盘点）。

## P12 不足与展望
- **不足**：单线程 worker + 内存（并发弱）；文件审批非事务；演示数据非真实。
- **展望**：真模型接入、LanceDB/向量库、Redis + DB 事务 + 幂等、LLM-as-judge 评测、告警与回滚、多租户隔离。

## P13 总结 / Q&A
- **一句话**：用 AgentScope 2.0-Java 把差旅诉求变成卡片化多智能体协作，并做到全程可观测。
- **Q&A 准备**：见 tech.html / Agent面试八股文 的高频问答（SSE vs WS、火焰图真伪、Mock 意义、1000 并发、怎么加工具）。

---
## 每页时间分配（10 分钟版）
| 页 | 内容 | 时间 |
|---|---|---|
| P0-P1 | 封面+背景 | 1.5min |
| P2-P5 | 选型+架构+流程+类图 | 3min |
| P6-P9 | 关键技术与实现 | 3.5min |
| P10-P12 | Bug + 亮点 + 展望 | 1.5min |
| P13 | 总结+Q&A | 0.5min |

> 建议：答辩时 <b>P2 先抛"先查 API 再动手"</b>，P11 <b>紧贴文章架构</b>，P10 <b>用三个真实 Bug 体现思考深度</b>。