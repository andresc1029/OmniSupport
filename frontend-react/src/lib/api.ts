const apiUrl = import.meta.env.VITE_CORE_API_URL ?? "http://localhost:8080";

export async function api<T>(path: string, accessToken: string, options: RequestInit = {}): Promise<T> {
  const response = await fetch(`${apiUrl}${path}`, {
    ...options,
    headers: {
      authorization: `Bearer ${accessToken}`,
      "content-type": "application/json",
      ...options.headers
    }
  });
  if (!response.ok) {
    const body = await response.json().catch(() => null) as {
      message?: string;
      error?: string;
      detail?: string;
    } | null;
    throw new Error(body?.message ?? body?.detail ?? body?.error ?? `The API responded with status ${response.status}.`);
  }
  if (response.status === 204) return undefined as T;
  return response.json() as Promise<T>;
}
