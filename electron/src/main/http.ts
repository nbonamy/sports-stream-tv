import https from "node:https";
import { lookup } from "node:dns";
import { createUnzip, createBrotliDecompress } from "node:zlib";
import { pipeline } from "node:stream";
import { destination, publicAddress } from "@sports/core/destination";
export { destination, publicAddress } from "@sports/core/destination";
import { USER_AGENT } from "@sports/core/provider";
import type { FormRequest } from "@sports/core/transport";

export interface Bytes {
  url: string;
  data: Buffer;
  status: number;
  island?: string;
}
export async function request(
  value: string,
  headers: Record<string, string> = {},
  signal?: AbortSignal,
  limit = 2 * 1024 * 1024,
  form?: FormRequest,
  redirects = 0,
): Promise<Bytes> {
  const url = destination(value);
  signal?.throwIfAborted();
  if (redirects > 5) throw new Error("Too many redirects");
  if (form && (form.method !== "POST" || typeof form.body !== "string" || Buffer.byteLength(form.body) > 65536)) throw new Error("Invalid player request");
  return new Promise((resolve, reject) => {
    const req = (form ? https.request : https.get)(
      url,
      {
        headers: {
          "User-Agent": USER_AGENT,
          "Accept-Encoding": "identity",
          ...headers,
        },
        signal,
        method: form?.method,
        timeout: 12_000,
        // Validate addresses in the actual connection lookup, preventing DNS rebinding.
        lookup: (hostname, options, callback) =>
          lookup(hostname, { all: true }, (error, addresses) => {
            if (
              error ||
              !addresses.length ||
              addresses.some((a) => !publicAddress(a.address))
            ) {
              callback(error ?? new Error("Destination is not public"), "", 4);
              return;
            }
            if (options.all) callback(null, addresses);
            else callback(null, addresses[0].address, addresses[0].family);
          }),
      },
      (res) => {
        const status = res.statusCode ?? 0;
        if (
          [301, 302, 303, 307, 308].includes(status) &&
          res.headers.location
        ) {
          res.resume();
          const next = new URL(res.headers.location, url).href;
          request(next, headers, signal, limit, status === 307 || status === 308 ? form : undefined, redirects + 1).then(
            resolve,
            reject,
          );
          return;
        }
        if (status < 200 || status >= 300) {
          res.resume();
          reject(new Error(`Provider HTTP ${status}`));
          return;
        }
        // Some providers compress even when identity is requested.
        const encoding = (res.headers["content-encoding"] ?? "identity")
          .trim()
          .toLowerCase();
        const decoder =
          encoding === "gzip" || encoding === "deflate"
            ? createUnzip()
            : encoding === "br"
              ? createBrotliDecompress()
              : null;
        if (!decoder && encoding !== "identity" && encoding !== "") {
          res.resume();
          reject(new Error("Unsupported content encoding"));
          return;
        }
        const body = decoder ?? res;
        if (decoder) {
          let wireSize = 0;
          res.on("data", (chunk: Buffer) => {
            wireSize += chunk.length;
            if (wireSize > limit) res.destroy(new Error("Response too large"));
          });
          pipeline(res, decoder, (error) => {
            if (error) reject(error);
          });
        }
        let size = 0;
        const chunks: Buffer[] = [];
        body.on("data", (chunk: Buffer) => {
          size += chunk.length;
          if (size > limit) {
            body.destroy(new Error("Response too large"));
            return;
          }
          chunks.push(chunk);
        });
        body.on("end", () =>
          resolve({ url: url.href, data: Buffer.concat(chunks), status, island: typeof res.headers.island === "string" ? res.headers.island : undefined }),
        );
        body.on("error", reject);
      },
    );
    const deadline = setTimeout(
      () => req.destroy(new Error("Request timed out")),
      18_000,
    );
    req.on("timeout", () => req.destroy(new Error("Request timed out")));
    req.on("close", () => clearTimeout(deadline));
    req.on("error", reject);
    if (form) req.end(form.encoding === "base64" ? Buffer.from(form.body, "base64") : form.body);
  });
}
export async function page(
  url: string,
  headers: Record<string, string> = {},
  signal?: AbortSignal,
  form?: FormRequest,
) {
  const response = await request(url, headers, signal, undefined, form);
  return { url: response.url, body: response.data.toString("utf8"), bytes: response.data, island: response.island };
}
