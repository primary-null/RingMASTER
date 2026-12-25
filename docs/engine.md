# RingMASTER Engine

The RingMASTER Engine is a small, optional program for a Proxmox node, a VM or a container. It tells RingMASTER what Proxmox itself does not report:

- **Hardware and performance:** every CPU core, clock speed, temperatures and fans, the activity and response time of each disk, and the traffic of each network port. Which of these appear depends on the system: a container reports only its own numbers, and temperatures need sensors the system can read.
- **Radios (Linux):** which Bluetooth and Wi-Fi adapters the system has, and a scan when you ask for one.

RingMASTER works without it. The numbers Proxmox reports are always shown.

## What it can and cannot do

- It only reads. It has no shell, runs nothing it is sent and never reads a saved Wi-Fi password.
- It runs as its own account, without root or administrator rights. Only installing and removing it needs them.
- It answers over TLS on port 8696, only to local networks and tailnets, and only with its pairing token.
- Measurements stay in memory for up to 24 hours and are never written to the system's disk. They go only to a paired RingMASTER.

## Systems

| System | Processor | Service |
| --- | --- | --- |
| Linux, including Proxmox VE nodes | x86_64, aarch64 | systemd or OpenRC |
| Windows 10 1809, Windows Server 2019 and newer | x86_64 | Windows service |

Other systems, such as macOS, BSD and appliances, are not supported.

## Install and pair

- A VM with the QEMU guest agent can be set up with one click, where your account is allowed to use the agent.
- Anywhere else, paste one command. It fetches the Engine from RingMASTER over a one-time link or, for a system with internet, from the release page. Its SHA-256 is checked before anything runs.
- Pairing compares the certificate fingerprint the installer prints and uses its one-time pairing token. The token is kept in your computer's password safe.
- **Settings > RingMASTER Engine** lists the pairings and removes them.

An upgrade keeps the pairing, and goes back to the version that worked if the new one does not start.

## Remove it, or make a new token

| | Linux | Windows (PowerShell as administrator) |
| --- | --- | --- |
| Remove | `sudo sh /usr/local/lib/ringmaster-engine/uninstall.sh` | `powershell -ExecutionPolicy Bypass -File "$env:ProgramFiles\RingMASTER Engine\uninstall.ps1"` |
| New token | `sudo sh /usr/local/lib/ringmaster-engine/install.sh --new-token` | `powershell -ExecutionPolicy Bypass -File "$env:ProgramFiles\RingMASTER Engine\install.ps1" -NewToken` |

After making a new token, pair again.

## WSL

On Windows, RingMASTER can also pair with an Engine in one local WSL 2 distribution: **Settings > RingMASTER Engine > Set up WSL Engine…**. It listens on 127.0.0.1 only and needs no Proxmox connection. RingMASTER shows the commands and you run them. Windows stops a distribution seconds after its last terminal closes, so keep one open while you use it.
