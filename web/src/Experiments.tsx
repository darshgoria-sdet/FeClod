import { useEffect, useRef, useState } from 'react';
import { Plus } from 'lucide-react';
import { api, messageOf, planPath, send } from './api.ts';
import { jsonFields, variantsOf } from './logic.ts';
import type { Experiment, LiveFlag, Plan } from './types.ts';
import { Field, Notice } from './ui.tsx';

type Draft = Experiment & { key: number };
let nextKey = 1;

/** The only flags this plan may touch, in the tester's own words. */
export function Experiments({ plan, onPlan, onSuggested }: { plan: Plan; onPlan: (p: Plan) => void; onSuggested: () => void }) {
    const [rows, setRows] = useState<Draft[] | null>(null);
    const [names, setNames] = useState<string[]>([]);
    const [error, setError] = useState('');
    const [busy, setBusy] = useState(false);
    const pending = plan.revision && plan.revision.state !== 'FAILED';
    const edit = () => setRows((plan.experiments.length ? plan.experiments : [{ name: '' }]).map((e) => ({ ...e, key: nextKey++ })));
    const run = async (work: () => Promise<void>) => { setError(''); setBusy(true); try { await work(); } catch (e) { setError(messageOf(e)); } finally { setBusy(false); } };

    if (rows) return <div className="reading">
        <p className="lede">The tool only touches the experiments listed here, and only the JSON fields you tick.</p>
        <datalist id="flagNames">{names.map((n) => <option key={n} value={n} />)}</datalist>
        {rows.map((r) => <Row key={r.key} value={r} onNames={setNames} onRemove={() => setRows(rows.filter((x) => x.key !== r.key))}
            onChange={(more) => setRows((all) => all && all.map((x) => x.key === r.key ? { ...x, ...more } : x))} />)}
        <button type="button" onClick={() => setRows([...rows, { name: '', key: nextKey++ }])}><Plus />Add experiment</button>
        {error && <Notice tone="bad">{error}</Notice>}
        <div className="actions"><button className="primary" disabled={busy} onClick={() => run(async () => {
            const list = rows.map(({ key, ...e }) => ({ ...e, name: e.name.trim(), purpose: (e.purpose || '').trim(), context: (e.context || '').trim() })).filter((e) => e.name || e.purpose);
            onPlan(await send<Plan>('PUT', planPath(plan.id, '/experiments'), list));
            setRows(null);
        })}>Save experiments</button><button onClick={() => { setRows(null); setError(''); }}>Cancel</button></div>
    </div>;

    return <div className="reading">
        <p className="lede">The Unleash experiments this feature uses. The tool can set them for each case, on the development environment only.</p>
        {plan.experiments.map((e) => <section className="experiment" key={e.name}><h3>{e.name}</h3>{e.purpose && <p>{e.purpose}</p>}{e.context && <p className="hint">{e.context}</p>}
            <p className="hint">Cases can change {(e.changeable || []).map((p) => p || 'the value').join(', ') || 'only ON/OFF and the variant'}.</p></section>)}
        {error && <Notice tone="bad">{error}</Notice>}
        <div className="actions"><button className={plan.experiments.length ? '' : 'primary'} onClick={edit}>{plan.experiments.length ? 'Edit experiments' : 'Add experiments'}</button>
            {plan.experiments.length > 0 && <button className="primary" disabled={busy || !!pending} onClick={() => run(async () => { onPlan(await send<Plan>('POST', planPath(plan.id, '/flags/suggest'))); onSuggested(); })}>Suggest flags for the cases</button>}</div>
        {pending && plan.experiments.length > 0 && <p className="hint">Finish the proposed change in “Change with AI” before asking for flags.</p>}
    </div>;
}

function Row({ value, onChange, onRemove, onNames }: { value: Draft; onChange: (more: Partial<Experiment>) => void; onRemove: () => void; onNames: (n: string[]) => void }) {
    const [values, setValues] = useState<Record<string, unknown>>({});
    const [note, setNote] = useState('');
    const wanted = useRef('');
    const typing = useRef(0);
    const ticked = value.changeable || [];
    async function load(name: string) {
        wanted.current = name;
        setValues({});
        if (!name) { setNote(''); return; }
        setNote('Loading from Unleash…');
        try {
            const live = await api<LiveFlag>('/api/unleash/flags/' + encodeURIComponent(name));
            if (wanted.current !== name) return;
            const variants = variantsOf(live);
            setValues(Object.assign({}, ...variants.map((v) => v.payload ? jsonFields(v.payload.value) : {})));
            setNote('Variants: ' + (variants.map((v) => v.name).join(', ') || 'none') + '. Now ' + (live.enabled ? 'ON' : 'OFF') + ' in ' + live.environment + '.');
        } catch (e) { if (wanted.current === name) setNote(messageOf(e)); }
    }
    useEffect(() => { load(value.name.trim()); return () => clearTimeout(typing.current); }, []);
    function suggest(q: string) {
        clearTimeout(typing.current);
        if (q.trim().length < 3) return;
        typing.current = window.setTimeout(() => api<string[]>('/api/unleash/flags?q=' + encodeURIComponent(q.trim())).then(onNames, (e) => setNote(messageOf(e))), 350);
    }
    const paths = [...new Set([...Object.keys(values), ...ticked])];
    return <section className="flag-row">
        <div className="cols">
            <Field label="Name in Unleash"><input list="flagNames" value={value.name} placeholder="Start typing, e.g. locker"
                onChange={(e) => { onChange({ name: e.target.value, changeable: [] }); suggest(e.target.value); }} onBlur={() => { if (wanted.current !== value.name.trim()) load(value.name.trim()); }} /></Field>
            <Field label="What it is for"><input value={value.purpose || ''} placeholder="Shows an amount on the home Locker button" onChange={(e) => onChange({ purpose: e.target.value })} /></Field>
        </div>
        <Field label="What the JSON means"><textarea rows={2} value={value.context || ''} placeholder="TEST shows Save ₹X, CONTROL shows Save Instantly." onChange={(e) => onChange({ context: e.target.value })} /></Field>
        {paths.length > 0 && <fieldset className="plain"><legend className="field-label">JSON fields cases may change</legend>{paths.map((p) => <label className="tick" key={p}>
            <input type="checkbox" checked={ticked.includes(p)} onChange={(e) => onChange({ changeable: e.target.checked ? [...ticked, p] : ticked.filter((x) => x !== p) })} />
            <code>{p || 'the value'}</code><span className="hint">{p in values ? 'now ' + JSON.stringify(values[p]).slice(0, 60) : 'no longer in Unleash'}</span></label>)}</fieldset>}
        {note && <p className="hint">{note}</p>}
        <button type="button" className="quiet start" onClick={onRemove}>Remove experiment</button>
    </section>;
}
