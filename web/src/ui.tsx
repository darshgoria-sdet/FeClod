import { useEffect, useRef, useState, type ReactNode } from 'react';
import { Check, CircleSlash, Minus, SkipForward, TriangleAlert, X } from 'lucide-react';
import { STATUS } from './logic.ts';
import type { Status } from './types.ts';

const MARKS = { PASS: Check, SOFT_FAIL: TriangleAlert, FAIL: X, BLOCKED: CircleSlash, SKIPPED: SkipForward, NOT_RUN: Minus };

/** A result is always a shape and a colour, never a colour alone. */
export function Mark({ status, running }: { status: Status; running?: boolean }) {
    if (running) return <span className="mark running" role="img" aria-label="Running now" />;
    const Icon = MARKS[status];
    return <span className={'mark s-' + status} role="img" aria-label={STATUS[status]} title={STATUS[status]}><Icon strokeWidth={3} /></span>;
}

export function Notice({ tone = 'info', children, action }: { tone?: 'info' | 'warn' | 'bad' | 'good'; children: ReactNode; action?: ReactNode }) {
    return <div className={'notice ' + tone} role={tone === 'bad' ? 'alert' : undefined}><div>{children}</div>{action}</div>;
}

export function Field({ label, hint, children, className }: { label: string; hint?: ReactNode; children: ReactNode; className?: string }) {
    return <label className={'field ' + (className || '')}><span className="field-label">{label}</span>
        {hint && <span className="hint">{hint}</span>}{children}</label>;
}

export interface Question { title: string; body?: ReactNode; yes: string; danger?: boolean }

/** Ask before anything that costs money, touches the phone or deletes. */
export function useAsk(): [ReactNode, (q: Question) => Promise<boolean>] {
    const [open, setOpen] = useState<{ q: Question; answer: (yes: boolean) => void } | null>(null);
    const box = useRef<HTMLDialogElement>(null);
    useEffect(() => { if (open && !box.current?.open) box.current?.showModal(); }, [open]);
    const close = (yes: boolean) => { open?.answer(yes); setOpen(null); };
    const node = open && <dialog ref={box} className="ask" aria-labelledby="askTitle" onCancel={(e) => { e.preventDefault(); close(false); }}>
        <h2 id="askTitle">{open.q.title}</h2>
        <div className="ask-body">{open.q.body}</div>
        <div className="actions end">
            <button onClick={() => close(false)}>Cancel</button>
            <button className={open.q.danger ? 'danger' : 'primary'} onClick={() => close(true)} autoFocus>{open.q.yes}</button>
        </div>
    </dialog>;
    return [node, (q) => new Promise((answer) => setOpen({ q, answer }))];
}
