// What the pages work out from a plan. No React here, so it is tested on its own.
import type { Flag, LiveFlag, Plan, PlanCase, Status } from './types.ts';

export const STATUS: Record<Status, string> = {
    PASS: 'Pass', SOFT_FAIL: 'Soft fail', FAIL: 'Fail', BLOCKED: 'Blocked', SKIPPED: 'Skipped', NOT_RUN: 'Not run',
};
export const STATUSES = Object.keys(STATUS) as Status[];

export const statusOf = (c: PlanCase): Status => c.status || 'NOT_RUN';
export const copyIssues = (c: PlanCase): string[] => (c.lastRun && c.lastRun.softFailures) || [];
export const plural = (n: number, one: string, many = one + 's') => n + ' ' + (n === 1 ? one : many);
export const money = (d: number) => '$' + d.toFixed(d > 0 && d < 1 ? 3 : 2);

/** Older cases only have a code name: "PauseEntryPoint" reads as "Pause entry point". */
export function caseTitle(c: PlanCase): string {
    if (c.title) return c.title;
    if (/\s/.test(c.name)) return c.name;
    const words = c.name.replace(/([a-z0-9])([A-Z])/g, '$1 $2').replace(/([A-Z]+)([A-Z][a-z])/g, '$1 $2').replace(/_/g, ' ').split(' ');
    return words.map((w, i) => i > 0 && /^[A-Z][a-z]*$/.test(w) ? w.toLowerCase() : w).join(' ');
}

export interface Filter { status: Status | 'ALL' | 'COPY'; kind: string; text: string }
export const NO_FILTER: Filter = { status: 'ALL', kind: 'ALL', text: '' };

export function matches(c: PlanCase, f: Filter): boolean {
    if (f.kind !== 'ALL' && c.kind !== f.kind) return false;
    if (f.status === 'COPY' ? !copyIssues(c).length : f.status !== 'ALL' && statusOf(c) !== f.status) return false;
    const text = f.text.trim().toLowerCase();
    return !text || [c.id, c.name, c.title, c.module, c.screen, c.expectedResult, ...c.steps, ...(c.covers || [])]
        .some((s) => (s || '').toLowerCase().includes(text));
}

export function byModule(cases: PlanCase[]): [string, PlanCase[]][] {
    const groups = new Map<string, PlanCase[]>();
    for (const c of cases) groups.set(c.module || '', [...(groups.get(c.module || '') || []), c]);
    return [...groups];
}

/**
 * What these cases may cost: what they cost last time where that is known, and the average of
 * those, or a rough figure when none is, for the rest.
 */
export function likelyCost(cases: PlanCase[], all: PlanCase[]): number {
    const cost = (c: PlanCase) => (c.lastRun && c.lastRun.dollars) || 0;
    const known = all.map(cost).filter((d) => d > 0);
    const average = known.length ? known.reduce((a, b) => a + b, 0) / known.length : 0.1;
    return cases.reduce((sum, c) => sum + (cost(c) || average), 0);
}

export const flagText = (f: Flag) => f.name + (f.enabled ? ' ON' : ' OFF') + (f.variant ? ', ' + f.variant : '') + (f.payload ? ', custom JSON' : '');

/** Lines a person compares: name, kind, preconditions, steps with their expected results. */
export function caseLines(c: PlanCase): string[] {
    const lines = ['Name: ' + c.name];
    if (c.title) lines.push('Test case: ' + c.title);
    if (c.expectedResult) lines.push('Expected result: ' + c.expectedResult);
    if (c.module) lines.push('Module: ' + c.module);
    lines.push('Kind: ' + c.kind + (c.kindReason ? ' (' + c.kindReason + ')' : ''));
    (c.preconditions || []).forEach((p) => lines.push('Before running: ' + p));
    (c.flags || []).forEach((f) => {
        lines.push('Flag: ' + flagText(f));
        if (f.payload) lines.push('Flag JSON for ' + f.name + ': ' + f.payload.replace(/\s+/g, ' '));
        if (f.sign) lines.push('Wait until the home feed shows: ' + f.sign);
    });
    if (c.paymentMock) lines.push('Payment mock: auto ' + c.paymentMock.autoPay + ', manual ' + c.paymentMock.manualPay);
    c.steps.forEach((s, i) => lines.push((i + 1) + '. ' + s + (c.expected?.[i] ? '  (expected: ' + c.expected[i] + ')' : '')));
    return lines;
}

export function diff(before: PlanCase, after: PlanCase): { removed: string[]; added: string[] } {
    const was = caseLines(before), now = caseLines(after);
    return { removed: was.filter((l) => !now.includes(l)), added: now.filter((l) => !was.includes(l)) };
}

export interface StepRow { step: string; expected: string }

export const stepRows = (c: PlanCase): StepRow[] => c.steps.map((step, i) => ({ step, expected: c.expected?.[i] || '' }));

/** "step => expected result", one per line, the way the Recorder's autopilot box takes them. */
export function parseLines(text: string): StepRow[] {
    return text.split('\n').map((l) => l.trim()).filter(Boolean).map((line) => {
        const at = line.indexOf('=>');
        return at < 0 ? { step: line, expected: '' } : { step: line.slice(0, at).trim(), expected: line.slice(at + 2).trim() };
    });
}

/** Every single value in a variant's JSON, by the same path the server uses. */
export function jsonFields(text: string): Record<string, unknown> {
    const out: Record<string, unknown> = {};
    const walk = (v: unknown, path: string) => {
        if (v && typeof v === 'object' && Object.keys(v).length) {
            for (const [k, inner] of Object.entries(v)) walk(inner, Array.isArray(v) ? path + '[' + k + ']' : path ? path + '.' + k : k);
        } else out[path] = v;
    };
    let parsed: unknown;
    try { parsed = JSON.parse(text); } catch { parsed = text; }
    walk(parsed, '');
    return out;
}

export const variantsOf = (live: LiveFlag | null) => live?.strategies[0]?.variants || [];

/** What to save for one flag row. Throws when the value was edited into invalid JSON. */
export function flagToSave(flag: Flag, live: LiveFlag | null): Flag | null {
    const name = flag.name.trim();
    if (!name) return null;
    const variant = flag.enabled ? flag.variant || null : null;
    let payload = variant ? (flag.payload || '').trim() || null : null;
    const now = variantsOf(live).find((v) => v.name === variant)?.payload;
    // Same as Unleash has: not an edit, so later changes there are picked up.
    if (payload && now && payload === String(now.value).trim()) payload = null;
    if (payload && (!now || now.type === 'json')) {
        try { JSON.parse(payload); } catch (e) { throw new Error('The value for ' + name + ' is not valid JSON: ' + (e as Error).message); }
    }
    return { name, enabled: flag.enabled, variant, payload, sign: (flag.sign || '').trim() || null };
}

export function coverage(plan: Plan): Map<string, PlanCase[]> {
    const by = new Map<string, PlanCase[]>();
    for (const c of plan.cases) for (const r of c.covers || []) by.set(r, [...(by.get(r) || []), c]);
    return by;
}
