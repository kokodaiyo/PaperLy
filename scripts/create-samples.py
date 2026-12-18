"""Maintainer helper: regenerate synthetic demo inputs (python-docx + Pillow)."""
from pathlib import Path
import json
from docx import Document
from docx.shared import Inches
from PIL import Image, ImageDraw

root = Path(__file__).resolve().parent.parent
samples = root / 'examples' / 'sections'
samples.mkdir(parents=True, exist_ok=True)
image = Image.new('RGB', (1400, 420), 'white')
draw = ImageDraw.Draw(image)
for i, label in enumerate(['Upload', 'Word layout', 'PDF conversion']):
    x = 40 + i * 465
    draw.rounded_rectangle((x, 100, x + 360, 300), 20, fill='#e6f1ff', outline='#245ca4', width=4)
    draw.text((x + 90, 190), label, fill='#183a60', font_size=26)
    if i < 2:
        draw.line((x + 360, 200, x + 460, 200), fill='#245ca4', width=5)
image.save(samples / 'workflow.png')
texts = {
    'rationale': ('研究背景与意义', '本课题研究学生开题报告的规范化生成与审核。系统需要在保留正文、图片和表格的同时统一排版，并确保正式提交版本可以追溯。'),
    'objectives': ('研究内容与目标', '研究目标是实现从分段材料到完整报告的自动组合，提供可下载的 Word 与可预览的 PDF。生成结果应与学生、草稿修订号和输入文件一一对应。'),
    'design': ('研究方案与技术路线', '系统采用 Java 与 Spring Boot 实现文档工作进程，使用 docx4j 校验文档结构，并在独立 LibreOffice 配置目录中完成 PDF 转换。'),
    'features': ('课题特色与创新', '本课题将固定模板、正文内容与业务审核分开管理。每次生成保存独立文件，后续报告修改不会改变先前提交和答辩使用的版本。'),
    'conditions': ('研究基础与工作条件', '已具备本地开发环境、真实开题报告模板和用于测试的课程及计划数据。后续将在学校 Linux 服务器上验证字体、并发处理和存储能力。'),
}
for key, (title, text) in texts.items():
    doc = Document()
    doc.sections[0].header.paragraphs[0].text = '章节页眉不应进入完整报告'
    doc.add_heading(title, level=1)
    for i in range(8 if key == 'rationale' else 3):
        p = doc.add_paragraph(text)
        if i == 0:
            p.add_run('正式提交的报告版本不可覆盖。').bold = True
    if key == 'rationale':
        doc.add_heading('国内外研究现状', level=1)
        doc.add_heading('国内研究现状', level=2)
        for _ in range(3): doc.add_paragraph('现有研究关注报告格式检查、材料组织和审核记录保存。各环节使用同一份内容快照，可以减少重复录入并保证审核依据一致。' * 2)
        doc.add_heading('国外研究现状', level=2)
        for _ in range(3): doc.add_paragraph('相关系统强调文档结构、可追溯性和转换兼容性。研究需要进一步验证复杂内容的排版效果，并通过真实样稿检查图片、表格和分页。' * 2)
    doc.add_paragraph('验证输入文件与报告版本对应关系。', style='List Number')
    doc.add_paragraph('检查生成文件可以打开并支持下载。', style='List Number')
    if key in ('objectives', 'design'):
        doc.add_picture(str(samples / 'workflow.png'), width=Inches(7.5))
        doc.add_paragraph('图：文档生成与转换流程')
    if key == 'design':
        doc.add_paragraph('表：文档处理环节')
        table = doc.add_table(rows=4, cols=3)
        table.style = 'Table Grid'
        for row, values in zip(table.rows, [('环节', '输入', '输出'), ('排版', '五部分 Word', '完整 Word'), ('转换', '完整 Word', 'PDF'), ('检查', 'Word 与 PDF', '任务结果')]):
            for cell, value in zip(row.cells, values): cell.text = value
        table.cell(1, 0).merge(table.cell(2, 0)).text = '文档处理'
        # Deliberately ends with a table, testing the required trailing paragraph in the wrapper cell.
    if key == 'rationale':
        doc.add_heading('主要参考文献', level=2)
        doc.add_paragraph('[1] 本段为合成测试参考文献，仅用于验证中英文排版。Synthetic reference, 2026.')
    doc.save(samples / f'{key}.docx')

data = {
    'draftRevision': 'demo-revision-1',
    'basicInfo': {'name': '测试学生', 'studentNumber': '2026000001', 'college': '计算机学院',
                  'major': '计算机科学与技术', 'className': '2026级一班',
                  'topic': '开题报告自动排版与版本管理系统', 'supervisor': '测试导师'},
    'reportDate': '2026-12-16',
    'courses': [
        {'name': '工程伦理', 'credits': 1, 'grade': '优秀'},
        {'name': '矩阵理论', 'credits': 3, 'grade': '58'},
        {'name': '矩阵理论', 'credits': 3, 'grade': '85'},
        {'name': '研究生英语', 'credits': 2.5, 'grade': '合格'}],
    'plans': [
        {'startDate': '2026-12-16', 'endDate': '2027-01-15', 'work': '需求分析、模板验证和文档生成模块开发', 'outcome': '可运行的 Word/PDF 生成模块'},
        {'startDate': '2027-01-16', 'endDate': '2027-03-01', 'work': '完成报告提交、导师审核与历史版本管理', 'outcome': '学生与导师可完成审核流程'}],
    'sections': {key: f'sections/{key}.docx' for key in texts},
}
(root / 'examples' / 'report.json').write_text(json.dumps(data, ensure_ascii=False, indent=2) + '\n')
print('Synthetic examples generated in', samples)
