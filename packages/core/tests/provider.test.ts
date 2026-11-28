import { test } from "vitest";
import assert from "node:assert/strict";
import { readFileSync } from "node:fs";
import { decodePortalMedia } from "../src/portal-player";
import { barecrop, indexed, playlist } from "../src/decoders";
import { nextPages, streamOptions, resolve, discover } from "../src/resolver";
import { destination, publicAddress } from "../src/destination";
import { getEvents, parseCatalog, parseCountries } from "../src/catalog";
import { sports, channelsFor, countdown, section } from "../src/model";
import { PROVIDER_BASE, USER_AGENT } from "../src/provider";

test("HLS config supplies a relative expiry for its selected manifest", async () => {
  const fixture = JSON.parse(readFileSync(new URL("../../../contracts/streams/relative-expiry-case.json", import.meta.url), "utf8"));
  const { pageUrl, manifestUrl, html, lifetimeSeconds } = fixture;
  const requests: string[] = [];
  const started = Date.now();
  const stream = await resolve({ label: "Stream 1", url: pageUrl }, undefined, async (url, headers) => {
    requests.push(url);
    if (url === pageUrl) return { url, body: html };
    assert.equal(url, manifestUrl);
    assert.equal(headers.Referer, "https://player.test/");
    assert.equal(headers.Origin, "https://player.test");
    return { url, body: "#EXTM3U\n#EXTINF:6,\nsegment.ts" };
  });
  const lifetime = lifetimeSeconds * 1000;
  assert.ok(stream.expiresAt && stream.expiresAt >= started + lifetime && stream.expiresAt <= Date.now() + lifetime);
  assert.deepEqual(requests, [pageUrl, manifestUrl]);
});

type PlaylistContract = {
  version: number;
  cases: { name: string; html: string; expectedUrl: string | null }[];
};

const playlistContract = JSON.parse(
  readFileSync(
    new URL("../../../contracts/streams/playlist-cases.json", import.meta.url),
    "utf8",
  ),
) as PlaylistContract;

const media = "https://cdn.example.test/live/channel.m3u8?expires=2000000000";

test("form player posts the selected payload and resolves DASH ClearKey data", async () => {
  const fixture = JSON.parse(readFileSync(new URL("../../../contracts/streams/form-player-case.json", import.meta.url), "utf8"));
  const calls: { url: string; headers: Record<string, string>; options?: unknown }[] = [];
  const result = await resolve({ label: "Stream 2", url: fixture.selectedUrl }, undefined,
    async (url, headers = {}, _signal, ...extra: unknown[]) => {
      calls.push({ url, headers, options: extra[0] });
      assert.ok(fixture.pages[url], "Unexpected request");
      return { url, body: fixture.pages[url] };
    });
  assert.deepEqual(calls.map(c => c.url), fixture.expectedRequests);
  assert.deepEqual(calls[2].options, { method: "POST", body: new URLSearchParams({ payload: btoa(JSON.stringify(fixture.payload)) }).toString() });
  assert.equal(calls[2].headers.Referer, "https://wrapper.test/");
  assert.equal(calls[2].headers.Origin, "https://wrapper.test");
  assert.equal(calls[2].headers["Content-Type"], "application/x-www-form-urlencoded");
  assert.deepEqual(result, { url: fixture.expectedRequests[3], headers: { Referer: "https://player.test/", Origin: "https://player.test", "User-Agent": USER_AGENT }, expiresAt: null, format: "dash", clearKeys: fixture.expectedKeys });
});

test("form player rejects unsafe, changed, and incomplete shared cases", async () => {
  const fixture = JSON.parse(readFileSync(new URL("../../../contracts/streams/form-player-case.json", import.meta.url), "utf8"));
  for (const rejection of fixture.rejections) {
    const pages = { ...fixture.pages };
    const changed = fixture.expectedRequests[rejection.pageIndex];
    pages[changed] = pages[changed].replace(rejection.find, rejection.replacement);
    const calls: string[] = [];
    await assert.rejects(resolve({ label: "Stream 2", url: fixture.selectedUrl }, undefined, async url => {
      calls.push(url);
      assert.ok(pages[url], "Unexpected request");
      return { url, body: pages[url] };
    }), /Stream unavailable/, rejection.name);
    assert.deepEqual(calls, fixture.expectedRequests.slice(0, rejection.requestCount), rejection.name);
  }
});

test("Canal stream 1 retries only its published same-media CDN mirror", async () => {
  const fixtures = JSON.parse(readFileSync(new URL("../../../contracts/streams/mirror-cases.json", import.meta.url), "utf8"));
  for (const fixture of fixtures.cases) {
    const selected = "https://wrapper.test/stream-one";
    const player = "https://player.test/channel";
    const calls: string[] = [];
    const result = resolve({ label: "Stream 1", url: selected }, undefined, async (url, headers = {}) => {
      calls.push(url);
      if (url === selected) return { url, body: `<a href="/stream-two">Stream 2</a><iframe src="${player}"></iframe>` };
      if (url === player) return { url, body: fixture.html };
      assert.equal(headers.Referer, "https://player.test/");
      assert.equal(headers.Origin, "https://player.test");
      if (url === fixture.expected[0]) throw new Error("Connection timed out");
      assert.equal(url, fixture.expected[1], "Unexpected mirror request");
      return { url, body: "#EXTM3U\n#EXTINF:6,\nsegment.ts" };
    });
    if (fixture.expected.length > 1) {
      const stream = await result;
      assert.equal(stream.url, fixture.expected[1]);
      assert.equal(stream.expiresAt, fixture.expiry ?? null);
    }
    else await assert.rejects(result, /Stream unavailable/);
    assert.deepEqual(calls, [selected, player, ...fixture.expected], fixture.name);
  }
});

test("shared playlist extraction contract", () => {
  assert.equal(playlistContract.version, 1);
  assert.ok(playlistContract.cases.length > 0);
  for (const fixture of playlistContract.cases)
    assert.equal(playlist(fixture.html), fixture.expectedUrl, fixture.name);
});

function envelope(value: unknown) {
  let json = JSON.stringify(value);
  while (Buffer.from(json).toString("base64").length % 4) json += " ";
  const data = Buffer.from(json).toString("base64");
  const size = data.length / 4;
  const pieces = [2, 0, 3, 1].map((i) => {
    const encoded = Buffer.from(data.slice(i * size, (i + 1) * size)).toString(
      "base64",
    );
    return encoded.slice(0, 3) + "x" + encoded.slice(3);
  });
  return `window._econfig = "${Buffer.from(pieces.join("")).toString("base64")}";`;
}
function indexedHtml(name = "rotatingData", url = media) {
  const pairs = [...url]
    .map((c, i) => [
      i,
      Buffer.from(`x${c.charCodeAt(0) + 21}x`).toString("base64"),
    ])
    .reverse();
  return `var ${name}=${JSON.stringify(pairs)}; function alpha(){return 9;} function beta(){return 12;} var k=alpha()+beta();
${name}.sort((a,b) => a[0]-b[0]); ${name}.forEach(e => {let v=e[1];playbackURL += String.fromCharCode(parseInt(atob(v).replace(/\u005cD/g, '')) - k)}); new Clappr.Player({source: playbackURL,});`;
}
test("econfig prefers native URL and rejects broken envelopes", () => {
  assert.equal(
    barecrop(
      envelope({
        stream_url: "https://peer.example.test/p2p.m3u8",
        stream_url_nop2p: media,
      }),
    ),
    media,
  );
  assert.equal(
    barecrop(envelope({ stream_url: media, stream_url_nop2p: " " })),
    media,
  );
  assert.equal(barecrop('window._econfig="AAAA"'), null);
  assert.equal(
    playlist(envelope({ stream_url: "http://localhost/a.m3u8" })),
    null,
  );
});
test("indexed format survives rotating identifiers but rejects changed operations", () => {
  for (const name of ["dataOne", "anotherName123", "data_$42"])
    assert.equal(indexed(indexedHtml(name)), media);
  assert.equal(indexed(indexedHtml().replace("a[0]-b[0]", "b[0]-a[0]")), null);
  assert.equal(
    indexed(indexedHtml().replace("source: playbackURL", "source: other")),
    null,
  );
  assert.equal(
    indexed(indexedHtml().replace("return 12;", "return random();")),
    null,
  );
});
test("literal and joined configs parse data without evaluating expressions", () => {
  assert.equal(
    playlist(
      `var playbackURL = '${media}'; new Clappr.Player({source: playbackURL,});`,
    ),
    media,
  );
  assert.equal(
    playlist(
      `var playbackURL = '${media}' + evil(); new Clappr.Player({source: playbackURL,});`,
    ),
    null,
  );
  assert.equal(
    playlist(
      `return (["https://cdn.example.test/", "live/channel.m3u8"].join("") + tail.join("")); var tail=["?expires=2000000000"];`,
    ),
    media,
  );
  assert.equal(
    playlist('return (["https://cdn.example.test/a.m3u8"].join("") + evil());'),
    null,
  );
  assert.equal(
    playlist(
      `<div id="token">?expires=2000000000</div><script>return (["https://cdn.example.test/live/channel.m3u8"].join("") + document.getElementById('token').innerHTML);</script>`,
    ),
    media,
  );
});
test("discovery ranks player evidence and excludes hidden ads, without a host list", () => {
  const candidates = nextPages(
    `<iframe src="https://other.test/frame"></iframe><aside class="advert"><iframe allowfullscreen src="https://ads.test/video"></iframe></aside><iframe hidden src="https://hidden.test/frame"></iframe><iframe width="1" src="https://pixel.test/frame"></iframe><iframe allowfullscreen data-src="https://new-host.test/player"></iframe>`,
    PROVIDER_BASE,
  );
  assert.deepEqual(candidates, [
    "https://new-host.test/player",
    "https://other.test/frame",
  ]);
  assert.deepEqual(
    nextPages(
      '<script src="https://igniteandship.com/wiki.js"></script><script>fid="tennis_1"</script>',
      PROVIDER_BASE,
    ),
    ["https://igniteandship.com/wiki.php?player=desktop&live=tennis_1"],
  );
  assert.deepEqual(
    nextPages(
      '<script src="https://igniteandship.com/wiki.js?v=2"></script><script>fid="tennis_1"</script>',
      PROVIDER_BASE,
    ),
    ["https://igniteandship.com/wiki.php?player=desktop&live=tennis_1"],
  );
  assert.deepEqual(
    nextPages(
      '<script src="https://user:pw@igniteandship.com/wiki.js"></script><script>fid="tennis_1"</script>',
      PROVIDER_BASE,
    ),
    [],
  );
  assert.deepEqual(
    nextPages('<iframe src="https:///wiki.php"></iframe>', PROVIDER_BASE),
    [],
  );
});
test("stream options are numbered, ordered, same-host, and distinct", () => {
  assert.deepEqual(
    streamOptions(
      '<a href="/s2">Stream 2</a><a href="/s1">STREAM #1</a><a href="/s2">Stream 2</a><a href="https://ad.test/">Stream 3</a>',
      PROVIDER_BASE,
    ).map((l) => l.url),
    [PROVIDER_BASE + "s1", PROVIDER_BASE + "s2"],
  );
});
test("selected stream 2 resolves only its embeds, preserving final-player headers", async () => {
  const selected = PROVIDER_BASE + "s2";
  const player = "https://rotating-host.test/embed";
  const calls: { url: string; headers: Record<string, string> }[] = [];
  const client = async (url: string, headers: Record<string, string> = {}) => {
    calls.push({ url, headers });
    const bodies: Record<string, string> = {
      [selected]: `<a href="/s1">Stream 1</a><a href="/s2">Stream 2</a><iframe src="${player}" allowfullscreen></iframe>`,
      [player]: envelope({ stream_url_nop2p: media }),
      [media]: "#EXTM3U\n#EXTINF:8,\nchunk.ts",
    };
    if (!bodies[url]) throw new Error("Unexpected request");
    return { url, body: bodies[url] };
  };
  const result = await resolve(
    { label: "Stream 2", url: selected },
    undefined,
    client,
  );
  assert.deepEqual(
    calls.map((c) => c.url),
    [selected, player, media],
  );
  assert.deepEqual(result.headers, {
    Origin: "https://rotating-host.test",
    Referer: "https://rotating-host.test/",
    "User-Agent": USER_AGENT,
  });
  assert.equal(calls[1].headers.Referer, selected);
  assert.deepEqual(calls[2].headers, result.headers);
  assert.equal(result.expiresAt, 2000000000000);
});
test("Win Sports resolves the literal playback variable through its selected embed", async () => {
  const channel = PROVIDER_BASE + "winsports/";
  const player = "https://la18hd.su/vivo/canales.php?stream=win";
  const selectedMedia = "https://media.test/live/win.m3u8";
  const calls: { url: string; headers: Record<string, string> }[] = [];
  const bodies: Record<string, string> = {
    [channel]: `<iframe src="${player}"></iframe><iframe src="https://ads.test/ad"></iframe>`,
    [player]: `var playbackURL = "${selectedMedia}"; new Clappr.Player({source: playbackURL});`,
    [selectedMedia]: "#EXTM3U\n#EXTINF:6,\nsegment.ts",
  };
  const result = await resolve(
    { label: "Stream 1", url: channel },
    undefined,
    async (url, headers = {}) => {
      calls.push({ url, headers });
      assert.ok(bodies[url], "Unexpected request");
      return { url, body: bodies[url] };
    },
  );
  assert.deepEqual(
    calls.map((call) => call.url),
    [channel, player, selectedMedia],
  );
  assert.equal(calls[1].headers.Referer, channel);
  assert.deepEqual(result.headers, {
    Referer: "https://la18hd.su/",
    Origin: "https://la18hd.su",
    "User-Agent": USER_AGENT,
  });
});
test("DirecTV resolves its indexed player without executing the script", async () => {
  const channel = PROVIDER_BASE + "directv-sports/";
  const player = "https://stream-xhd.com/live2.php?channel=directv";
  const selectedMedia =
    "https://media.test/live/directv.m3u8?expires=1999999999";
  const calls: string[] = [];
  const bodies: Record<string, string> = {
    [channel]: `<iframe src="${player}"></iframe>`,
    [player]: indexedHtml("rotated_$42", selectedMedia),
    [selectedMedia]: "#EXTM3U\n#EXTINF:6,\nsegment.ts",
  };
  const result = await resolve(
    { label: "Stream 1", url: channel },
    undefined,
    async (url) => {
      calls.push(url);
      assert.ok(bodies[url], "Unexpected request");
      return { url, body: bodies[url] };
    },
  );
  assert.deepEqual(calls, [channel, player, selectedMedia]);
  assert.equal(result.headers.Referer, "https://stream-xhd.com/");
  assert.equal(result.expiresAt, 1999999999000);
});
test("Tennis stream 2 resolves only stream 2 through the econfig player", async () => {
  const channel = PROVIDER_BASE + "tennis-channel/";
  const wrapper = "https://wikisport.info/court/ten20.php";
  const second = "https://wikisport.info/court/ten201.php";
  const frame = "https://wikisport.info/court/wik20.php";
  const player = "https://barecrop.net/player/wik20";
  const selectedMedia = "https://media.test/tennis.m3u8";
  const bodies: Record<string, string> = {
    [channel]: `<iframe src="${wrapper}"></iframe>`,
    [wrapper]: `<a href="${wrapper}">Stream 1</a><a href="${second}">Stream 2</a>`,
    [second]: `<iframe src="${frame}"></iframe>`,
    [frame]: `<iframe src="${player}"></iframe>`,
    [player]: envelope({
      stream_url: "https://p2p.test/tennis.m3u8",
      stream_url_nop2p: selectedMedia,
    }),
    [selectedMedia]: "#EXTM3U\n#EXTINF:6,\nsegment.ts",
  };
  const options = await discover(
    { name: "Tennis Channel", links: [{ label: "Stream 1", url: channel }] },
    undefined,
    async (url) => {
      assert.ok(bodies[url], "Unexpected discovery request");
      return { url, body: bodies[url] };
    },
  );
  assert.deepEqual(
    options.map((option) => option.url),
    [wrapper, second],
  );
  const calls: string[] = [];
  const result = await resolve(options[1], undefined, async (url) => {
    calls.push(url);
    assert.ok(bodies[url], "Unexpected resolution request");
    return { url, body: bodies[url] };
  });
  assert.deepEqual(calls, [second, frame, player, selectedMedia]);
  assert.equal(result.url, selectedMedia);
  assert.equal(result.headers.Referer, "https://barecrop.net/");
});
test("discovery returns options without touching signed playlists", async () => {
  const result = await discover(
    {
      name: "Example",
      links: [{ label: "Example", url: PROVIDER_BASE + "channel/" }],
    },
    undefined,
    async (url) => ({
      url,
      body: '<a href="/one/">Stream 1</a><a href="/two/">Stream 2</a>',
    }),
  );
  assert.equal(result.length, 2);
  assert.equal(result[1].url, PROVIDER_BASE + "two/");
});
test("traversal stays bounded and aborts obsolete selections", async () => {
  let reads = 0;
  const client = async (url: string) => {
    ++reads;
    return {
      url,
      body: Array.from(
        { length: 15 },
        (_, i) => `<iframe src="${url}/${i}" allowfullscreen></iframe>`,
      ).join(""),
    };
  };
  await assert.rejects(
    resolve(
      { label: "Stream 1", url: "https://player.test/root" },
      undefined,
      client,
    ),
  );
  assert.equal(reads, 12);
  const aborted = new AbortController();
  aborted.abort();
  reads = 0;
  await assert.rejects(
    resolve(
      { label: "Stream 1", url: "https://player.test/root" },
      aborted.signal,
      client,
    ),
  );
  assert.equal(reads, 0);
});
test("destinations reject local, malformed and insecure URLs", () => {
  for (const url of [
    "http://player.test/video",
    "https:///wiki.php",
    "https://user:pw@player.test/a",
    "https://localhost/a",
    "https://127.0.0.1/a",
    "https://10.0.0.2/a",
    "https://[::1]/a",
    "https://[::ffff:127.0.0.1]/a",
    "https://device.local/a",
  ])
    assert.throws(() => destination(url), url);
  assert.equal(
    destination("https://new-player.test/a").hostname,
    "new-player.test",
  );
  assert.equal(publicAddress("8.8.8.8"), true);
  assert.equal(publicAddress("192.168.1.4"), false);
  assert.equal(publicAddress("100.64.0.1"), false);
});
test("schedule parsing preserves timestamps, league art and channel labels", () => {
  const html = `<h2>SEPTEMBER 13, 2026</h2><table><tr data-timestamp="1789316100"><td class="matchtime">15:15</td><td><img class="leagueimg" src="/league.png"><span class="leaguename">Primera Division</span><span class="event-title">Home v Away</span><a href="/sports/">Sky Sports</a><a href="/sports-alt/">Sky Sports #2</a></td></tr></table>`;
  const events = parseCatalog(html, PROVIDER_BASE);
  assert.equal(events.length, 1);
  assert.equal(events[0].startsAt, 1789316100000);
  assert.equal(events[0].leagueIconUrl, PROVIDER_BASE + "league.png");
  assert.equal(channelsFor(events[0])[0].links.length, 2);
  assert.equal(
    section(events[0], sports[0], events[0].startsAt! + 1000),
    "Current",
  );
  assert.equal(countdown(89 * 60_000, 0), "in 1h29");
});
test("American schedule times accept provider casing and spacing", () => {
  for (const time of ["7:30 PM ET", "7:30 pm et", "7:30 PM   ET"]) {
    const html = `<h2>SEPTEMBER 14, 2026</h2><section class="elementor-top-section"><div class="teamz">A vs B</div><span>${time}</span><a href="/watch">Watch</a></section>`;
    assert.notEqual(parseCatalog(html, PROVIDER_BASE)[0].startsAt, null);
  }
});
test("NHL schedule uses the current route and emits each nested matchup once", async () => {
  const fixture = JSON.parse(
    readFileSync(
      new URL("../../../contracts/streams/nhl-schedule.json", import.meta.url),
      "utf8",
    ),
  );
  const events = await getEvents("nhl", undefined, async (url) => {
    assert.equal(url, PROVIDER_BASE + fixture.path);
    return { url, body: fixture.html };
  });
  assert.deepEqual(
    events.map(({ title, timeLabel, startsAt, competition, links }) => ({
      title,
      timeLabel,
      startsAt,
      competition,
      channelLabels: links.map((link) => link.label),
    })),
    fixture.events,
  );
});
test("MLB matchups keep home and away feeds across provider sibling domains", () => {
  const html = `<h2>SEPTEMBER 15, 2026</h2><section class="elementor-top-section">
    <div class="teamzlg"><img src="https://a.espncdn.com/atl.png"></div>
    <div class="teamz">BRAVES @ CUBS</div><span>7:40 PM ET</span>
    <a href="https://freestreams-live1g.pk/chicago-cubs-live-stream/">HOME</a>
    <a href="/atlanta-braves-live-streaming/">AWAY</a>
    <div class="teamzlg"><img src="https://a.espncdn.com/chc.png"></div></section>`;
  const event = parseCatalog(html, PROVIDER_BASE)[0];
  assert.deepEqual(
    event.links.map(({ label, url }) => ({ label, url })),
    [
      {
        label: "HOME",
        url: "https://freestreams-live1g.pk/chicago-cubs-live-stream/",
      },
      {
        label: "AWAY",
        url: PROVIDER_BASE + "atlanta-braves-live-streaming/",
      },
    ],
  );
  assert.deepEqual(
    channelsFor(event).map(({ side, teamName, artworkUrl }) => ({
      side,
      teamName,
      artworkUrl,
    })),
    [
      {
        side: "HOME",
        teamName: "CUBS",
        artworkUrl: "https://a.espncdn.com/chc.png",
      },
      {
        side: "AWAY",
        teamName: "BRAVES",
        artworkUrl: "https://a.espncdn.com/atl.png",
      },
    ],
  );
});
test("catalog links reject credentials and fragments", () => {
  const html = `<h2>SEPTEMBER 14, 2026</h2><table><tr><td class="matchtime">12:00</td><td class="event-title">A vs B</td><td><a href="https://user:pw@freestreams-live1h.pk/private">Credentials</a><a href="/valid#chat">Fragment</a><a href="/valid">Watch</a></td></tr></table>`;
  assert.deepEqual(
    parseCatalog(html, PROVIDER_BASE)[0].links.map((link) => link.url),
    [PROVIDER_BASE + "valid"],
  );
});
test("LiveTV prioritizes FR US UK and ignores off-site channels", () => {
  const html = ["DE", "UK", "US", "FR"]
    .map(
      (code) =>
        `<div class="dropdown"><button class="dropbtn">${code}</button><div class="dropdown-content"><a href="/${code}/">${code} TV</a><a href="https://ads.test/">Ad</a><a href="https://user:pw@freestreams-live1h.pk/private">Credentials</a></div></div>`,
    )
    .join("");
  const result = parseCountries(html, PROVIDER_BASE);
  assert.deepEqual(
    result.map((c) => c.code),
    ["FR", "US", "UK", "DE"],
  );
  assert.equal(result[0].channels.length, 1);
  assert.equal(result[2].name, "United Kingdom");
});

test("NBA with only WNBA listings is an empty schedule, not a load failure", async () => {
  const body = `<h2>WNBA STREAMS</h2><h3>AUGUST 30, 2026</h3>
    <section class="elementor-top-section"><h3 class="teamz">Home @ Away</h3>
      <p>3:00 PM ET</p><a href="/basketball-game/">Watch</a></section>`;
  const client = async (url: string) => ({ url, body });
  assert.deepEqual(await getEvents("nba", undefined, client), []);
  assert.equal((await getEvents("basketball", undefined, client)).length, 1);
});

test("unrecognized schedule pages still report a loading failure", async () => {
  await assert.rejects(
    getEvents("nba", undefined, async (url) => ({
      url,
      body: "<h1>Unavailable</h1>",
    })),
    /No schedule available/,
  );
});

test("Giants stream 1 resolves its literal array source without selecting alternatives", async () => {
  const selected = "https://freestreams-live1h.pk/new-york-giants-live-stream/";
  const wrapper = "https://wikisport.info/nfl0/";
  const stream1 = wrapper + "01.php";
  const player = "https://in-stream.click/embed/giants";
  const calls: string[] = [];
  const bodies: Record<string, string> = {
    [selected]: `<iframe src="${wrapper}" allowfullscreen></iframe>`,
    [wrapper]: `<a href="01.php">Stream 1</a><a href="012.php">Stream 2</a><iframe src="01.php" allowfullscreen></iframe>`,
    [stream1]: `<iframe src="${player}" allowfullscreen></iframe>`,
    [player]: `const streamUrls = ["${media}", "https://other.test/alternative.m3u8"]; player.setup({file: streamUrls[0], autostart: false});`,
    [media]: "#EXTM3U\n#EXTINF:8,\nsegment.ts",
  };
  const result = await resolve(
    { label: "Stream 1", url: selected },
    undefined,
    async (url, headers) => {
      calls.push(url);
      assert.ok(bodies[url], "Unexpected request");
      if (url === media)
        assert.equal(headers?.Origin, "https://in-stream.click");
      return { url, body: bodies[url] };
    },
  );
  assert.equal(result.url, media);
  assert.deepEqual(calls, [selected, wrapper, stream1, player, media]);
});

test("array source extraction binds the literal index and rejects unsupported data", () => {
  for (const name of ["streamUrls", "rotated_$42"]) {
    assert.equal(
      playlist(
        `const ${name} = ["https://other.test/other.m3u8", "${media}"]; player.setup({file: ${name}[1],});`,
      ),
      media,
    );
    for (const expression of [
      `${name}[2]`,
      `${name}[-1]`,
      `${name}[getIndex()]`,
      `${name}[0] + evil()`,
    ])
      assert.equal(
        playlist(
          `const ${name} = ["${media}"]; player.setup({file: ${expression},});`,
        ),
        null,
      );
  }
  for (const data of [
    '["http://insecure.test/live.m3u8"]',
    '["https://127.0.0.1/live.m3u8"]',
    '["https://cdn.test/live.mp4"]',
    "[42]",
    "[evil()]",
    '["https://cdn.test/live.m3u8", null]',
    '["https://cdn.test/live.m3u8"] + evil()',
  ])
    assert.equal(
      playlist(`const urls = ${data}; player.setup({file: urls[0],});`),
      null,
    );
  assert.equal(
    playlist(`const urls = ["${media}"]; player.setup({file: other[0],});`),
    null,
  );
});

test("malformed provider table sections do not combine separate matches", () => {
  const html = `<h2>SEPTEMBER 14, 2026</h2><table><tr><tbody>
    <tr><td class="matchtime">11:00</td><td class="event-title">First match</td><td><a href="/first/">Watch</a></td></tr>
    <tr><td class="matchtime">11:00</td><td class="event-title">Second match</td><td><a href="/second/">Watch</a></td></tr>
    </tbody></tr></table>`;
  const events = parseCatalog(html, PROVIDER_BASE, Date.UTC(2026, 8, 14));
  assert.deepEqual(
    events.map((e) => e.title),
    ["First match", "Second match"],
  );
  assert.ok(events.every((e) => e.startsAt === Date.UTC(2026, 8, 14, 10)));
  assert.ok(events.every((e) => e.links.length === 1));
});

test("scheduled fixtures do not leak out of the continuous-channel section", () => {
  const row = (title: string, time = "") =>
    `<tr><td class="matchtime">${time}</td><td class="event-title">${title}</td><td><a href="/${title}/">Watch</a></td></tr>`;
  const html = `<h2>SEPTEMBER 14, 2026</h2><h2>WTA</h2><table>${row("WTA-match", "19:00")}</table>
    <h2>24/7 CHANNELS</h2><table>${row("TENNIS-CHANNEL")}</table>
    <section class="spacer"></section><div><table>${row("leftover-match", "11:00")}</table></div>
    <h2>SEPTEMBER 15, 2026</h2><h2>ATP</h2><table>${row("next-day-match", "12:00")}</table>`;
  const events = parseCatalog(html, PROVIDER_BASE);
  assert.deepEqual(
    events.map((e) => e.title),
    ["WTA-match", "TENNIS-CHANNEL", "next-day-match"],
  );
  assert.equal(events[1].isChannel, true);
});

test("ordered evening fixtures roll past midnight within each competition table", () => {
  const row = (title: string, time: string, timestamp = "") =>
    `<tr ${timestamp ? `data-timestamp="${timestamp}"` : ""}><td class="matchtime">${time}</td><td class="event-title">${title}</td><td><a href="/${title}/">Watch</a></td></tr>`;
  const html = `<h2>SEPTEMBER 14, 2026</h2><h2>WTA A</h2><table>
    ${row("evening", "22:00")}${row("midnight", "00:00")}${row("late", "01:30")}</table>
    <h2>WTA B</h2><table>${row("afternoon", "17:00")}${row("earlier", "16:00")}${row("explicit", "00:00", String(Date.UTC(2026, 8, 14, 20)))}</table>`;
  assert.deepEqual(
    parseCatalog(html, PROVIDER_BASE).map((e) => e.startsAt),
    [
      Date.UTC(2026, 8, 14, 21),
      Date.UTC(2026, 8, 14, 23),
      Date.UTC(2026, 8, 15, 0, 30),
      Date.UTC(2026, 8, 14, 16),
      Date.UTC(2026, 8, 14, 15),
      Date.UTC(2026, 8, 14, 20),
    ],
  );
});

test("dynamic player session follows the shared request and renewal contract", async () => {
  const fixture = JSON.parse(
    readFileSync(
      new URL("../../../contracts/streams/session-case.json", import.meta.url),
      "utf8",
    ),
  );
  const calls: { url: string; headers: Record<string, string> }[] = [];
  const result = await resolve(
    { label: "Stream 1", url: fixture.selectedUrl },
    undefined,
    async (url, headers = {}) => {
      calls.push({ url, headers });
      if (!(url in fixture.pages)) throw new Error("Unexpected request");
      return { url, body: fixture.pages[url] };
    },
  );
  assert.deepEqual(
    calls.map((c) => c.url),
    fixture.expectedRequests,
  );
  assert.equal(result.url, fixture.expectedUrl);
  assert.equal(result.expiresAt, fixture.expectedExpiresAt);
  assert.deepEqual(calls[3].headers, {
    ...fixture.expectedAuthHeaders,
    "User-Agent": USER_AGENT,
  });
  assert.deepEqual(result.headers, {
    ...fixture.expectedMediaHeaders,
    "User-Agent": USER_AGENT,
  });
});

test("dynamic player rejects unsafe or incomplete shared session cases", async () => {
  const fixture = JSON.parse(
    readFileSync(
      new URL("../../../contracts/streams/session-case.json", import.meta.url),
      "utf8",
    ),
  );
  for (const rejection of fixture.rejections) {
    const pages = { ...fixture.pages };
    const changed = fixture.expectedRequests[rejection.pageIndex];
    pages[changed] = pages[changed].replace(
      rejection.find,
      rejection.replacement,
    );
    const requests: string[] = [];
    await assert.rejects(
      resolve(
        { label: "Stream 1", url: fixture.selectedUrl },
        undefined,
        async (url) => {
          requests.push(url);
          if (!(url in pages)) throw new Error("Unexpected request");
          return { url, body: pages[url] };
        },
      ),
      /Stream unavailable/,
      rejection.name,
    );
    assert.deepEqual(
      requests,
      fixture.expectedRequests.slice(0, rejection.requestCount),
      rejection.name,
    );
  }
});

test("portal resolves the selected feed using the shared binary fixture", async () => {
  const fixture = JSON.parse(readFileSync(new URL("../../../contracts/streams/portal-player-case.json", import.meta.url), "utf8"));
  const calls: string[] = [];
  const result = await resolve({ label: "Stream 1", url: fixture.pageUrl }, undefined,
    async (url, headers, _signal, form) => {
      calls.push(url);
      if (url === fixture.pageUrl) return { url, body: fixture.html };
      if (url === fixture.endpoint) {
        assert.deepEqual(form, { method: "POST", body: fixture.requestBase64, encoding: "base64" });
        assert.equal(headers?.["Content-Type"], "application/octet-stream");
        return { url, body: "", bytes: Buffer.from(fixture.responseBase64, "base64"), island: fixture.key };
      }
      assert.equal(url, fixture.expectedUrl);
      assert.equal(headers?.Referer, "https://portal.test/");
      return { url, body: "#EXTM3U" };
    });
  assert.deepEqual(calls, [fixture.pageUrl, fixture.endpoint, fixture.expectedUrl]);
  assert.equal(result.url, fixture.expectedUrl);
});

test("portal rejects altered ciphertext and incomplete binary fields", () => {
  const fixture = JSON.parse(readFileSync(new URL("../../../contracts/streams/portal-player-case.json", import.meta.url), "utf8"));
  const response = Buffer.from(fixture.responseBase64, "base64");
  const altered = Buffer.from(response);
  altered[10] ^= 1;
  for (const bytes of [altered, response.subarray(0, 3), Buffer.concat([response, response])])
    assert.throws(() => decodePortalMedia(bytes, fixture.key));
  assert.throws(() => decodePortalMedia(response, "x".repeat(32)));
});
