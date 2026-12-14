package vpmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.vp.plugin.diagram.IDiagramTypeConstants;
import com.vp.plugin.diagram.IDiagramUIModel;
import com.vp.plugin.model.IProject;
import vpmcp.core.McpTool;
import vpmcp.core.McpToolException;
import vpmcp.core.ToolDefinition;
import vpmcp.vp.DiagramLocator;

/** Lists the Doc Composer documents of the open project. Read-only. */
public final class ListDocsTool implements McpTool {

    private static final String DESCRIPTION =
            "List the Doc Composer documents of the Visual Paradigm project that is currently "
            + "open (VP stores each as a diagram of type ReportDiagram). Returns {project_name, "
            + "count, docs[{id, name}]}; pass an id or name to vp_generate_doc to produce a Word "
            + "file. When there are none, the user builds one in VP via Tools > Doc. Composer.";

    private static final String INPUT_SCHEMA =
            "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}";

    private final ToolDefinition definition = new ToolDefinition("vp_list_docs", DESCRIPTION,
            JsonParser.parseString(INPUT_SCHEMA).getAsJsonObject());

    @Override
    public ToolDefinition getDefinition() {
        return definition;
    }

    @Override
    public JsonObject execute(JsonObject params) throws McpToolException {
        return listing(DiagramLocator.requireOpenProject());
    }

    /** The listing for one project; separate so it is testable with fakes. */
    public static JsonObject listing(IProject project) {
        JsonArray docs = new JsonArray();
        IDiagramUIModel[] diagrams = project.toDiagramArray();
        if (diagrams != null) {
            for (IDiagramUIModel diagram : diagrams) {
                if (!isDoc(diagram)) {
                    continue;
                }
                JsonObject entry = new JsonObject();
                entry.addProperty("id", diagram.getId());
                entry.addProperty("name", diagram.getName());
                docs.add(entry);
            }
        }
        JsonObject result = new JsonObject();
        result.addProperty("project_name", project.getName());
        result.addProperty("count", docs.size());
        result.add("docs", docs);
        if (docs.size() == 0) {
            result.addProperty("hint", "No Doc Composer documents yet. Create one in Visual "
                    + "Paradigm (Tools > Doc. Composer), or use vp_generate_doc with source "
                    + "\"project\" for a report of the whole project.");
        }
        return result;
    }

    static boolean isDoc(IDiagramUIModel diagram) {
        return diagram != null
                && IDiagramTypeConstants.DIAGRAM_TYPE_REPORT_DIAGRAM.equals(diagram.getType());
    }
}
