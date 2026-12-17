import { useState } from 'react';
import { api, messageOf, planPath, send } from './api.ts';
import { caseTitle, diff, plural } from './logic.ts';
import type { Plan } from './types.ts';
import { Notice } from './ui.tsx';

/** Say what changed; the model proposes edits; a person reads each and applies what is right. */
export function Revise({ plan, shown, text, onText, onPlan }: { plan: Plan; shown: string[]; text: string; onText: (t: string) => void; onPlan: (p: Plan) => void }) {
    const r = plan.revision;
    const [off, setOff] = useState<string[]>([]);
    const [shownOnly, setShownOnly] = useState(false);
    const [error, setError] = useState('');
    const [busy, setBusy] = useState(false);
    const filtered = shown.length < plan.cases.length;
    const run = async (work: () => Promise<void>) => { setError(''); setBusy(true); try { await work(); } catch (e) { setError(messageOf(e)); } finally { setBusy(false); } };
    const clear = () => api<Plan>(planPath(plan.id, '/revise'), { method: 'DELETE' });
    const discard = () => run(async () => { onPlan(await clear()); setOff([]); });

    if (!r || r.state === 'FAILED') return <form className="reading" onSubmit={(e) => { e.preventDefault(); run(async () => {
        if (!text.trim()) throw new Error('Say what changed first.');
        onPlan(await send<Plan>('POST', planPath(plan.id, '/revise'), { instruction: text.trim(), caseIds: shownOnly && filtered ? shown : [] }));
        setOff([]);
    }); }}>
        <p className="lede">Say what changed in the app or the plan. You see every edit before it is applied.</p>
        {r && <Notice tone="bad" action={<button type="button" onClick={discard}>Clear</button>}>Could not work out the changes: {r.message}</Notice>}
        <textarea rows={4} aria-label="What changed" value={text} onChange={(e) => onText(e.target.value)} placeholder={'The Buy Gold button on home is now called "Save Instantly".\nThe minimum amount is now ₹50.\nMake every coupon case manual.'} />
        {filtered && <label className="tick"><input type="checkbox" checked={shownOnly} onChange={(e) => setShownOnly(e.target.checked)} />Only the {plural(shown.length, 'case')} shown by the current filter</label>}
        {error && <Notice tone="bad">{error}</Notice>}
        <div className="actions"><button className="primary" disabled={busy}>Propose changes</button></div>
    </form>;

    const picked = r.changes.filter((c) => !off.includes(c.caseId)).map((c) => c.caseId);
    return <div className="reading">
        <blockquote>{r.instruction}</blockquote>
        {r.state === 'WORKING' ? <Notice>Working out which cases change… {r.message}</Notice>
            : !r.changes.length ? <><Notice>{r.message || 'No case needs changing for that.'}</Notice><div className="actions"><button onClick={discard}>OK</button></div></>
            : <>
                {r.message && <Notice tone="warn">{r.message}</Notice>}
                <div className="actions sticky-top"><button className="primary" disabled={busy || !picked.length} onClick={() => run(async () => {
                    let next = await send<Plan>('POST', planPath(plan.id, '/revise/apply'), { caseIds: picked });
                    // What was not ticked is not wanted: applying is the end of this proposal.
                    if (next.revision) next = await clear();
                    onPlan(next);
                    onText('');
                    setOff([]);
                })}>Apply {plural(picked.length, 'change')}</button>
                    <button disabled={busy} onClick={discard}>Discard all</button>
                    <button className="quiet" onClick={() => setOff(picked.length ? r.changes.map((c) => c.caseId) : [])}>{picked.length ? 'Select none' : 'Select all'}</button></div>
                {r.changes.map((ch) => {
                    const before = plan.cases.find((c) => c.id === ch.caseId);
                    const d = before && diff(before, ch.after);
                    return <section className="change" key={ch.caseId}><label className="tick"><input type="checkbox" checked={!off.includes(ch.caseId)}
                        onChange={(e) => setOff(e.target.checked ? off.filter((x) => x !== ch.caseId) : [...off, ch.caseId])} /><b>{ch.caseId}</b> {before ? caseTitle(before) : 'Deleted since'}</label>
                        {ch.why && <p className="hint">{ch.why}</p>}
                        {d && <div className="diff">{d.removed.map((l) => <del key={l}>{l}</del>)}{d.added.map((l) => <ins key={l}>{l}</ins>)}{!d.removed.length && !d.added.length && <span>No visible difference.</span>}</div>}</section>;
                })}
            </>}
        {error && <Notice tone="bad">{error}</Notice>}
    </div>;
}
