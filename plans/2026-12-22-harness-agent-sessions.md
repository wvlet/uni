# Run Claude Code and Codex as sessions in uni-harness

## Goals

- Make the harness do real AI work: start Claude Code or Codex from the app, in a project folder, and keep several sessions running side by side.
- Show that Uni's terminal emulator and Electron RPC are enough to build an agent workspace.
- Let a session operate the harness UI itself, through the MCP bridge the app already has.

## Background

- The CLIs bring their own login, tools, approvals, and history, so the harness needs no API key and no agent loop. The chat pane stays on its mock model; connecting it to a real one is a separate PR.
- The Terminal tab has one pty per window and always starts in the home directory. Its IPC messages carry no session id, so a second program can't run next to the shell.
- The dock is 320px wide by default. Full-screen CLIs need about 80 columns, which takes about 600px.
- An app opened from Finder doesn't get the `PATH` of the user's shell, so `claude` and `codex` are often not found there.
- `TerminalEmulator` handles the alternate screen, bracketed paste, mouse, focus, and synchronized output modes. The two CLIs have not been run in it yet, so they may expose rendering bugs.
- The bridge starts only with `pnpm dev:agent`, and the README promises that plain `pnpm dev` opens no endpoint.
- Checked with Claude Code 2.1.310 and Codex 0.179.0 against a local test server: both accept an MCP server for one run and read its bearer token from an environment variable.

## Design

Lane: Standard. It adds a view and saved state, starts programs on the user's machine, and passes the bridge token to them.

User flow:

- The user clicks **Agents** in the icon rail. The sidebar lists sessions, and the main area shows the selected one in place of the chat.
- **New session** offers Claude Code, Codex, and Shell. A CLI that isn't installed is shown disabled, with a hint.
- The working folder shows above these buttons, so starting takes one click. Clicking it lists recent folders and the ones next to the current folder. Typing filters them, and a typed path looks inside a folder. The system dialog is behind **Browse…**.
- The CLI opens in the main area. The user logs in, approves actions, and works as in any terminal.
- Each row shows the program, the folder, and its state: running, needs attention (a bell while out of view), or exited with its code. The open session also shows whether the UI bridge is on, with a hint to use `pnpm dev:agent` when it is off.
- **Stop** ends the program and keeps the row. **Restart** starts a new conversation in the same folder. **Remove** deletes the row, and asks first while the program runs.
- After an app restart, sessions are listed as stopped. **Resume** continues the earlier Claude Code conversation. For Codex, it opens Codex's own resume picker.
- When a resume fails or the folder is gone, the row stays and shows the error. The user can start fresh or pick another folder.

Decisions:

- **Electron only.** The browser app shows a short note in the Agents view. Running programs through its HTTP server, which has no authentication, would be unsafe.
- **A window can own many sessions.** Messages carry a session id, and only the owning window can read or write that session. Closing a window stops its sessions, and asks first if any are running. A page reload stops them too, as it does for the shell today. Any window can start a stopped session. The dock's Terminal tab keeps its own shell and its behavior.
- **The renderer can't name a program to run.** It sends a kind (Claude Code, Codex, Shell), and the main process builds the command. It also sends the folder. This adds no power, because the page can already type into a shell.
- **CLIs start through a login and interactive shell with the user's own startup files**, so they are found as in a normal terminal. The "is it installed" check uses the same lookup. Windows has no such shell, so it searches `PATH`.
- **Keys go to the terminal first.** While a terminal has focus, Ctrl shortcuts such as Ctrl+B and Ctrl+K reach only the program. On macOS, ⌘ shortcuts still work for the app. This also fixes the dock's terminal, where Ctrl+B folds the sidebar today.
- **The bridge connects only under `pnpm dev:agent`.** Claude Code and Codex sessions then get the endpoint for that run only; Shell sessions don't. The token goes in an environment variable, never on the command line, and the user's CLI config files are not changed. Programs that the CLI starts inherit the token.
- **Each session gets its own token**, which stops working when the session ends. Calls made with it go to the session's own window unless they name another.
- **Agents can't control sessions through the bridge.** The session list, its buttons and dialogs, and terminal content are hidden from `UiAgent`. Otherwise one agent could start, stop, or remove another.
- **The CLIs' own approval settings are untouched.** The harness never passes a flag that skips permission prompts.
- **The harness assigns the Claude Code session id at launch**, so Resume knows it. Restart assigns a new one. If the user switches conversations inside the CLI, Resume returns to the assigned one.
- **Saved state** is the kind, folder, and that session id, in a file next to `conversations.json`. Terminal output is not saved.
- **The Agents view remembers its own dock state**, closed at first, so the CLI gets the full width.
- **Emulator bugs** found with the two CLIs are fixed in this PR when small, and otherwise listed as follow-ups.
- Tests cover command building, session routing, folder checks, and saved state. A run over CDP covers both real CLIs, two sessions at once, and the bridge.

## Alternatives and Why Not?

- **Run the CLIs in the dock's Terminal tab.** It is too narrow by default, and it holds one program.
- **Run the CLIs without a terminal and draw their JSON events as chat.** It looks better in the chat pane, but approvals, slash commands, and login must be rebuilt for each CLI.
- **Ask for the folder in the system dialog each time.** It interrupts every start, and it doesn't show recent folders.
- **Always start the bridge.** It is simpler, but every launch would open an endpoint that can operate the UI.
- **Add the bridge to the user's CLI config.** The port and token change at each launch, so stale entries would pile up.
