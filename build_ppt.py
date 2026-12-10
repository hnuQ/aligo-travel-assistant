# -*- coding: utf-8 -*-
from pptx import Presentation
from pptx.util import Inches, Pt
from pptx.dml.color import RGBColor
from pptx.enum.text import PP_ALIGN
from pptx.oxml.ns import qn
import os

CN = "Microsoft YaHei"

def _ea(run):
    rPr = run._r.get_or_add_rPr()
    ea = rPr.find(qn("a:ea"))
    if ea is None:
        ea = rPr.makeelement(qn("a:ea"), {})
        rPr.append(ea)
    ea.set(qn("a:typeface"), CN)

def font(run, size=14, bold=False, color=(0xD8,0xE0,0xF0)):
    run.font.size = Pt(size)
    run.font.bold = bold
    run.font.name = CN
    run.font.color.rgb = RGBColor(*color)
    _ea(run)

def box(slide, text, l, t, w, h, size=14, bold=False, color=(0xD8,0xE0,0xF0), align=PP_ALIGN.LEFT):
    tb = slide.shapes.add_textbox(Inches(l), Inches(t), Inches(w), Inches(h))
    tf = tb.text_frame; tf.word_wrap = True
    lines = text.split("\n")
    for i, ln in enumerate(lines):
        p = tf.paragraphs[0] if i == 0 else tf.add_paragraph()
        p.alignment = align
        r = p.add_run(); r.text = ln
        font(r, size, bold, color)
    return tb

prs = Presentation()
prs.slide_width = Inches(13.333)
prs.slide_height = Inches(7.5)
blank = prs.slide_layouts[6]
def new_slide(): return prs.slides.add_slide(blank)

BG = RGBColor(0x0F,0x15,0x22)
FG = (0xD8,0xE0,0xF0)
ACC = (0x4F,0x8F,0xFF)
GRAY = (0x90,0x9D,0xB0)

def title(s, t):
    box(s, t, 0.8, 0.4, 11.7, 0.7, size=30, bold=True, color=ACC)

def sub(s, t):
    box(s, t, 0.8, 1.15, 11.7, 0.4, size=13, color=GRAY)

# Read outline and build slides
rec = None  # not used for reading; we render text directly

print("start")
# S1 cover
s = new_slide()
title(s, "基于 AgentScope 2.0-Java 的智能差旅助手")
sub(s, "一句话差旅 → 多智能体协作 → 卡片化回答 · 答辩演示")
box(s, "多智能体 · 意图识别 · 快慢车道 · ReAct 编排 · Trace 可观测 · RAG", 2.5, 4.0, 8.5, 0.5, size=14, color=ACC, align=PP_ALIGN.CENTER)

# S2 background
s = new_slide()
title(s, "P1 背景与痛点")
sub(s, "为什么单 Agent 承接不了企业差旅？")
box(s, "1. 流程割裂：一次出差跨多个Agent,缺乏编排\n2. 意图模糊：口语多意图混排,单次分类易误判\n3. 黑盒：识别错了难定位,缺少全链路观测\n\n结论：需要 多智能体 + 意图识别 + 上下文工程 + 全程可观测 的组合", 0.8, 1.8, 11.7, 4.5, size=16)

# S3 tech selection
s = new_slide()
title(s, "P2 技术选型：先查 API 再动手")
sub(s, "哪些用 AgentScope 框架，哪些自研？")
box(s, "框架复用：ReActAgent / streamEvents / Toolkit @Tool / MiddlewareBase / Model\n自研：编排层 / IntentClassifier / FlowTracer / KnowledgeBaseService / ApprovalTool\n\n原则：能复用的框架能力一律复用，只写文章特有的「编排 + 观测」", 0.8, 1.8, 11.7, 4.5, size=15)

# S4 architecture (text diagram)
s = new_slide()
title(s, "P3 系统架构图")
sub(s, "分层视图：浏览器 → 编排层 → 框架层 → 业务工具 → 存储")
box(s, "chat.html (SSE) ---> ChatController\n            \u2193\n    OrchestratorService\n        \u2193\nIntentClassifier{快/慢车道} ---> SubAgentFactory\n                              \u2193\n     ReActAgent{循环+事件} \u2022 Toolkit \u2022 Middleware\n            \u2193\n    TravelTools / Itinerary / Approval / Knowledge\n            \u2193\n   data/approvals.json  \u2022 Trace 存储\n  (全程 FlowTracer 记录 span)", 0.8, 1.8, 11.7, 5.0, size=14, color=(0xC8,0xD6,0xE8))

# S5 flow sequence
s = new_slide()
title(s, "P4 核心流程（时序）")
sub(s, "一句话如何被拆解并串起各部门")
box(s, "用户 --> chat.html --> ChatController(SSE) --> OrchestratorService\n  --> IntentClassifier(classify)\n  --> [快车道] 直达 itinerary/approval\n  --> [慢车道] main_plan 编排 + 改写 query\n      loop: 子 Agent --> toolkit tool_call --> _card JSON\n  --> agent_end 汇总 --> appendTurn 记忆 --> 事件流(think/text/card/done)\n  --> 前端卡片化回答", 0.8, 1.8, 11.7, 5.0, size=14, color=(0xC8,0xD6,0xE8))

prs.save("答辩关键技术与架构.pptx")
print("pptx saved")