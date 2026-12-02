# Manual GUI Checklist

Automated tests cover layout construction, controller wiring, and terminal buffers, but they do not drive real mouse or keyboard gestures. Run this checklist by hand before a release, on each target session type.

## Preconditions

- Project-local toolchain is available (`./scripts/bootstrap-jdk.sh` on Linux, `.\scripts\bootstrap-jdk.ps1` on Windows).
- A disposable remote host is reachable with Password, Public Key, and keyboard-interactive available; an OpenSSH agent socket is present for the agent case.
- Start with `./scripts/gradlew-local.sh run` (Linux) or `.\scripts\gradlew-local.ps1 run` (Windows).

## Sessions to cover

| Platform | Session type | Result |
|---|---|---|
| Ubuntu 26.04 | GNOME Wayland (XWayland) | |
| Ubuntu 24.04 | X11 | |
| Windows 10/11 | native | |

## 1. Launch and layout

- The window titled `eyeShell v<version>` (for example `eyeShell v0.1.2`) opens with the Monitor panel on the left, session tabs on the right, and the bottom dock collapsed.
- The Monitor header shows a settings gear at its right edge; clicking it opens the Settings dialog.
- `+` on the tab strip opens the Saved hosts dialog (the same as `Hosts...`), stays enabled while a connection is in progress, and sits immediately after the last tab; only the bottom `Connect...` button opens the ad-hoc SSH dialog.
- With five or more sessions open, the tab strip stays on one row and scrolls instead of wrapping; every tab stays left-aligned, the strip height does not change, and a long title ends with `…` while its tooltip shows the full name and `user@host:port`.
- A session opened from a Saved Host shows that profile's Name on its tab; its status line at the bottom still shows `user@host:port`.
- Closing the last tab restores the `Start` tab.
- Resizing and moving the window, then closing and reopening eyeShell, restores the same size and position; maximizing before closing reopens maximized, and un-maximizing after the restart returns to the previous normal size.
- After a resolution change or an unplugged secondary monitor, the window still opens fully reachable on a remaining screen instead of off-screen.

## 2. Saved hosts and folders

- `Hosts...` shows a tree table with the columns Name, Host, Port, User, Authentication, Group, Remark, and Tags (the same order as the host editor); ungrouped hosts sit at the top level, folders are sorted and labelled with a count, and folder rows expand/collapse on a single click.
- The filter field above the table matches name, host, port, user, authentication, group, tag, and remark, and keeps matching hosts under their folder; folders with no match are hidden.
- A Tags value typed in the host editor (`hermes-agent`, `a, b`) shows as `hermes-agent` / `a, b` in the Tags column and is found by the filter.
- `Export...` writes a `eyeshell-hosts-YYYYMMDD.csv` file; `Import...` reads it back and the summary reports new and updated counts.
- Exporting and importing the same file twice leaves exactly one profile per host and keeps jump-host references intact.
- The file never contains a password, private key, or passphrase; opening it in a text editor confirms only the documented columns.
- A host whose authentication changes from Password to Public Key during import is listed in the confirmation dialog as losing its saved password.
- The bottom bar separates `Export...`/`Import...` from `Add...`/`Edit...`/`Delete`/`Connect`/`Close` with a vertical line, and the host count on the left is localized.
- Double-clicking a host row connects to it directly; with a usable saved password, agent, or keyboard-interactive profile no SSH dialog appears.
- Selecting a folder enables only `Add...`, and `Add...` pre-fills that folder into the Group field.
- Selecting a host enables `Edit...`, `Delete`, and `Connect`.
- Expanding/collapsing folders survives an add or edit; the edited host stays selected (its folder expands if the host moved).
- A Remark typed in the host editor is shown in the table's Remark column and is matched by the filter.
- Saving a password works, `Clear saved password` removes it, and leaving the field blank keeps the previous password.
- Editing an existing PASSWORD host opens with a blank Password field showing a `********` mask and the hint `A saved password is set. Leave the field blank to keep it; an entered password is used for this session only.` when a secret exists; the saved secret is never shown. Typing replaces the mask, and `Clear saved password` hides it.
- `Save password in OS credential store` is checked by default for both Add and Edit, so a password typed in the editor is stored in the OS credential store (unless the box is cleared); `Clear saved password` removes a stored one.
- With the OS keyring locked, saving a password shows the desktop unlock prompt; after unlocking, the password is stored and is retrieved on the next launch without retyping.
- With the OS keyring locked, the Password field is still editable, the hint says the keyring is locked, and the entered password is used by the next `Connect` without retyping (it is kept only in memory).
- `Connect after saving` on a new host saves it and starts the connection confirmation for that host.
- A folder with no remaining hosts disappears after its last host moves away or is deleted.

## 3. Connection flows

- Password, Public Key (with and without passphrase), keyboard-interactive, and agent each open a terminal.
- `Connect...` is the only button that always opens the SSH dialog, for ad-hoc connections that are not saved.
- `Hosts...` → `Connect` connects straight to the selected profile when its credentials are usable; the dialog only appears for a profile that still needs a secret the catalog never stores (a password that was not saved, or a Public Key file).
- Connecting to a Saved Host with a stored password shows `********` in the empty Password field when the dialog does appear; typing removes the mask, and leaving it untouched uses the stored password.
- A new host key shows the confirmation screen; rejecting it aborts the connection.
- An unknown key needs an explicit confirmation; rejecting it aborts the connection. A changed key shows the decision dialog with the saved and presented SHA-256 fingerprints; the default is `Cancel`, replacement stays disabled until the checkbox is ticked, and trusting it replaces that one endpoint and logs the change. `Forget host key...` on the Saved Hosts list shows the pinned fingerprint and removes only that endpoint.

## 4. Jump host

- The host editor lists eligible jump hosts and rejects self-reference.
- A target without usable credentials asks for jump-host credentials only.
- First use shows the jump-host key screen; once trusted, the target shows a single combined confirmation that restates the jump trust state.
- The Known Hosts file contains the target and jump `host:port` entries and no loopback forwarding port.

## 5. Session lifecycle

- Typing works immediately after a connection completes: the terminal has keyboard focus without clicking the tab or the terminal first. Switching to another session tab also moves the focus to that terminal, and reconnecting an exited tab puts the cursor back in the shell.
- Clicking anywhere in a tab header — the title text (which has a tooltip), the status text, or the empty space — selects that tab on the first click.
- Typing `exit` marks the tab `Exited` and keeps the scrollback visible.
- Pressing Enter in the exited session reconnects **into the same tab** without showing the SSH dialog: the tab title and position stay, the previous scrollback remains above the new shell's output, and the password typed for that session is reused without asking again.
- If a reconnect needs a missing secret and its dialog is cancelled, pressing Enter again reopens it; a failed attempt can be retried the same way.
- Exiting while an alternate-screen application (for example `vim` or `less`) was killed leaves no alternate-screen residue after the reconnect.
- Editing the Host/Port before connecting on a reconnect renames the tab to the new endpoint instead of leaving the old name.
- A new session never shows another session's output in the same tab.
- Connection failures show the full cause chain, and monitor/SFTP failures never abort terminal attachment.
- Clicking the window `X` (or pressing Alt+F4) while any session tab is open shows a confirmation whose default button is `Cancel`; cancelling keeps the window open and every session connected with its scrollback intact.
- With no sessions open, `X` closes eyeShell immediately without a prompt.

## 6. Terminal behaviour

- Scroll through 100,000 lines without freezing the UI.
- Text renders in a monospace font at a comfortable size; Chinese/Japanese/Korean glyphs occupy exactly two Latin cells without visible gaps, and a 120-character log line does not wrap at a 1280 px window.
- Search (Ctrl+F) navigates matches and rejects invalid regex with a message.
- Add/Manage highlight rules: colors, bold/italic/underline, priority, and Merge/Override all render as chosen.
- Select Visible, Select All Output, Copy All Output (8,388,608 limit prompt), and Save All Output behave as documented, including on the alternate screen.
- `Clear Buffer` empties the visible screen and the scrollback, keeps the last line, and is disabled while an alternate-screen application is running.
- After a program that owns a scroll region exits (for example a long `apt dist-upgrade` that fills the screen), the next prompt line still advances: pressing Enter adds a line, typed text does not overwrite the last row, and the log carries one `Repaired scroll margins left behind by a program …` line. The manual `Reset Terminal` action still exists in the context menu and logs `… ; before: …` before it repairs anything.
- Connecting to a Password host with nothing saved does not raise an OS keyring password prompt; connecting to a host with a saved password raises it only when the keyring must be unlocked to read the secret.
- CJK and wide characters select and copy correctly.
- The terminal uses the selected color scheme (`eyeShell Dark` by default); light text sits on the scheme background rather than white-on-black.
- Switching the scheme in Settings recolors **already-printed** scrollback, not only new output, and no white boxes appear behind the text.
- Emoji render as monochrome glyphs (Linux) and Nerd Font icons render when a patched font is installed; missing glyphs fall back per run instead of showing boxes.
- Choosing a non-UTF-8 encoding (for example GBK or BIG5) on a host that prints those bytes turns previously garbled output into readable text, and typed Chinese text reaches the shell intact.
- Switching the encoding while connected re-decodes the existing screen and scrollback in place without reconnecting, and new output continues immediately.
- Only output beyond the retained 8 MiB window keeps its old decoding; `Clear Buffer` still empties everything.
- With a background image enabled, the image is visible behind the text; ANSI-colored lines, selection, search hits, highlights, and the cursor still draw their own opaque colors.

## 6a. Settings dialog

- The dialog shows the categories General, Terminal, Colors, Background, and About, with the content on the right.
- `Terminal` changes the font size live for every open session (the PTY reflows) and the value survives a restart.
- `Terminal` shows a font preview box (Latin and CJK sample text painted with the active terminal palette) above two FinalShell-style font lists, `Latin font` and `CJK font`, each starting with `Automatic`. Selecting a family re-renders the preview and every open terminal immediately; a CJK choice goes first in the per-glyph fallback chain, and both survive a restart as `terminal.font.family` / `terminal.font.cjkFamily`. An uninstalled family falls back to the automatic choice.
- `Terminal` also lists the character encodings with UTF-8 selected by default; the choice applies to every open session immediately and survives a restart as `terminal.charset`.
- `Colors` lists the six eyeShell palettes plus the imported iTerm2 themes, updates the four-line preview and the WCAG contrast figure when a scheme is picked, and applies it to every open session immediately.
- The color scheme survives a restart and is stored as `terminal.color.scheme` in `settings.properties`.
- `Background` offers `Enable background image`, `Choose image...`, `Clear`, the opacity spinner, and an image list that always starts with the five bundled presets (`bg1`–`bg5`, marked `(preset)`) followed by imported files. A fresh profile has `bg1` selected and applied; choosing any entry applies it to every open session at once. A missing or corrupt file falls back to the plain scheme background without an error dialog.
- A preset is copied into `backgrounds/` the first time it is used; replacing that file by hand is preserved (the bundled copy is never silently overwritten).
- The background image and its opacity survive a restart as `terminal.background.enabled`, `terminal.background.image`, and `terminal.background.opacity`; resizing the window rescales the image without freezing the UI.
- The language row switches between System default, English, Traditional Chinese, Simplified Chinese, and Japanese: the whole UI (Settings, workbench, Monitor, SFTP, Commands, table headers, terminal menus, search, and highlight dialogs) relocalizes immediately, and the choice survives a restart as `app.locale`.
- `About` lists eyeShell's version, the Java runtime, the OS, and a table of the open-source components that are actually packaged (name, version, license, scope); `Third-party notices` opens the bundled notice text. A version in that table must match the packaged jar, so it comes from the build rather than being typed by hand.
- The language row is enabled; Settings, the workbench buttons, the session status labels, the Monitor sidebar, the SFTP and Commands panels (including their dialogs and status lines), the table headers, the terminal context menu, search, and highlight dialogs are translated. The SSH connection dialog and the Saved Host editor are still English and will be translated next.

## 7. SFTP

- The listing shows `Name`, `Size`, `Type`, `Modified`, `Permissions`, and `Owner / Group`; folders carry a trailing `/` in Name and `Folder` in Type, files show `File` (or `Link` for a symlink).
- Clicking `Size` or `Modified` sorts numerically/by time, not as text.
- The path field sits flush with the left edge and fills everything except the `Refresh`/`Up` buttons; widening the window widens the field.
- `Owner / Group` shows account names (for example `eye / eye`), falls back to numeric ids when the server's account database is unavailable, and shows `—` only when the listing carried neither.
- Directory listing, upload, download, new folder, rename, and delete all succeed against the remote host.
- `Download` is enabled only for a selected file and writes it to the chosen local path with progress; double-clicking a file does the same. Selecting a folder disables Download.
- `Clear Transfers` empties the finished upload/download history and is disabled while nothing has finished; a running transfer keeps its row.
- Switching to a tab briefly shows `Opening SFTP...` and then that session's listing; another session's files are never shown.
- A server without the SFTP subsystem shows `SFTP is unavailable for this session.` with the reason and a `Retry` button instead of looking unconnected.
- Dropping local files uploads them to the current directory; dropping a folder shows a rejection message.
- The transfer table shows increasing percentages and reaches 100%.
- A failed transfer is reported and does not leave a partial target file behind.

## 8. Monitoring

- Before connecting, the left panel shows the metric skeleton (Host, Address, OS, Kernel, Uptime, Load, CPU, Memory, Swap, Network, Filesystems, Processes) with `—` values, a `Not connected` status, and the Java/OS footer; no fabricated numbers appear.
- `OS` shows the distribution from `/etc/os-release` (for example `Ubuntu 26.04.1 LTS`) and `Kernel` shows the kernel release on its own row.
- The panel shows connected address, CPU, memory, swap, load, network rates, filesystems, and top processes.
- Clicking the `Host`, `Address`, `OS`, or `Uptime` label (or its value) copies that value to the clipboard and briefly tints it green; there is no separate copy button.
- Shrinking the window height makes the left panel scroll vertically with a thin scrollbar instead of clipping the Processes section.
- The network section per-interface selector defaults to the interface that owns the connected address; switching it re-renders the Down/Up rates for that interface.
- `Load` shows the 1/5/15-minute averages above CPU; hovering explains it, and it turns amber when the 1-minute value exceeds the CPU core count.
- Switching tabs retargets monitoring; closing a tab stops it and resets the panel.
- The Processes table measures its columns from the content, shows a thin horizontal scrollbar when it is wider than the sidebar, and a long process name can be read in full by scrolling.
- Dragging a Processes column width keeps that width across the ~2 s refresh; double-clicking the header restores the content-measured width.
- Process CPU% moves between refreshes (it is computed from `/proc/<pid>/stat` deltas); the first sample for a new pid may still show the `ps` lifetime average.
- A host without `/proc` (or a non-Linux host) degrades gracefully with a clear message.

## 9. Commands

- Add, edit, and delete a snippet; the list and preview update.
- Run sends the command to the active session with a single carriage return.
- Run is disabled when no session is selected.

## 10. Launch strategy and Safe Mode

- `--safe-mode` lowers scrollback to 10,000, caps refresh at 10, disables FlatLaf animations, and still launches under XWayland and X11.
- Windows applies its platform-default toolkit; Linux picks Wayland only when `sun.awt.WLToolkit` is available and otherwise X11.

## 11. Packaging

- The DEB installs, launches from the desktop entry, and opens the same window.
- The portable `tar.gz` runs from a directory without a system JDK.
- The Windows portable ZIP (`eyeShell-<version>.zip`) extracts to a folder, and `eyeShell.exe` starts with `JAVA_HOME`/`JDK_HOME` cleared and no JDK on `PATH`.
- The packaged window title carries the same version as the archive name.
- Closing the window while a session is streaming output (for example after `yes` or a large `cat`) exits without printing `Exception in thread ... java.lang.IllegalStateException: Executor has been shut down` on the console.
- MSI generation is deferred (it needs the WiX toolset), so there is no MSI item here.

## Recording results

Append a short entry to `handoff.md` under Validation Evidence with: date, session type, checklist sections run, and any divergence. Do not mark a section as passed without performing it.
