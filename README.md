# RingMASTER

A desktop app for **Proxmox VE** and **Proxmox Datacenter Manager**, for **Windows** and **Linux** (Debian 13, Ubuntu 26.04, Fedora 45 and Arch Linux).

<p align="center"><img src="design/icon/final/ringmaster-icon.svg" width="160" height="160" alt="The RingMASTER emblem: a ringmaster raising a top hat inside a ring"></p>

Watch every node and guest with live charts, open their consoles, start, stop or snapshot them, and see every Bluetooth and Wi-Fi adapter across your fleet, without opening the Proxmox web interface. RingMASTER asks you to confirm each change, and it tells you an action worked only after the task on the server has finished.

![Fleet overview with live sparklines for every guest and the inspector open on a container](docs/images/fleet.png)

<sub>All pictures use invented sample data.</sub>

## Download

Get the latest version from the [Releases page](https://github.com/primary-null/RingMASTER/releases/latest).

| System | File |
|---|---|
| Windows 11, 64-bit | `RingMASTER-<version>.msi` |
| Debian 13 (trixie), amd64 | `ringmaster-<version>-debian-13-amd64.deb` |
| Ubuntu 26.04 LTS, amd64 | `ringmaster-<version>-ubuntu-26.04-amd64.deb` |
| Fedora 45, x86_64 | `ringmaster-<version>-fedora-45-x86_64.rpm` |
| Arch Linux, x86_64 | `ringmaster-<version>-arch-x86_64.pkg.tar.zst` |

Every package includes its own Java runtime, so there is nothing else to install. Windows 10 may work but is not tested.

### Updating

Open **Settings > Updates** and choose **Update now**. RingMASTER downloads the package, checks it against the signed release, then asks before it closes, installs and reopens. On Linux, your system may ask for your password. In-place updates start with the release that includes this feature. To get that release from an older version, install its package once using the steps below.

![An update from Settings > Updates: it downloads, is checked, and a separate window installs it and reopens RingMASTER](docs/images/update.gif)

You can also update with one command: see [Updating from a terminal](docs/command-line-updates.md).

### Windows

1. Download the `.msi` and, to check it, `SHA256SUMS` (see [Checking a download](#checking-a-download)).
2. Run the `.msi`. It installs for your Windows account only, without an administrator prompt, and adds RingMASTER to the Start menu.
3. The installer is not code-signed yet, so Windows SmartScreen may show "Windows protected your PC". Choose **More info**, then **Run anyway**. Your browser may also ask whether to keep the file.

To remove RingMASTER, use Settings > Apps > Installed apps.

### Debian and Ubuntu

Download the file for your distribution and install it with apt, which also installs the libraries it needs:

```sh
sudo apt install ./ringmaster-<version>-debian-13-amd64.deb       # Debian 13
sudo apt install ./ringmaster-<version>-ubuntu-26.04-amd64.deb    # Ubuntu 26.04
```

The two distributions name some libraries differently, so each has its own package. RingMASTER appears in the application menu under System, or run `/opt/ringmaster/bin/ringmaster`. Remove it with `sudo apt remove ringmaster`.

Optional: `virt-viewer` (SPICE consoles), BlueZ (Bluetooth scans), `iperf3` (iPerf3 tests), and the Tailscale or WireGuard tools (VPN page).

### Fedora 45

```sh
sudo dnf install ./ringmaster-<version>-fedora-45-x86_64.rpm
```

The package is for Fedora Workstation or Server 45; rpm-ostree systems such as Silverblue are not supported. It is not GPG-signed, so check it against `SHA256SUMS` before you install it (see [Checking a download](#checking-a-download)). RingMASTER appears under System, or run `/opt/ringmaster/bin/ringmaster`. Remove it with `sudo dnf remove ringmaster`. GNOME on Wayland has not been checked yet; the window runs through XWayland.

Optional: `virt-viewer`, `bluez`, `iperf3`, `tailscale`, `wireguard-tools`.

### Arch Linux

```sh
sudo pacman -U ./ringmaster-<version>-arch-x86_64.pkg.tar.zst
```

RingMASTER appears under System, or run `ringmaster`. Remove it with `sudo pacman -R ringmaster`. The package is for Arch Linux itself; derivatives such as Manjaro are not supported, and the update check does not offer them a package. Arch is a rolling distribution: if RingMASTER stops starting after a system update, a library it uses has probably changed. Install the newest release, or build the package yourself (see [Building from source](#building-from-source)).

Optional: `virt-viewer`, `bluez`, `bluez-utils`, `gtk3` (file dialogs), `iperf3`, `tailscale`, `wireguard-tools`.

### Checking a download

Each release lists the SHA-256 of every file in `SHA256SUMS`.

```powershell
# Windows (PowerShell): compare the result with the line in SHA256SUMS
Get-FileHash .\RingMASTER-<version>.msi -Algorithm SHA256
```

```sh
# Linux: checks every file you downloaded
sha256sum -c SHA256SUMS --ignore-missing
```

Release files are built by GitHub Actions from the tagged source, never on a personal computer, and GitHub keeps a signed record of each build. With the [GitHub CLI](https://cli.github.com/) you can check that a file came from this repository's workflow. The same command works for every release file:

```sh
gh attestation verify RingMASTER-<version>.msi --repo primary-null/RingMASTER
```

## What it does

**Connect**
- Saved connections to Proxmox VE and Proxmox Datacenter Manager. Sign in with an API token or a password, with a TOTP or recovery code on two-factor accounts.
- RingMASTER never writes a secret to its own files. Each connection asks for its secret when it opens, unless you tick **Remember on this computer**. Then your operating system's password vault keeps it: Windows Credential Manager, or the Secret Service on Linux (such as GNOME Keyring or KeePassXC). The secret is stored only after a sign-in with it has worked. Without a vault you type the secret each time. **Forget** removes it, and so does changing the connection's server, user, token ID or certificate pin. Other programs you run under the same account can read what the vault holds.
- Normal TLS validation, or a SHA-256 certificate pin you enter. There is no trust-on-first-use and no switch to ignore certificate errors.
- Up to six connections open at once, each with its own live data, tasks and secret.

**Fleet**
- Guests grouped by node (or by PDM remote, then node), with search and filters, and live CPU, memory, network and disk with sparklines. The view refreshes every 5 s, 10 s, 30 s or 2 min, pauses while the window is minimised, and backs off after errors.
- History charts for nodes and guests, from an hour to a year, with drag to zoom, a shared crosshair and CSV export.
- Hover any live chart or gauge to read its value and time. Click it to open it large over the page.
- Guest pages: summary, hardware, snapshots (create with RAM, roll back, delete), backups, radios, console and actions.
- New VM and New container: a guided form with the node's own storages, bridges, ISO images and templates, and one confirmation that lists what will be created.
- Power actions: start, shut down, reboot, stop, reset, suspend and resume. The confirmation names the server, node, guest and action.
- Node tools include services and the system log. **Proxmox updates** refreshes a node's package lists (needs `Sys.Modify`) and opens the interactive upgrade terminal for a `root@pam` login. Package actions need a direct Proxmox VE connection.
- Storage: usage and contents of every storage. Upload or download ISO images and templates, remove a volume, and edit a backup's notes or protection, each with its own confirmation.
- Permissions: what the signed-in account may do, feature by feature, and which privilege each feature needs.
- Pins: keep a guest, one of its tabs, or a web page it serves in the sidebar, with a live dot for the guest's state.
- Tags mark templates, HA, locks, protected backups, unplugged network cards, firewalls and shared storage.

![A virtual machine's summary with CPU and memory gauges and an hour of history charts](docs/images/guest-summary.png)

![Hovering the CPU chart shows each sample's value and time; a click opens the chart in a large lens](docs/images/chart-lens.gif)

**Consoles**
- An in-app VNC console for VMs, and in-app terminals for containers, nodes and serial ports. VMs with a SPICE display open in remote-viewer.
- A list of guests beside the console, each with its last screen, so you can click from one console to the next. Ctrl+Alt+PageUp and Ctrl+Alt+PageDown do the same from the keyboard. A toolbar chip shows whether your keys go to the guest.
- Immersive console: Ctrl+Alt+Enter fills the screen with the guest and also exits it, even while the console holds the keyboard. F11 toggles full screen when the console is not capturing the keyboard.
- A console you leave stays connected, paused, for a time you choose: Off, 5, 10 or 30 minutes, or 1 hour (10 minutes by default), at most 4 per connection.

![The console page with the guest list beside a running console; another guest's console is kept open](docs/images/console.png)

**Activity**
- The cluster's tasks with counts by outcome, and a live task log you can follow, copy and save. A task that ends with warnings counts as succeeded and is marked amber.

**AI apps (optional, read-only)**
- Let an AI app on this computer, such as ChatGPT or Antigravity, answer questions about your servers through the Model Context Protocol: nodes, guests, storage, tasks and backup health. It cannot change anything.
- Off until you turn it on in Settings > AI apps, then only for the connections you share. Each needs its own API token, and RingMASTER refuses one that can do more than read.
- Hide any node or guest, see every request in an activity list, and end all access with **Disconnect AI**. It works only while RingMASTER is running.
- What an AI app reads is sent to the company behind that app.

![Settings > AI apps: a shared connection with its read-only token and the list of recent requests](docs/images/ai-apps.png)

**Radios: Bluetooth and Wi-Fi**
- One map of every Bluetooth and Wi-Fi adapter: this computer's, each node's (USB and PCI), and which guest each one is given to, with how sure that match is. Lines are solid to a running guest and dashed to a stopped one.
- Four states, each drawn in its own icon, colour and word: Active, Ready, Inactive (kept for a stopped guest) and Disabled (turned off by a radio switch). They change live as guests start and stop.
- Wi-Fi: the networks this computer sees, with channels and signal over time, or the networks a VM sees through its own adapter. Bluetooth: a live scan on this computer or inside a VM.
- Network names and Bluetooth and Wi-Fi addresses stay hidden until you choose Show names, and never go into diagnostics. Saved Wi-Fi passwords are never read, and a command runs inside a guest only when you click for it.
- On Windows, Wi-Fi scans need Location turned on (Settings > Privacy & security > Location). On Linux they use NetworkManager or `iw`. Listing a node's USB adapters needs an account that may list USB devices (in Proxmox VE, `Sys.Modify` on `/`).

![The Radios map: this computer and two nodes with their Bluetooth and Wi-Fi adapters, lines to the guests that hold them](docs/images/radios.png)

**RingMASTER Engine (optional, for Linux guests)**
- Where the QEMU guest agent cannot answer (a container, or an account without guest-agent rights), a guest's Radios tab offers to set up the RingMASTER Engine: a small program that runs inside the guest and answers RingMASTER over TLS on port 8696.
- It only reads which radios the guest has, and scans when you ask. It has no shell, runs without root, and answers only local networks and tailnets.
- [Setting up the Engine](docs/engine.md) covers installing, pairing, upgrading and removing it, and the WSL option on Windows.

**Network and devices**
- A scan of your private networks that finds Proxmox VE, Backup Server and Datacenter Manager, Pi-hole, AdGuard Home, Home Assistant and other web services. It sends no credentials, and it shows each certificate for you to compare rather than trusting it.
- Network tools: ping, traceroute, port check, DNS, HTTP/TLS, iPerf3 and WireGuard, plus [your own tools](docs/plugins/README.md) described in small JSON files.
- VPN: Tailscale and WireGuard status, up and down, exit node, and WireGuard import.

![A network scan sweeping a /24: Proxmox servers and other services appear as the sweep reaches their addresses](docs/images/scan.gif)

![Network tools after a ping, with the latency chart and the ping output](docs/images/network-tools.png)

**Schedules and alerts**
- Schedules: start or shut down a guest once, daily, on weekdays or on chosen days. They run while RingMASTER is running, also when its window is closed to the notification area; a run missed by more than 15 minutes is recorded as Missed.
- Watcher: keep an eye on chosen nodes and guests across your saved connections, with notifications when one changes state or stays under heavy load, and when a task fails.

**The app**
- A notification-area menu with shortcuts to the main pages, Settings and update checks, plus schedule status.
- Its own title bar in the colours of the theme you choose, with dragging, resizing, minimize and maximize. On 64-bit Windows it supports Snap; set `RINGMASTER_NATIVE_FRAME=0` to turn the native frame off.
- Dark, Pitch Black (true black for OLED screens) and Light themes, or follow the system. A High Contrast theme uses pure black or white, and RingMASTER follows the operating system's own high-contrast setting unless you turn that off. Custom backgrounds, an interface size for each display, and Reduce motion, which follows the operating system unless you set it.
- Accent colours: pick your own for the main highlight, sidebar, charts and motion, from ready-made looks or a colour picker, and share them as a short theme code. Picks are adjusted to stay readable on each theme. Running green, error red and warning amber never change.
- Under the Hood: a live trace of every API call, socket, process, refresh and task poll, with latency, counts per source and the slowest and failed operations. Request bodies and secrets are never recorded.
- Browser mode: start RingMASTER with `--web` and it serves itself to a browser on this computer, with one-time login links. See [Browser mode](docs/browser-mode.md) for keys, sessions, TLS and serving a network address.
- Showcase blur for screenshots (Ctrl+Shift+B; hold Alt to peek).
- Keyboard: Ctrl 1-9 for pages, Ctrl , for settings, Ctrl B for the sidebar, Ctrl F to search the fleet, F5 to refresh, and Ctrl +, Ctrl - and Ctrl 0 for the interface size.

![The fleet overview fading from the Dark theme to a custom accent colour, then to Light, and back](docs/images/theme.gif)

![The colour picker: dragging changes the highlight everywhere at once, and Apply keeps it](docs/images/colour-picker.gif)

![Under the Hood showing a stream of synthetic API calls, latency bands and the slowest requests](docs/images/under-the-hood.png)

**Not yet:** guest editing, creating or restoring backups, node actions, firewall, SDN, attaching radios to guests, pairing and connecting Bluetooth devices, and a file manager.

## Privacy and network use

- No telemetry, no analytics and no account.
- RingMASTER connects only to the servers you add, the networks you scan, the hosts you test and, if you allow it, GitHub for updates.
- AI access is off by default. When you turn it on, the AI app you chose sends what it reads to its own provider.
- Update checks are optional, and RingMASTER asks before the first one. A check downloads `ringmaster-update.json` and its signature from this repository's latest release. Checks and package downloads contact github.com and its release file server (release-assets.githubusercontent.com). A redirect to any other host, a different port or plain HTTP stops the request. Each request sends `User-Agent: RingMASTER/<version>` and nothing about you or your servers. GitHub sees normal web request details, including your IP address. Automatic checks only retrieve the signed feed. The package is downloaded only when you choose to update. Linux package managers may contact your configured repositories for dependencies. Set `RINGMASTER_DISABLE_UPDATES=1` to disable desktop and command-line updates.
- The consoles are part of the app, so RingMASTER does not download a browser engine. An older Chromium engine download, if one is still in the cache, is left alone.
- What RingMASTER keeps stays on this computer: settings and a cache in your home folder, and remembered secrets in your password vault. [Removing RingMASTER](#removing-ringmaster) says where.

## Removing RingMASTER

Uninstalling the app leaves its data in place:

- Settings: `~/.config/ringmaster` (Windows: `%USERPROFILE%\.config\ringmaster`). The folder is backed up whenever the version changes, and the three newest copies are kept.
- Cache: `~/.cache/ring-leader` (Windows: `%USERPROFILE%\.cache\ring-leader`).
- If `XDG_CONFIG_HOME` or `XDG_CACHE_HOME` is set, the matching folder is under it instead.
- Remembered secrets: in your password vault, not in those folders. Windows Credential Manager lists them as `RingMASTER/...`; in a Linux vault their labels start with `RingMASTER:`.

Before uninstalling, use Settings > About > Clear everything. It removes saved connections, remembered secrets, appearance, window, refresh and update preferences, configuration backups, and a leftover console browser profile if one is present, then RingMASTER quits. It keeps your tool plugins folder and the rest of the cache, and nothing on any server is changed. Delete the two folders yourself if you want them gone too.

## Building from source

Requires JDK 21.

```sh
./gradlew :core:test :desktop:test    # run the tests
./gradlew :desktop:run                # run from source
./gradlew :desktop:packageMsi         # Windows installer
./gradlew :desktop:packageDeb         # .deb for the distribution you build on
./gradlew :desktop:packageRpm         # .rpm for Fedora (build on Fedora)
```

Build each `.deb` or `.rpm` on the distribution it is for. On Arch Linux, wrap the app image with the in-tree PKGBUILD:

```sh
./gradlew :desktop:createDistributable
cd packaging/arch
tar -C ../../desktop/build/compose/binaries/main/app -czf ringmaster-app.tar.gz ringmaster
cp ../../LICENSE ../../NOTICE ../../desktop/icons/ringmaster.png .
RINGMASTER_VERSION=<version> makepkg -si    # run as your user, not root; -i installs the result
```

On Windows, the Bluetooth helper in `native/ringmaster-bt` (Rust) is built when `cargo` is installed. Without it, RingMASTER uses a PowerShell scanner instead.

How releases and the signed update feed are made: [RELEASING.md](RELEASING.md).

## Licence

RingMASTER is free software under the GNU Affero General Public License, version 3 only (`AGPL-3.0-only`): see [LICENSE](LICENSE) and [NOTICE](NOTICE). You may use, change and share it. If you give a changed version to someone, or let people use a changed version over a network (browser mode included), you must offer them that version's complete source under the same licence. It comes with no warranty.

Versions 0.25.0 and earlier were published under the Apache License 2.0 and stay available under it. Later versions are AGPL only.

Third-party licences are listed in [desktop/resources/common/THIRD-PARTY-NOTICES.txt](desktop/resources/common/THIRD-PARTY-NOTICES.txt). JediTerm is LGPL-3.0 and ships as a separate, replaceable jar.

RingMASTER is an independent project. It is not affiliated with or endorsed by Proxmox Server Solutions GmbH. Proxmox is a trademark of Proxmox Server Solutions GmbH.
