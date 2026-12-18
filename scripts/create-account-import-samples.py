#!/usr/bin/env python3
"""为浏览器回归生成合成 XLSX 和精确清理清单，不创建数据库账号。"""
import json,time,zipfile
from pathlib import Path
from xml.sax.saxutils import escape
root=Path(__file__).resolve().parent.parent
out=root/'.work'/'account-import-qa'
out.mkdir(parents=True,exist_ok=True)
suffix=str(int(time.time()*1000))
headers=['身份','学工号','姓名','学院','专业','班级']
student='000'+suffix+'S'
teacher='B'+suffix+'T'
restart_student='000'+suffix+'R'
restart_teacher='B'+suffix+'R'
bad='BAD'+suffix

def write(name, rows):
 sheet='<worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main"><sheetData>'
 for index, row in enumerate([headers]+rows,1):
  sheet+=f'<row r="{index}">'
  for col,value in enumerate(row):
   sheet+=f'<c r="{chr(65+col)}{index}" t="inlineStr"><is><t>{escape(value)}</t></is></c>'
  sheet+='</row>'
 sheet+='</sheetData></worksheet>'
 with zipfile.ZipFile(out/name,'w',zipfile.ZIP_DEFLATED) as z:
  z.writestr('[Content_Types].xml','<Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types"><Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/><Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/><Override PartName="/xl/worksheets/sheet1.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/></Types>')
  z.writestr('_rels/.rels','<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>')
  z.writestr('xl/workbook.xml','<workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets><sheet name="账号" sheetId="1" r:id="rId1"/></sheets></workbook>')
  z.writestr('xl/_rels/workbook.xml.rels','<Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet1.xml"/></Relationships>')
  z.writestr('xl/worksheets/sheet1.xml',sheet)
write('good.xlsx',[['学生',student,'批量联调学生'+suffix,'计算机学院','软件工程','一班'],['老师',teacher,'批量联调老师'+suffix,'','','']])
write('bad.xlsx',[['学生',bad,'批量联调错误学生','','软件工程','一班'],['老师',bad,'批量联调错误老师','','','']])
write('restart.xlsx',[['学生',restart_student,'批量联调重启学生'+suffix,'计算机学院','软件工程','一班'],['老师',restart_teacher,'批量联调重启老师'+suffix,'','','']])
manifest={'student':student,'teacher':teacher,'bad':bad,'restartStudent':restart_student,'restartTeacher':restart_teacher,'suffix':suffix}
(out/'manifest.json').write_text(json.dumps(manifest,ensure_ascii=False,indent=2))
print('已生成批量导入合成测试文件，目录为',out)
