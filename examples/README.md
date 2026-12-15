# Graffiti Independent Client API & Examples

Graffiti exposes a local HTTP + WebSocket API that lets independent processes (written in any language) inspect identities/peers, send messages or files by key, and subscribe to topic-filtered real-time events.

## 1. Starting Graffiti for API Clients

Pass `--port` for a fixed localhost API port (or omit for ephemeral `0`), `--api-token` for a static bearer token, and `--headless` when running without a GUI window:

```bash
java --enable-native-access=ALL-UNNAMED -jar graffiti.jar \
  --dir ./graffiti-data \
  --port 8765 \
  --api-token my-secret-token \
  --headless
```

On startup, Graffiti writes `<dir>/api.json` (and deletes it on clean shutdown):

```json
{
  "port": 8765,
  "url": "http://localhost:8765",
  "wsUrl": "ws://localhost:8765/api/events",
  "token": "my-secret-token",
  "pid": 12345
}
```

Clients authenticate using either `Authorization: Bearer <token>` or `X-Auth-Token: <token>`.

---

## 2. Key HTTP Endpoints

| Method & Path | Purpose |
| --- | --- |
| `GET /api/identities` | List local identities (`name`, `key`, `peerKey`, `persistent`, `ignored`) |
| `POST /api/identity/create` | Create an identity (`{"persistent": true}`), returns `name`, `key`, `peerKey` |
| `GET /api/peers` | List known peers (`name`, `key`) |
| `POST /api/message/send/text?identityKey=...&peerKey=...` | Send UTF-8 text body |
| `POST /api/message/send/file?identityKey=...&peerKey=...&file=...` | Send raw file body (supports 0-byte bodies) |
| `GET /api/messages` | List messages; optional query params: `recipient` (or `topic`), `author`, `since`, `hasContent=true`, `includeMeta=true`, `limit` |
| `GET /api/message/meta?key=...` | Fetch decrypted metadata for a message |
| `GET /api/content?key=...` | Download decrypted message payload |

---

## 3. Real-Time Topic Events (`ws://.../api/events`)

Connect via WebSocket with `Authorization: Bearer <token>`:

```text
ws://localhost:8765/api/events?topics=<identityKey1>,<identityKey2>&includeLocal=true&includeMetaOnly=false
```

- Use `topics=*` to subscribe to all local identities.
- Set `includeLocal=false` to ignore messages sent by the local node itself.
- Send JSON control frames after connecting:
  - `{"action": "subscribe", "topics": ["<key>"], "replace": false, "includeLocal": true}`
  - `{"action": "unsubscribe", "topics": ["<key>"]}`
  - `{"action": "list_subscriptions"}`
  - `{"action": "ping"}` -> replies with `{"event": "pong", "ts": ...}`
- Incoming message events look like:

```json
{
  "event": "message_received",
  "key": "...",
  "author": "SilverWolf",
  "authorKey": "...",
  "recipient": "AmberFox",
  "recipientKey": "...",
  "name": "notes.txt",
  "size": 1234,
  "type": "txt",
  "created": 1734150000000,
  "fileTime": 1734150000000,
  "hasContent": true,
  "ignored": false,
  "local": false
}
```

---

## 4. Running the Zero-Dependency Node.js Examples

Requires Node.js 22+ (uses built-in `fetch` and `WebSocket`, no `npm install` needed).

1. Start Graffiti headless (above) in `./graffiti-data`.
2. Create a test topic identity (or pass `--create-test-id` to `folder-sender.mjs` and copy the printed `key`):
   ```bash
   node folder-sender.mjs --dir ./graffiti-data --watch ./inbox --create-test-id
   ```
3. Start the receiver in another terminal using the printed identity `key` (or `*` for all local identities):
   ```bash
   node folder-receiver.mjs --dir ./graffiti-data --topic <topicIdentityKey> --out ./outbox --catch-up
   ```
4. Drop files into `./inbox` — `folder-sender.mjs` uploads them to Graffiti, and `folder-receiver.mjs` receives `/api/events`, downloads each payload, writes it to `./outbox`, and prints byte size, SHA-256 digest, and running totals.

---

## 5. Portable Zero-Dependency Kotlin Client (JVM & Android)

A single-file, zero-external-dependency Kotlin client lives at [`src/main/kotlin/r3/graffiti/client/GraffitiClient.kt`](../src/main/kotlin/r3/graffiti/client/GraffitiClient.kt) (`package r3.graffiti.client`). It uses only standard `java.*` (`HttpURLConnection`, `Socket`/`SSLSocketFactory`) and `kotlin.*` APIs—no `java.net.http.*`, `r3.*`, `org.json.*`, or Android-only imports—so you can either use it directly from `GraffitiCore` or copy-paste the single file into any standalone JVM or Android project.

```kotlin
import r3.graffiti.client.GraffitiClient
import r3.graffiti.client.GraffitiEvent

// Discover from <dir>/api.json (or use GraffitiClient(url, token) / GraffitiClient.fromEnv())
val client = GraffitiClient.fromDir("./graffiti-data")

val sender = client.createIdentity(persistent = true)
val sub = client.subscribeEvents(topics = listOf(sender.key)) { event ->
    if (event is GraffitiEvent.MessageReceived && event.hasContent) {
        val content = client.downloadContent(event.key)
        println("Received ${event.name} (${content.bytes.size} bytes)")
    }
}

client.sendText(sender.key, sender.peerKey, "Hello from Kotlin!")
```

> **Android note:** Call `GraffitiClient` HTTP methods off the main thread and ensure cleartext `localhost` traffic is permitted in `network_security_config.xml`.
