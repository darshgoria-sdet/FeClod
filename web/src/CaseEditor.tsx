import { useEffect, useRef, useState } from 'react';
import { Plus, X } from 'lucide-react';
import { api, messageOf, planPath, send } from './api.ts';
import { flagToSave, parseLines, stepRows, variantsOf, type StepRow } from './logic.ts';
import type { Flag, Kind, LiveFlag, Plan, PlanCase } from './types.ts';
import { Field, Notice } from './ui.tsx';

const PAY = ['SUCCESS', 'PENDING', 'FAILED', 'FAILURE'];
interface FlagDraft { key: number; flag: Flag; live: LiveFlag | null; note: string }
let nextKey = 1;

export function CaseEditor({ plan, original, onDirty, onSaved, onCancel }: { plan: Plan; original: PlanCase; onDirty: () => void; onSaved: () => Promise<void>; onCancel: () => void }) {
    const [c, setC] = useState(original);
    const [covers, setCovers] = useState((original.covers || []).join(', '));
    const [pre, setPre] = useState((original.preconditions || []).join('\n'));
    const [steps, setSteps] = useState<(StepRow & { key: number })[]>(() => (original.steps.length ? stepRows(original) : [{ step: '', expected: '' }]).map((r) => ({ ...r, key: nextKey++ })));
    const [flags, setFlags] = useState<FlagDraft[]>(() => (original.flags || []).map((flag) => ({ key: nextKey++, flag, live: null, note: '' })));
    const [error, setError] = useState('');
    const [busy, setBusy] = useState(false);
    const set = (more: Partial<PlanCase>) => setC({ ...c, ...more });
    const setFlag = (key: number, more: Partial<FlagDraft>) => setFlags((all) => all.map((f) => f.key === key ? { ...f, ...more } : f));
    const setStep = (key: number, more: Partial<StepRow>) => setSteps(steps.map((s) => s.key === key ? { ...s, ...more } : s));

    function paste(e: React.ClipboardEvent, at: number) {
        const rows = parseLines(e.clipboardData.getData('text'));
        if (rows.length < 2 || steps[at].step.trim()) return;
        e.preventDefault();
        setSteps([...steps.slice(0, at), ...rows.map((r) => ({ ...r, key: nextKey++ })), ...steps.slice(at + 1)]);
    }

    async function save() {
        setError('');
        setBusy(true);
        try {
            const { lastRun, qaResult, status, statusSource, ...rest } = c;
            const kept = steps.map((s) => ({ step: s.step.trim(), expected: s.expected.trim() })).filter((s) => s.step);
            await send('PUT', planPath(plan.id, '/cases'), {
                ...rest, name: c.name.trim(), module: (c.module || '').trim(), title: (c.title || '').trim(),
                expectedResult: (c.expectedResult || '').trim(), kindReason: (c.kindReason || '').trim(),
                covers: covers.split(',').map((s) => s.trim().toUpperCase()).filter(Boolean),
                preconditions: pre.split('\n').map((s) => s.trim()).filter(Boolean),
                flags: flags.map((f) => flagToSave(f.flag, f.live)).filter(Boolean),
                steps: kept.map((s) => s.step), expected: kept.map((s) => s.expected),
            });
            await onSaved();
        } catch (e) { setError(messageOf(e)); setBusy(false); }
    }

    const mock = c.paymentMock;
    const pay = (label: string, key: 'autoPay' | 'manualPay') => <Field label={label}><select value={mock![key]} onChange={(e) => set({ paymentMock: { ...mock!, [key]: e.target.value } })}>
        {PAY.map((s) => <option key={s}>{s}</option>)}</select></Field>;
    return <form className="editor" onInput={onDirty} onClick={(e) => { if ((e.target as Element).closest('button[type="button"]')) onDirty(); }} onSubmit={(e) => { e.preventDefault(); save(); }}>
        <h2>{original.id ? 'Edit ' + original.id : 'New case'}</h2>
        <Field label="Test case"><input value={c.title || ''} placeholder="Verify ..., then ..." onChange={(e) => set({ title: e.target.value })} /></Field>
        <Field label="Expected result"><input value={c.expectedResult || ''} onChange={(e) => set({ expectedResult: e.target.value })} /></Field>
        <div className="cols">
            <Field label="Module"><input value={c.module || ''} placeholder="Language Overlay - Timeout" onChange={(e) => set({ module: e.target.value })} /></Field>
            <Field label="Covers requirements"><input value={covers} placeholder="R1, R4" onChange={(e) => setCovers(e.target.value)} /></Field>
        </div>
        <div className="cols">
            <Field label="Name in code"><input value={c.name} required onChange={(e) => set({ name: e.target.value })} /></Field>
            <Field label="How it runs"><select value={c.kind} onChange={(e) => set({ kind: e.target.value as Kind })}>
                <option value="AUTOMATE">Automate</option><option value="MANUAL">Manual</option><option value="DEFERRED">Deferred</option></select></Field>
        </div>
        {c.kind !== 'AUTOMATE' && <Field label="Why it is not automated"><input value={c.kindReason || ''} onChange={(e) => set({ kindReason: e.target.value })} /></Field>}

        <h3>Steps</h3>
        <p className="hint">Paste several lines into an empty step to add them all. <code>step =&gt; expected</code> fills both sides.</p>
        <ol className="step-edit">{steps.map((s, i) => <li key={s.key}>
            <textarea rows={2} aria-label={'Step ' + (i + 1)} placeholder="What to do" value={s.step} onPaste={(e) => paste(e, i)} onChange={(e) => setStep(s.key, { step: e.target.value })} />
            <textarea rows={2} aria-label={'Expected after step ' + (i + 1)} placeholder="Expected, if anything" value={s.expected} onChange={(e) => setStep(s.key, { expected: e.target.value })} />
            <span><button type="button" className="quiet" aria-label={'Add a step after step ' + (i + 1)} onClick={() => setSteps([...steps.slice(0, i + 1), { step: '', expected: '', key: nextKey++ }, ...steps.slice(i + 1)])}><Plus /></button>
                <button type="button" className="quiet" aria-label={'Remove step ' + (i + 1)} onClick={() => setSteps(steps.filter((x) => x.key !== s.key))}><X /></button></span></li>)}</ol>
        {!steps.length && <button type="button" onClick={() => setSteps([{ step: '', expected: '', key: nextKey++ }])}><Plus />Add step</button>}

        <h3>Before it runs</h3>
        <Field label="Set by hand" hint="One per line."><textarea rows={2} value={pre} onChange={(e) => setPre(e.target.value)} /></Field>
        <label className="tick"><input type="checkbox" checked={!!mock} onChange={(e) => set({ paymentMock: e.target.checked ? original.paymentMock || { autoPay: 'SUCCESS', manualPay: 'SUCCESS' } : null })} />Set the staging payment mock first</label>
        {mock && <div className="cols">{pay('Autopay', 'autoPay')}{pay('Manual pay', 'manualPay')}</div>}

        <h3>Unleash flags</h3>
        <p className="hint">Set before the case and put back after the run. They change for everyone on the development environment while it runs.</p>
        {flags.map((f) => <FlagRow key={f.key} draft={f} names={plan.experiments.map((e) => e.name)} onChange={(more) => setFlag(f.key, more)} onRemove={() => setFlags(flags.filter((x) => x.key !== f.key))} />)}
        {plan.experiments.length ? <button type="button" className="start" onClick={() => setFlags([...flags, { key: nextKey++, flag: { name: '', enabled: true }, live: null, note: '' }])}><Plus />Add flag</button>
            : !flags.length && <p className="hint">Add the experiment in this plan's Experiments tab first.</p>}

        {error && <Notice tone="bad">{error}</Notice>}
        <div className="actions sticky"><button className="primary" disabled={busy}>Save case</button><button type="button" onClick={onCancel}>Cancel</button></div>
    </form>;
}

/** One flag: its name, then what Unleash has for it, so variants are picked and not typed. */
function FlagRow({ draft, names, onChange, onRemove }: { draft: FlagDraft; names: string[]; onChange: (more: Partial<FlagDraft>) => void; onRemove: () => void }) {
    const { flag, live } = draft;
    const wanted = useRef(flag.name);
    const set = (more: Partial<Flag>) => onChange({ flag: { ...flag, ...more } });
    const valueOf = (l: LiveFlag | null, variant?: string | null) => variantsOf(l).find((v) => v.name === variant)?.payload?.value || '';

    async function load(now: Flag) {
        wanted.current = now.name;
        if (!now.name) { onChange({ flag: now, live: null, note: '' }); return; }
        onChange({ flag: now, live: null, note: 'Loading from Unleash…' });
        try {
            const l = await api<LiveFlag>('/api/unleash/flags/' + encodeURIComponent(now.name));
            if (wanted.current === now.name) onChange({ flag: { ...now, payload: now.payload || valueOf(l, now.variant) }, live: l, note: '' });
        } catch (e) { if (wanted.current === now.name) onChange({ flag: now, live: null, note: messageOf(e) }); }
    }
    useEffect(() => { if (flag.name) load(flag); }, []);

    const listed = flag.name && !names.includes(flag.name) ? [...names, flag.name] : names;
    const variants = variantsOf(live).map((v) => v.name);
    if (flag.variant && !variants.includes(flag.variant)) variants.push(flag.variant);
    let note = draft.note;
    if (!note && live) {
        note = 'Now in ' + live.environment + ': ' + (live.enabled ? 'ON' : 'OFF') + variantsOf(live).filter((v) => v.weight > 0).map((v) => ', ' + v.name + ' ' + v.weight / 10 + '%').join('') + '.';
        if (/"stickinessEnabled"\s*:\s*true/.test(flag.payload || '')) note += ' "stickinessEnabled" is true, so a user who already got another variant may keep it.';
    }
    return <div className="flag-row">
        <div className="cols">
            <Field label="Experiment"><select value={flag.name} onChange={(e) => load({ name: e.target.value, enabled: flag.enabled, sign: flag.sign })}><option value="">Choose…</option>{listed.map((n) => <option key={n}>{n}</option>)}</select></Field>
            <Field label="State"><select value={String(flag.enabled)} onChange={(e) => set({ enabled: e.target.value === 'true' })}><option value="true">ON</option><option value="false">OFF</option></select></Field>
            <Field label="Variant"><select disabled={!flag.enabled} value={flag.variant || ''} onChange={(e) => set({ variant: e.target.value || null, payload: valueOf(live, e.target.value) })}><option value="">Leave as it is</option>{variants.map((n) => <option key={n}>{n}</option>)}</select></Field>
        </div>
        {flag.enabled && flag.variant && <Field label="Value"><textarea className="mono" rows={6} spellCheck={false} value={flag.payload || ''} onChange={(e) => set({ payload: e.target.value })} /></Field>}
        <Field label="Words on the home feed once it has arrived" hint="Optional. The case waits up to 3 minutes for them, and is skipped if they never come."><input value={flag.sign || ''} placeholder="Save Instantly" onChange={(e) => set({ sign: e.target.value })} /></Field>
        {note && <p className="hint">{note}</p>}
        <button type="button" className="quiet start" onClick={onRemove}>Remove flag</button>
    </div>;
}
