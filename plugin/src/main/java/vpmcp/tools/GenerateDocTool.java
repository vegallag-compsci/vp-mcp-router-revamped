package vpmcp.tools;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import com.vp.plugin.ApplicationManager;
import com.vp.plugin.DocumentationManager;
import com.vp.plugin.diagram.IDiagramUIModel;
import com.vp.plugin.diagram.IReportDiagramUIModel;
import com.vp.plugin.model.IProject;
import java.awt.Component;
import java.io.File;
import java.util.ArrayList;
import java.util.List;
import javax.swing.JComponent;
import javax.swing.RootPaneContainer;
import javax.swing.SwingUtilities;
import javax.swing.filechooser.FileSystemView;
import vpmcp.core.McpTool;
import vpmcp.core.McpToolException;
import vpmcp.core.ToolDefinition;
import vpmcp.docs.DocJobs;
import vpmcp.docs.DocRequest;
import vpmcp.docs.OutputWaiter;
import vpmcp.vp.DiagramLocator;
import vpmcp.vp.Edt;
import vpmcp.vp.VpLog;
import vpmcp.vp.VppUrl;

/**
 * Generates a document file with Visual Paradigm's own generators: a Doc Composer document
 * as Word, or the whole project as Word, PDF, HTML or a published web site. Never changes the
 * model; writes only the output, and refuses to replace existing output unless asked.
 *
 * <p>Runs off the EDT. The output is planned on the EDT, the generator is queued on the EDT
 * (as VP's own menu actions run), and this thread waits up to {@code wait_seconds} for it.
 * Generators can outlast an MCP request (publishing a site took over a minute live), so a
 * job keeps running after the call returns, and {@code check} reports on it later.
 */
public final class GenerateDocTool implements McpTool {

    private static final String DESCRIPTION =
            "Generate a document with Visual Paradigm's own generators and write it to disk. "
            + "Does not change the project. source \"doc\" (default when \"doc\" is given): the "
            + "Doc Composer document named by \"doc\" (id or exact name from vp_list_docs) as "
            + "Word (.docx); this is the way to a complete, formatted document. source "
            + "\"project\" (default otherwise) in \"format\": site = the Project Publisher web "
            + "site with every diagram (a folder; can take minutes); word, pdf or html = VP's "
            + "quick report, which holds only what VP's report settings select (often just a "
            + "title page and contents). Output goes to out_dir (default "
            + "<Documents>/VP Docs/<project>/) named after the document or project, or "
            + "file_name. Existing output is refused unless overwrite is true. Waits up to "
            + "wait_seconds (default 40, max 55); a longer job keeps running, and "
            + "{check: <path>} reports on it. Result {source, format, doc?, path, folder, bytes, "
            + "files, seconds, done, running, warnings}.";

    private static final String INPUT_SCHEMA =
            "{\"type\":\"object\",\"properties\":{"
            + "\"source\":{\"type\":\"string\",\"enum\":[\"doc\",\"project\"]},"
            + "\"doc\":{\"type\":\"string\",\"description\":\"Doc Composer document id or exact "
            + "name (vp_list_docs).\"},"
            + "\"format\":{\"type\":\"string\",\"enum\":[\"word\",\"pdf\",\"html\",\"site\"],"
            + "\"default\":\"word\"},"
            + "\"out_dir\":{\"type\":\"string\",\"description\":\"Folder for the output.\"},"
            + "\"file_name\":{\"type\":\"string\",\"description\":\"Output name; the extension is "
            + "set by the format.\"},"
            + "\"overwrite\":{\"type\":\"boolean\",\"default\":false},"
            + "\"wait_seconds\":{\"type\":\"integer\",\"minimum\":0,\"maximum\":55,\"default\":40},"
            + "\"check\":{\"type\":\"string\",\"description\":\"The path a previous call returned: "
            + "report on that job instead of starting one. Only wait_seconds applies.\"}},"
            + "\"additionalProperties\":false}";

    private static final String QUICK_REPORT_NOTE = "VP's quick report holds only what its "
            + "report settings select, which is often just a title page and contents. For a "
            + "complete document, generate a Doc Composer document (vp_list_docs), or format "
            + "\"site\" for every diagram.";

    private final ToolDefinition definition = new ToolDefinition("vp_generate_doc", DESCRIPTION,
            JsonParser.parseString(INPUT_SCHEMA).getAsJsonObject());
    private final OutputWaiter waiter;
    private final DocJobs jobs = new DocJobs();

    public GenerateDocTool() {
        this(OutputWaiter.system());
    }

    GenerateDocTool(OutputWaiter waiter) {
        this.waiter = waiter;
    }

    @Override
    public ToolDefinition getDefinition() {
        return definition;
    }

    @Override
    public boolean runsOnEdt() {
        return false;
    }

    @Override
    public JsonObject execute(JsonObject params) throws McpToolException {
        JsonElement check = params.get("check");
        if (check != null && !check.isJsonNull()) {
            return check(params, check);
        }
        DocRequest request = DocRequest.parse(params);
        List<String> warnings = new ArrayList<>();

        Planned planned = Edt.call(() -> plan(request, warnings));
        DocJobs.Job job = new DocJobs.Job(planned.target, System.currentTimeMillis(),
                request.source(), request.format(),
                planned.doc == null ? null : planned.doc.getId(),
                planned.doc == null ? null : planned.doc.getName());
        DocJobs.Job running = jobs.startOrRunning(job);
        if (running != null) {
            throw new McpToolException("Visual Paradigm is still generating "
                    + running.target.getAbsolutePath() + ". Check on it with {\"check\": \""
                    + running.target.getAbsolutePath() + "\"}.");
        }
        SwingUtilities.invokeLater(() -> generate(job, planned.doc));
        return report(job, request.waitSeconds(), warnings);
    }

    private JsonObject check(JsonObject params, JsonElement check) throws McpToolException {
        if (!check.isJsonPrimitive() || check.getAsString().trim().isEmpty()) {
            throw new McpToolException("\"check\" must be the path a previous call returned.");
        }
        for (String key : params.keySet()) {
            if (!key.equals("check") && !key.equals("wait_seconds")) {
                throw new McpToolException("\"check\" takes only \"wait_seconds\"; \"" + key
                        + "\" starts a new job, so drop \"check\" for that.");
            }
        }
        File target = new File(check.getAsString().trim());
        DocJobs.Job job = jobs.get(target);
        if (job == null) {
            throw new McpToolException("No generation of " + target.getAbsolutePath()
                    + " was started since Visual Paradigm opened.");
        }
        return report(job, DocRequest.waitSeconds(params), new ArrayList<>());
    }

    private JsonObject report(DocJobs.Job job, int waitSeconds, List<String> warnings)
            throws McpToolException {
        OutputWaiter.Result written;
        try {
            written = waiter.await(job.target, job.startedMillis, waitSeconds * 1000L,
                    () -> job.finished);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new McpToolException("Interrupted while waiting for " + job.target + ".");
        }
        if (job.error != null) {
            throw new McpToolException("Visual Paradigm's generator failed: " + job.error);
        }
        boolean running = !written.done && !job.finished;
        if (!written.done && job.finished && written.bytes == 0) {
            throw new McpToolException("Visual Paradigm finished but wrote nothing to "
                    + job.target.getAbsolutePath() + ". This edition may not include document "
                    + "generation.");
        }
        if (running) {
            warnings.add("Visual Paradigm is still generating; nothing is wrong. Call "
                    + "vp_generate_doc with \"check\" set to this path to see when it is done.");
        } else if (!written.done) {
            warnings.add("Still being written; check again in a moment.");
        }
        if (job.source == DocRequest.Source.PROJECT && job.format != DocRequest.Format.SITE) {
            warnings.add(QUICK_REPORT_NOTE);
        }

        JsonObject result = new JsonObject();
        result.addProperty("source", job.source.name().toLowerCase());
        result.addProperty("format", job.format.label());
        if (job.docId != null) {
            JsonObject doc = new JsonObject();
            doc.addProperty("id", job.docId);
            doc.addProperty("name", job.docName);
            result.add("doc", doc);
        }
        result.addProperty("path", job.target.getAbsolutePath());
        result.addProperty("folder", job.format.isFolder());
        result.addProperty("bytes", written.bytes);
        result.addProperty("files", written.files);
        result.addProperty("seconds",
                Math.round((System.currentTimeMillis() - job.startedMillis) / 100.0) / 10.0);
        result.addProperty("done", written.done);
        result.addProperty("running", running);
        JsonArray warningList = new JsonArray();
        warnings.forEach(warningList::add);
        result.add("warnings", warningList);
        return result;
    }

    private static final class Planned {
        File target;
        IReportDiagramUIModel doc;
    }

    /** On the EDT: resolve the source and prepare the output location. */
    private Planned plan(DocRequest request, List<String> warnings) throws Exception {
        IProject project = DiagramLocator.requireOpenProject();
        Planned planned = new Planned();
        String baseName = project.getName();
        if (request.source() == DocRequest.Source.DOC) {
            planned.doc = (IReportDiagramUIModel) findDoc(project, request.doc(), warnings);
            baseName = planned.doc.getName();
        }
        planned.target = request.target(docsHome(), project.getName(), baseName);
        DocJobs.Job previous = jobs.get(planned.target);
        if (previous != null && !previous.finished) {
            return planned; // execute() reports the running job; touch nothing here.
        }
        request.checkTarget(planned.target);
        File parent = request.format().isFolder() ? planned.target : planned.target.getParentFile();
        if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
            throw new McpToolException("Cannot create folder " + parent.getAbsolutePath() + ".");
        }
        if (!request.format().isFolder() && planned.target.isFile() && !planned.target.delete()) {
            // Deleted first so VP never stops on its own "replace file?" question.
            throw new McpToolException("Cannot replace " + planned.target.getAbsolutePath()
                    + "; is it open in another program?");
        }
        if (ApplicationManager.instance().getDocumentationManager() == null) {
            throw new McpToolException("This Visual Paradigm has no documentation manager "
                    + "(document generation may not be in this edition).");
        }
        return planned;
    }

    /** On the EDT, after the tool call has planned it. */
    private static void generate(DocJobs.Job job, IReportDiagramUIModel doc) {
        try {
            DocumentationManager docs = ApplicationManager.instance().getDocumentationManager();
            if (doc != null) {
                docs.generateDocComposerWord(doc, job.target, parentComponent());
            } else {
                switch (job.format) {
                    case PDF:
                        docs.generatePDFDoc(job.target);
                        break;
                    case HTML:
                        docs.generateHTMLDoc(job.target);
                        break;
                    case SITE:
                        docs.publishProject(job.target);
                        break;
                    default:
                        docs.generateWordDoc(job.target);
                        break;
                }
            }
            VpLog.info("DOC " + job.source.name().toLowerCase() + "/" + job.format.label() + " -> "
                    + job.target.getAbsolutePath() + " (generator returned after "
                    + (System.currentTimeMillis() - job.startedMillis) + " ms)");
        } catch (Throwable failure) {
            String message = failure.getMessage();
            job.error = failure.getClass().getSimpleName() + (message == null ? "" : ": " + message);
            VpLog.error("DOC generation failed for " + job.target.getAbsolutePath(), failure);
        } finally {
            job.finished = true;
        }
    }

    /** A Doc Composer document by id, address or exact name (case-insensitive). */
    public static IDiagramUIModel findDoc(IProject project, String ref, List<String> warnings)
            throws McpToolException {
        IDiagramUIModel byId = project.getDiagramById(VppUrl.parse(ref).getId());
        if (byId != null) {
            if (!ListDocsTool.isDoc(byId) || !(byId instanceof IReportDiagramUIModel)) {
                throw new McpToolException("\"" + byId.getName() + "\" is a " + byId.getType()
                        + ", not a Doc Composer document. vp_list_docs lists the documents.");
            }
            return byId;
        }
        IDiagramUIModel match = null;
        int matches = 0;
        IDiagramUIModel[] diagrams = project.toDiagramArray();
        if (diagrams != null) {
            for (IDiagramUIModel diagram : diagrams) {
                if (ListDocsTool.isDoc(diagram) && diagram.getName() != null
                        && diagram.getName().trim().equalsIgnoreCase(ref.trim())) {
                    match = match == null ? diagram : match;
                    matches++;
                }
            }
        }
        if (match == null) {
            throw new McpToolException("No Doc Composer document \"" + ref + "\" in project \""
                    + project.getName() + "\". vp_list_docs lists the documents.");
        }
        if (matches > 1) {
            warnings.add(matches + " documents are named \"" + ref + "\"; used the first ("
                    + match.getId() + "). Pass an id to pick another.");
        }
        if (!(match instanceof IReportDiagramUIModel)) {
            throw new McpToolException("\"" + ref + "\" cannot be generated through the Open API.");
        }
        return match;
    }

    private static File docsHome() {
        File documents = FileSystemView.getFileSystemView().getDefaultDirectory();
        if (documents == null || !documents.isDirectory()) {
            documents = new File(System.getProperty("user.home"));
        }
        return new File(documents, "VP Docs");
    }

    private static JComponent parentComponent() {
        Component root = ApplicationManager.instance().getViewManager().getRootFrame();
        if (root instanceof RootPaneContainer) {
            return ((RootPaneContainer) root).getRootPane();
        }
        return root instanceof JComponent ? (JComponent) root : null;
    }
}
