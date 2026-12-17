import { useEffect, useRef, useState, type FormEvent } from 'react';
import { ImagePlus, X } from 'lucide-react';
import { api, messageOf } from './api.ts';
import { Field, Notice } from './ui.tsx';
import type { Plan } from './types.ts';

interface Shot { file: File; name: string; url: string }

export function NewPlan({ figmaReady, onDone, onCancel }: { figmaReady: boolean; onDone: (p: Plan) => void; onCancel: () => void }) {
    const [shots, setShots] = useState<Shot[]>([]);
    const [error, setError] = useState('');
    const [busy, setBusy] = useState(false);
    const pasted = useRef(0);
    const all = useRef<Shot[]>([]);
    all.current = shots;

    // Kept apart from the file box, which forgets its files each time more are chosen.
    function add(files: File[]) {
        const good = files.filter((f) => /^(image\/(png|jpeg)|application\/pdf)$/.test(f.type));
        const bad = files.find((f) => !good.includes(f));
        setError(bad ? (bad.name || 'That file') + ' is not a PNG, JPG or PDF.' : '');
        const next = good.map((file) => ({ file, name: file.name === 'image.png' ? 'Pasted ' + (++pasted.current) + '.png' : file.name, url: URL.createObjectURL(file) }));
        setShots((s) => [...s, ...next]);
    }
    useEffect(() => {
        const paste = (e: ClipboardEvent) => {
            const files = [...(e.clipboardData?.files || [])];
            if (files.length) { e.preventDefault(); add(files); }
        };
        document.addEventListener('paste', paste);
        return () => { document.removeEventListener('paste', paste); all.current.forEach((s) => URL.revokeObjectURL(s.url)); };
    }, []);

    async function create(e: FormEvent<HTMLFormElement>) {
        e.preventDefault();
        const data = new FormData(e.currentTarget);
        const prd = data.get('prdFile');
        const hasFile = prd instanceof File && prd.size > 0;
        if (!hasFile) data.delete('prdFile');
        if (!hasFile && !String(data.get('prdText') || '').trim()) { setError('Upload the PRD as a PDF, or paste its text.'); return; }
        shots.forEach((s) => data.append('screenshots', s.file, s.name));
        setError('');
        setBusy(true);
        try { onDone(await api<Plan>('/api/plans', { method: 'POST', body: data })); } catch (x) { setError(messageOf(x)); setBusy(false); }
    }

    return <form className="new-plan" onSubmit={create} onDragOver={(e) => { if ((e.target as HTMLInputElement).type !== 'file') e.preventDefault(); }}
        onDrop={(e) => { if ((e.target as HTMLInputElement).type === 'file' || !e.dataTransfer.files.length) return; e.preventDefault(); add([...e.dataTransfer.files]); }}>
        <h1>New test plan</h1>
        <p className="lede">Give it the PRD and the design. It writes the cases, and you review them before anything runs.</p>

        <fieldset><legend>What to test</legend>
            <Field label="PRD as a PDF" hint="Confluence: ••• menu, Export, PDF. Google Docs: File, Download, PDF."><input type="file" name="prdFile" accept="application/pdf,.pdf" /></Field>
            <details><summary>Paste the PRD text instead</summary><textarea name="prdText" rows={6} aria-label="PRD text" /></details>
            <Field label="How to reach the feature from home" hint="Every case starts on the home screen."><input name="entryPath" placeholder="Home > Buy Gold (opens the Instant Save screen)" /></Field>
            <Field label="Feature name" hint="Optional. Read from the PRD when blank."><input name="title" placeholder="Manual Buy Gold revamp" /></Field>
        </fieldset>

        <fieldset><legend>Design</legend>
            <label className="drop"><ImagePlus aria-hidden="true" /><span><b>Add screenshots</b> Choose files, drop them here, or press Cmd+V. PNG, JPG or PDF.</span>
                <input type="file" accept="image/png,image/jpeg,application/pdf,.pdf" multiple onChange={(e) => { add([...(e.target.files || [])]); e.target.value = ''; }} /></label>
            {shots.length > 0 && <ul className="shots">{shots.map((s) => <li key={s.url} title={s.name}>
                {s.file.type === 'application/pdf' ? <div className="shot-pdf">PDF</div> : <img alt="" src={s.url} />}<span>{s.name}</span>
                <button type="button" aria-label={'Remove ' + s.name} onClick={() => { URL.revokeObjectURL(s.url); setShots(shots.filter((x) => x !== s)); }}><X /></button></li>)}</ul>}
            <Field label="Figma links" hint="One per line. In Figma, select a section of the feature, then Copy link to selection."><textarea name="figmaUrl" rows={2} placeholder="https://www.figma.com/design/…?node-id=…" /></Field>
            {!figmaReady && <Notice tone="warn">No Figma token is set, so links cannot be read. <a href="/setup">Add yours in Setup</a>, or use screenshots.</Notice>}
        </fieldset>

        <fieldset><legend>Tech documentation</legend>
            <Field label="Files" hint="Optional. PDF, .md or .txt. Used for limits, error cases and exact flag names."><input type="file" name="techFiles" accept="application/pdf,.pdf,.md,.txt" multiple /></Field>
            <details><summary>Paste tech notes</summary><textarea name="techText" rows={4} aria-label="Tech notes" placeholder="e.g. the flag's JSON, API error cases" /></details>
        </fieldset>

        {error && <Notice tone="bad">{error}</Notice>}
        <div className="actions"><button className="primary" disabled={busy}>{busy ? 'Uploading…' : 'Draft test plan'}</button><button type="button" onClick={onCancel}>Cancel</button></div>
    </form>;
}
