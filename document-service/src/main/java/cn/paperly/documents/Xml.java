package cn.paperly.documents;

import org.w3c.dom.*;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.transform.*;
import javax.xml.transform.dom.DOMSource;
import javax.xml.transform.stream.StreamResult;
import java.io.*;
import java.util.*;

/** Namespace-aware OOXML helpers; DTDs and external entities are disabled. */
final class Xml {
    static final String W = "http://schemas.openxmlformats.org/wordprocessingml/2006/main";
    static final String R = "http://schemas.openxmlformats.org/officeDocument/2006/relationships";
    static final String REL = "http://schemas.openxmlformats.org/package/2006/relationships";
    static final String CT = "http://schemas.openxmlformats.org/package/2006/content-types";
    static Document parse(byte[] bytes) {
        try {
            var f = DocumentBuilderFactory.newDefaultInstance(); f.setNamespaceAware(true);
            f.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
            f.setFeature("http://xml.org/sax/features/external-general-entities", false);
            f.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");
            var builder = f.newDocumentBuilder();
            builder.setErrorHandler(new org.xml.sax.helpers.DefaultHandler() {
                @Override public void error(org.xml.sax.SAXParseException e) throws org.xml.sax.SAXException { throw e; }
                @Override public void fatalError(org.xml.sax.SAXParseException e) throws org.xml.sax.SAXException { throw e; }
            });
            return builder.parse(new ByteArrayInputStream(bytes));
        } catch (Exception e) { throw new DocumentException("INVALID_DOCX", "Word 内部 XML 损坏或包含不支持的声明", e); }
    }
    static byte[] bytes(Document doc) {
        try {
            var f = TransformerFactory.newDefaultInstance();
            f.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, ""); f.setAttribute(XMLConstants.ACCESS_EXTERNAL_STYLESHEET, "");
            var t = f.newTransformer(); t.setOutputProperty(OutputKeys.ENCODING, "UTF-8");
            var out = new ByteArrayOutputStream(); t.transform(new DOMSource(doc), new StreamResult(out)); return out.toByteArray();
        } catch (Exception e) { throw new DocumentException("DOCUMENT_WRITE_FAILED", "无法保存 Word 内容", e); }
    }
    static List<Element> children(Node n, String local) {
        List<Element> result = new ArrayList<>();
        for (Node c = n.getFirstChild(); c != null; c = c.getNextSibling())
            if (c instanceof Element e && (local == null || local.equals(e.getLocalName()))) result.add(e);
        return result;
    }
    static List<Element> all(Node n, String namespace, String local) {
        List<Element> result = new ArrayList<>();
        if (n instanceof Element e && namespace.equals(e.getNamespaceURI()) && local.equals(e.getLocalName())) result.add(e);
        for (Element c : children(n, null)) result.addAll(all(c, namespace, local));
        return result;
    }
    static List<Element> all(Node n, String local) { return all(n, W, local); }
    static Element first(Node n, String local) { return n == null ? null : children(n, local).stream().findFirst().orElse(null); }
    static Element add(Node n, String local) {
        Document d = n instanceof Document doc ? doc : n.getOwnerDocument();
        Element e = d.createElementNS(W, "w:" + local); n.appendChild(e); return e;
    }
    static Element prop(Node n, String local) {
        Element e = first(n, local);
        if (e == null) { e = add(n, local); n.insertBefore(e, n.getFirstChild()); }
        return e;
    }
    static String val(Element e) { return e == null ? "" : e.getAttributeNS(W, "val"); }
    static void attr(Element e, String key, String value) { e.setAttributeNS(W, "w:" + key, value); }
    static void value(Node n, String local, String value) { attr(prop(n, local), "val", value); }
    static void removeAll(Node n, String local) { for (Element e : all(n, local)) e.getParentNode().removeChild(e); }
    static String text(Node n) { return all(n, "t").stream().map(Node::getTextContent).reduce("", String::concat); }
    static Element paragraph(Document doc, String text) {
        Element p = doc.createElementNS(W, "w:p"); Element r = add(p, "r"); Element t = add(r, "t");
        t.setAttributeNS(XMLConstants.XML_NS_URI, "xml:space", "preserve"); t.setTextContent(text); return p;
    }
    /** Keep the paragraph/run formatting; replace just the text-bearing content. */
    static void replaceText(Element p, String value) {
        List<Element> texts = all(p, "t");
        if (texts.isEmpty()) { Element r = add(p, "r"); add(r, "t").setTextContent(value); return; }
        texts.get(0).setTextContent(value);
        texts.get(0).setAttributeNS(XMLConstants.XML_NS_URI, "xml:space", "preserve");
        for (int i = 1; i < texts.size(); i++) texts.get(i).setTextContent("");
    }
}
