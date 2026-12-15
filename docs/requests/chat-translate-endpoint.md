# Chat translation

A click on another player's chat line sends its plain message body to the launcher's Arctic
server at `/v1/translate`. The default is `https://cosmetics.arcticlauncher.com/v1/translate`.
Set `chatTranslateEndpoint` in `arctic.json` to override the complete URL.
The JVM property `-Darctic.translateEndpoint=<url>` takes precedence. Blank uses the Arctic base.

## Contract

`POST /v1/translate` with `Content-Type: application/json; charset=utf-8`

```json
{"text":"hola amigos, ¿cómo estáis?","target":"en"}
```

- `text` contains up to 1,000 characters. The client keeps the sender, click and hover events,
  colors and inline styles locally. Translatable spans travel as plain text separated by
  newlines in one request. Preserve those line breaks when translating. If a provider merges
  spans, the client approximates style boundaries in the result.
- `target` is a language code such as `en`, `de`, `pt`, `zh-CN` or `zh-TW`.
- The client sends an available Arctic player session as an Authorization bearer token only to
  the active Arctic translation route. An anonymous request works with an IP limit.

A successful response has the following shape.

```json
{"text":"hello friends, how are you?","source":"es"}
```

The optional source language may be empty. The client uses it only for the tooltip.
An unchanged translation leaves the original line in place.

Errors use a non-2xx status and `{"error":"short reason"}`. HTTP 429 includes
`Retry-After` in seconds. The client backs off and shows a retry message on the line and button.
HTTP 404 means that the route has yet to ship. The client retries that click directly through
Google and remembers the missing URL for the rest of the game session. Other HTTP errors
do not trigger this fallback.

Wrapping and hovering never request language detection or translation. Each click uses the
session cache before requesting a translation on a background thread. Connect and read timeouts
are five seconds each per request.
