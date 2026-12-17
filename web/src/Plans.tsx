import { useCallback, useEffect, useMemo, useRef, useState, type ReactNode } from 'react';
import { FileText, Play, Plus, Search, Square, Trash2 } from 'lucide-react';
import { api, messageOf, planPath, send } from './api.ts';
import { CaseDetail } from './CaseDetail.tsx';
import { CaseEditor } from './CaseEditor.tsx';
import { Experiments } from './Experiments.tsx';
import { NewPlan } from './NewPlan.tsx';
import { Revise } from './Revise.tsx';
import { byModule, caseTitle, copyIssues, coverage, flagText, likelyCost, matches, money, NO_FILTER, plural, STATUS, STATUSES, statusOf, type Filter } from './logic.ts';
import type { Batch, Plan, PlanCase, PlanSummary, Spend, Status } from './types.ts';
import { Mark, Notice, useAsk } from './ui.tsx';

type Tab = 'cases' | 'requirements' | 'questions' | 'experiments' | 'change' | 'sources';
const fromHash = () => { const [plan, caseId] = location.hash.slice(1).split('/').map(decodeURIComponent); return { plan: plan || '', caseId: caseId || '' }; };
const stored = (key: string) => { try { return localStorage.getItem(key); } catch { return null; } };

export function Plans() {
    const [plans, setPlans] = useState<PlanSummary[] | null>(null);
    const [plan, setPlan] = useState<Plan | null>(null);
    const [creating, setCreating] = useState(false);
    const [batch, setBatch] = useState<Batch | null>(null);
    const [stopping, setStopping] = useState(false);
    const [spend, setSpend] = useState<Spend | null>(null);
    const [remembered, setRemembered] = useState(0);
    const [held, setHeld] = useState<string[]>([]);
    const [ready, setReady] = useState({ modelConfigured: true, figmaConfigured: true });
    const [error, setError] = useState('');
    const [ask, confirm] = useAsk();
    const planId = useRef('');
    const awaiting = useRef(0);
    const wasRunning = useRef(false);

    const fail = (e: unknown) => setError(messageOf(e));
    const loadList = useCallback(async () => setPlans(await api<PlanSummary[]>('/api/plans')), []);
    const loadExtras = useCallback(async () => {
        api<{ steps: number }>('/api/step-memory').then((r) => setRemembered(r.steps), () => setRemembered(0));
        api<Spend>('/api/spend').then(setSpend, () => setSpend(null));
        api<{ running: boolean; flags: string[] }>('/api/unleash/held').then((h) => setHeld(h.running ? [] : h.flags), () => { /* the run's own result says what went wrong */ });
    }, []);
    const refresh = useCallback(async () => {
        const id = planId.current;
        if (!id) return;
        const fresh = await api<Plan>(planPath(id));
        if (planId.current === id) setPlan(fresh);
    }, []);

    const open = useCallback(async (id: string) => {
        setError('');
        setCreating(false);
        planId.current = id;
        try {
            const p = await api<Plan>(planPath(id));
            if (planId.current === id) setPlan(p);
        } catch (e) { planId.current = ''; setPlan(null); history.replaceState(null, '', location.pathname); fail(e); }
    }, []);

    useEffect(() => {
        loadList().catch(fail);
        loadExtras();
        api<typeof ready>('/api/plans/setup').then(setReady, fail);
        const go = () => { const id = fromHash().plan; if (id && id !== planId.current) open(id); };
        go();
        addEventListener('hashchange', go);
        return () => removeEventListener('hashchange', go);
    }, []);

    // A run may be started from another tab, so the batch is always watched, only slower when idle.
    const working = plan?.status === 'DRAFTING' || plan?.revision?.state === 'WORKING';
    const running = !!batch?.running;
    useEffect(() => {
        let stop = false, timer = 0;
        const tick = async () => {
            if (document.hidden && !running && !working) { timer = window.setTimeout(tick, 5000); return; }
            try {
                const b = await api<Batch>('/api/flow/autonomous/batch/status');
                if (stop) return;
                if (b.running) awaiting.current = 0;
                const starting = !b.running && Date.now() < awaiting.current;
                if (!starting) setBatch(b);
                const finished = wasRunning.current && !b.running && !starting;
                wasRunning.current = b.running || starting;
                if (b.running || starting || finished || working) await refresh();
                if (finished) { setStopping(false); loadExtras(); await loadList(); }
            } catch (e) { if (!stop && (running || working)) fail(e); }
            if (!stop) timer = window.setTimeout(tick, working ? 2000 : running ? 3000 : 10000);
        };
        timer = window.setTimeout(tick, batch ? (working ? 2000 : running ? 3000 : 10000) : 0);
        return () => { stop = true; clearTimeout(timer); };
    }, [working, running, plan?.id]);
    useEffect(() => { if (plan) loadList().catch(fail); }, [plan]);

    async function stop() {
        setStopping(true);
        try { await send('POST', '/api/flow/autonomous/batch/stop'); } catch (e) { setStopping(false); fail(e); }
    }

    // The autopilot cannot set up an account, so a person confirms they have, with the exact list
    // in front of them, before the phone is handed over.
    async function automate(cases: PlanCase[], cheaper: boolean) {
        if (!cases.length || !plan) return;
        const pre = [...new Set(cases.flatMap((c) => c.preconditions || []))];
        const flags = [...new Set(cases.flatMap((c) => (c.flags || []).map(flagText)))];
        const pays = cases.filter((c) => c.paymentMock).length;
        const cost = likelyCost(cases, plan.cases);
        const list = (items: string[]) => <ul>{items.map((i) => <li key={i}>{i}</li>)}</ul>;
        const yes = await confirm({
            title: 'Automate ' + plural(cases.length, 'case') + ' on the connected phone?', yes: 'Start',
            body: <>
                {pre.length > 0 && <><h3>Set these by hand first</h3>{list(pre)}</>}
                {flags.length > 0 && <><h3>Unleash flags the tool sets, then puts back</h3>{list(flags)}<Notice tone="warn">They change for everyone on the development environment while this runs.</Notice></>}
                {pays > 0 && <p>{plural(pays, 'case sets', 'cases set')} the staging payment mock through Dev Tools first.</p>}
                <p>Each case starts from the home screen.{spend && <> Likely AI cost: about {money(cost)}{cheaper ? ', less with cheaper runs on' : ''}. Spent today: {money(spend.dollars)}.</>}</p>
                {spend && spend.budget > 0 && spend.dollars + cost > spend.budget && <Notice tone="warn">This may go over the ${spend.budget} daily budget. The run stops if the budget ends, so consider fewer cases.</Notice>}
            </>,
        });
        if (!yes) return;
        setError('');
        try {
            await send('POST', planPath(plan.id, '/automate'), { caseIds: cases.map((c) => c.id), cheaperFirst: cheaper });
            awaiting.current = Date.now() + 15000;
            wasRunning.current = true;
            setBatch({ running: true, cases: cases.map((c) => ({ name: c.name, state: 'waiting' })) });
        } catch (e) { fail(e); }
    }

    async function restoreFlags(force = false): Promise<void> {
        try {
            const r = await api<{ problems: string[] }>('/api/unleash/restore?force=' + force, { method: 'POST' });
            setError(r.problems.join(' '));
            if (r.problems.length && !force && await confirm({ title: 'Put the flags back anyway?', yes: 'Put them back', body: <>{r.problems.map((p) => <p key={p}>{p}</p>)}<p>They go back to how they were before the run.</p></> })) return restoreFlags(true);
        } catch (e) { fail(e); }
        loadExtras();
    }

    const done = (batch?.cases || []).filter((c) => c.state === 'finished' || c.state === 'skipped').length;
    const now = (batch?.cases || []).find((c) => c.state === 'running');
    return <div className="plans">
        <aside className="plan-nav">
            <h1>Test plans</h1>
            <button className="primary" onClick={() => { setCreating(true); setError(''); }}><Plus />New plan</button>
            <nav aria-label="Plans">{plans?.map((p) => <a key={p.id} href={'#' + encodeURIComponent(p.id)} aria-current={!creating && plan?.id === p.id ? 'true' : undefined} onClick={() => setCreating(false)}>
                <b>{p.title || 'Untitled'}</b>
                {p.status === 'READY' ? <><MiniBar results={p.results} total={p.cases} /><span>{plural(p.cases, 'case')}, {p.cases - (p.results?.NOT_RUN ?? p.cases)} run</span></>
                    : <span>{p.status === 'DRAFTING' ? 'Drafting…' : 'Drafting failed'}</span>}</a>)}
                {plans && !plans.length && <p className="hint">No plans yet.</p>}</nav>
        </aside>
        <main className="plan-main">
            <div className="banners">
                {error && <Notice tone="bad" action={<button className="quiet" onClick={() => setError('')}>Dismiss</button>}>{error}</Notice>}
                {!ready.modelConfigured && <Notice tone="warn">No Bifrost API key is set, so plans cannot be drafted or run yet. <a href="/setup">Add it in Setup</a>.</Notice>}
                {held.length > 0 && <Notice tone="warn" action={<button onClick={() => restoreFlags()}>Put them back</button>}>An earlier run left these Unleash flags on test values: <b>{held.join(', ')}</b></Notice>}
                {running && <div className="run-bar" role="status"><div><b>{done} of {batch!.cases?.length || 0} done</b> {now ? 'Now running ' + caseTitle({ name: now.name } as PlanCase) : 'Getting the phone ready'}. <a href="/">Watch the phone</a>
                    <progress max={batch!.cases?.length || 1} value={done} /></div><button className="danger" disabled={stopping} onClick={stop}><Square />{stopping ? 'Stopping…' : 'Stop automation'}</button></div>}
            </div>
            {creating ? <NewPlan figmaReady={ready.figmaConfigured} onCancel={() => setCreating(false)} onDone={(p) => { planId.current = p.id; setPlan(p); setCreating(false); location.hash = encodeURIComponent(p.id); loadList().catch(fail); }} />
                : plan ? <PlanView key={plan.id} plan={plan} batch={batch} stopping={stopping} spend={spend} remembered={remembered} confirm={confirm} fail={fail}
                    onPlan={(p) => { setPlan(p); }} refresh={refresh} automate={automate} stop={stop}
                    forget={async () => { if (await confirm({ title: 'Forget every remembered step?', yes: 'Forget them', danger: true, body: <p>The next runs ask the AI again and learn them afresh.</p> })) try { setRemembered((await api<{ steps: number }>('/api/step-memory', { method: 'DELETE' })).steps); } catch (e) { fail(e); } }}
                    onDeleted={() => { planId.current = ''; setPlan(null); history.replaceState(null, '', location.pathname); loadList().catch(fail); }} />
                : plans && !fromHash().plan && <div className="empty"><FileText aria-hidden="true" /><h2>{plans.length ? 'Pick a plan' : 'Start with a PRD'}</h2>
                    <p>{plans.length ? 'Choose one on the left to see its cases, or start a new one.' : 'Upload the PRD and the design. You get test cases to review, then run on the phone.'}</p>
                    {!plans.length && <button className="primary" onClick={() => setCreating(true)}><Plus />New plan</button>}</div>}
        </main>
        {ask}
    </div>;
}

function MiniBar({ results, total }: { results?: PlanSummary['results']; total: number }) {
    return <span className="mini" aria-hidden="true">{results && STATUSES.filter((s) => results[s]).map((s) => <i key={s} className={'f-' + s} style={{ width: 100 * results[s]! / total + '%' }} />)}</span>;
}

function PlanView({ plan, batch, stopping, spend, remembered, confirm, fail, onPlan, refresh, automate, stop, forget, onDeleted }: {
    plan: Plan; batch: Batch | null; stopping: boolean; spend: Spend | null; remembered: number;
    confirm: ReturnType<typeof useAsk>[1]; fail: (e: unknown) => void; onPlan: (p: Plan) => void; refresh: () => Promise<void>;
    automate: (cases: PlanCase[], cheaper: boolean) => void; stop: () => void; forget: () => void; onDeleted: () => void;
}) {
    const [tab, setTab] = useState<Tab>('cases');
    const [filter, setFilter] = useState<Filter>(NO_FILTER);
    const [picked, setPicked] = useState<string[]>([]);
    const [caseId, setCaseId] = useState(fromHash().caseId);
    const [editing, setEditing] = useState<PlanCase | null>(null);
    const [cheaperOn, setCheaperOn] = useState(stored('cheaperRuns') === 'yes');
    const [change, setChange] = useState('');
    const dirty = useRef(false);
    useEffect(() => { dirty.current = false; }, [editing]);
    const list = useRef<HTMLDivElement>(null);
    const detail = useRef<HTMLDivElement>(null);

    const shown = useMemo(() => plan.cases.filter((c) => matches(c, filter)), [plan.cases, filter]);
    const groups = useMemo(() => byModule(shown), [shown]);
    const ordered = groups.flatMap(([, cases]) => cases);
    const current = plan.cases.find((c) => c.id === caseId);
    const running = !!batch?.running;
    const isNow = (c: PlanCase) => running && (batch!.cases || []).some((x) => x.name === c.name && x.state === 'running');
    const cheaper = !!spend?.cheaperAvailable && cheaperOn;
    const filtered = shown.length < plan.cases.length;
    const chosen = plan.cases.filter((c) => c.id && picked.includes(c.id) && c.kind === 'AUTOMATE');
    const targets = chosen.length ? chosen : shown.filter((c) => c.kind === 'AUTOMATE');

    async function leaveEditor() {
        return !editing || !dirty.current || confirm({ title: 'Leave without saving?', yes: 'Leave', danger: true, body: <p>The changes to {editing.id || 'the new case'} are not saved.</p> });
    }
    async function show(id: string, from: 'list' | 'jump' = 'list') {
        if (!await leaveEditor()) return;
        setEditing(null);
        setCaseId(id);
        setTab('cases');
        history.replaceState(null, '', '#' + encodeURIComponent(plan.id) + (id ? '/' + encodeURIComponent(id) : ''));
        detail.current?.scrollTo(0, 0);
        if (from === 'jump') {
            setFilter((f) => { const c = plan.cases.find((x) => x.id === id); return c && !matches(c, f) ? NO_FILTER : f; });
            setTimeout(() => list.current?.querySelector('[aria-current]')?.scrollIntoView({ block: 'center' }), 50);
        }
    }
    function arrows(e: React.KeyboardEvent) {
        if (e.key !== 'ArrowDown' && e.key !== 'ArrowUp') return;
        const rows = [...list.current!.querySelectorAll<HTMLButtonElement>('.row-open')];
        const next = rows[rows.indexOf(document.activeElement as HTMLButtonElement) + (e.key === 'ArrowDown' ? 1 : -1)];
        if (next) { e.preventDefault(); next.focus(); }
    }
    const change$ = async (work: () => Promise<unknown>) => { try { await work(); await refresh(); } catch (e) { fail(e); } };

    async function remove(c: PlanCase) {
        if (!await confirm({ title: 'Delete case ' + c.id + '?', yes: 'Delete case', danger: true, body: <p>{caseTitle(c)}</p> })) return;
        await change$(() => api(planPath(plan.id, '/cases/' + encodeURIComponent(c.id!)), { method: 'DELETE' }));
        show('');
    }
    async function copyFlags(from: PlanCase) {
        const to = shown.filter((c) => c.id !== from.id && c.kind === 'AUTOMATE');
        if (!to.length) { fail(new Error('No other automated case is shown. Pick a filter that shows the ones you want.')); return; }
        if (!await confirm({ title: 'Copy these flags to ' + plural(to.length, 'case') + '?', yes: 'Copy flags', body: <><ul>{from.flags!.map((f) => <li key={f.name}>{flagText(f)}</li>)}</ul><p>They replace any flags on {to.map((c) => c.id).join(', ')}.</p></> })) return;
        await change$(() => send('POST', planPath(plan.id, '/flags'), { caseIds: to.map((c) => c.id), flags: from.flags }));
    }
    async function removePlan() {
        if (!await confirm({ title: 'Delete the plan “' + (plan.title || 'Untitled') + '”?', yes: 'Delete plan', danger: true, body: <p>Its {plural(plan.cases.length, 'case')} and results are deleted. Recorded flows and generated code are kept.</p> })) return;
        try { await api(planPath(plan.id), { method: 'DELETE' }); onDeleted(); } catch (e) { fail(e); }
    }
    async function pick(next: Tab) { if (next === tab || await leaveEditor()) { if (next !== tab) setEditing(null); setTab(next); } }

    const uncovered = useMemo(() => { const by = coverage(plan); return plan.requirements.filter((r) => r.testable && !by.has(r.id)).length; }, [plan]);
    const tabs: [Tab, string, ReactNode][] = [
        ['cases', 'Test cases', plan.cases.length],
        ['requirements', 'Requirements', uncovered ? <em title={uncovered + ' with no case'}>{plan.requirements.length}, {uncovered} uncovered</em> : plan.requirements.length],
        ['questions', 'Open questions', plan.openQuestions.length],
        ['experiments', 'Experiments', plan.experiments.length],
        ['change', 'Change with AI', plan.revision?.state === 'READY' && plan.revision.changes.length ? <em>{plan.revision.changes.length} to review</em> : null],
        ['sources', 'Sources', plan.notes.length + plan.figmaSkipped.length ? <em>{plural(plan.notes.length + (plan.figmaSkipped.length ? 1 : 0), 'note')}</em> : null],
    ];
    const count = (s: Status) => plan.cases.filter((c) => statusOf(c) === s).length;
    const issues = plan.cases.filter((c) => copyIssues(c).length).length;

    return <>
        <header className="plan-head">
            <div className="plan-title"><h1>{plan.title || 'Untitled plan'}</h1>
                <div className="actions"><button className="quiet" aria-label="Delete plan" title="Delete plan" onClick={removePlan}><Trash2 /></button>
                    {plan.status === 'READY' && <button className="primary" disabled={!targets.length || running} onClick={() => automate(targets, cheaper)}><Play />Automate {chosen.length ? targets.length + ' selected' : filtered ? targets.length + ' shown' : 'all ' + targets.length}</button>}</div></div>
            {plan.status === 'DRAFTING' && <Notice>Drafting… {plan.statusMessage}</Notice>}
            {plan.status === 'FAILED' && <Notice tone="bad">Drafting failed: {plan.statusMessage}</Notice>}
            {plan.cases.length > 0 && <div className="strip" role="group" aria-label="Every case by result">{byModule(plan.cases).map(([m, cases]) => <span key={m} className="strip-group" style={{ flexGrow: cases.length }}>
                {cases.map((c) => <button key={c.id} tabIndex={-1} className={'f-' + statusOf(c) + (c.id === caseId ? ' on' : '') + (isNow(c) ? ' now' : '') + (matches(c, filter) ? '' : ' out')} title={c.id + ' ' + caseTitle(c) + ': ' + STATUS[statusOf(c)]} aria-label={c.id + ', ' + STATUS[statusOf(c)]} onClick={() => show(c.id!, 'jump')} />)}</span>)}</div>}
            <div className="tabs" role="tablist">{tabs.map(([id, name, n]) => <button key={id} role="tab" aria-selected={tab === id} onClick={() => pick(id)}>{name}{n !== null && <span>{n}</span>}</button>)}</div>
        </header>

        {tab === 'cases' && <>
            <div className="toolbar">
                <div className="filters" role="group" aria-label="Filter by result">
                    <button aria-pressed={filter.status === 'ALL'} onClick={() => setFilter({ ...filter, status: 'ALL' })}>All {plan.cases.length}</button>
                    {STATUSES.filter((s) => count(s) || filter.status === s).map((s) => <button key={s} aria-pressed={filter.status === s} onClick={() => setFilter({ ...filter, status: s })}><i className={'f-' + s} />{STATUS[s]} {count(s)}</button>)}
                    {(issues > 0 || filter.status === 'COPY') && <button aria-pressed={filter.status === 'COPY'} onClick={() => setFilter({ ...filter, status: 'COPY' })}>Copy differs {issues}</button>}
                </div>
                <select aria-label="How it runs" value={filter.kind} onChange={(e) => setFilter({ ...filter, kind: e.target.value })}><option value="ALL">Automated and manual</option><option value="AUTOMATE">Automate</option><option value="MANUAL">Manual</option><option value="DEFERRED">Deferred</option></select>
                <span className="search"><Search aria-hidden="true" /><input type="search" aria-label="Search cases" placeholder="Search cases" value={filter.text} onChange={(e) => setFilter({ ...filter, text: e.target.value })} /></span>
                <button onClick={async () => { if (await leaveEditor()) { setCaseId(''); setEditing({ id: null, name: '', kind: 'AUTOMATE', covers: [], preconditions: [], steps: [], expected: [] }); } }}><Plus />Add case</button>
            </div>
            <div className={'split' + (current || editing ? ' has-detail' : '')}>
                <div className="case-list" ref={list} onKeyDown={arrows}>
                    {groups.map(([m, cases]) => <section key={m}>{m && <h3>{m}<span>{cases.length}</span></h3>}
                        {cases.map((c) => <div key={c.id} className="row" aria-current={c.id === caseId ? 'true' : undefined}>
                            <input type="checkbox" aria-label={'Select ' + c.id} disabled={c.kind !== 'AUTOMATE'} checked={picked.includes(c.id!)} onChange={(e) => setPicked(e.target.checked ? [...picked, c.id!] : picked.filter((x) => x !== c.id))} />
                            <button className="row-open" onClick={() => show(c.id!)}><Mark status={statusOf(c)} running={isNow(c)} /><span className="row-id">{c.id}</span><span className="row-title">{caseTitle(c)}</span>{c.kind !== 'AUTOMATE' && <span className="tag">{c.kind === 'MANUAL' ? 'Manual' : 'Deferred'}</span>}</button></div>)}</section>)}
                    {!ordered.length && <div className="empty small">{plan.cases.length ? <><p>No case matches.</p><button onClick={() => setFilter(NO_FILTER)}>Show all cases</button></> : <p>{plan.status === 'DRAFTING' ? 'The cases appear here when the draft is ready.' : 'No cases yet.'}</p>}</div>}
                    <footer>{picked.length > 0 && <button className="quiet start" onClick={() => setPicked([])}>Clear selection</button>}
                        {spend?.cheaperAvailable && <label className="tick" title="Haiku picks the simple steps. Sonnet takes over on trouble and decides every pass or fail that needs judgement."><input type="checkbox" checked={cheaperOn} onChange={(e) => { setCheaperOn(e.target.checked); try { localStorage.setItem('cheaperRuns', e.target.checked ? 'yes' : 'no'); } catch { /* this visit only */ } }} />Cheaper runs, Haiku first</label>}
                        {remembered > 0 && <p className="hint">{plural(remembered, 'step is', 'steps are')} remembered from earlier runs and need no AI. <button className="quiet" onClick={forget}>Forget</button></p>}</footer>
                </div>
                <div className="case-pane" ref={detail}>
                    {editing ? <CaseEditor key={editing.id || 'new'} plan={plan} original={editing} onDirty={() => { dirty.current = true; }} onCancel={() => setEditing(null)} onSaved={async () => { await refresh(); setEditing(null); }} />
                        : current ? <CaseDetail plan={plan} c={current} running={isNow(current)} busy={running} stopping={stopping} actions={{
                            automate: () => automate([current], cheaper), stop, edit: () => setEditing(current), remove: () => remove(current), copyFlags: () => copyFlags(current), close: () => show(''),
                            result: (status, note) => change$(() => send('PUT', planPath(plan.id, '/cases/' + encodeURIComponent(current.id!) + '/result'), { status, note })),
                        }} /> : <div className="empty small"><p>Pick a case to see its steps and last result.</p></div>}
                </div>
            </div></>}

        {tab !== 'cases' && <div className="tab-body">
            {tab === 'requirements' && <Requirements plan={plan} onCase={(id) => show(id, 'jump')} />}
            {tab === 'questions' && <div className="reading">{plan.openQuestions.length ? <><p className="lede">The PRD and the design do not answer these. Ask product or design, then use “Change with AI” to update the cases.</p><ol className="questions">{plan.openQuestions.map((q) => <li key={q}>{q}</li>)}</ol></> : <p className="lede">No open questions.</p>}</div>}
            {tab === 'experiments' && <Experiments plan={plan} onPlan={onPlan} onSuggested={() => setTab('change')} />}
            {tab === 'change' && <Revise plan={plan} shown={shown.map((c) => c.id!)} text={change} onText={setChange} onPlan={onPlan} />}
            {tab === 'sources' && <Sources plan={plan} />}
        </div>}
    </>;
}

function Requirements({ plan, onCase }: { plan: Plan; onCase: (id: string) => void }) {
    const by = coverage(plan);
    return <table className="reqs"><thead><tr><th scope="col">ID</th><th scope="col">Requirement</th><th scope="col">From</th><th scope="col">Cases</th></tr></thead><tbody>{plan.requirements.map((r) => {
        const cases = by.get(r.id) || [];
        return <tr key={r.id}><td><b>{r.id}</b></td><td>{r.text}{r.note && <p className="hint">{r.note}</p>}</td><td className="hint">{r.source}</td><td>{cases.length
            ? cases.map((c) => <button key={c.id} className="jump" title={caseTitle(c)} onClick={() => onCase(c.id!)}><Mark status={statusOf(c)} />{c.id}</button>)
            : r.testable ? <b className="gap">No case covers this</b> : <span className="hint">Not testable on a phone</span>}</td></tr>;
    })}</tbody></table>;
}

function Sources({ plan }: { plan: Plan }) {
    const links = (plan.figmaUrl || '').trim().split(/\s+/).filter((u) => /^https:\/\//.test(u));
    return <div className="reading">
        {plan.notes.map((n) => <Notice key={n} tone="warn">{n}</Notice>)}
        {plan.figmaSkipped.length > 0 && <Notice tone="warn">Not read, over the screen limit: {plan.figmaSkipped.join(', ')}. Link a smaller section to include them.</Notice>}
        <dl><dt>PRD</dt><dd>{plan.prdName || 'Pasted text'}</dd>
            {plan.entryPath && <><dt>Reached from home by</dt><dd>{plan.entryPath}</dd></>}
            {links.length > 0 && <><dt>Figma</dt><dd>{links.map((u, i) => <a key={u} href={u} target="_blank" rel="noopener">Link {i + 1}</a>)}</dd></>}
            {plan.figmaScreens.length > 0 && <><dt>Design screens read</dt><dd>{plan.figmaScreens.join(', ')}</dd></>}
            {plan.screenshots.length > 0 && <><dt>Screenshots</dt><dd><ul>{plan.screenshots.map((s) => <li key={s}>{s}</li>)}</ul></dd></>}
            {plan.techDocs.length > 0 && <><dt>Tech documentation</dt><dd>{plan.techDocs.join(', ')}</dd></>}</dl>
    </div>;
}
