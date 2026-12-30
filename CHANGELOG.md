# Changelog

## 1.1.1

Fixes, on all three platforms together. Nothing an app calls has changed.

### Fixed

- **A connection that died without a word is noticed and replaced.** A phone that changed networks, or
  slept, could be left with a socket that still called itself open: every message failed with `TIMEOUT`,
  and neither replies nor the close arrived until the app called `disconnect()` and `resume()`. The client
  now expects an answer to its pings, sends one beside every message, and opens another connection when
  none comes. A message caught in between is sent again on that one, usually within 11 seconds.
- **The reload after a reconnect is tried until it works.** Failed once, it left out whatever had been said
  while the connection was down.
- **`resume()` no longer trusts a connection it finds open.** One that has been silent for as long as an app
  sleeps is replaced at once, and any other is asked.
- **A conversation that has closed stays closed on screen.** Reading it back to learn whether it can be
  rated could show it as open, and as a person's, while the client was already treating it as over.

## 1.1.0

For apps whose own assistant answers the customer, and that need a person from the team when one is
asked for. Released together with the web and iOS SDKs, from Part 5 of `docs/chat-ui/SPEC.md`.

### Added

- **`handOver(reason, phone)`** asks for a person, both optional. It works where the inbox has **The
  app's own assistant answers here** switched on, and fails with `CnctErrorCode.HANDOVER_UNAVAILABLE`
  elsewhere. `state.canHandOver` says which.
- **`conversation.handover`**, a `CnctChatHandover` with `waiting`, `agentsOnline` and `position`:
  whether anybody is online and where the customer is in line, kept up to date while they wait. CNCT
  says nothing to them, so the words are the app's.
- **`send(text, from = CnctChatAuthor.ASSISTANT)`** marks a line of the app's own assistant. Messages
  carry `from`, and the ready-made screen draws those lines on the team's side.

### Changed

- **A message sent after the conversation has closed is no longer refused.** The client starts a new
  conversation for the same visitor and sends it there, under the same `clientKey`, and `upload` and
  `handOver` start one too. A message carrying files still fails with `CONVERSATION_CLOSED`, because
  files belong to the conversation they were uploaded to.
- **`Closed` is also announced for a close this client missed**: when the session is read back, when the
  next message is refused, or when the visitor has begun the next conversation on another device.
- **`Closed` is announced every time the visitor ends the conversation with `end()`.** It was missed
  whenever the server's answer arrived before the socket's word for it.
- **A chat that closed while the connection was down no longer costs the visitor their session.** The
  server refuses a socket for a closed conversation with the same code as for a dead token; the client
  now reads the session back to tell the two apart.
- A `409` on `send` is thrown as `CONVERSATION_CLOSED`. The error in `state` already said so; the one
  thrown said `CONFLICT`.

Needs nothing new from the server to keep working as 1.0.0 did.

## 1.0.0 — 2026-11-09

Shipped together with the web and iOS SDKs' 1.0.0, from one spec (`docs/chat-ui/SPEC.md`): a
ready-made chat interface a business can brand, Arabic and right-to-left, files both ways, and the
rest of the visitor API. Install pinned to `v1.0.0`; see the README.

**Breaking, from 0.1.0** (which was never tagged): `send(body, clientKey)` is now
`send(body, attachmentIds, replyId, clientKey)` — positional callers passing a client key name it;
`CnctChatConversation` and `CnctChatVisitor` gain fields; `CnctChatEvent` gains `MessageUpdated` and
`Read`, so an exhaustive `when` over it needs the two new branches.

### Headless (`cnct`)

The rest of the visitor API, as CNCT's hosted chat page uses it (Part 1).

- **The inbox** (`boot()`) carries `widget` — the business's brand (`color`, `appearance`, `avatarUrl`,
  `language`, `showBranding`) and chat settings (`allowAttachments`, `allowEndConversation`, `start`,
  `askForRating`) — plus `team` (first names and faces) and `availability` (in or out, when the team
  is back, whether the assistant answers, how fast replies come). Missing sections read as the
  hosted widget's defaults.
- **The full message**: `sender` (`CnctChatSender`: a person's first name and face, or the
  assistant), `flow` (`CnctChatFlow`: words, `buttons`/`list` choices, footer, media, the kind of
  answer it `expects`), `suggestions`, `replyTo` (a quoted earlier message) and `attachments`.
  `CnctChatState` gains `awaiting` (what a flow is waiting for), `suggestions`, `seen` and `isLive`.
- **Files both ways.** `upload(bytes | stream, filename, mimeType, onProgress)` sends one
  file as `multipart/form-data` (part `file`) with real per-file progress, after checking it against
  `CnctAttachmentRules` (10 files, 50 MB, the accepted types; HEIC/HEIF must be converted to JPEG). The
  server's refusals keep its sentence. New codes, the same on every CNCT SDK: `too_many` (the
  eleventh file), `unsupported_type` (before upload, or `415`/`422`) and `attachments_disabled` (`403`,
  `503`); `409` is `conversation_closed` and `413` `too_large`. None clears the session. Uploads and
  downloads have no whole-call deadline.
- `send(body, attachmentIds, replyId, clientKey)`: words, files or both, and the flow choice a visitor
  tapped (`choose(choice)` does it for you). Over the socket and over HTTP alike. `retry` resends the
  same files and choice under the same `clientKey`.
- **Signed-in users**: `identify(CnctChatIdentity(userId, userHash, …))` with the current token, so an
  anonymous chat moves across; the answered token replaces the stored one. A refusal leaves the
  anonymous session as it was. `CnctChatIdentity` never prints its hash.
- `conversations()` and `conversation(id)`; `read()` (once per team reply); `rate(score, comment)`;
  `updateProfile(displayName, phone)`.
- Socket frames `chat.message.updated` (replaced in place, `CnctChatEvent.MessageUpdated`) and
  `chat.read` (`seenAt`, `CnctChatEvent.Read`). `chat.conversation.updated` also takes the flat
  payload the hosted widget reads (`status`, `withPerson`, `assignee`) and patches rather than resets.
  When a conversation closes, the client asks the server whether it can be rated.
- The session start and resume send the device's IANA `timezone`.

### The chat UI (`cnct-ui`)

A third artifact: CNCT's chat, ready-made, in Jetpack Compose (Part 2). Built only on the headless
client's public API.

- `CnctChat(client | publicKey, theme, language, strings, identity, onClose, onEvent)`, and
  `CnctChatActivity.intent(…)` for apps without Compose.
- `CnctChatTheme` with the shared token names (`primary`, `onPrimary`, `background`, `surface`, `text`,
  `textMuted`, `border`, the bubble pairs, `cornerRadius`, `font`, `logo`, `title`, `appearance`,
  `showPoweredBy`), light and dark. What the app passes wins over the console's widget settings,
  which win over the defaults. `onPrimary` follows the server's contrast rule. Does not use or change
  the app's `MaterialTheme`.
- English and Arabic from the shared string table, generated as `values/strings.xml` and
  `values-ar/strings.xml` (`./gradlew :cnct-ui:generateCnctStrings`) with a test that they match it.
  Arabic mirrors the whole screen; every piece of user text takes its own direction; phone numbers,
  emails, addresses and file sizes stay left to right; Latin digits.
- The conversation: grouped bubbles signed with face and first name, system lines, day stamps,
  links, quotes, flow choices (buttons or a list) and suggestions, typing, pending and failed (with
  retry) messages, "Seen", an offline line, the name card for visitors who typed first, "End chat",
  the rating card and "Start a new conversation".
- Files: the photo picker, the camera (through a `FileProvider`) and the document picker — no
  storage permissions. The attach menu's words (`attachPhotos`, `attachCamera`, `attachFiles`) are
  outside the shared table, the same keys and words as the iOS SDK's. Checked before upload, uploaded at once with a progress ring, HEIC/HEIF
  converted to JPEG and photos brought down to 2560 px. Received photos inline (tap for a zoomable
  viewer), other files as cards that open in the phone's own viewer or the share sheet.
- `CnctChatFixture`: the shared fixture conversation on an in-process fake server, for previews,
  tests and a demo with no key. CI renders it with Roborazzi and uploads the PNGs as `screenshots`.

### The release (Parts 3 and 4)

- `version=1.0.0` and `CnctConfig.SDK_VERSION` (a test keeps them equal).
- JitPack builds and serves all three artifacts — `cnct`, `cnct-android`, `cnct-ui` — as
  `com.github.doo-inc.cnct-android-sdk:<artifact>:v1.0.0`; `cnct-ui`'s POM depends on the other two
  at the same coordinates. The release workflow attaches all three.
- The README leads with the chat UI in ten lines, then theming, Arabic and RTL, files, signed-in
  users (with the server-side HMAC example), then the headless API.
- `sample` is the chat UI with switches for language, appearance and the custom theme, and a fixture
  mode that needs no key. The hand-built headless screen it had is gone: `cnct-ui` is that, done
  properly.

## 0.1.0 — never tagged

- The foundation, matching the Flutter and web SDKs at 0.2.0: `Cnct`, `CnctConfig` (production
  `https://app.doo.ooo` by default, path prefixes kept, the socket origin derived), `CnctHosts`,
  `CnctChatPublicKey`, `CnctApiKey` with `CnctKeyMode` (sandbox / production), `CnctModule`,
  `CnctException` with the shared `CnctErrorCode` vocabulary, `CnctTokenStore` with a memory store,
  and `CnctTransport` on OkHttp.
- Plain Kotlin on the JVM (Java 11 bytecode), `explicitApi()`, warnings as errors.
- Credentials redact themselves in `toString()`.
- Query values are encoded strictly, so a `+` in a phone number is not read as a space.
- A response that is not JSON — an HTML login page, a proxy's plain-text error — is
  `bad_response`, even though kotlinx.serialization's tree reader would accept an unquoted word.
- **Bookings and tickets** on a `kaer_sk_` API key: `CnctAgentClient` (or `Cnct().agent(key)`) with
  `catalogue()`, `bookings` (`services`, `people`, `checkAvailability`, `create`, `forCustomer`,
  `reschedule`, `cancel`) and `tickets` (`types`, `type`, `create`, `forCustomer`, `get`, `addTo`),
  plus `call()` / `callOrThrow()` onto any tool the platform adds later. Calls `/api/tools`. A tool
  that declines with `200 {error}` is `tool_refused`; the raw `call()` hands it back instead. Models
  are `@Serializable`, ignore fields they do not know, and carry `sandbox` where the platform does.
- A response that parses but is the wrong shape is `bad_response` rather than a serialization
  exception.
- **Live chat** on an inbox public key: `CnctChatClient` (or `Cnct().chat(key, tokenStore, storageKey,
  scope)`) with `boot`, `start`, `resume`, `send`, `retry`, `typing`, `end`, `downloadAttachment`,
  `attachmentRequest`, `connect`, `disconnect`, `close`; `state` is a `StateFlow<CnctChatState>`,
  `events` a `SharedFlow<CnctChatEvent>`. A reconnect reloads the transcript; every send carries a
  `clientKey`; sends go over the socket when the handshake accepts them and over HTTP otherwise; the
  session token rides on `x-chat-token`; a refused token is cleared. Ticket and booking cards are
  typed, and an unrecognised card degrades to its own body.
- The socket is OkHttp's WebSocket behind `CnctSocketFactory`, so tests and apps can bring their own.
  The client's work runs one piece at a time on the dispatcher of the `CoroutineScope` it is given,
  and cancelling that scope closes it.
- `Cnct().clientFor(credentials)` answers a sealed `CnctClient`.
- **`cnct-android`**, a second artifact: `CnctKeystoreTokenStore` keeps the chat session token in
  `SharedPreferences`, encrypted with an AES-256-GCM key generated in the Android Keystore and bound
  to the entry it was written under. Anything that will not decrypt reads as no session. Below API 23,
  where the Keystore has no AES keys, it keeps the token in memory. Not built on the deprecated
  `androidx.security:security-crypto`.
- **`sample`**, a Compose chat screen on the headless client, configured from `local.properties`.
  Not published.
- README sections for chat, bookings and tickets. Timestamps are `java.time.Instant`, so an app below
  API 26 needs core library desugaring.
