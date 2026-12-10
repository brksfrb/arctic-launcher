# Server request: chat translation endpoint

The in-game chat translator (Chat → Chat translator) calls a `TranslationService`
(`mod/core/.../feature/TranslationService.java`). Until this route exists, the client asks
Google's keyless web endpoint directly. Once the server ships it, point the client at it by
setting `chatTranslateEndpoint` in `arctic.json` (or `-Darctic.translateEndpoint=<url>`) to the
route's URL. The default can move to the server later.

## Contract

`POST /v1/translate`, `Content-Type: application/json; charset=utf-8`

```json
{"text": "hola amigos, ¿cómo estáis?", "target": "en"}
```

- `text`: one chat message body, at most 1000 characters. The client has already stripped
  `§` formatting codes and the sender prefix (`<Steve> `, `[VIP] Steve: `).
- `target`: a Google-style language code (`en`, `de`, `zh-CN`, `zh-TW`, `pt`, …).

Success (HTTP 2xx):

```json
{"text": "hello friends, how are you?", "source": "es"}
```

- `source`: the detected language of the original, or `""` when it isn't known. When
  `source` equals `target`, the client shows "Already in your language" and leaves the line alone.

Failure (any non-2xx): `{"error": "<short reason>"}`. The client shows the reason in a notice and
on the button's tooltip, and the player can click again to retry.

## Client behaviour the server can count on

- One request per click (the same body and target are cached for the session), never automatic.
- 5 s connect and 5 s read timeout. Requests run on a background thread, never the game's.
- No account token is sent yet. Add auth and rate limits on the server side as needed.
