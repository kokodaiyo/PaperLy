package cn.paperly.documents;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.w3c.dom.*;
import java.nio.file.*;
import java.util.*;
import static org.junit.jupiter.api.Assertions.*;

class LayoutRegressionTest {
    @TempDir Path temp;
    final DocumentModuleTest helper = new DocumentModuleTest();
    final Path template = Path.of("../word模版.docx");
    static final String PROSE = "（1）数据集构建与规范化。围绕常见类别整理公开数据并补充校园场景图片。统一图像尺寸和类别标签，检查重复、误标与类别数量差异。";
    Path source(boolean picture, boolean emphasis) throws Exception {
        DocxPackage pkg = DocxPackage.read(helper.files().get("objectives"));
        Document doc = pkg.xml("word/document.xml");
        Element body = Xml.first(doc.getDocumentElement(), "body");
        Element image = (Element) Xml.all(doc, "p").stream().filter(DrawingLayout::standaloneInline).findFirst().orElseThrow().cloneNode(true);
        for (Element e : Xml.children(body, null)) if (!e.getLocalName().equals("sectPr")) body.removeChild(e);
        Element heading = Xml.paragraph(doc, "实验内容"); Xml.value(Xml.prop(heading, "pPr"), "pStyle", "Heading1");
        append(body, heading);
        append(body, Xml.paragraph(doc, "（1）独立小标题"));
        append(body, Xml.paragraph(doc, PROSE));
        if (emphasis) {
            Element mixed = Xml.paragraph(doc, "（2）重点提示。");
            Xml.value(Xml.prop(Xml.first(mixed, "r"), "rPr"), "b", "true");
            Xml.add(Xml.add(mixed, "r"), "t").setTextContent("后面的普通说明应保持正文格式。");
            append(body, mixed);
        }
        if (picture) {
            Element box = Xml.children(Xml.all(image, "drawing").get(0), null).get(0);
            setSize(box, 5760000, 1497600);
            append(body, image); append(body, Xml.paragraph(doc, "图 1 流程图"));
        }
        pkg.putXml("word/document.xml", doc); Path file = temp.resolve(UUID.randomUUID()+".docx"); pkg.write(file); return file;
    }
    static void append(Element body, Element p) { body.insertBefore(p, Xml.first(body, "sectPr")); }
    static void setSize(Element box, long width, long height) {
        Element outer = DrawingLayout.child(box, DrawingLayout.WP, "extent"); outer.setAttribute("cx",Long.toString(width)); outer.setAttribute("cy",Long.toString(height));
        for(Element transform:Xml.all(box,DrawingLayout.A,"xfrm")) {
            Element inner=DrawingLayout.child(transform,DrawingLayout.A,"ext");inner.setAttribute("cx",Long.toString(width));inner.setAttribute("cy",Long.toString(height));
        }
    }
    DocxPackage render(Path source) throws Exception {
        var files=helper.files(); files.put("objectives",source); Path out=temp.resolve(UUID.randomUUID()+".docx");
        new TemplateRenderer().render(template,helper.sample(),files,out); return DocxPackage.read(out);
    }
    static Element paragraph(Document d,String text) { return Xml.all(d,"p").stream().filter(p->Xml.text(p).equals(text)).findFirst().orElseThrow(); }
    static boolean bold(Element rPr) {
        for(String key:List.of("b","bCs")) { Element b=Xml.first(rPr,key);if(b!=null&&!Set.of("0","false","off").contains(Xml.val(b)))return true; }
        return false;
    }
    @Test void numberedProseDoesNotBecomeBoldWhileStandaloneHeadingsStillDo() throws Exception {
        DocxPackage pkg=render(source(false,false));Document d=pkg.xml("word/document.xml");
        var resolver=new StyleResolver(pkg.xml("word/styles.xml"));
        for(String title:List.of("2.1 实验内容","（1）独立小标题")) {
            Element p=paragraph(d,title);assertTrue(bold(resolver.run(p,Xml.first(p,"r"))),title);
        }
        Element body=paragraph(d,PROSE);
        for(Element run:Xml.all(body,"r"))assertFalse(bold(resolver.run(body,run)),"The numbered body must use the template's regular body weight");
        assertNotEquals("true",Xml.val(Xml.first(Xml.first(body,"pPr"),"keepNext")),"Body paragraphs must not all chain as headings");
    }
    @Test void inlineEmphasisDoesNotSpreadToTheRestOfANumberedBody() throws Exception {
        DocxPackage pkg=render(source(false,true));Document d=pkg.xml("word/document.xml");
        Element p=paragraph(d,"（2）重点提示。后面的普通说明应保持正文格式。");
        var resolver=new StyleResolver(pkg.xml("word/styles.xml"));var runs=Xml.children(p,"r");
        assertTrue(bold(resolver.run(p,runs.get(0))));assertFalse(bold(resolver.run(p,runs.get(1))));
    }
    @Test void narrowerStandalonePictureFitsTheTemplateWidthAndPreservesAspectAndPixels() throws Exception {
        Path input=source(true,false);DocxPackage pkg=render(input);Document d=pkg.xml("word/document.xml");
        Element output=Xml.all(ImageLayoutTest.sectionCell(d,2),DrawingLayout.WP,"inline").get(0);
        Element exemplar=Xml.all(DocxPackage.read(template).xml("word/document.xml"),DrawingLayout.WP,"inline").get(0);
        Element extent=DrawingLayout.child(output,DrawingLayout.WP,"extent");
        assertEquals(DrawingLayout.child(exemplar,DrawingLayout.WP,"extent").getAttribute("cx"),extent.getAttribute("cx"));
        assertEquals(1497600d/5760000d,Double.parseDouble(extent.getAttribute("cy"))/Double.parseDouble(extent.getAttribute("cx")),.000001);
        var evidence=helper.mapper.readTree(temp.resolve("content-integrity.json").toFile());assertEquals("PASSED",evidence.get("status").asText());
    }
    @Test void smallMixedInlinePicturesKeepTheirOriginalSize() throws Exception {
        DocxPackage pkg=DocxPackage.read(source(true,false));Document d=pkg.xml("word/document.xml");
        Element p=Xml.all(d,"p").stream().filter(DrawingLayout::standaloneInline).findFirst().orElseThrow();
        Element box=Xml.children(Xml.all(p,"drawing").get(0),null).get(0);setSize(box,914400,237744);
        Xml.add(Xml.add(p,"r"),"t").setTextContent("图片旁的正文");
        pkg.putXml("word/document.xml",d);Path input=temp.resolve("mixed.docx");pkg.write(input);
        Document out=render(input).xml("word/document.xml");Element mixed=paragraph(out,"图片旁的正文");
        assertEquals("914400",DrawingLayout.child(Xml.children(Xml.all(mixed,"drawing").get(0),null).get(0),DrawingLayout.WP,"extent").getAttribute("cx"));
    }
}
