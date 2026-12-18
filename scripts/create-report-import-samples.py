#!/usr/bin/env python3
"""Generate synthetic course files using the shipped template; no third party packages."""
from pathlib import Path
from zipfile import ZipFile, ZIP_DEFLATED
from xml.sax.saxutils import escape
root = Path(__file__).resolve().parent.parent
out = root / '.work/report-import-qa'
out.mkdir(parents=True, exist_ok=True)
for name, rows in {'valid': [('软件工程', '2.5', '58'), ('软件工程', '2.5', '优秀'), ('工程伦理', '1', '通过')], 'invalid': [('数学', '1.2', '101'), ('英语', '1', '未知等级')]}.items():
    with ZipFile(root / 'frontend/public/templates/课程导入模板.xlsx') as source, ZipFile(out / (name + '.xlsx'), 'w', ZIP_DEFLATED) as target:
        xml = source.read('xl/worksheets/sheet1.xml').decode()
        extra = ''.join('<row r="%d">'%i + ''.join('<c r="%s%d" t="inlineStr"><is><t>%s</t></is></c>'%(chr(65+c), i, escape(v)) for c,v in enumerate(row)) + '</row>' for i,row in enumerate(rows, 2))
        xml = xml.replace('</sheetData>', extra + '</sheetData>')
        for part in source.namelist(): target.writestr(part, xml if part == 'xl/worksheets/sheet1.xml' else source.read(part))
print(out)
