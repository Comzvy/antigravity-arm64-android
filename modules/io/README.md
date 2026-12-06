# I/O & Event Bus Subsystem (`modules/io`)

Lightweight publish/subscribe event bus, stream interceptors, and Android/FIFO IPC adapters bridging native OS events with the standalone core runtime.

## Components

| Directory | Key Files | Purpose |
| :--- | :--- | :--- |
| `spec/` | `event_schema.json`, `default_routes.json` | Event envelope JSON schema (`event`, `timestamp`, `source`, `data`) and wildcard route mappings (`core.url.open`, `agent.task.*`, `system.error`, `external.*`). |
| `core_bus/` | `envelope.py`, `subscriber_router.py`, `event_broker.py` | Event validation, wildcard `fnmatch` routing, in-memory callbacks, and timeout-guarded subprocess execution with zombie/FD cleanup. |
| `inputs/` | `fifo_input.py`, `templates/template_input.sh` | Non-blocking FIFO (`O_NONBLOCK`, FUSE-safe redirection off `/storage/`) event listener and custom input template. |
| `interceptors/` | `stream_splitter.py`, `filters/filter_{open_url,task_events,error_alerts}.py` | Queued async `stdout`/`stderr` tee (`queue.Queue`) that intercepts OAuth URLs, task transitions, and panic/fatal errors (ignoring normal `[lse_compat]` boot logs, serialized with `json.dumps`) without blocking the core process. |
| `outputs/` | `notify_tray.sh`, `broadcast_emitter.sh`, `file_sink.py`, `templates/template_output.sh` | Delivers tray notifications (`agy-notify`), external URL broadcasts (`com.agy.ACTION_OPEN_URL`), and append-only `events.jsonl` logs. |
| `tests/` | `test_{envelope,event_broker,fifo_io,stream_splitter}.py`, `run_all.sh` | Unit and integration test suite. |

## Tests

```bash
bash modules/io/tests/run_all.sh
```
