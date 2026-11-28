import { chacha20poly1305 } from "@noble/ciphers/chacha.js";
import { load } from "cheerio";
import { destination } from "./destination";
import { USER_AGENT } from "./provider";
import type { PageClient } from "./transport";

export function decodePortalMedia(bytes: Uint8Array, key: string): string {
  if (!/^[!-~]{32}$/.test(key) || bytes.length > 16384)
    throw new Error("Invalid portal response");
  let offset = 0;
  function integer(): number {
    let value = 0;
    for (let shift = 0; shift <= 28; shift += 7) {
      const byte = bytes[offset++];
      if (byte === undefined || (shift === 28 && byte >= 8)) break;
      value += (byte & 127) * 2 ** shift;
      if (byte < 128) return value;
    }
    throw new Error("Invalid portal field");
  }
  let media: Uint8Array | undefined;
  for (let fields = 0; offset < bytes.length; fields++) {
    const tag = integer();
    const length = integer();
    if (fields >= 8 || !tag || (tag & 7) !== 2 || length > bytes.length - offset)
      throw new Error("Invalid portal field");
    if (tag >>> 3 === 1) {
      if (media) throw new Error("Duplicate portal media");
      media = bytes.subarray(offset, offset + length);
    }
    offset += length;
  }
  if (!media?.length || media.some(byte => byte < 33 || byte > 126))
    throw new Error("Missing portal media");
  const encoded = Array.from(media, byte => String.fromCharCode((byte - 33 + 71) % 94 + 33)).join("");
  if (!/^[A-Za-z0-9+/]+={0,2}$/.test(encoded))
    throw new Error("Invalid portal media encoding");
  const data = Uint8Array.from(atob(encoded), char => char.charCodeAt(0));
  if (data.length < 29) throw new Error("Invalid portal ciphertext");
  const cipher = chacha20poly1305(new TextEncoder().encode(key), data.subarray(0, 12));
  const url = destination(new TextDecoder().decode(cipher.decrypt(data.subarray(12))));
  if (!url.pathname.endsWith(".m3u8")) throw new Error("Invalid portal manifest URL");
  return url.href;
}

export async function resolvePortalPlayer(html: string, pageUrl: string, client: PageClient, signal: AbortSignal) {
  const page = new URL(pageUrl);
  const path = decodeURIComponent(page.pathname);
  if (!path.startsWith("/embed/")) return null;
  const route = path.slice("/embed/".length);
  if (!/^[A-Za-z0-9_/-]{1,1024}$/.test(route)) return null;
  const $ = load(html);
  if (!$("#player").length || !$("script:not([src])").toArray().some(script => {
    const code = $(script).text();
    return ["location.protocol", "location.host", 'document.createElement("script")',
      "document.body.appendChild(", '"/js/bundle-jw.js"', '"/js/bundle.js"'].every(marker => code.includes(marker));
  })) return null;
  const length = route.length < 128 ? [route.length] : [(route.length & 127) | 128, route.length >>> 7];
  const body = btoa(String.fromCharCode(10, ...length) + route);
  const headers = { Referer: page.origin + "/", Origin: page.origin, "User-Agent": USER_AGENT };
  const response = await client(page.origin + "/fetch",
    { ...headers, "Content-Type": "application/octet-stream" }, signal,
    { method: "POST", body, encoding: "base64" });
  if (!response.bytes || !response.island) throw new Error("Incomplete portal response");
  const url = decodePortalMedia(response.bytes, response.island);
  const manifest = await client(url, headers, signal);
  if (!manifest.body.trimStart().startsWith("#EXTM3U")) throw new Error("Invalid portal manifest");
  return { url, headers, expiresAt: null };
}
