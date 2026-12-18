"""Deterministic DOCX fixtures for image order, placement and wrapping (synthetic data only)."""
from pathlib import Path
import json
from PIL import Image, ImageDraw, ImageFont
from docx import Document
from docx.shared import Inches
from docx.oxml import OxmlElement
from docx.oxml.ns import qn

ROOT = Path(__file__).resolve().parent.parent
OUT = ROOT / 'examples/image-layout'
OUT.mkdir(exist_ok=True)
(OUT / 'cases').mkdir(exist_ok=True)
COLORS = {'A1': '#e65c5c', 'B2': '#4e90dc', 'C3': '#61b277', 'D4': '#c697db'}
for label, color in COLORS.items():
    im = Image.new('RGB', (720, 420), color)
    draw = ImageDraw.Draw(im)
    draw.rectangle((8, 8, 711, 411), outline='#242424', width=5)
    font = None
    for candidate in ('/System/Library/Fonts/Helvetica.ttc', '/usr/share/fonts/truetype/dejavu/DejaVuSans.ttf'):
        if Path(candidate).exists(): font = ImageFont.truetype(candidate, 100); break
    draw.text((280, 155), label, font=font or ImageFont.load_default(), fill='#ffffff')
    im.save(OUT / f'{label}.png')

def doc():
    d = Document()
    d.styles['Normal'].font.name = 'Times New Roman'
    d.styles['Normal'].font.size = __import__('docx').shared.Pt(10.5)
    return d

def picture(p, label, inches=1.4):
    return p.add_run().add_picture(str(OUT / f'{label}.png'), width=Inches(inches))._inline

def floating(p, label, wrap='wrapSquare', side='left', horizontal='column', vertical='paragraph', width=1.4):
    inline = picture(p, label, width)
    a = OxmlElement('wp:anchor')
    for k, v in {'distT':'63500','distB':'63500','distL':'127000','distR':'127000','simplePos':'0','relativeHeight':'251659264','behindDoc':'0','locked':'0','layoutInCell':'1','allowOverlap':'0'}.items(): a.set(k, v)
    sp = OxmlElement('wp:simplePos'); sp.set('x','0'); sp.set('y','0'); a.append(sp)
    h = OxmlElement('wp:positionH'); h.set('relativeFrom', horizontal)
    align = OxmlElement('wp:align'); align.text = side; h.append(align); a.append(h)
    v = OxmlElement('wp:positionV'); v.set('relativeFrom', vertical)
    offset = OxmlElement('wp:posOffset'); offset.text = '0'; v.append(offset); a.append(v)
    a.append(inline.find(qn('wp:extent')))
    effect = OxmlElement('wp:effectExtent')
    for k in ('l','t','r','b'): effect.set(k,'0')
    a.append(effect)
    w = OxmlElement('wp:' + wrap)
    if wrap in ('wrapSquare','wrapTight','wrapThrough'): w.set('wrapText', 'bothSides')
    if wrap in ('wrapTight','wrapThrough'):
        poly = OxmlElement('wp:wrapPolygon'); poly.set('edited','0')
        for i,(x,y) in enumerate([(0,0),(21600,0),(21600,21600),(0,21600),(0,0)]):
            point = OxmlElement('wp:start' if i == 0 else 'wp:lineTo'); point.set('x',str(x)); point.set('y',str(y)); poly.append(point)
        w.append(poly)
    a.append(w)
    for child in list(inline): a.append(child)
    inline.getparent().replace(inline, a)
    return a

def wrap_paragraph(d, label, wrap, side, token):
    p = d.add_paragraph()
    floating(p, label, wrap, side)
    p.add_run((token + ' The surrounding text must stay outside the picture and keep its original paragraph attachment. ') * 7)
    return p

# Full report: several distinct pictures, repeated picture, two pictures within one paragraph.
d = doc(); d.add_heading('图片顺序与环绕验证', 1)
d.add_paragraph('INLINE_BEFORE：独立图片应位于本段之后。')
p = d.add_paragraph(); picture(p, 'A1', 7.5)
d.add_paragraph('图：独立图片 A1')
p = d.add_paragraph('MIX_LEFT '); picture(p, 'B2', .65); p.add_run(' MIX_MIDDLE '); picture(p, 'C3', .65); p.add_run(' MIX_RIGHT')
d.add_paragraph('WRAP_LEFT_BEFORE')
wrap_paragraph(d, 'B2', 'wrapSquare', 'left', 'LEFT_WRAP')
d.add_paragraph('WRAP_LEFT_AFTER')
d.add_paragraph('WRAP_RIGHT_BEFORE')
wrap_paragraph(d, 'C3', 'wrapSquare', 'right', 'RIGHT_WRAP')
d.add_paragraph('WRAP_RIGHT_AFTER')
p = d.add_paragraph(); picture(p, 'A1', 1.1)
d.add_paragraph('图：重复图片 A1，保持第二次出现位置')
d.save(OUT / 'objectives.docx')

d = doc(); d.add_heading('表内图片与跨页验证', 1)
d.add_paragraph('TABLE_BEFORE')
d.add_paragraph('表：单元格图片位置')
t = d.add_table(rows=2, cols=3)
for c,s in zip(t.rows[0].cells, ['编号','说明','图片']):c.text=s
for c,s in zip(t.rows[1].cells, ['D4','CELL_BEFORE','']):c.text=s
p = t.cell(1,2).paragraphs[0]; p.add_run('CELL_IMAGE_BEFORE '); picture(p,'D4',6); p.add_run(' CELL_IMAGE_AFTER')
d.add_paragraph('TABLE_AFTER')
for i in range(15): d.add_paragraph(f'FLOW_{i:02d} ' + '用于验证图片随正文跨页移动，保持原始顺序和前后文字。' * 8)
d.add_paragraph('PAGE_IMAGE_BEFORE')
p = d.add_paragraph(); picture(p,'C3',3)
d.add_paragraph('图：跨页后的图片 C3')
d.add_paragraph('PAGE_IMAGE_AFTER')
d.save(OUT / 'design.docx')

for wrap in ('wrapSquare','wrapTight','wrapThrough','wrapTopAndBottom','wrapNone'):
    for side in ('left','right'):
        d = doc(); d.add_paragraph('CASE_BEFORE')
        wrap_paragraph(d, 'B2' if side == 'left' else 'C3', wrap, side, 'CASE_WRAP')
        d.add_paragraph('CASE_AFTER'); d.save(OUT / 'cases' / f'{wrap}-{side}.docx')

# Empty anchor and text split across paragraphs; also a float in a wide table cell.
d = doc(); d.add_paragraph('CROSS_BEFORE')
p = d.add_paragraph(); floating(p, 'B2', 'wrapSquare', 'left')
d.add_paragraph(('CROSS_WRAP_FIRST Surrounding text in a separate paragraph must flow on the right side. ') * 3)
d.add_paragraph(('CROSS_WRAP_SECOND The next paragraph remains in the same wrap area. ') * 3)
d.add_paragraph('CROSS_AFTER')
t = d.add_table(rows=2, cols=3)
for cell, value in zip(t.rows[0].cells, ('Code', 'Description', 'Floating picture')): cell.text=value
for cell, value in zip(t.rows[1].cells, ('D4', 'NESTED_CELL', '')): cell.text=value
p = t.cell(1, 2).paragraphs[0]
floating(p, 'D4', 'wrapSquare', 'left', width=1.1)
p.add_run(('NESTED_FLOAT_WRAP Text must remain inside this cell, beside the picture. ') * 6)
d.add_paragraph('NESTED_AFTER')
d.save(OUT / 'cases/cross-paragraph-and-nested.docx')

base = json.loads((ROOT/'examples/report.json').read_text())
base['draftRevision']='image-layout-v4'
base['sections']={k: (f'{k}.docx' if k in ('objectives','design') else f'../sections/{k}.docx') for k in base['sections']}
(OUT/'report.json').write_text(json.dumps(base, ensure_ascii=False, indent=2)+'\n')
print(OUT)
