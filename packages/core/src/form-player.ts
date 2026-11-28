import { load } from "cheerio";
import { destination } from "./destination";
import { USER_AGENT } from "./provider";
import type { PageClient } from "./transport";

/** Interpret the published v4 form loader without executing its scripts. */
export function formEmbed(html: string, pageUrl: string) {
  try {
    const $ = load(html);
    const script = $("script[data-pldm][data-pid][data-play]").toArray().find(e =>
      /^\/scripts\/v[12]\/embedv4\.min\.js$/.test(destination(new URL($(e).attr("src") ?? "", pageUrl).href).pathname));
    if (!script || !$("#video-player,.video-player,.player-embed,.ratio").length) return null;
    const node = $(script);
    const config = JSON.parse(/\b(?:const|let|var)\s+siteConfig\s*=\s*(\{[^\n]{1,65536}?\})\s*;/.exec(html)?.[1] ?? "");
    const value = (v: unknown) => {
      if ((typeof v !== "string" && typeof v !== "number") || !String(v).trim() || String(v).length > 8192) throw new Error("Invalid player data");
      return String(v);
    };
    const host = value(node.attr("data-pldm")).trim();
    const category = node.attr("data-gc")?.trim() || "sports";
    if (/[\s/\\?#@%]/.test(host) || !/^[\w-]+$/.test(category)) return null;
    const url = destination(`https://${host}/vimpl/${category}`).href;
    const data = JSON.stringify({ pid: value(node.attr("data-pid")).trim(), vimg: value(node.attr("data-play")).trim(), player: node.attr("data-player")?.trim() || "jw", csrf: value(config.csrf), csrf_ip: value(config.csrf_ip), expires: value(config.sec_expires), sec_hash: value(config.sec_hash) });
    const payload = btoa(Array.from(new TextEncoder().encode(data), c => String.fromCharCode(c)).join(""));
    const body = new URLSearchParams({ payload }).toString();
    if (body.length > 65536) return null;
    return { url, body };
  } catch { return null; }
}

export function studySource(html: string) {
  try {
    const literal = /\bwindow\.STUDY_CONFIG\s*=\s*(\{[^\n]{1,65536}?\})\s*;/.exec(html)?.[1];
    if (!literal) return null;
    const config = JSON.parse(literal);
    const format: "dash" | "hls" = typeof config.source?.dash === "string" ? "dash" : "hls";
    const url = destination(config.source?.[format]).href;
    if (!new URL(url).pathname.endsWith(format === "dash" ? ".mpd" : ".m3u8")) return null;
    if (Object.keys(config.headers ?? {}).length || (config.additionalMediaOrigins ?? []).length) return null;
    const clearKeys: Record<string, string> = {};
    if (config.source.drm !== undefined) {
      const keys = config.source.drm.clearkey;
      if (!Array.isArray(keys) || !keys.length || keys.length > 16 || Object.keys(config.source.drm).length !== 1) return null;
      for (const item of keys) {
        if (typeof item.kid !== "string" || typeof item.key !== "string" || !/^[\da-f]{32}$/i.test(item.kid) || !/^[\da-f]{32}$/i.test(item.key) || clearKeys[item.kid.toLowerCase()]) return null;
        clearKeys[item.kid.toLowerCase()] = item.key.toLowerCase();
      }
    }
    return { url, format, clearKeys };
  } catch { return null; }
}

export async function resolveFormPlayer(html: string, pageUrl: string, client: PageClient, signal: AbortSignal) {
  const embed = formEmbed(html, pageUrl);
  if (!embed) return null;
  const origin = new URL(pageUrl).origin;
  const player = await client(embed.url, { Referer: origin + "/", Origin: origin, "User-Agent": USER_AGENT, "Content-Type": "application/x-www-form-urlencoded" }, signal, { method: "POST", body: embed.body });
  const source = studySource(player.body);
  if (!source) return null;
  const playerOrigin = new URL(player.url).origin;
  const headers = { Referer: playerOrigin + "/", Origin: playerOrigin, "User-Agent": USER_AGENT };
  const manifest = await client(source.url, headers, signal);
  const valid = source.format === "dash" ? load(manifest.body, { xml: true })("MPD[xmlns='urn:mpeg:dash:schema:mpd:2011'] > Period").length > 0 : manifest.body.trimStart().startsWith("#EXTM3U");
  if (!valid) throw new Error("Invalid player manifest");
  return { ...source, headers, expiresAt: null };
}
