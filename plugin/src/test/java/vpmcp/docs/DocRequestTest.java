package vpmcp.docs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import vpmcp.core.McpToolException;

/** vp_generate_doc arguments: defaults, refusals, output naming and overwrite safety. */
class DocRequestTest {

    private static DocRequest parse(String json) throws McpToolException {
        return DocRequest.parse(JsonParser.parseString(json).getAsJsonObject());
    }

    @Test
    void defaultsToAWordReportOfTheProject() throws Exception {
        DocRequest request = parse("{}");
        assertEquals(DocRequest.Source.PROJECT, request.source());
        assertEquals(DocRequest.Format.WORD, request.format());
        assertFalse(request.overwrite());
        assertEquals(DocRequest.DEFAULT_WAIT_SECONDS, request.waitSeconds());
    }

    @Test
    void naming_a_doc_implies_source_doc() throws Exception {
        DocRequest request = parse("{\"doc\":\"SRS\"}");
        assertEquals(DocRequest.Source.DOC, request.source());
        assertEquals("SRS", request.doc());
    }

    @Test
    void refusesContradictoryOrMissingArguments() throws Exception {
        assertThrows(McpToolException.class, () -> parse("{\"source\":\"doc\"}"));
        assertThrows(McpToolException.class, () -> parse("{\"source\":\"project\",\"doc\":\"SRS\"}"));
        assertThrows(McpToolException.class, () -> parse("{\"doc\":\"SRS\",\"format\":\"pdf\"}"));
        assertThrows(McpToolException.class, () -> parse("{\"format\":\"rtf\"}"));
        assertThrows(McpToolException.class, () -> parse("{\"source\":\"diagram\"}"));
        assertThrows(McpToolException.class, () -> parse("{\"file_name\":\"a/b.docx\"}"));
        assertThrows(McpToolException.class, () -> parse("{\"overwrite\":\"yes\"}"));
        assertThrows(McpToolException.class, () -> parse("{\"wait_seconds\":-1}"));
        assertThrows(McpToolException.class, () -> parse("{\"wait_seconds\":600}"));
        assertEquals(0, parse("{\"wait_seconds\":0}").waitSeconds());
    }

    @Test
    void outputIsNamedAfterTheSourceInAProjectFolder() throws Exception {
        File home = new File("docs-home");
        File word = parse("{}").target(home, "Wash Watch (temp)", "Wash Watch (temp)");
        assertEquals(new File(new File(home, "Wash-Watch-temp"), "Wash-Watch-temp.docx"), word);

        File html = parse("{\"format\":\"HTML\"}").target(home, "P", "P");
        assertEquals("P-html", html.getName());
        File site = parse("{\"format\":\"site\"}").target(home, "P", "P");
        assertEquals("P-site", site.getName());
        File pdf = parse("{\"format\":\"pdf\",\"file_name\":\"Final Report.docx\",\"out_dir\":\"out\"}")
                .target(home, "P", "P");
        assertEquals(new File("out", "Final-Report.pdf"), pdf);
    }

    @Test
    void existingOutputIsRefusedUnlessOverwrite(@TempDir Path dir) throws Exception {
        File file = dir.resolve("a.docx").toFile();
        Files.write(file.toPath(), new byte[] {1});
        McpToolException refused = assertThrows(McpToolException.class,
                () -> parse("{}").checkTarget(file));
        assertTrue(refused.getMessage().contains("overwrite"));
        parse("{\"overwrite\":true}").checkTarget(file);

        File empty = dir.resolve("empty-html").toFile();
        assertTrue(empty.mkdir());
        parse("{\"format\":\"html\"}").checkTarget(empty);
        Files.write(empty.toPath().resolve("index.html"), new byte[] {1});
        assertThrows(McpToolException.class, () -> parse("{\"format\":\"html\"}").checkTarget(empty));

        parse("{}").checkTarget(dir.resolve("new.docx").toFile());
    }

    @Test
    void blankStringsCountAsAbsent() throws Exception {
        JsonObject params = new JsonObject();
        params.addProperty("doc", "  ");
        params.addProperty("format", "word");
        assertEquals(DocRequest.Source.PROJECT, DocRequest.parse(params).source());
    }
}
