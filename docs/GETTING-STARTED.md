# Getting started

This guide takes you from nothing to an AI assistant that can read and
edit your Visual Paradigm diagrams. It takes about 10 minutes.

## What you need

- **Visual Paradigm** installed, and started at least once. Tested on
  version 18.1; other recent versions will probably work.
- **An AI app that supports MCP.** The steps below use
  [Claude Code](https://claude.com/claude-code) (the desktop app or the
  `claude` command). Any other MCP client works too: see
  [Other AI apps](#other-ai-apps).
- Windows, macOS or Linux.

You do **not** need Java, Maven or Python to install a release.

## 1. Download

Go to the
[Releases page](https://github.com/vegallag-compsci/vp-mcp-router-revamped/releases),
open the newest release, and download `vp-router-revamped-<version>.zip`
under **Assets**. (Not the "Source code" zips.)

## 2. Install

### Windows

1. Right-click the zip, choose **Extract All...**, and extract it.
2. **Close Visual Paradigm** (save your work first).
3. In the extracted folder, double-click **`install.cmd`**.
   - If Windows says "Windows protected your PC", click **More info**,
     then **Run anyway**. If it asks "Do you want to run this file?",
     click **Run**.
4. A window shows each step. When it asks
   `Connect Claude Code now?`, press **Enter** for yes. This registers the
   plugin with Claude Code and installs its instructions (the `vp-router`
   skill).
5. When it says `Done.`, press any key to close the window.

### macOS / Linux

Close Visual Paradigm, then in a terminal:

```bash
curl -fsSL https://raw.githubusercontent.com/vegallag-compsci/vp-mcp-router-revamped/main/install.sh | bash
```

It asks where Visual Paradigm keeps its plugins (the suggested folder is
usually right) and a few yes/no questions. It needs `curl`, `unzip` and
`python3`. Then connect Claude Code:

```bash
claude mcp add -s user --transport http visual-paradigm http://127.0.0.1:8899/mcp
mkdir -p ~/.claude/skills/vp-router
curl -fsSL https://raw.githubusercontent.com/vegallag-compsci/vp-mcp-router-revamped/main/.claude/skills/vp-router/SKILL.md -o ~/.claude/skills/vp-router/SKILL.md
```

## 3. Check it works

1. Open Visual Paradigm and open a project.
2. Open the **Tools** menu (on some versions, **Plugin**) and choose
   **MCP Router**. It should say it is running on port 8899.
3. Start a **new** Claude Code session (one started before the install
   can't see the new tools) and ask:

   > List the diagrams in my Visual Paradigm project.

   Claude should list your diagrams. Visual Paradigm must stay open with a
   project while you work.

## How editing works

Claude never changes your project silently:

1. It **previews** every change and explains it in plain words.
2. It applies the change only after **you approve** it.
3. Before the first change, the plugin **backs up** your `.vpp` file.
4. Any change can be **undone** (ask "undo the last change").
5. It **never saves** unless you ask.

Good first requests: "Check this diagram for problems", "Connect the
Student actor to its use cases", "Tidy the layout of this diagram".

## Troubleshooting

| Problem | Fix |
|---|---|
| `install.cmd` closes instantly or says scripts are disabled | Make sure you extracted the whole zip and ran `install.cmd`, not `install-windows.ps1`. |
| "Visual Paradigm is running" | Close every Visual Paradigm window, then run it again. |
| "Visual Paradigm's settings folder was not found" | Start Visual Paradigm once, close it, then run the installer again. |
| No **MCP Router** in the menus | The plugin didn't load. Check that `%APPDATA%\VisualParadigm\plugins\vp.router\plugin.xml` exists, then restart Visual Paradigm. |
| Claude says it has no Visual Paradigm tools | Start a new Claude Code session. Run `claude mcp list` in a terminal: `visual-paradigm` should say Connected (only while Visual Paradigm is open). |
| "MCP server failed to start" in the log | Something else uses port 8899. Create `mcp.properties` next to `plugin.xml` with the line `port=8910`, restart Visual Paradigm, and re-register Claude Code with port 8910. |
| A warning about the schema pack | Harmless. It means your Visual Paradigm build differs from the one the type list was made from. |

Still stuck? Send the plugin log to whoever shared this with you, or
[open an issue](https://github.com/vegallag-compsci/vp-mcp-router-revamped/issues).
The log is at:

- Windows: `%APPDATA%\VisualParadigm\plugins\vp.router\vpmcp.log`
- macOS: `~/Library/Application Support/VisualParadigm/plugins/vp.router/vpmcp.log`
- Linux: `~/.config/VisualParadigm/plugins/vp.router/vpmcp.log`

## Other AI apps

The plugin is a standard MCP server at `http://127.0.0.1:8899/mcp`
(Streamable HTTP, only reachable from your own computer). Add it as a
remote or HTTP MCP server in your app's settings. The workflow
instructions for your assistant are in `claude-skills/vp-router/SKILL.md`
(Claude Code) and `skills/vp-router/SKILL.md` (opencode) in the zip.

## Uninstall

Close Visual Paradigm and delete the `vp.router` folder from the plugins
folder above. To disconnect Claude Code: `claude mcp remove -s user visual-paradigm`.
