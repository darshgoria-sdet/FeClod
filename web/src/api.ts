export async function api<T = unknown>(path: string, options?: RequestInit): Promise<T> {
    let res: Response;
    try { res = await fetch(path, options); } catch {
        throw new Error('The studio is not answering. Check that ./run.sh is still running.');
    }
    const text = await res.text();
    let body: any = {};
    try { body = text ? JSON.parse(text) : {}; } catch { /* not JSON: the status says enough */ }
    if (!res.ok) throw new Error(body.error || 'Request failed: ' + res.status);
    return body as T;
}

export const send = <T = unknown>(method: string, path: string, body: unknown = {}) =>
    api<T>(path, { method, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });

export const planPath = (id: string, rest = '') => '/api/plans/' + encodeURIComponent(id) + rest;
export const messageOf = (e: unknown) => e instanceof Error ? e.message : String(e);
