export interface Bytes {
  url: string;
  data: Uint8Array;
  status: number;
  island?: string;
}
export interface FormRequest {
  method: "POST";
  body: string;
  encoding?: "base64";
}
/** GET public HTTPS URLs, validate redirects/DNS, bound time and decoded bytes,
 * preserve provider headers, and cancel the underlying request on abort. */
export type Transport = (
  url: string,
  headers?: Record<string, string>,
  signal?: AbortSignal,
  limit?: number,
  form?: FormRequest,
) => Promise<Bytes>;
export type PageClient = (
  url: string,
  headers?: Record<string, string>,
  signal?: AbortSignal,
  form?: FormRequest,
) => Promise<{ url: string; body: string; bytes?: Uint8Array; island?: string }>;
export function pageClient(request: Transport): PageClient {
  return async (url, headers, signal, form) => {
    const result = await request(url, headers, signal, undefined, form);
    return { url: result.url, body: new TextDecoder().decode(result.data), bytes: result.data, island: result.island };
  };
}
