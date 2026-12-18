package cn.paperly.documents;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.*;
import static org.assertj.core.api.Assertions.*;

class DocumentInputsTest {
    @TempDir Path temp;
    private Path root() { return Path.of("..").toAbsolutePath().normalize(); }
    @Test void suppliedTemplateAndFiveSectionsUseTheGenerationValidation() {
        Path template=root().resolve("word模版.docx");
        DocumentInputs.validateTemplate(template);
        int index=1;
        for(String key:ReportData.SECTION_KEYS)DocumentInputs.validateSection(template,root().resolve("examples/sections/"+key+".docx"),index++);
    }
    @Test void templateMissingRequiredCoverFieldIsRejectedBeforeItCanBecomeCurrent()throws Exception{
        var pkg=DocxPackage.read(root().resolve("word模版.docx"));var doc=pkg.xml("word/document.xml");
        var body=Xml.first(doc.getDocumentElement(),"body");
        var name=Xml.children(body,"p").stream().filter(p->Xml.text(p).replaceAll("\\s","").startsWith("姓名")).findFirst().orElseThrow();
        body.removeChild(name);pkg.putXml("word/document.xml",doc);Path invalid=temp.resolve("invalid.docx");pkg.write(invalid);
        assertThatThrownBy(()->DocumentInputs.validateTemplate(invalid)).isInstanceOf(DocumentException.class).hasMessageContaining("姓名");
    }
    @Test void corruptSectionsAreRejected()throws Exception{
        Path corrupt=temp.resolve("corrupt.docx");Files.writeString(corrupt,"not a Word file");
        assertThatThrownBy(()->DocumentInputs.validateSection(root().resolve("word模版.docx"),corrupt,1)).isInstanceOf(DocumentException.class);
    }
}
