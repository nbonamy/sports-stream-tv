# Channel support

Sports reads channel listings from FSL, discovers the selected embedded player,
extracts its HLS or DASH configuration, and passes it to the platform player. Support depends
on the configuration format in the page; iframe and CDN hostnames can change.

The code map below names the Kotlin implementation under `android/`. Electron and
mobile share the TypeScript implementation under `packages/core/`.
Platform behavior and additional support details are documented in
[Android playback](../android/docs/player.md) and [Desktop playback](../electron/docs/player.md).

## Diagnose a channel that does not work

1. **Identify the exact selection.** Record the stable channel-page URL and stream
   number. Open that same selection on the provider's website. A channel that also
   fails there may be unavailable at the source; establish a working browser stream
   before treating the failure as missing app support.
2. **Check the listing.** If a channel or stream choice is missing or misnamed,
   compare the provider's listing HTML with `Catalog.kt`, `LiveTv.kt`, or
   `StreamResolver.streamOptions()`. Keep provider names and selections intact.
3. **Run a targeted probe.** From `android/`:

   ```sh
   ./gradlew :core:probe --args="https://freestreams-live1h.pk/tennis-channel/ 1" --console=plain
   ```

   Pass the channel URL and a one-based stream number to check that selection.
   With the number omitted, the probe discovers alternatives and tries them in order.
   For HLS it checks the manifest and samples a media segment. For DASH it checks
   the manifest and reports whether ClearKey is configured. Verify video playback
   on the device or emulator.
4. **Trace the document chain.** Follow the channel page, selected numbered wrapper,
   nested iframes, and final player configuration. Use `PageClient.USER_AGENT` and
   the referring page's URL for each document request. Identify the expression or
   configuration that supplies the manifest URL, including any decoding steps. Separate
   player requests from advertising scripts and unrelated browser errors.
5. **Locate the failing stage.** Use the table below to choose the code to change.
   If a supported configuration is never reached, inspect iframe visibility,
   ranking, lazy-load attributes, and request headers before changing a decoder.

| Evidence | Check |
| --- | --- |
| Listing or stream option is missing | Provider HTML and listing/numbered-link parsing |
| Final player page is never reached | Iframe extraction/ranking, dynamically constructed embeds, destination policy, redirects |
| Player page loads but no manifest URL is extracted | Supported configuration shapes, encoding, and rotating identifiers |
| Playlist, key, or segment returns an HTTP error | Fresh URL, full User-Agent, Referer, Origin, expiry, and provider availability |
| HTTP media probe succeeds but Android playback fails | Media3 error code, Android parser behavior, selected tracks/codecs, and device clock |
| Playback starts and later fails | Signed URL expiry, renewal, network interruption, and bounded recovery |

Keep captured HTML and player configurations outside the repo. Use synthetic URLs
and tokens in fixtures. Diagnostics may include hosts, HTTP status codes, and
exception classes; redact signed URLs, query tokens, cookies, and credentials.

## Add or repair support

1. **Create a failing cross-platform regression.** Add playlist extraction shapes to
   [`contracts/streams/playlist-cases.json`](../contracts/streams/playlist-cases.json);
   both cores execute those exact inputs and expectations. For traversal, selection,
   and request behavior, intercept `PageClient` as in
   [SourceTests.kt](../android/core/src/test/kotlin/fr/bonamy/sports/core/SourceTests.kt)
   and mirror the same sanitized page chain in `packages/core/tests/provider.test.ts`.
   Assert request order and headers, and confirm both cores fail before the fix.
   Media-envelope cases belong in
   [`contracts/streams/media-cases.json`](../contracts/streams/media-cases.json),
   with synthetic input bytes and the exact decoded output shared by both engines.
   [`contracts/streams/session-case.json`](../contracts/streams/session-case.json)
   covers dynamic embed construction, session registration, request headers, and
   renewal expiry, including rejected and incomplete session responses.
2. **Change the narrowest component.** Reuse a decoder when the format is already
   supported. Adjust iframe discovery for a missing HTML shape. For a dynamically
   constructed iframe, derive its URL only after inspecting its construction.
   Put substantial decoding logic in a pure parser; validate types, sizes, and the
   resulting URL, and return null for unknown or malformed data. Parse data without
   evaluating arbitrary provider JavaScript.
3. **Cover the real variations.** Include malformed encoding, invalid URLs, changed
   identifiers, and unsupported expressions. A stream-2 fixture must prove that
   stream 1 was not selected instead. Keep fullscreen and visibility metadata faithful
   to the source HTML. Follow [PlayerDiscoveryTests.kt](../android/core/src/test/kotlin/fr/bonamy/sports/core/PlayerDiscoveryTests.kt)
   for renamed domains, iframe ranking, destination checks, and traversal bounds.
4. **Run the parity and affected-platform checks.** `make stream-check` runs the shared
   stream contract through both cores. Use `make check` from `android/` for core
   and Android tests, lint, and the debug build; use `npm run check` from `electron/`
   for TypeScript checks, tests, and the production build.
   Check parser behavior on Android when regex or decoding changes: desktop Java
   and Android use different regex implementations. Escape literal braces and
   brackets explicitly, including closing delimiters. A swallowed regex-construction
   exception can look like an unsupported player.
5. **Verify fresh provider data.** Re-fetch the selected page with the updated code.
   Follow master playlists to a media playlist and fetch media bytes with the resolved
   headers. A valid `#EXTM3U` alone is insufficient. The probe samples MPEG-TS sync;
   other HLS segment containers require an appropriate check.
6. **Verify native playback when device testing is authorized.** Exercise the exact
   channel and stream. Report separately which local checks, native playback,
   sustained playback, and URL renewal were verified. HTTP success alone does not
   establish that the TV can decode and render the stream.

## Architecture and request flow

Catalogs use the provider's dated competition sections. A `24/7 Channels` heading
ends the timed fixture list; timed rows below it are ignored until a new competition
heading. Within a competition table, a clock jump backwards by more than 12 hours
advances the source date by one day. Explicit row timestamps take precedence.
American matchup cards use the innermost `.teamz` element for the title; nested
layout wrappers do not create extra events or add kickoff times to titles.
The shared [`nhl-schedule.json`](../contracts/streams/nhl-schedule.json) fixture
checks schedule routing, nested titles, times, and broadcast labels in both engines.

MLB matchup listings preserve the provider's Home and Away links, including links
to its sibling domains. The first team/logo is Away and the second is Home. When
both feeds are available, all platforms show broadcast cards with the team names
and logos; other channel lists retain their standard layout. Listing a feed does
not imply that its embedded player format is supported.

Core files are under `android/core/src/main/kotlin/fr/bonamy/sports/core/`;
Android files are under `android/app/src/main/java/fr/bonamy/sports/`.

| Component | Responsibility |
| --- | --- |
| `Catalog.kt`, `LiveTv.kt` | Provider listings, channel names, stable channel-page URLs |
| `StreamResolver.streams()` | Discover numbered alternatives without resolving signed media URLs |
| `PlayerPageParser.nextPages()`, `PlayerEmbeds.kt` | Rank iframe candidates and derive supported dynamic embeds |
| `PlayerPageParser.playlist()` | Extract supported configurations and validate HTTPS `.m3u8` URLs |
| `IndexedPlaylistParser.kt`, `BarecropConfigParser.kt` | Decode individual encoded configuration formats |
| `StreamResolver.resolve()` / `walk()` | Traverse the selected embed chain, check the manifest, return `ResolvedStream` |
| `PageClient.kt`, `PlayerDestination.kt` | Cancellable HTTP, request/size limits, public HTTPS destination policy |
| `MainActivity.kt` | Media3 configuration, selection, lifecycle, renewal, recovery |
| `PlayerChrome.kt`, `LivePlayback.kt`, `RetainedVideoFrame.kt` | Player UI, live seeking, retained frame during reconnection |

`nextPages()` follows iframe candidates and never numbered alternative links.
Only stream discovery reads those links, keeping the user's playback selection stable.
Fullscreen frames and player-related metadata rank ahead of generic visible frames.
Hidden/tiny frames and frames explicitly marked as advertising, tracking, or chat
are excluded. An unmarked unrelated frame may still require a bounded read.
Traversal limits candidates per document, visited documents, depth, and total time.

`getPlayerPage()` accepts public HTTPS destinations, rejects credentials and local
addresses, checks DNS results, and disallows HTTPS-to-HTTP redirects. It covers
resolver document and manifest requests. Media3 uses its own data source for playback.
Preserve destination checks, cancellation, traversal limits, and ad filtering when
extending discovery.

### Request headers and expiry

Document requests use the parent page as Referer. Resolved media requests use the
final player's origin as Origin, its root URL as Referer, and the shared User-Agent.
`ResolvedStream.headers` must reach Media3's data-source factory so playlists,
encryption keys, and segments share that context. If another header or a full-page
Referer is required, establish it with a request comparison and regression fixture.

Use the app's complete User-Agent when probing. A minimal browser-like string can
produce different provider responses. Inspection scripts may require cookies or a
full-page Referer even when playback configuration is already present in the HTML;
establish playback requirements independently from inspection requirements.

Store stable channel-page URLs and resolve media URLs afresh. The resolver reads
an `expires` query parameter, or an `e` timestamp paired with an `st`
signature, and the app schedules renewal from it. Additional
expiry formats need explicit parsing and fixtures. Preserve coroutine cancellation
so a previous channel's resolution cannot replace the current selection.

### Session-based players

`session-player.ts` and `SessionPlayer.kt` recognize the embed script's data
attributes and literal `siteConfig` JSON, then construct its player iframe URL.
They interpret the known base64/character-array URL bindings and register the
published session with its CSRF header. Only a successful response with a device
ID and valid expiry permits the manifest request. The registered device ID is
applied to the media URL, and `valid_until` feeds the existing renewal mechanism.
These manifests may use a `.ts` path; their response must still contain `#EXTM3U`.
All derived destinations retain the public HTTPS and DNS checks.

Literal array getters such as `file: currentSource()` are supported when the
function only returns a declared array at a declared initial integer index.
The app uses that initial entry and does not execute the website's automatic
fallback logic or switch the user's numbered stream.

### Binary player responses

For the portal player, both cores submit the selected embed route as a bounded
binary request. They authenticate and decode the returned playlist URL using
the response key, then validate the HLS manifest. The shared
[`portal-player-case.json`](../contracts/streams/portal-player-case.json) fixture
covers the request bytes, response decoding, and media headers.

### Image-wrapped video segments

Some players bind `file` to a literal URL variable and deliver MPEG-TS segments
inside PNG pixel data. The `TIKTIKPX` envelope contains a length-prefixed gzip payload
in the image's RGB bytes. Both engines reconstruct 8-bit, non-interlaced RGB/RGBA
PNG rows, decompress the payload, and validate MPEG-TS packet boundaries before
passing bytes to the player. Image rendering APIs are unsuitable because they can
change the encoded colors. Ordinary media passes through unchanged.

`media-segments.ts` runs inside the shared playback session for Electron and mobile.
Android's `SegmentDataSource` wraps Media3 media requests and delegates decoding to
`MediaSegments.kt`; manifests and keys retain the normal data source. Encoded input,
expanded pixels, and decoded segments are bounded to 32 MiB. Unknown envelopes,
malformed data, unsupported PNG layouts, and oversized expansions fail explicitly.

Some HLS sources wrap MPEG-TS packets in a one-pixel lossless WebP container. Both
cores verify the wrapper sizes and packet boundaries before passing the payload to
the player.

### Playback contract

All platforms start stream 1 while discovering alternatives and preserve the selected
channel and stream. Playback interruptions retry after 3, 6, and 9 seconds; a stream
must play continuously for 30 seconds before that retry budget resets. Signed-URL
renewal keeps a paused stream paused. An ended stream goes to Retry. Reconnecting and
errors retain the last video frame under a translucent overlay when one exists.

## Supported configuration formats

These shapes determine decoder support. Provider names are examples of those shapes,
not an allowlist or a guarantee that every stream on a domain works.

| Format | Recognition and extraction |
| --- | --- |
| Direct HLS value | Quoted `source`, `file`, `src`, or `streamUrl`; unescape slashes/entities and validate HTTPS with a `.m3u8` path. A tokenized `streamUrl` can declare its lifetime with `tokenExpiresIn` in the channel configuration. |
| Literal source variable | `source: variableName` plus its literal `var`/`let`/`const` URL declaration. Require both; an unused URL or executable concatenation is insufficient. Used by la18hd/Win Sports. |
| Indexed literal array | `source`, `file`, or `src` selects one exact index from a declared JSON string array. Require a literal index and use only that entry; never try alternatives. Used by in-stream/Giants. |
| Joined string arrays | Inspected `return([...].join("") + ...)` expression. Supported suffixes are declared string-array joins and a named DOM element's contents. Reject unknown expressions. |
| Indexed character encoding | `IndexedPlaylistParser` reads shuffled `[index, base64]` pairs. Decode each value, keep its numeric character code, subtract the sum of two literal-return constants, then reconstruct by index. Validate the sort/decoding/source operations; reject duplicate indices and invalid characters. Used by stream-xhd/DirecTV. |
| `_econfig` envelope | `BarecropConfigParser` reads `window._econfig`: outer base64 → four equal pieces → remove character at index 3 of each → base64-decode each → place at destinations `[2, 0, 3, 1]` → concatenate → base64-decode → JSON. Prefer nonblank `stream_url_nop2p`, otherwise `stream_url`; ignore advertising and P2P settings. Used by barecrop, traitaunt, and assetrage. |
| Dynamic iframe | An `igniteandship.com/wiki.js` script and restricted `fid` determine `https://igniteandship.com/wiki.php?player=desktop&live=…`. Derive the URL without executing the script. |

Encoded players can rotate array and function names between requests. Capture names
from the decoding expression and match their declarations. Bind the parser to the
recognized operations instead of an identifier from one response.

Nested wrapper chains need no special host entries. For example, quellefrappe →
traitaunt and dlive → assetrage lead to the same `_econfig` decoder. Derive media
headers from the final player's URL, regardless of the wrapper's domain.

## Shared TypeScript implementation

Electron and mobile share `packages/core/src/`: `catalog.ts` parses listings,
`resolver.ts` discovers alternatives and resolves the selected chain, `decoders.ts`
recognizes player formats, and `service.ts` owns cancellable playback sessions.
`transport.ts` defines the supplied HTTP interface. Shared regression fixtures live
in `packages/core/tests/`; add decoder fixes there once for both applications.

`packages/ui/src/Player.vue` and `media-loader.ts` handle HLS.js playback and recovery.
Platform details are in [Desktop playback](../electron/docs/player.md) and
[Mobile playback](../mobile/docs/player.md). Android TV retains its Kotlin implementation.
