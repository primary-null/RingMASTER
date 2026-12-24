# RingMASTER Engine

The RingMASTER Engine is a small, optional program that runs inside a Linux guest and tells RingMASTER which Bluetooth and Wi-Fi adapters the guest has. It answers over TLS on port 8696. Use it where the QEMU guest agent cannot answer: a container, or an account without guest-agent rights.

- It only reads which radios the guest has, and scans when you ask. It has no shell, runs nothing it is sent, never reads a saved Wi-Fi password, and runs as its own account without root. It answers only local networks and tailnets.
- Install it with one click through the guest agent where that is allowed, by pasting one command that fetches it from RingMASTER over a one-time link, or, for a guest with internet, from this release page, checked by its SHA-256. You pair it by comparing the certificate fingerprint the installer prints and typing its one-time pairing token. Settings > RingMASTER Engine lists the pairings and removes them.
- The Engine is built for Linux on x86_64 and aarch64 by this repository's release workflow and ships inside each RingMASTER package. Remove it from a guest with `sudo sh /usr/local/lib/ringmaster-engine/uninstall.sh`.
- An upgrade keeps the pairing, and goes back to the version that worked if the new one does not start. If you lose the token, run `sudo sh /usr/local/lib/ringmaster-engine/install.sh --new-token` in the guest and pair again.
- On Windows, RingMASTER can also pair with an Engine in one local WSL 2 distribution: Settings > RingMASTER Engine > **Set up WSL Engine…**. It listens on 127.0.0.1 only and needs no Proxmox connection. RingMASTER shows the commands and you run them. Windows stops a distribution seconds after its last terminal closes, so keep one open while you use it.
