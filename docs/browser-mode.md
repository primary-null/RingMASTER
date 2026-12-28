# Browser mode

- Start RingMASTER with `--web` to use it in a browser on your computer. Each login link works once; press Enter in the terminal (or New link in Settings) for another. A fixed `RINGMASTER_WEB_KEY` of 24 or more characters can be reused and is never printed. Sessions end after 30 minutes idle or 12 hours, and the page has a Sign out button.
- To serve a network address, add `--allow-remote` and TLS: either `--tls-keystore`, or `--public-origin` with the `https://` address of a reverse proxy or tunnel that terminates TLS in front of RingMASTER. `--bind 0.0.0.0` and `--bind ::` are accepted only with `--public-origin`.
- Tools that act on the computer running RingMASTER (JSON plug-ins, iperf's server and custom-path modes, VPN changes) stay read-only in the browser unless you pass `--allow-host-actions`. On a listener other computers can reach (a network bind or `--public-origin`), RingMASTER refuses to start with `--allow-host-actions` unless you also pass `--allow-remote-host-actions`, because every signed-in browser can then run programs on your computer.

- The browser must be Chrome or Edge 103, Firefox 113, Safari 16.4, or later.
