# 0044: Document generation (vp_list_docs, vp_generate_doc)

## Context

Coursework and design reviews end in documents (an SRS, a design
document), and VP builds those with Doc Composer. The router could
export diagrams as images and text, but not produce a document, so every
regeneration after a model change was a manual trip through VP's menus.

## VP facts (from `openapi.jar` 18.1 signatures; live behavior below)

- `ApplicationManager.getDocumentationManager()` has no-dialog
  generators: `generateWordDoc(File)`, `generatePDFDoc(File)`,
  `generateHTMLDoc(File)` and `publishProject(File)` (whole project, VP's
  default template), plus `generateDocComposerWord(IReportDiagramUIModel,
  File, JComponent)` for one Doc Composer document. `ReportManager` has
  the same project-level calls; `DocumentationManager` is the one with
  Doc Composer, so it is used for everything.
- A Doc Composer document is a diagram of type `ReportDiagram`
  (`IReportDiagramUIModel`), so `IProject.toDiagramArray()` lists it.
- Doc Composer content (`IRD*Template`) is only partly settable through
  the API; building documents is left to a later probe (TODO.md).

## Decision

1. `vp_list_docs`: the project's `ReportDiagram`s as `{id, name}`, with a
   hint when there are none.
2. `vp_generate_doc {source doc|project, doc, format word|pdf|html|site,
   out_dir, file_name, overwrite, wait_seconds, check}`:
   - `doc` generates as Word only (the only Doc Composer call in the API);
     the project generates in any format. html and site write folders.
   - Output defaults to `<Documents>/VP Docs/<project>/`, named after the
     document or project. Existing output is refused unless `overwrite`;
     with it, an existing file is deleted first so VP never stops on its
     own "replace?" question.
   - Never touches the model: no backup, no journal entry, no confirm.
3. The tool runs **off the EDT** (new `McpTool.runsOnEdt()`, default true;
   `Edt.call` marshals the Open API work). The output is planned on the
   EDT, the generator is queued on the EDT with `invokeLater` (as VP's own
   menu actions run), and `OutputWaiter` polls off the EDT until the
   generator has returned and the output is fresh, non-empty and unchanged
   for one second.
4. **Jobs outlive the call.** The wait is capped by `wait_seconds`
   (default 40, max 55) to stay under MCP clients' ~60 s request limit.
   A longer job keeps running (`done: false, running: true`), and
   `{check: <path>}` reports on it. `DocJobs` keeps jobs by output path;
   a second job for an output that is still being written is refused.
5. Project quick reports (word/pdf/html) always carry a note pointing to
   Doc Composer or `site` (see live results).

## Live results (VP 18.1 Professional, wash-watch-temp, 2026-12-14)

- `generateDocComposerWord`: a valid 15 KB .docx in about 2 s, holding
  the document's own content (here a Data Specification template with
  placeholders). The `JComponent` parent (root pane) caused no dialog.
- `generatePDFDoc` / `generateWordDoc` / `generateHTMLDoc`: valid output
  in 1-4 s (PDF by Apache FOP, 3 pages), but only a title page, table of
  contents and table of figures. VP's quick report includes what its
  report settings select, and the API takes no options.
- `publishProject`: the full Project Publisher site, 2,595 files and
  19.8 MB. The call returns only when the site is written: 43-75 s across
  three runs. The first build waited for it inside the tool call, and the
  MCP client timed out at ~60 s while VP finished fine; hence decision 4.
- With decision 4: the call returned `running: true` at 40 s, and
  `{check}` returned `done: true` with all 2,595 files. A second job for
  the same folder was refused while it ran. A Doc Composer Word
  generation started during a publish still finished in about 2 s, so VP
  keeps handling other work while it publishes.
- Clients cache tool schemas: a Claude Code session started before the
  upgrade still offers the old arguments until it is restarted.
- No generator added an extension or asked a question. The output went to
  exactly the given file or folder.

## Consequences

- One generator call per tool call; VP may show its own progress window.
- Doc Composer editions: generation needs an edition with Doc Composer.
