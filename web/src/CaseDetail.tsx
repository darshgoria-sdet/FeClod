import { useState } from 'react';
import { Pencil, Play, Square, Trash2 } from 'lucide-react';
import { caseTitle, copyIssues, flagText, money, plural, STATUS, STATUSES, statusOf } from './logic.ts';
import type { Plan, PlanCase, Status } from './types.ts';
import { Mark, Notice } from './ui.tsx';

const KIND = { AUTOMATE: 'Automate', MANUAL: 'Manual', DEFERRED: 'Deferred' };

export function CaseDetail({ plan, c, running, busy, stopping, actions }: {
    plan: Plan; c: PlanCase; running: boolean; busy: boolean; stopping: boolean;
    actions: { automate: () => void; stop: () => void; edit: () => void; remove: () => void; copyFlags: () => void; result: (s: Status | null, note: string | null) => void; close: () => void };
}) {
    const run = c.lastRun;
    // A run after the QA's own result takes over, and then the picker must not show the old one.
    const byQa = c.statusSource === 'QA' && !!c.qaResult;
    const issues = copyIssues(c);
    const hasExpected = (c.expected || []).some(Boolean);
    const setup = !!(c.preconditions?.length || c.paymentMock || c.flags?.length);
    return <article className="case">
        <button className="quiet start back" onClick={actions.close}>Back to the list</button>
        <header>
            <p className="case-meta"><b>{c.id}</b> {KIND[c.kind]}{c.module ? ', ' + c.module : ''}</p>
            <h2>{caseTitle(c)}</h2>
            {c.expectedResult && <p className="case-expected">{c.expectedResult}</p>}
            {c.kindReason && <p className="hint">{c.kindReason}</p>}
            <div className="actions">
                {running ? <button className="danger" disabled={stopping} onClick={actions.stop}><Square />{stopping ? 'Stopping…' : 'Stop'}</button>
                    : c.kind === 'AUTOMATE' && <button className="primary" disabled={busy} title={busy ? 'A run is going on already' : undefined} onClick={actions.automate}><Play />Automate this case</button>}
                <button onClick={actions.edit}><Pencil />Edit</button>
                <button className="quiet" onClick={actions.remove}><Trash2 />Delete</button>
            </div>
        </header>

        <section className={'result r-' + statusOf(c)}>
            <div className="result-head"><Mark status={statusOf(c)} running={running} /><b>{running ? 'Running now' : STATUS[statusOf(c)]}</b>
                <span className="hint">{running ? '' : c.statusSource === 'QA' ? 'set by QA' : c.statusSource === 'automation' ? 'from the automated run' : ''}</span>
                <select aria-label="Set the result by hand" value={byQa ? c.qaResult!.status : ''} onChange={(e) => actions.result((e.target.value || null) as Status | null, null)}>
                    <option value="">{run ? 'Use the run’s result' : 'Set result by hand'}</option>{STATUSES.map((s) => <option key={s} value={s}>{STATUS[s]}</option>)}</select></div>
            {byQa ? <QaNote key={c.id + c.qaResult!.status + (c.qaResult!.note || '')} note={c.qaResult!.note || ''} onSave={(note) => actions.result(c.qaResult!.status, note || null)} />
                : c.qaResult?.note && <p>Earlier QA note: {c.qaResult.note}</p>}
            {run?.reason && <p>{run.reason}</p>}
            {issues.length > 0 && <div><b>Copy on screen differs</b><ul>{issues.map((s) => <li key={s}>{s}</li>)}</ul></div>}
            {run && (run.modelCalls > 0 || run.remembered > 0) && <p className="hint">{plural(run.modelCalls, 'AI call')}, {plural(run.remembered, 'step')} done from memory
                {run.quickCalls ? ', ' + run.quickCalls + ' on Haiku' : ''}{run.dollars ? ', about ' + money(run.dollars) : ''}</p>}
        </section>

        {setup && <section><h3>Before it runs</h3>
            {c.preconditions && c.preconditions.length > 0 && <><p className="hint">Set by hand</p><ul>{c.preconditions.map((p) => <li key={p}>{p}</li>)}</ul></>}
            {c.paymentMock && <p>Payment mock: autopay {c.paymentMock.autoPay}, manual pay {c.paymentMock.manualPay}</p>}
            {c.flags && c.flags.length > 0 && <><p className="hint">Unleash flags, set by the tool and put back after</p><ul>{c.flags.map((f) => <li key={f.name} title={f.payload || ''}>{flagText(f)}</li>)}</ul>
                <button className="quiet start" onClick={actions.copyFlags}>Copy these flags to the cases shown</button></>}</section>}

        <section><h3>Steps</h3>
            {c.steps.length ? <table className="steps"><thead><tr><th scope="col"><span className="sr">Number</span></th><th scope="col">Do this</th>{hasExpected && <th scope="col">Expect this</th>}</tr></thead>
                <tbody>{c.steps.map((s, i) => <tr key={i}><td>{i + 1}</td><td>{s}</td>{hasExpected && <td>{c.expected?.[i]}</td>}</tr>)}</tbody></table>
                : <Notice>No steps yet. Edit the case to add them.</Notice>}</section>

        {((c.covers && c.covers.length > 0) || c.screen) && <section><h3>Covers</h3>
            <ul className="covers">{(c.covers || []).map((r) => <li key={r}><b>{r}</b> {plan.requirements.find((x) => x.id === r)?.text}</li>)}</ul>
            {c.screen && <p className="hint">Design screen: {c.screen}</p>}</section>}
    </article>;
}

function QaNote({ note, onSave }: { note: string; onSave: (n: string) => void }) {
    const [text, setText] = useState(note);
    return <form className="qa-note" onSubmit={(e) => { e.preventDefault(); onSave(text.trim()); }}>
        <input aria-label="What you saw" placeholder="What did you see? Optional" value={text} onChange={(e) => setText(e.target.value)} />
        {text.trim() !== note && <button>Save note</button>}</form>;
}
