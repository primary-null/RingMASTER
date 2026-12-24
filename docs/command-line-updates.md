# Updating from a terminal

Choose **Command line** under **Settings > Updates > How to update** to see the command for your installation. Quit RingMASTER from its tray menu before updating from a terminal. On Windows, also close any AI app using the RingMASTER bridge.

- **Arch** uses `ringmaster --update`. On Debian, Ubuntu and Fedora, use `/opt/ringmaster/bin/ringmaster --update`. Add `--check` to check only or `--yes` to skip confirmation. Running the command gives consent for that check and keeps your saved preferences.
- **Windows** uses the PowerShell command shown in Settings. It runs the bundled `ringmaster-update.ps1` with an execution policy override scoped to that PowerShell process. Add `-Check` or `-Yes` to the script command. The script waits and returns the result. If launching `ringmaster.exe --update` directly from PowerShell, use `Start-Process -NoNewWindow -Wait` with `-ArgumentList '--update'` so the launcher can use the console. A direct install hands off to the update window.

| Exit code | Meaning |
|---|---|
| 0 | Installed or already up to date |
| 1 | Update failed or updates are disabled |
| 2 | Invalid arguments |
| 3 | An update is available in check-only mode |
| 4 | Update declined |
| 5 | Direct Windows launcher handed off to the update window |
