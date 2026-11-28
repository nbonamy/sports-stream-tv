import shaka from "shaka-player";
import type { Playback, SportsApi } from "@sports/core/model";

const sessions = new Map<string, SportsApi>();
let registered = false;

/** Route every DASH byte through the same native transport as HLS. */
function registerTransport() {
  if (registered) return;
  registered = true;
  shaka.net.NetworkingEngine.registerScheme("sports-media", (uri, request) => {
    const target = new URL(uri);
    const token = target.host;
    const api = sessions.get(token);
    const url = decodeURIComponent(target.pathname.slice(1));
    const id = crypto.randomUUID();
    let range: [number, number] | undefined;
    const header = Object.entries(request.headers).find(([name]) => name.toLowerCase() === "range")?.[1];
    const match = header && /^bytes=(\d+)-(\d+)$/.exec(header);
    if (match) range = [+match[1], +match[2] + 1];
    const promise = !api || request.method !== "GET" || (header && !match)
      ? Promise.reject(new Error("Invalid media request"))
      : api.media(token, url, id, range).then(response => ({
        uri: response.url, originalUri: url, originalRequest: request,
        data: new Uint8Array(response.data), headers: {}, status: response.status,
      }));
    return new shaka.util.AbortableOperation(promise, async () => { api?.cancel(id); });
  });
}

export function dashPlayer(api: SportsApi, playback: Playback, onError: () => void) {
  shaka.polyfill.installAll();
  registerTransport();
  const player = new shaka.Player();
  sessions.set(playback.token, api);
  player.configure({ drm: { clearKeys: playback.clearKeys ?? {} }, streaming: { bufferingGoal: 30, bufferBehind: 30 }, manifest: { dash: { autoCorrectDrift: true } } });
  player.getNetworkingEngine()!.registerRequestFilter((_type, request) => {
    request.uris = request.uris.map(url => /^https:\/\//.test(url) ? `sports-media://${playback.token}/${encodeURIComponent(url)}` : url);
  });
  player.addEventListener("error", onError);
  return {
    async load(video: HTMLVideoElement) {
      await player.attach(video);
      await player.load(playback.url, null, "application/dash+xml");
    },
    get live() { return player.isLive(); },
    get liveSyncPosition() { return player.isLive() ? player.seekRange().end : undefined; },
    async destroy() {
      sessions.delete(playback.token);
      player.removeEventListener("error", onError);
      await player.destroy();
    },
  };
}
