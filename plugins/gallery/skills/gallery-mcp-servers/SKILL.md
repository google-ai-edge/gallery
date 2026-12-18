---
name: gallery-mcp-servers
description: >-
  Connect StreamableHTTP MCP servers to Google AI Edge Gallery Agent Chat
  (local servers via supergateway + tunnels, cloud servers with custom auth
  headers). Use when adding fetch/Maps or other MCP tools to the on-device
  app—not when looking for a coding-agent MCP server for this repo.
---

# MCP servers in Gallery Agent Chat

Canonical guide: `mcp/README.md`. Gallery is an **MCP client**. This
repository does **not** ship a coding-agent MCP server; do not add `.mcp.json`
for agent hosts unless a server binary is added later.

MCP in Gallery is experimental. Prefer **Gemma-4-E4B** for tool calling. Keep
few tools enabled—on-device context is ~4k–10k tokens.

## Local server (stdio → StreamableHTTP)

Example: official [`fetch`](https://github.com/modelcontextprotocol/servers/tree/main/src/fetch)
MCP server.

```bash
python3 -m venv venv && source venv/bin/activate
pip install mcp-server-fetch
npx -y supergateway --stdio 'mcp-server-fetch' --outputTransport streamableHttp
# listens at http://localhost:8000/mcp
```

Expose HTTPS if the phone is not on the same network as a routable host:

```bash
cloudflared tunnel --url http://localhost:8000
```

In the app: **Agent Chat** → **MCP** → **Add MCP Server** → paste
`https://<tunnel>/mcp` (include the `/mcp` path). Toggle only the tools you
need.

Try: fetch a Play Store / news URL and summarize.

## Cloud server (headers)

Example: Maps Grounding Lite at `https://mapstools.googleapis.com/mcp`
([setup](https://developers.google.com/maps/ai/grounding-lite)).

Add server URL plus header:

- Header name: `X-Goog-Api-Key`
- Header value: your Google Cloud API key

Gallery injects custom headers; full OAuth for remote MCP is not finished yet.

Try prompts that map to `compute_routes` or `search_places`. Disable unrelated
tools if the model struggles.

## Limitations to warn about

- Large official tool schemas can blow the on-device context—enable selectively.
- GPU kernels may distort floats/coordinates on math-heavy tools.
- Follow each server's own docs/safety notes (e.g. fetch SSRF limits).
