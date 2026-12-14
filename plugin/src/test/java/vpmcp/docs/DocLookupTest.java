package vpmcp.docs;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.google.gson.JsonObject;
import com.vp.plugin.diagram.IDiagramUIModel;
import com.vp.plugin.diagram.IReportDiagramUIModel;
import com.vp.plugin.model.IModelElement;
import com.vp.plugin.model.IProject;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import vpmcp.VpFakes;
import vpmcp.core.McpToolException;
import vpmcp.tools.GenerateDocTool;
import vpmcp.tools.ListDocsTool;

/** vp_list_docs and the doc lookup of vp_generate_doc. */
class DocLookupTest {

    private static IReportDiagramUIModel doc(String id, String name) {
        Map<String, Object> values = new HashMap<>();
        values.put("getId", id);
        values.put("getName", name);
        values.put("getType", "ReportDiagram");
        return VpFakes.of(IReportDiagramUIModel.class, values);
    }

    private static IProject project(IDiagramUIModel... diagrams) {
        Map<String, IDiagramUIModel> byId = new HashMap<>();
        for (IDiagramUIModel diagram : diagrams) {
            byId.put(diagram.getId(), diagram);
        }
        Map<String, Object> values = new HashMap<>();
        values.put("getName", "Shop");
        values.put("toDiagramArray", diagrams);
        values.put("toModelElementArray", new IModelElement[0]);
        return VpFakes.of(IProject.class, values, (method, args) ->
                "getDiagramById".equals(method.getName()) ? byId.get(args[0]) : null);
    }

    private final IReportDiagramUIModel srs = doc("D1", "Software Requirements");
    private final IReportDiagramUIModel sdd = doc("D2", "Design Document");
    private final IDiagramUIModel useCases = VpFakes.diagram("U1", "Use Cases", "UseCaseDiagram");

    @Test
    void listsOnlyDocComposerDocuments() {
        JsonObject listing = ListDocsTool.listing(project(useCases, srs, sdd));
        assertEquals(2, listing.get("count").getAsInt());
        assertEquals("D1", listing.getAsJsonArray("docs").get(0).getAsJsonObject().get("id").getAsString());
        assertEquals("Shop", listing.get("project_name").getAsString());
    }

    @Test
    void anEmptyListingExplainsWhatToDo() {
        JsonObject listing = ListDocsTool.listing(project(useCases));
        assertEquals(0, listing.get("count").getAsInt());
        assertTrue(listing.get("hint").getAsString().contains("Doc. Composer"));
    }

    @Test
    void findsADocByIdAddressOrName() throws Exception {
        IProject project = project(useCases, srs, sdd);
        List<String> warnings = new ArrayList<>();
        assertSame(srs, GenerateDocTool.findDoc(project, "D1", warnings));
        assertSame(sdd, GenerateDocTool.findDoc(project, "Shop.vpp://diagram/D2", warnings));
        assertSame(sdd, GenerateDocTool.findDoc(project, "  design document ", warnings));
        assertTrue(warnings.isEmpty());
    }

    @Test
    void refusesOtherDiagramsAndUnknownNames() {
        IProject project = project(useCases, srs);
        McpToolException notADoc = assertThrows(McpToolException.class,
                () -> GenerateDocTool.findDoc(project, "U1", new ArrayList<>()));
        assertTrue(notADoc.getMessage().contains("not a Doc Composer document"));
        assertThrows(McpToolException.class,
                () -> GenerateDocTool.findDoc(project, "Nope", new ArrayList<>()));
    }

    @Test
    void duplicateNamesPickTheFirstAndWarn() throws Exception {
        IReportDiagramUIModel twin = doc("D9", "Software Requirements");
        List<String> warnings = new ArrayList<>();
        assertSame(srs, GenerateDocTool.findDoc(project(srs, twin), "Software Requirements", warnings));
        assertEquals(1, warnings.size());
    }
}
