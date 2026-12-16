// Test plans: PRD + Figma in, reviewed cases out, and the buttons that automate them.
(function () {
    'use strict';

    const $ = (id) => document.getElementById(id);
    const state = { plans: [], plan: null, filter: 'ALL', editing: null, batch: null, figmaConfigured: false };
    let pollTimer = null;

    const esc = (s) => String(s == null ? '' : s)
        .replace(/&/g, '&amp;').replace(/</g, '&lt;').replace(/>/g, '&gt;')
        .replace(/"/g, '&quot;').replace(/'/g, '&#39;');

    async function api(path, options) {
        const res = await fetch(path, options);
        const text = await res.text();
        const body = text ? JSON.parse(text) : {};
        if (!res.ok) throw new Error(body.error || ('Request failed: ' + res.status));
        return body;
    }
    const json = (method, body) => ({
        method, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body || {})
    });

    function showError(message) {
        const banner = $('errorBanner');
        banner.textContent = message || '';
        banner.classList.toggle('hidden', !message);
    }

    // --- list ---------------------------------------------------------------------------

    async function loadList() {
        state.plans = await api('/api/plans');
        const list = $('planList');
        list.innerHTML = state.plans.length ? '' : '<div class="hint">No plans yet.</div>';
        for (const p of state.plans) {
            const item = document.createElement('div');
            item.className = 'plan-item' + (state.plan && state.plan.id === p.id ? ' selected' : '');
            item.innerHTML = '<div>' + esc(p.title || 'Untitled') + '</div>'
                + '<div class="meta">' + esc(p.status === 'READY'
                    ? p.cases + ' cases · ' + p.requirements + ' requirements'
                    : p.status.toLowerCase() + (p.statusMessage ? ': ' + p.statusMessage : '')) + '</div>';
            item.onclick = () => openPlan(p.id);
            list.appendChild(item);
        }
    }

    // --- new plan -----------------------------------------------------------------------

    function showForm(show) {
        $('newPlanForm').classList.toggle('hidden', !show);
        $('planEmpty').classList.toggle('hidden', show || !!state.plan);
        $('planView').classList.toggle('hidden', show || !state.plan);
        $('figmaMissing').classList.toggle('hidden', state.figmaConfigured);
    }

    async function createPlan(event) {
        event.preventDefault();
        showError(null);
        const form = $('newPlanForm');
        const data = new FormData(form);
        const file = form.elements.prdFile.files[0];
        if (!file) data.delete('prdFile');
        if (!file && !String(data.get('prdText') || '').trim()) {
            showError('Upload the PRD as a PDF, or paste its text.');
            return;
        }
        $('createPlanBtn').disabled = true;
        try {
            const plan = await api('/api/plans', { method: 'POST', body: data });
            form.reset();
            showForm(false);
            await openPlan(plan.id);
        } catch (e) {
            showError(e.message);
        } finally {
            $('createPlanBtn').disabled = false;
        }
    }

    // --- one plan -----------------------------------------------------------------------

    async function openPlan(id) {
        showError(null);
        state.editing = null;
        state.plan = await api('/api/plans/' + encodeURIComponent(id));
        showForm(false);
        render();
        await loadList();
        schedulePoll();
    }

    function schedulePoll() {
        clearTimeout(pollTimer);
        const plan = state.plan;
        if (!plan) return;
        const drafting = plan.status === 'DRAFTING';
        const running = state.batch && state.batch.running;
        if (!drafting && !running && !state.awaitingBatch) return;
        pollTimer = setTimeout(poll, drafting ? 2000 : 3000);
    }

    async function poll() {
        try {
            if (!state.plan) return;
            state.batch = await api('/api/flow/autonomous/batch/status');
            if (state.batch.running) state.awaitingBatch = false;
            const fresh = await api('/api/plans/' + encodeURIComponent(state.plan.id));
            const wasDrafting = state.plan.status === 'DRAFTING';
            state.plan = fresh;
            if (!state.editing) render();
            if (wasDrafting && fresh.status !== 'DRAFTING') await loadList();
        } catch (e) {
            showError(e.message);
        }
        schedulePoll();
    }

    function coverage(plan) {
        const by = {};
        for (const c of plan.cases) for (const r of (c.covers || [])) (by[r] = by[r] || []).push(c);
        return by;
    }

    const STATUS = {
        NOT_RUN: ['not run', 'other'], PASS: ['pass', 'pass'], SOFT_FAIL: ['soft fail', 'soft'],
        FAIL: ['fail', 'fail'], BLOCKED: ['blocked', 'other'], SKIPPED: ['skipped', 'other'],
    };

    /** The case's result, whoever set it, and who did. */
    function statusBadge(c) {
        const [label, cls] = STATUS[c.status || 'NOT_RUN'];
        const by = c.statusSource === 'QA' ? ' · QA' : c.statusSource === 'automation' ? ' · auto' : '';
        return '<span class="badge ' + cls + '" title="' + (c.statusSource === 'QA' ? 'Set by QA' : 'From the automated run') + '">'
            + esc(label + by) + '</span>';
    }

    /** QA sets any case's result by hand, run or not; "auto" goes back to the run's result. */
    function resultPicker(c) {
        const current = c.qaResult ? c.qaResult.status : '';
        const opts = [['', c.lastRun ? 'Result: from run' : 'Set result…'], ['PASS', 'Pass'], ['SOFT_FAIL', 'Soft fail'],
            ['FAIL', 'Fail'], ['BLOCKED', 'Blocked'], ['SKIPPED', 'Skipped'], ['NOT_RUN', 'Not run']];
        return '<select class="result-pick" data-result="' + esc(c.id) + '">'
            + opts.map(([v, l]) => '<option value="' + v + '"' + (v === current ? ' selected' : '') + '>' + l + '</option>').join('')
            + '</select>';
    }

    function runBadge(run) {
        if (!run) return '<span class="badge other">not run</span>';
        const soft = run.success && run.softFailures && run.softFailures.length;
        const cls = soft ? 'soft' : run.success ? 'pass' : (run.outcome === 'FAILED' ? 'fail' : 'other');
        const label = soft ? 'run: soft fail' : run.success ? 'run: passed' : run.outcome === 'FAILED' ? 'run: app did not match'
            : run.outcome.toLowerCase().replace(/_/g, ' ');
        return '<span class="badge ' + cls + '">' + esc(label) + '</span>';
    }

    function render() {
        const plan = state.plan;
        const view = $('planView');
        $('planEmpty').classList.add('hidden');
        view.classList.remove('hidden');
        view.className = 'plan-view';

        let html = '<div class="plan-head"><div><h2>' + esc(plan.title || 'Untitled plan') + '</h2>'
            + '<div class="source">' + esc(plan.prdName || '')
            + (plan.figmaUrl ? plan.figmaUrl.trim().split(/\s+/).map((u, i) => ' · <a class="nav-link" target="_blank" rel="noopener" href="'
                + esc(u) + '">Figma' + (i ? ' ' + (i + 1) : '') + '</a>').join('')
                + (plan.figmaScreens && plan.figmaScreens.length ? ' (' + plan.figmaScreens.length + ' screens read)' : '') : '')
            + (plan.entryPath ? ' · reached via: ' + esc(plan.entryPath) : '') + '</div></div>'
            + '<div class="actions">';
        const automatable = plan.cases.filter(c => c.kind === 'AUTOMATE');
        if (plan.status === 'READY') {
            html += '<button class="primary" id="automateAllBtn"' + (automatable.length ? '' : ' disabled') + '>Automate all ('
                + automatable.length + ')</button>';
        }
        html += '<button id="deletePlanBtn">Delete plan</button></div></div>';

        if (plan.status === 'DRAFTING') {
            html += '<div class="plan-section"><div class="note-info">Drafting… ' + esc(plan.statusMessage || '') + '</div></div>';
        } else if (plan.status === 'FAILED') {
            html += '<div class="plan-section"><div class="note-bad">Drafting failed: ' + esc(plan.statusMessage || '') + '</div></div>';
        }

        const batch = state.batch;
        if (batch && batch.running) {
            const done = (batch.cases || []).filter(c => c.state === 'finished' || c.state === 'skipped').length;
            const current = (batch.cases || []).find(c => c.state === 'running');
            html += '<div class="run-bar"><span>Automating: ' + done + ' of ' + (batch.cases || []).length + ' done'
                + (current ? ' · now ' + esc(current.name) : '') + '. Watch the phone in the Recorder.</span>'
                + '<button id="stopBatchBtn">Stop after this case</button></div>';
        }

        if (plan.notes && plan.notes.length) {
            html += '<div class="plan-section">' + plan.notes.map(n => '<div class="note-warn">' + esc(n) + '</div>').join('') + '</div>';
        }
        if (plan.figmaSkipped && plan.figmaSkipped.length) {
            html += '<div class="plan-section"><div class="note-warn">Not read (over the screen limit): '
                + esc(plan.figmaSkipped.join(', ')) + '. Link a smaller section to include them.</div></div>';
        }

        if (plan.openQuestions && plan.openQuestions.length) {
            html += '<div class="plan-section"><h3>Open questions in the PRD</h3><div class="note-warn"><ul class="case-steps">'
                + plan.openQuestions.map(q => '<li>' + esc(q) + '</li>').join('') + '</ul></div></div>';
        }

        if (plan.requirements && plan.requirements.length) {
            const cov = coverage(plan);
            const gaps = plan.requirements.filter(r => r.testable && !cov[r.id]).length;
            html += '<div class="plan-section"><h3>Requirements (' + plan.requirements.length + ')'
                + (gaps ? ' · <span class="req-gap">' + gaps + ' with no case</span>' : '') + '</h3>'
                + '<table class="req-table">';
            for (const r of plan.requirements) {
                const cases = cov[r.id] || [];
                let cell;
                if (!r.testable) cell = '<span class="req-off">not testable on a phone' + (r.note ? ': ' + esc(r.note) : '') + '</span>';
                else if (!cases.length) cell = '<span class="req-gap">no case covers this</span>';
                else cell = cases.map(c => '<span class="chip link" data-jump="' + esc(c.id) + '">' + esc(c.id) + '</span>').join('');
                html += '<tr><td class="rid">' + esc(r.id) + '</td><td>' + esc(r.text)
                    + (r.testable && r.note ? ' <span class="req-off">(' + esc(r.note) + ')</span>' : '') + '</td>'
                    + '<td class="rsrc">' + esc(r.source || '') + '</td><td class="rcov">' + cell + '</td></tr>';
            }
            html += '</table></div>';
        }

        if (plan.status !== 'DRAFTING') {
            const counts = { ALL: plan.cases.length };
            for (const k of ['AUTOMATE', 'MANUAL', 'DEFERRED']) counts[k] = plan.cases.filter(c => c.kind === k).length;
            for (const k of Object.keys(STATUS)) counts['S_' + k] = plan.cases.filter(c => (c.status || 'NOT_RUN') === k).length;
            const names = { ALL: 'All', AUTOMATE: 'Automate', MANUAL: 'Manual', DEFERRED: 'Deferred',
                S_PASS: 'Pass', S_SOFT_FAIL: 'Soft fail', S_FAIL: 'Fail', S_BLOCKED: 'Blocked', S_NOT_RUN: 'Not run' };
            html += '<div class="plan-section"><h3>Test cases</h3><div class="filters">'
                + Object.keys(names).map(k => '<button data-filter="' + k + '" class="' + (state.filter === k ? 'on' : '') + '">'
                    + names[k] + ' (' + counts[k] + ')</button>').join('')
                + '<button id="addCaseBtn">+ Add case</button></div>';
            if (state.editing && !state.editing.id) html += editForm(state.editing);
            for (const c of plan.cases.filter(matchesFilter)) {
                html += state.editing && state.editing.id === c.id ? editForm(state.editing) : caseCard(c, plan);
            }
            html += '</div>';
        }
        view.innerHTML = html;
        wire(view);
    }

    function matchesFilter(c) {
        switch (state.filter) {
            case 'AUTOMATE': case 'MANUAL': case 'DEFERRED': return c.kind === state.filter;
            default:
                if (state.filter.startsWith('S_')) return (c.status || 'NOT_RUN') === state.filter.slice(2);
                return true;
        }
    }

    function caseCard(c, plan) {
        const running = state.batch && state.batch.running;
        let html = '<div class="case-card" id="case-' + esc(c.id) + '"><div class="case-top">'
            + '<span class="cid">' + esc(c.id) + '</span><span class="cname">' + esc(c.name) + '</span>'
            + '<span class="badge ' + esc(c.kind) + '">' + esc(c.kind.toLowerCase()) + '</span>'
            + (c.paymentMock ? '<span class="badge pay">payment mock: auto ' + esc(c.paymentMock.autoPay)
                + ' · manual ' + esc(c.paymentMock.manualPay) + '</span>' : '')
            + (c.covers || []).map(r => '<span class="chip" title="' + esc(reqText(plan, r)) + '">' + esc(r) + '</span>').join('')
            + (c.screen ? '<span class="chip" title="Figma screen">' + esc(c.screen) + '</span>' : '')
            + '<span class="spacer"></span>'
            + statusBadge(c) + resultPicker(c)
            + (c.kind === 'AUTOMATE' ? '<button class="primary" data-automate="' + esc(c.id) + '"' + (running ? ' disabled' : '') + '>Automate</button>' : '')
            + '<button data-edit="' + esc(c.id) + '">Edit</button>'
            + '<button data-delete="' + esc(c.id) + '">Delete</button></div>';
        if (c.kindReason) html += '<div class="case-reason">' + esc(c.kindReason) + '</div>';
        if (c.preconditions && c.preconditions.length) {
            html += '<div class="case-pre">Set by hand before running:<ul>'
                + c.preconditions.map(p => '<li>' + esc(p) + '</li>').join('') + '</ul></div>';
        }
        html += '<ol class="case-steps">' + c.steps.map((s, i) => '<li>' + esc(s)
            + (c.expected && c.expected[i] ? '<span class="exp">Expected: ' + esc(c.expected[i]) + '</span>' : '') + '</li>').join('') + '</ol>';
        if (c.qaResult && c.qaResult.note) html += '<div class="case-run"><span class="badge other">QA note</span> ' + esc(c.qaResult.note) + '</div>';
        if (c.lastRun && c.lastRun.reason) html += '<div class="case-run">' + runBadge(c.lastRun) + ' ' + esc(c.lastRun.reason) + '</div>';
        if (c.lastRun && c.lastRun.softFailures && c.lastRun.softFailures.length) {
            html += '<div class="case-run"><span class="badge soft">copy differs</span><ul>'
                + c.lastRun.softFailures.map(s => '<li>' + esc(s) + '</li>').join('') + '</ul></div>';
        }
        return html + '</div>';
    }

    function reqText(plan, id) {
        const r = (plan.requirements || []).find(x => x.id === id);
        return r ? r.text : id;
    }

    // Steps are edited as lines, "step => expected", the same way the Recorder's autopilot box takes them.
    function editForm(c) {
        const lines = c.steps.map((s, i) => s + (c.expected && c.expected[i] ? ' => ' + c.expected[i] : '')).join('\n');
        const statuses = ['SUCCESS', 'PENDING', 'FAILED', 'FAILURE'];
        const opts = (sel) => statuses.map(s => '<option' + (s === sel ? ' selected' : '') + '>' + s + '</option>').join('');
        const mock = c.paymentMock;
        return '<div class="case-card case-edit" id="editCase">'
            + '<div class="row"><label>Name<input id="eName" value="' + esc(c.name) + '"></label>'
            + '<label>Kind<select id="eKind">' + ['AUTOMATE', 'MANUAL', 'DEFERRED'].map(k => '<option' + (k === c.kind ? ' selected' : '') + '>' + k + '</option>').join('') + '</select></label>'
            + '<label>Covers<input id="eCovers" value="' + esc((c.covers || []).join(', ')) + '" placeholder="R1, R4"></label></div>'
            + '<label>Why manual or deferred<input id="eReason" value="' + esc(c.kindReason || '') + '"></label>'
            + '<label>Set by hand before running (one per line)<textarea id="ePre" rows="2">' + esc((c.preconditions || []).join('\n')) + '</textarea></label>'
            + '<div class="row"><label>Payment mock<select id="eMock"><option value="">none (case never taps pay)</option>'
            + '<option value="on"' + (mock ? ' selected' : '') + '>set before the case</option></select></label>'
            + '<label>Autopay<select id="eAuto">' + opts(mock ? mock.autoPay : 'SUCCESS') + '</select></label>'
            + '<label>Manual pay<select id="eManual">' + opts(mock ? mock.manualPay : 'SUCCESS') + '</select></label></div>'
            + '<label>Steps, one per line: <span class="hint">step =&gt; expected result</span>'
            + '<textarea id="eSteps" rows="' + Math.max(5, c.steps.length + 1) + '">' + esc(lines) + '</textarea></label>'
            + '<div class="form-actions"><button class="primary" id="saveCaseBtn">Save</button><button id="cancelEditBtn">Cancel</button></div></div>';
    }

    function readEditForm() {
        const c = Object.assign({}, state.editing);
        c.name = $('eName').value.trim();
        c.kind = $('eKind').value;
        c.covers = $('eCovers').value.split(',').map(s => s.trim().toUpperCase()).filter(Boolean);
        c.kindReason = $('eReason').value.trim();
        c.preconditions = $('ePre').value.split('\n').map(s => s.trim()).filter(Boolean);
        c.paymentMock = $('eMock').value ? { autoPay: $('eAuto').value, manualPay: $('eManual').value } : null;
        c.steps = []; c.expected = [];
        for (const raw of $('eSteps').value.split('\n')) {
            const line = raw.trim();
            if (!line) continue;
            const at = line.indexOf('=>');
            c.steps.push(at < 0 ? line : line.slice(0, at).trim());
            c.expected.push(at < 0 ? '' : line.slice(at + 2).trim());
        }
        delete c.lastRun;
        delete c.qaResult;
        delete c.status;
        delete c.statusSource;
        return c;
    }

    function wire(view) {
        const plan = state.plan;
        const on = (id, fn) => { const el = $(id); if (el) el.onclick = fn; };
        on('deletePlanBtn', async () => {
            if (!confirm('Delete the plan "' + (plan.title || 'Untitled') + '"? Recorded flows and generated code are kept.')) return;
            await api('/api/plans/' + encodeURIComponent(plan.id), { method: 'DELETE' });
            state.plan = null;
            $('planView').classList.add('hidden');
            $('planEmpty').classList.remove('hidden');
            await loadList();
        });
        on('automateAllBtn', () => automate(plan.cases.filter(c => c.kind === 'AUTOMATE')));
        on('stopBatchBtn', async () => { await api('/api/flow/autonomous/batch/stop', json('POST')); });
        on('addCaseBtn', () => {
            state.editing = { id: null, name: '', kind: 'AUTOMATE', covers: [], preconditions: [], steps: [], expected: [] };
            state.filter = 'ALL';
            render();
        });
        on('cancelEditBtn', () => { state.editing = null; render(); });
        on('saveCaseBtn', async () => {
            try {
                await api('/api/plans/' + encodeURIComponent(plan.id) + '/cases', json('PUT', readEditForm()));
                state.editing = null;
                state.plan = await api('/api/plans/' + encodeURIComponent(plan.id));
                showError(null);
                render();
            } catch (e) { showError(e.message); }
        });
        view.querySelectorAll('[data-filter]').forEach(b => b.onclick = () => { state.filter = b.dataset.filter; render(); });
        view.querySelectorAll('[data-edit]').forEach(b => b.onclick = () => {
            state.editing = JSON.parse(JSON.stringify(plan.cases.find(c => c.id === b.dataset.edit)));
            render();
        });
        view.querySelectorAll('[data-delete]').forEach(b => b.onclick = async () => {
            if (!confirm('Delete case ' + b.dataset.delete + '?')) return;
            try {
                await api('/api/plans/' + encodeURIComponent(plan.id) + '/cases/' + encodeURIComponent(b.dataset.delete), { method: 'DELETE' });
                state.plan = await api('/api/plans/' + encodeURIComponent(plan.id));
                render();
            } catch (e) { showError(e.message); }
        });
        view.querySelectorAll('[data-result]').forEach(sel => sel.onchange = async () => {
            const status = sel.value || null;
            let note = null;
            if (status === 'FAIL' || status === 'SOFT_FAIL' || status === 'BLOCKED') {
                note = window.prompt('What did you see? (optional)', '');
                if (note === null) { render(); return; }
            }
            try {
                await api('/api/plans/' + encodeURIComponent(plan.id) + '/cases/' + encodeURIComponent(sel.dataset.result) + '/result',
                    { method: 'PUT', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify({ status, note }) });
                state.plan = await api('/api/plans/' + encodeURIComponent(plan.id));
                render();
            } catch (e) { showError(e.message); render(); }
        });
        view.querySelectorAll('[data-automate]').forEach(b => b.onclick = () =>
            automate(plan.cases.filter(c => c.id === b.dataset.automate)));
        view.querySelectorAll('[data-jump]').forEach(b => b.onclick = () => {
            state.filter = 'ALL';
            render();
            const card = $('case-' + b.dataset.jump);
            if (card) { card.scrollIntoView({ behavior: 'smooth', block: 'center' }); card.classList.add('flash'); }
        });
    }

    // The autopilot cannot flip Unleash flags or set up an account, so a person confirms they
    // have, with the exact list in front of them, before the phone is handed over.
    async function automate(cases) {
        if (!cases.length) return;
        const pre = [...new Set(cases.flatMap(c => c.preconditions || []))];
        const pays = cases.filter(c => c.paymentMock).length;
        let message = 'Automate ' + cases.length + ' case' + (cases.length === 1 ? '' : 's') + ' on the connected phone?\n';
        if (pre.length) message += '\nSet these by hand first:\n' + pre.map(p => '  • ' + p).join('\n') + '\n';
        if (pays) message += '\n' + pays + ' case(s) set the staging payment mock through Dev Tools before they start.\n';
        message += '\nEach case starts from the home screen.';
        if (!confirm(message)) return;
        try {
            showError(null);
            await api('/api/plans/' + encodeURIComponent(state.plan.id) + '/automate',
                json('POST', { caseIds: cases.map(c => c.id) }));
            state.awaitingBatch = true;
            state.batch = { running: true, cases: cases.map(c => ({ name: c.name, state: 'waiting' })) };
            render();
            schedulePoll();
        } catch (e) { showError(e.message); }
    }

    // --- start --------------------------------------------------------------------------

    async function init() {
        $('newPlanBtn').onclick = () => showForm(true);
        $('cancelPlanBtn').onclick = () => showForm(false);
        $('newPlanForm').addEventListener('submit', createPlan);
        try {
            state.figmaConfigured = (await api('/api/plans/setup')).figmaConfigured;
            state.batch = await api('/api/flow/autonomous/batch/status');
            await loadList();
        } catch (e) { showError(e.message); }
    }

    init();
})();
