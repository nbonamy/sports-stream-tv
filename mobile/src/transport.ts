import { registerPlugin } from "@capacitor/core";
import { destination } from "@sports/core/destination";
import { USER_AGENT } from "@sports/core/provider";
import type { Transport } from "@sports/core/transport";
export interface NativeTransport {
  request(options: {
    id: string;
    url: string;
    headers: Record<string, string>;
    limit: number;
    method?: "POST";
    body?: string;
    encoding?: "base64";
  }): Promise<{ url: string; data: string; status: number; island?: string }>;
  cancel(options: { id: string }): Promise<void>;
}
const native = registerPlugin<NativeTransport>("SportsHttp");
export function createTransport(bridge: NativeTransport): Transport {
  return async (value, headers = {}, signal, limit = 2 * 1024 * 1024, form) => {
    const url = destination(value).href;
    signal?.throwIfAborted();
    if (form && (form.method !== "POST" || typeof form.body !== "string" || new TextEncoder().encode(form.body).length > 65536)) throw new Error("Invalid player request");
    const id = crypto.randomUUID();
    const cancel = () => {
      void bridge.cancel({ id }).catch(() => {});
    };
    signal?.addEventListener("abort", cancel, { once: true });
    try {
      const response = await bridge.request({
        id,
        url,
        headers: { "User-Agent": USER_AGENT, ...headers },
        limit,
        ...form,
      });
      signal?.throwIfAborted();
      destination(response.url);
      if (response.status < 200 || response.status >= 300)
        throw new Error("Source unavailable");
      if (response.data.length > Math.ceil(limit / 3) * 4)
        throw new Error("Response too large");
      const data = Uint8Array.from(atob(response.data), (c) => c.charCodeAt(0));
      if (data.length > limit) throw new Error("Response too large");
      return { url: response.url, status: response.status, data, ...(response.island ? { island: response.island } : {}) };
    } finally {
      signal?.removeEventListener("abort", cancel);
    }
  };
}
export const request = createTransport(native);
