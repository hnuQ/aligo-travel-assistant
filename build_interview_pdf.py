
# -*- coding: utf-8 -*-
import os, re
from reportlab.lib.pagesizes import A4
from reportlab.lib.units import mm
from reportlab.lib import colors
from reportlab.lib.styles import ParagraphStyle
from reportlab.pdfbase import pdfmetrics
from reportlab.pdfbase.ttfonts import TTFont
from reportlab.platypus import SimpleDocTemplate, Paragraph, Spacer, Table, TableStyle, Preformatted, PageBreak

BASE = os.path.dirname(os.path.abspath(__file__))
FONT = 'C:/Windows/Fonts/simhei.ttf'
pdfmetrics.registerFont(TTFont('CJK', FONT))

ACC = colors.HexColor('#0b5fa5')

S = {
 'h1': ParagraphStyle('h1', fontName='CJK', fontSize=15, leading=20, spaceBefore=6, spaceAfter=4, textColor=ACC),
 'h2': ParagraphStyle('h2', fontName='CJK', fontSize=12, leading=16, spaceBefore=10, spaceAfter=4, textColor=colors.HexColor('#0b7a3b')),
 'body': ParagraphStyle('body', fontName='CJK', fontSize=10, leading=15, spaceAfter=3, textColor=colors.HexColor('#1a1a1a')),
 'bullet': ParagraphStyle('bullet', fontName='CJK', fontSize=10, leading=15, spaceAfter=2, leftIndent=12, bulletIndent=2),
 'quote': ParagraphStyle('quote', fontName='CJK', fontSize=9.5, leading=14, leftIndent=10, textColor=colors.HexColor('#555'), spaceAfter=3),
 'code': ParagraphStyle('code', fontName='Courier', fontSize=8.5, leading=11, spaceAfter=4),
 'cover': ParagraphStyle('cover', fontName='CJK', fontSize=24, leading=32, alignment=1, textColor=ACC),
 'coversub': ParagraphStyle('coversub', fontName='CJK', fontSize=12, leading=18, alignment=1, textColor=colors.HexColor('#555')),
}

def esc(s):
    return s.replace('&', '&amp;').replace('<', '&lt;').replace('>', '&gt;')

def wrap_delim(s, delim, before, after):
    parts = s.split(delim)
    out = []
    for idx, p in enumerate(parts):
        if idx % 2 == 1:
            out.append(before + p + after)
        else:
            out.append(p)
    return ''.join(out)

def inline(s):
    s = esc(s)
    s = wrap_delim(s, '`', '<font face="Courier" size="8.5">', '</font>')
    s = wrap_delim(s, '**', '<b>', '</b>')
    s = wrap_delim(s, '__', '<i>', '</i>')
    return s

def parse(md):
    flow = []
    lines = md.split('\n')
    i = 0
    n = len(lines)
    while i < n:
        ln = lines[i].rstrip()
        t = ln.strip()
        if not t:
            i += 1
            continue
        if t.startswith('```'):
            j = i + 1
            buf = []
            while j < n and not lines[j].strip().startswith('```'):
                buf.append(lines[j])
                j += 1
            flow.append(Preformatted('\n'.join(buf), S['code']))
            i = j + 1
            continue
        if t.startswith('##'):
            flow.append(Paragraph(inline(t), S['h2']))
        elif t.startswith('#'):
            flow.append(Paragraph(inline(t), S['h1']))
        elif t.startswith('|'):
            rows = []
            while i < n and lines[i].strip().startswith('|'):
                cells = [inline(c.strip()) for c in lines[i].strip().strip('|').split('|')]
                rows.append(cells)
                i += 1
            header = rows[0]
            body = []
            for r in rows[1:]:
                if len(r) == 1 and r[0].replace('-', '').replace(' ', '') == '' and '-' in r[0]:
                    continue
                body.append(r)
            tbl = Table([header] + body, repeatRows=1)
            tbl.setStyle(TableStyle([
                ('BACKGROUND', (0, 0), (-1, 0), colors.HexColor('#eef2f7')),
                ('GRID', (0, 0), (-1, -1), 0.5, colors.HexColor('#cccccc')),
                ('FONTNAME', (0, 0), (-1, -1), 'CJK'), ('FONTSIZE', (0, 0), (-1, -1), 8.5),
                ('VALIGN', (0, 0), (-1, -1), 'TOP'), ('LEFTPADDING', (0, 0), (-1, -1), 4),
                ('RIGHTPADDING', (0, 0), (-1, -1), 4), ('TOPPADDING', (0, 0), (-1, -1), 3),
                ('BOTTOMPADDING', (0, 0), (-1, -1), 3)]))
            flow.append(tbl)
            continue
        elif t.startswith('- ') or t.startswith('• '):
            flow.append(Paragraph(inline(t[2:].strip()), S['bullet'], bulletText='•'))
        elif t.startswith('>'):
            flow.append(Paragraph(inline(t.lstrip('>').strip()), S['quote']))
        elif re.match('^[0-9]+\. ', t):
            flow.append(Paragraph(inline(re.sub('^[0-9]+\. ', '', t)), S['bullet'], bulletText='•'))
        else:
            flow.append(Paragraph(inline(t), S['body']))
        i += 1
    return flow

def build():
    p1 = os.path.join(BASE, 'Agent面试八股文.md')
    p2 = os.path.join(BASE, '项目面试稿.md')
    outpdf = os.path.join(BASE, 'Agent面试题库与项目稿.pdf')
    doc = SimpleDocTemplate(outpdf, pagesize=A4, leftMargin=18*mm, rightMargin=18*mm, topMargin=16*mm, bottomMargin=16*mm, title='Agent AI 应用开发工程师 面试题库与项目稿')
    story = []
    story.append(Spacer(1, 28*mm))
    story.append(Paragraph('Agent / AI 应用开发工程师', S['cover']))
    story.append(Paragraph('面试八股文 × 项目面试稿', S['cover']))
    story.append(Spacer(1, 10*mm))
    story.append(Paragraph('配套课题项目：基于 AgentScope 2.0-Java 的多智能体智能差旅助手', S['coversub']))
    story.append(Spacer(1, 6*mm))
    story.append(Paragraph('LLM 原理 · Function Calling · Agent/ReAct · 多智能体 · RAG · 记忆 · 可观测 · 流式 · 场景题 · 手撕 · 项目深挖', S['coversub']))
    story.append(PageBreak())
    story.extend(parse(open(p1, encoding='utf-8').read()))
    story.append(PageBreak())
    story.extend(parse(open(p2, encoding='utf-8').read()))
    doc.build(story)
    print('PDF done size=', os.path.getsize(outpdf))

build()
