import { useEffect, useState, type FormEvent, type ReactNode } from 'react';
import { api, messageOf, send } from './api.ts';
import { Field, Notice } from './ui.tsx';

interface Key { set: boolean; ending?: string | null }
interface State { bifrost: Key; figma: Key; unleash: Key; unleashUrl?: string; model?: string; repoPath?: string; repoProblem?: string | null }
type Checks = Record<string, { ok: boolean | null; message?: string | null }>;

const saved = (k: Key | undefined, empty: string) => k?.set ? 'Saved' + (k.ending ? ', ends in ' + k.ending : '') + '. Paste a new one to replace it.' : empty;

function Result({ check, waiting }: { check?: Checks[string]; waiting: boolean }) {
    if (waiting) return <span className="check">Checking…</span>;
    if (!check?.message) return null;
    return <span className={'check ' + (check.ok === true ? 'ok' : check.ok === false ? 'bad' : '')}>{check.message}</span>;
}

function Part({ title, about, children }: { title: string; about: ReactNode; children: ReactNode }) {
    return <section className="setup-part"><div><h2>{title}</h2><p className="hint">{about}</p></div><div className="setup-fields">{children}</div></section>;
}

export function Setup() {
    const [state, setState] = useState<State | null>(null);
    const [checks, setChecks] = useState<Checks | null>(null);
    const [checking, setChecking] = useState(false);
    const [busy, setBusy] = useState(false);
    const [error, setError] = useState('');
    const [keys, setKeys] = useState({ bifrostKey: '', figmaToken: '', unleashToken: '', unleashUrl: '', model: '' });
    const [repo, setRepo] = useState('');

    const take = (s: State) => {
        setState(s);
        setKeys({ bifrostKey: '', figmaToken: '', unleashToken: '', unleashUrl: s.unleashUrl || '', model: s.model || '' });
    };
    async function check() {
        setChecking(true);
        try { setChecks(await api<Checks>('/api/setup/checks')); } finally { setChecking(false); }
    }
    const guarded = (work: () => Promise<void>) => async (e?: FormEvent) => {
        e?.preventDefault();
        setError('');
        setBusy(true);
        try { await work(); } catch (x) { setError(messageOf(x)); } finally { setBusy(false); }
    };
    useEffect(() => { guarded(async () => { const s = await api<State>('/api/setup'); take(s); setRepo(s.repoPath || ''); await check(); })(); }, []);

    const input = (name: keyof typeof keys, placeholder: string, secret = true) => <input type={secret ? 'password' : 'text'} value={keys[name]}
        placeholder={placeholder} autoComplete={secret ? 'new-password' : 'off'} spellCheck={false} onChange={(e) => setKeys({ ...keys, [name]: e.target.value })} />;
    const missing = state && checks && !checking ? [
        state.repoProblem && 'the FE repo folder', checks.bifrost?.ok !== true && 'a working Bifrost key',
        checks.phone?.ok !== true && 'a phone', checks.appium?.ok !== true && 'Appium'].filter(Boolean) as string[] : null;

    return <main className="setup">
        <h1>Setup</h1>
        {error && <Notice tone="bad">{error}</Notice>}
        {missing && (missing.length ? <Notice tone="warn">Still needed before cases can run on a phone: {missing.join(', ')}.</Notice>
            : <Notice tone="good">Ready. Cases can be drafted and run on the phone.</Notice>)}

        <Part title="FE automation repo" about="Required. The folder on this laptop where you cloned Jar_Frontend_Automation. Test plans and the Recorder open once it is set.">
            <form onSubmit={guarded(async () => { const s = await send<State>('POST', '/api/setup/repo', { repoPath: repo }); setState(s); setRepo(s.repoPath || ''); })}>
                <Field label="Folder"><input value={repo} onChange={(e) => setRepo(e.target.value)} spellCheck={false} placeholder="/Users/you/work/Jar_Frontend_Automation" /></Field>
                {state && <span className={'check ' + (state.repoProblem ? 'bad' : 'ok')}>{state.repoProblem || 'Repo connected'}</span>}
                <div className="actions"><button disabled={busy}>Save folder</button></div>
            </form>
        </Part>

        <form autoComplete="off" onSubmit={guarded(async () => {
            // The model goes along only when changed, so saving a key does not pin today's default.
            take(await send<State>('POST', '/api/setup/keys', { ...keys, model: keys.model.trim() === (state?.model || '') ? null : keys.model }));
            await check();
        })}>
            <Part title="AI" about="Needed to draft plans and to run cases. Use your own key.">
                <Field label="Bifrost API key">{input('bifrostKey', saved(state?.bifrost, 'Paste your Bifrost API key'))}</Field>
                <Result check={checks?.bifrost} waiting={checking} />
                <Field label="AI model" hint="Change it only if your key is not allowed to use this one.">{input('model', '', false)}</Field>
            </Part>
            <Part title="Figma" about={<>Only for Figma links. In Figma open Settings, Security, Personal access tokens, and give it the scope “File content: read”. A View or Collab seat allows only a few reads a month.</>}>
                <Field label="Figma token">{input('figmaToken', saved(state?.figma, 'Paste your Figma token (figd_…)'))}</Field>
                <Result check={checks?.figma} waiting={checking} />
            </Part>
            <Part title="Unleash" about="Optional, and staging only. In Unleash open your profile picture, View profile settings, Personal API tokens. The token can do whatever your account can, so give it a short expiry.">
                <Field label="Unleash URL">{input('unleashUrl', 'https://…', false)}</Field>
                <Field label="Unleash token">{input('unleashToken', saved(state?.unleash, 'Paste your Unleash token (user:…)'))}</Field>
                <Result check={checks?.unleash} waiting={checking} />
            </Part>
            <div className="setup-save"><button className="primary" disabled={busy}>Save keys and check</button>
                <span className="hint">Saved only on this laptop, in <code>~/.flow-capture-studio/secrets.env</code>.</span></div>
        </form>

        <Part title="Phone" about="Connect it by USB with USB debugging on, and tap Allow on the phone.">
            <Result check={checks?.phone} waiting={checking} />
            <Result check={checks?.appium} waiting={checking} />
            <div className="actions"><button type="button" disabled={checking} onClick={() => guarded(check)()}>Check again</button></div>
        </Part>
    </main>;
}
