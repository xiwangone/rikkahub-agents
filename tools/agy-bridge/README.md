# agy LAN bridge

Host-side bridge for the direct channel. The agent runs unmodified on this
host; the bridge only relays its standard streams after token authentication.

```bash
AGY_BRIDGE_TOKEN='<long random token>' python3 agy_bridge.py --bind <tailnet-or-LAN-ip> --port 8765
```

- Bind only to a private or tailnet address. The app refuses public targets.
- Put the same token in the app credential vault and reference its name in
  the agy binding settings; the token itself is never stored in settings.
- Only fixed agent commands are accepted (`--version`, `login --status`,
  `login --no-browser`, `acp --login`, `acp`, `acp --process-per-session`, `pwd`); arbitrary shell is refused.
- Closing the connection ends the agent process for that connection.
