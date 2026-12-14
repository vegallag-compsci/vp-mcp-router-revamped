package vpmcp.docs;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.File;
import vpmcp.core.McpToolException;
import vpmcp.tools.ExportTextTool;

/**
 * Validated arguments of {@code vp_generate_doc}: what to generate (one Doc Composer
 * document, or the whole project), in which format, and where. Pure, so it is unit tested
 * without Visual Paradigm.
 */
public final class DocRequest {

    /** Stays under MCP clients' request limit (about 60 s); longer jobs keep running. */
    public static final int DEFAULT_WAIT_SECONDS = 40;
    public static final int MAX_WAIT_SECONDS = 55;

    /** What the output is built from. */
    public enum Source { DOC, PROJECT }

    /** Output formats. HTML and SITE write a folder; the others a single file. */
    public enum Format {
        WORD("docx", false), PDF("pdf", false), HTML("html", true), SITE("site", true);

        private final String suffix;
        private final boolean folder;

        Format(String suffix, boolean folder) {
            this.suffix = suffix;
            this.folder = folder;
        }

        public boolean isFolder() {
            return folder;
        }

        /** File name for a file format, folder name for a folder format. */
        public String outputName(String base) {
            return folder ? base + "-" + suffix : base + "." + suffix;
        }

        public String label() {
            return name().toLowerCase();
        }
    }

    private final Source source;
    private final String doc;
    private final Format format;
    private final String outDir;
    private final String name;
    private final boolean overwrite;
    private final int waitSeconds;

    private DocRequest(Source source, String doc, Format format, String outDir, String name,
            boolean overwrite, int waitSeconds) {
        this.source = source;
        this.doc = doc;
        this.format = format;
        this.outDir = outDir;
        this.name = name;
        this.overwrite = overwrite;
        this.waitSeconds = waitSeconds;
    }

    public static DocRequest parse(JsonObject params) throws McpToolException {
        String doc = optionalString(params, "doc");
        String sourceText = optionalString(params, "source");
        Source source;
        if (sourceText == null) {
            source = doc == null ? Source.PROJECT : Source.DOC;
        } else if (sourceText.equalsIgnoreCase("doc")) {
            source = Source.DOC;
        } else if (sourceText.equalsIgnoreCase("project")) {
            source = Source.PROJECT;
        } else {
            throw new McpToolException("\"source\" must be \"doc\" or \"project\".");
        }
        if (source == Source.DOC && doc == null) {
            throw new McpToolException("source \"doc\" needs \"doc\": the id or exact name of a "
                    + "Doc Composer document (see vp_list_docs).");
        }
        if (source == Source.PROJECT && doc != null) {
            throw new McpToolException("\"doc\" applies to source \"doc\" only; drop it to "
                    + "generate a report of the whole project.");
        }

        String formatText = optionalString(params, "format");
        Format format;
        if (formatText == null) {
            format = Format.WORD;
        } else {
            try {
                format = Format.valueOf(formatText.trim().toUpperCase());
            } catch (IllegalArgumentException unknown) {
                throw new McpToolException("\"format\" must be one of word, pdf, html, site.");
            }
        }
        if (source == Source.DOC && format != Format.WORD) {
            throw new McpToolException("Doc Composer documents generate as Word only "
                    + "(format \"word\"); pdf, html and site are for source \"project\".");
        }

        String name = optionalString(params, "file_name");
        if (name != null && (name.contains("/") || name.contains("\\"))) {
            throw new McpToolException("\"file_name\" is a name, not a path; use \"out_dir\" "
                    + "for the folder.");
        }

        boolean overwrite = false;
        JsonElement overwriteValue = params.get("overwrite");
        if (overwriteValue != null && !overwriteValue.isJsonNull()) {
            if (!overwriteValue.isJsonPrimitive() || !overwriteValue.getAsJsonPrimitive().isBoolean()) {
                throw new McpToolException("\"overwrite\" must be true or false.");
            }
            overwrite = overwriteValue.getAsBoolean();
        }

        int wait = waitSeconds(params);

        return new DocRequest(source, doc, format, optionalString(params, "out_dir"), name,
                overwrite, wait);
    }

    /**
     * Where the output goes: {@code out_dir} when given, else {@code <docsHome>/<project>}.
     * The name is {@code file_name} (its extension replaced) or the document/project name,
     * made file-system safe.
     */
    public File target(File docsHome, String projectName, String defaultBase) {
        File dir = outDir != null
                ? new File(outDir)
                : new File(docsHome, ExportTextTool.fileBase(projectName));
        String base = name != null ? stripExtension(name) : defaultBase;
        return new File(dir, format.outputName(ExportTextTool.fileBase(base)));
    }

    /** Refuses to replace existing output unless {@code overwrite} is set. */
    public void checkTarget(File target) throws McpToolException {
        if (overwrite || !target.exists()) {
            return;
        }
        if (target.isDirectory()) {
            String[] entries = target.list();
            if (entries == null || entries.length == 0) {
                return;
            }
        }
        throw new McpToolException(target.getAbsolutePath() + " already exists. Pass "
                + "\"overwrite\": true to replace it, or a different \"file_name\".");
    }

    /** {@code wait_seconds}: 0 to {@link #MAX_WAIT_SECONDS}, default {@link #DEFAULT_WAIT_SECONDS}. */
    public static int waitSeconds(JsonObject params) throws McpToolException {
        JsonElement value = params.get("wait_seconds");
        if (value == null || value.isJsonNull()) {
            return DEFAULT_WAIT_SECONDS;
        }
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isNumber()) {
            throw new McpToolException("\"wait_seconds\" must be a number.");
        }
        int wait = value.getAsInt();
        if (wait < 0 || wait > MAX_WAIT_SECONDS) {
            throw new McpToolException("\"wait_seconds\" must be between 0 and "
                    + MAX_WAIT_SECONDS + "; longer jobs keep running, check on them with "
                    + "\"check\".");
        }
        return wait;
    }

    private static String stripExtension(String name) {
        String trimmed = name.trim();
        int dot = trimmed.lastIndexOf('.');
        return dot > 0 ? trimmed.substring(0, dot) : trimmed;
    }

    private static String optionalString(JsonObject params, String key) throws McpToolException {
        JsonElement value = params.get(key);
        if (value == null || value.isJsonNull()) {
            return null;
        }
        if (!value.isJsonPrimitive() || !value.getAsJsonPrimitive().isString()) {
            throw new McpToolException("\"" + key + "\" must be a string.");
        }
        String text = value.getAsString().trim();
        return text.isEmpty() ? null : text;
    }

    public Source source() {
        return source;
    }

    public String doc() {
        return doc;
    }

    public Format format() {
        return format;
    }

    public boolean overwrite() {
        return overwrite;
    }

    public int waitSeconds() {
        return waitSeconds;
    }
}
