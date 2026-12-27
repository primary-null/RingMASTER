# RingMASTER

A desktop app for **Proxmox VE** and **Proxmox Datacenter Manager**, for **Windows** and **Linux**.

<p align="center"><img src="design/icon/final/ringmaster-icon.svg" width="160" height="160" alt="The RingMASTER emblem: a top hat inside a ring"></p>

See every node and guest with live charts, open their consoles, and start, stop or snapshot them without opening the Proxmox web interface. RingMASTER asks before every change and reports success only when the task on the server has finished.

![Fleet overview with live charts for every guest and the inspector open on a container](docs/images/fleet.png)

<sub>All pictures use sample data.</sub>

**[Try the demo in your browser](https://primary-null.github.io/RingMASTER/)**. It uses sample data and does not connect to a server.

## Install

Download the file for your system from the [latest release](https://github.com/primary-null/RingMASTER/releases/latest). Java is included.

| System | File | Install |
|---|---|---|
| Windows 11 | `RingMASTER-<version>.msi` | Run the file |
| Debian 13 | `ringmaster-<version>-debian-13-amd64.deb` | `sudo apt install ./<file>` |
| Ubuntu 26.04 | `ringmaster-<version>-ubuntu-26.04-amd64.deb` | `sudo apt install ./<file>` |
| Fedora 45 | `ringmaster-<version>-fedora-45-x86_64.rpm` | `sudo dnf install ./<file>` |
| Arch Linux | `ringmaster-<version>-arch-x86_64.pkg.tar.zst` | `sudo pacman -U ./<file>` |

The Windows installer is not code-signed yet. If SmartScreen appears, choose **More info**, then **Run anyway**.

To update, open **Settings > Updates**, or [use a terminal](docs/command-line-updates.md). Versions before 0.40.0 need the new package installed once by hand.

**Optional on Linux:** `virt-viewer` for SPICE consoles, `bluez` for Bluetooth, `iperf3` for speed tests, and the Tailscale or WireGuard tools for the VPN page.

<details>
<summary>Check a download</summary>

Every release includes `SHA256SUMS`, and GitHub keeps a signed record of each build.

```sh
sha256sum -c SHA256SUMS --ignore-missing                              # Linux
gh attestation verify <file> --repo primary-null/RingMASTER           # any system, with the GitHub CLI
```

On Windows, run `Get-FileHash <file>` in PowerShell and compare the result with `SHA256SUMS`.
</details>

## Features

### Fleet

- Live CPU, memory, network and disk for every node and guest.
- Create VMs and containers, control power, and manage snapshots.
- Browse storage, upload ISO images and templates, and manage backup notes and protection.
- Follow cluster tasks and their logs, and check node services.
- Review and install Proxmox updates node by node, and move running guests to other nodes before a restart.
- Filter and group guests by tag, and save the views you use often.
- Keep up to six connections open at once, and pin the guests you use most.
- Link Datacenter Manager with the servers you are signed in to, and see them as one fleet.

Hover any live chart to read it, or click to enlarge it.

![Reading a CPU chart and opening it large](docs/images/chart-lens.gif)

In a linked fleet, every guest is listed once. Guests on servers you are signed in to keep their consoles and power buttons, and the others are view only.

![Two servers and Datacenter Manager shown as one linked fleet](docs/images/linked-fleet.png)

### Backups

See which guests are protected, which are at risk and which have no backup job, with the reason for each. Check the backup storage to confirm that the copies are really there.

![The Backups page listing each guest with its backup state and the reason](docs/images/backups.png)

### Metrics

- See every running guest on one page, and compare up to six guests or nodes in one chart.
- Read a value every 10 seconds (Proxmox VE 8.2.5 or later), for each disk and network card, with disk response times and pressure.
- Look back from 15 minutes to a year, zoom in on a moment, and export the numbers as CSV.
- See backups and other tasks marked on the charts, and which guests are using a node's CPU.
- With Proxmox Datacenter Manager, see all your clusters together.

![The Metrics page: a heat map of CPU by guest above a chart comparing three guests](docs/images/metrics.png)

![A virtual machine's summary with its live readings and its CPU and memory charts](docs/images/guest-summary.png)

RingMASTER keeps the readings it has seen for up to 90 days, on your computer only. You can turn this off in Settings.

The optional [RingMASTER Engine](docs/engine.md) adds what Proxmox does not report: every CPU core, temperatures, fans and the activity of each disk. It runs on a Proxmox node or inside a Linux or Windows guest, and RingMASTER guides you through setting it up.

### Consoles

VNC for virtual machines and terminals for containers, nodes and serial ports, all inside the app. Switch between guests from the list beside the console, or press Ctrl+Alt+Enter to fill the screen. SPICE displays open in remote-viewer.

![A running console with the list of guests beside it](docs/images/console.png)

### Bluetooth and Wi-Fi

One map of every adapter on your computer and your nodes, and the guest each one belongs to. Scan for nearby networks and devices from your computer or from inside a VM.

For containers and other Linux guests that the QEMU guest agent cannot reach, the optional [RingMASTER Engine](docs/engine.md) reports their adapters.

![Bluetooth and Wi-Fi adapters on a computer and two nodes, linked to the guests that use them](docs/images/radios.png)

### Network

- Find Proxmox servers and other services on your network.
- Run ping, traceroute, port, DNS, HTTP/TLS, iPerf3 and WireGuard checks, or [add your own tools](docs/plugins/README.md).
- See and control Tailscale and WireGuard connections.
- Follow the links between your sites: Tailscale, Proxmox site networks, and the uplinks, WireGuard peers and probes of a MikroTik router.
- Read the Proxmox firewall in plain words: which guests are filtered, by which rules, and what is left open. RingMASTER does not change it.

![A network scan finding Proxmox servers and other services](docs/images/scan.gif)

![Ping results with a latency chart](docs/images/network-tools.png)

![The Site links page with a router's uplinks, WireGuard sites and Tailscale devices](docs/images/site-links.png)

![The Firewall page with the switches for the datacenter and nodes, and the state of each guest](docs/images/firewall.png)

### AI apps

Connect an AI app on your computer, such as ChatGPT or Antigravity, and ask it about your servers. It can read nodes, guests, storage, tasks and backup health, but it cannot change anything.

AI access is off until you turn it on. You choose which connections to share and which guests to hide, and you can see every request. Whatever the AI app reads is sent to its provider.

![AI app settings with a shared connection and recent requests](docs/images/ai-apps.png)

### Schedules and alerts

Start or shut down guests on a schedule, and get a notification when a guest changes state, a task fails or a load stays high. RingMASTER needs to be running, but its window can be closed.

### Appearance

Dark, Pitch Black, Light and High Contrast themes, with your own colours for highlights, the sidebar, charts and motion, and a choice of fonts.

![The Fleet page changing from Dark to a custom colour, then to Light](docs/images/theme.gif)

![Choosing a highlight colour](docs/images/colour-picker.gif)

### And more

- **Under the Hood** shows every request RingMASTER makes, live.
- **[Browser mode](docs/browser-mode.md)** lets you use RingMASTER from a web browser.
- **Permissions** shows what your account can do and which privilege each feature needs.

![Live requests with response times](docs/images/under-the-hood.png)

## Privacy

No account, telemetry or analytics. RingMASTER connects only to your servers, the networks you scan or test, and GitHub for updates. Passwords and tokens are saved only if you ask, in Windows Credential Manager or your Linux password vault.

## Remove RingMASTER

To erase your saved connections and settings, choose **Settings > About > Clear everything**. Then uninstall RingMASTER like any other app. Anything left is in `~/.config/ringmaster` and `~/.cache/ring-leader`, which you can delete.

## Build from source

You need JDK 21.

```sh
./gradlew :desktop:run            # run
./gradlew :desktop:packageMsi     # Windows installer
./gradlew :desktop:packageDeb     # Debian or Ubuntu package
./gradlew :desktop:packageRpm     # Fedora package
```

Build each Linux package on the distribution it is for. The Arch package uses [`packaging/arch/PKGBUILD`](packaging/arch/PKGBUILD).

## Licence

RingMASTER is free software under the GNU Affero General Public License, version 3 only (`AGPL-3.0-only`). See [LICENSE](LICENSE), [NOTICE](NOTICE) and the [third-party licences](desktop/resources/common/THIRD-PARTY-NOTICES.txt). Versions 0.25.0 and earlier remain available under the Apache License 2.0.

RingMASTER is an independent project and is not affiliated with Proxmox Server Solutions GmbH. Proxmox is its trademark.
