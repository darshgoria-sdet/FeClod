// Flow Capture Studio dashboard client.
// Handles: SSE screen mirror, click -> device-pixel mapping, actually performing the
// tap/input/scroll on the real device (this is a remote control, not just an observer),
// step recording with thumbnails, the "use existing method?" prompt, undo, live
// generated-code preview, resuming a persisted session, and triggering codegen on finish.

const state = {
    connected: false,
    recording: false,
    eventSource: null,
    pendingClick: null, // {x, y} in device pixel space, awaiting a label before posting
    pendingAction: null, // "tap" | "input"
    activePreviewTab: 'locators',
    lastPreview: null,
    // Real device resolution, from the server. Never derived from the mirrored image: the
    // MJPEG broadcaster downscales frames (600x1335 for a 1200x2670 screen), so using the
    // image's own size would halve every tap coordinate.
    deviceWidth: 0,
    deviceHeight: 0,
    // The flow's try/catch blocks, so a step row can show the block it belongs to.
    tryBlocks: [],
    // The flow's named methods, and the steps themselves — the tree is rendered from these
    // rather than read back out of the DOM, because a tree has no row order to read.
    methodGroups: [],
    loops: [],
    steps: [],
    // Step ids, in the order they were clicked. Every bulk action re-orders them into flow
    // order first: acting in click order would paste a selection scrambled.
    selection: [],
    clipboard: [],
    // Method group ids the user has collapsed. A Set so collapsing survives a re-render.
    collapsed: new Set(),
    // Where the next recorded action goes, or null for the end of the flow.
    insertBeforeStepId: null,
    // The step just recorded, for the prompts that are about it.
    lastRecordedStepId: null,
    // Hand edits per file, keyed by tab. A file with an entry here is no longer refreshed
    // from the generator — otherwise the next recorded step would silently discard the edit.
    edits: {},
    // The generated text each edit started from, so the panel can tell whether the
    // generator has moved on since — which is what used to be lost in silence.
    editBase: {},
};

const el = (id) => document.getElementById(id);

const screenImg = el('screenImg');
const connectBtn = el('connectBtn');
const disconnectBtn = el('disconnectBtn');
const connectionStatus = el('connectionStatus');
const startFlowBtn = el('startFlowBtn');
const finishFlowBtn = el('finishFlowBtn');
const flowNameInput = el('flowNameInput');
const targetAreaSelect = el('targetAreaSelect');
const stepsList = el('stepsList');
const scrollDownBtn = el('scrollDownBtn');
const scrollUpBtn = el('scrollUpBtn');
const newScreenBtn = el('newScreenBtn');
const undoBtn = el('undoBtn');
const suggestionBox = el('suggestionBox');
const suggestionText = el('suggestionText');
const acceptSuggestionBtn = el('acceptSuggestionBtn');
const declineSuggestionBtn = el('declineSuggestionBtn');
const resultBox = el('resultBox');
const resultText = el('resultText');
const labelModal = el('labelModal');
const modalPrompt = el('modalPrompt');
const labelInput = el('labelInput');
const inputValueField = el('inputValueField');
const labelConfirmBtn = el('labelConfirmBtn');
const labelCancelBtn = el('labelCancelBtn');
const previewCode = el('previewCode');
const previewTabs = document.querySelectorAll('.preview-tab');
const editedFlag = el('editedFlag');
const revertPreviewBtn = el('revertPreviewBtn');
const resumeBanner = el('resumeBanner');
const resumeText = el('resumeText');
const resumeBtn = el('resumeBtn');
const discardResumeBtn = el('discardResumeBtn');
const actionGroups = el('actionGroups');
const actionSearch = el('actionSearch');
const actionsEmpty = el('actionsEmpty');
const actionCount = el('actionCount');
const stepCount = el('stepCount');
const stepsEmpty = el('stepsEmpty');
// Declared up here, not with the other insert-modal refs at the foot of the file:
// updateStepCount() touches it during init, before those would have initialised.
const appendWaitBtn = el('appendWaitBtn');
const stepsPane = el('stepsPane');
const previewStale = el('previewStale');
const previewStaleText = el('previewStaleText');
const previewKeepMineBtn = el('previewKeepMineBtn');
const previewTakeNewBtn = el('previewTakeNewBtn');
const pickOverlay = el('pickOverlay');
const pickOverlayText = el('pickOverlayText');
const paneTabs = document.querySelectorAll('.pane-tab');
const locatorIndexStatus = el('locatorIndexStatus');
const paramModal = el('paramModal');
const paramModalTitle = el('paramModalTitle');
const paramModalDesc = el('paramModalDesc');
const paramFields = el('paramFields');
const paramConfirmBtn = el('paramConfirmBtn');
const paramCancelBtn = el('paramCancelBtn');
const reuseModal = el('reuseModal');
const reuseDetail = el('reuseDetail');
const reuseAcceptBtn = el('reuseAcceptBtn');
const reuseDeclineBtn = el('reuseDeclineBtn');
const replayBtn = el('replayBtn');
const replayModal = el('replayModal');
const replayRestartBtn = el('replayRestartBtn');
const replayHereBtn = el('replayHereBtn');
const replayCancelBtn = el('replayCancelBtn');
const replayBox = el('replayBox');
const replaySummary = el('replaySummary');
const replayResults = el('replayResults');
const replayCloseBtn = el('replayCloseBtn');
const finishModal = el('finishModal');
const finishWithReplayBtn = el('finishWithReplayBtn');
const finishSkipReplayBtn = el('finishSkipReplayBtn');
const finishCancelBtn = el('finishCancelBtn');
const assertionsToggle = el('assertionsToggle');
const outputPathText = el('outputPathText');
const changeOutputBtn = el('changeOutputBtn');
const outputModal = el('outputModal');
const outputPathInput = el('outputPathInput');
const outputDestinations = el('outputDestinations');
const outputSaveBtn = el('outputSaveBtn');
const outputCancelBtn = el('outputCancelBtn');

async function api(path, method = 'GET', body) {
    const res = await fetch(path, {
        method,
        headers: body ? { 'Content-Type': 'application/json' } : undefined,
        body: body ? JSON.stringify(body) : undefined,
    });
    if (!res.ok) {
        // GlobalExceptionHandler on the backend returns {"error": "<real message>"} for
        // every /api/** failure — surface that instead of a generic HTTP status line.
        let message = `${method} ${path} failed: ${res.status}`;
        try {
            const errorBody = await res.json();
            if (errorBody && errorBody.error) message = errorBody.error;
        } catch {
            // response wasn't JSON (e.g. the servlet container's own error page) — keep the generic message
        }
        throw new Error(message);
    }
    const contentType = res.headers.get('content-type') || '';
    return contentType.includes('application/json') ? res.json() : null;
}

const errorBanner = el('errorBanner');
const warningBanner = el('warningBanner');
const warningText = el('warningText');
const dismissWarningBtn = el('dismissWarningBtn');

function showError(message) {
    errorBanner.textContent = message;
    errorBanner.classList.remove('hidden');
}

function clearError() {
    errorBanner.classList.add('hidden');
}

/**
 * Advisory warnings live in their own banner: clearError() runs before every action, and a
 * package mismatch must survive that — it stays true until the app in the foreground changes.
 */
function showWarning(message) {
    if (!message) return;
    warningText.textContent = message;
    warningBanner.classList.remove('hidden');
}

function clearWarning() {
    warningBanner.classList.add('hidden');
}

dismissWarningBtn.addEventListener('click', clearWarning);

/** Wraps a click handler so any failure (backend error, bad click target, etc.) shows in the error banner instead of vanishing into an unhandled promise rejection. */
function guarded(handler) {
    return async (...args) => {
        try {
            clearError();
            await handler(...args);
        } catch (e) {
            showError(e.message || String(e));
        }
    };
}

// --- Startup: populate target areas, check for a resumable session ---

(async function init() {
    try {
        const areas = await api('/api/flow/target-areas');
        targetAreaSelect.innerHTML = areas.map(a => `<option value="${a}">${a}</option>`).join('');
    } catch (e) {
        showError('Could not load target areas: ' + e.message);
    }

    // The backend may already hold a live device session (e.g. this is a page reload, or a
    // previous tab connected). Sync to it rather than showing a misleading "not connected".
    try {
        const status = await api('/api/flow/device/status');
        if (status.connected) setConnected(true, status);
        showWarning(status.packageWarning);
    } catch (e) {
        // non-fatal — worst case the user clicks Connect, which is idempotent server-side
    }

    try {
        await refreshOutputPath();
    } catch (e) {
        showError('Could not read the output path: ' + e.message);
    }

    try {
        await loadMethodCatalogue();
    } catch (e) {
        showError('Could not load the method catalogue: ' + e.message);
    }

    try {
        const resumable = await api('/api/flow/resumable');
        if (resumable.hasActiveFlow) {
            resumeText.textContent = `A previous recording ("${resumable.flow.flowName}", ${resumable.flow.steps.length} step(s)) is still in progress.`;
            resumeBanner.classList.remove('hidden');
        }
    } catch (e) {
        // non-fatal — resuming is a convenience, not required to use the tool
    }
})();

resumeBtn.addEventListener('click', guarded(async () => {
    const current = await api('/api/flow/current');
    resumeBanner.classList.add('hidden');
    enterRecordingUi(current.flowName);
    assertionsToggle.checked = current.generateAssertions !== false;
    renderSteps(current);
    await refreshPreview();
}));

discardResumeBtn.addEventListener('click', guarded(async () => {
    await api('/api/flow/discard', 'POST');
    resumeBanner.classList.add('hidden');
}));

function setConnected(connected, deviceInfo) {
    state.connected = connected;
    connectBtn.disabled = connected;
    disconnectBtn.disabled = !connected;
    connectionStatus.textContent = connected ? 'connected' : 'not connected';
    connectionStatus.classList.toggle('live', connected);

    if (deviceInfo && deviceInfo.screenWidth) {
        state.deviceWidth = deviceInfo.screenWidth;
        state.deviceHeight = deviceInfo.screenHeight;
    }
    if (connected) startScreenStream(deviceInfo); else stopScreenStream();
}

/**
 * Two mirrors, and the server says which is live.
 *
 * MJPEG is the device's own broadcaster, piped through as multipart/x-mixed-replace and
 * rendered natively by the <img> — measured at ~10 fps. The screenshot-polling fallback
 * manages ~0.26 fps and, because every frame is a WebDriver command, it also competes with
 * element lookups for the driver.
 */
function startScreenStream(deviceInfo) {
    stopScreenStream();
    const mode = deviceInfo && deviceInfo.mirror;
    if (mode === 'MJPEG') {
        // Cache-buster: without it a reconnect reuses the dead stream from the previous session.
        screenImg.src = '/api/screen-mjpeg?t=' + Date.now();
        state.mirrorMode = 'MJPEG';
        return;
    }
    state.mirrorMode = 'SCREENSHOT_POLLING';
    state.eventSource = new EventSource('/api/screen-stream');
    state.eventSource.addEventListener('frame', (ev) => {
        screenImg.src = 'data:image/png;base64,' + ev.data;
    });
    state.eventSource.onerror = () => {
        // SSE auto-reconnects by default; nothing to do unless the session itself was stopped server-side.
    };
}

function stopScreenStream() {
    if (state.eventSource) {
        state.eventSource.close();
        state.eventSource = null;
    }
    // Pointing src at nothing is what actually closes an in-flight MJPEG connection.
    screenImg.removeAttribute('src');
}

connectBtn.addEventListener('click', guarded(async () => {
    connectBtn.disabled = true;
    connectionStatus.textContent = 'connecting...';
    try {
        const result = await api('/api/flow/device/connect', 'POST');
        setConnected(true, result);
        if (result.packageWarning) showWarning(result.packageWarning); else clearWarning();
    } catch (e) {
        connectionStatus.textContent = 'not connected';
        connectBtn.disabled = false;
        throw e;
    }
}));

disconnectBtn.addEventListener('click', guarded(async () => {
    await api('/api/flow/device/disconnect', 'POST');
    setConnected(false);
}));

function enterRecordingUi(flowName) {
    state.recording = true;
    state.edits = {};
    state.editBase = {};
    state.selection = [];
    state.clipboard = [];
    state.collapsed = new Set();
    state.insertBeforeStepId = null;
    // The override button renames itself to "Generate anyway" after a blocked finish; a new
    // flow has not been blocked by anything, so it goes back to describing what it does.
    finishSkipReplayBtn.textContent = 'Generate without replaying';
    replayBox.classList.add('hidden');
    flowNameInput.value = flowName;
    stepsList.innerHTML = '';
    resultBox.classList.add('hidden');
    startFlowBtn.disabled = true;
    finishFlowBtn.disabled = false;
    replayBtn.disabled = false;
    scrollDownBtn.disabled = false;
    scrollUpBtn.disabled = false;
    newScreenBtn.disabled = false;
    undoBtn.disabled = false;
    setQuickActionsEnabled(true);
    showPane('stepsPane');
    updateStepCount();
}

function exitRecordingUi() {
    state.recording = false;
    startFlowBtn.disabled = false;
    finishFlowBtn.disabled = true;
    replayBtn.disabled = true;
    scrollDownBtn.disabled = true;
    scrollUpBtn.disabled = true;
    newScreenBtn.disabled = true;
    undoBtn.disabled = true;
    setQuickActionsEnabled(false);
    updateStepCount();
}

startFlowBtn.addEventListener('click', guarded(async () => {
    const flowName = flowNameInput.value.trim();
    if (!flowName) { showError('Enter a flow name first'); return; }
    await api('/api/flow/start', 'POST', {
        flowName, targetArea: targetAreaSelect.value, generateAssertions: assertionsToggle.checked,
    });
    enterRecordingUi(flowName);
    try {
        const status = await api('/api/flow/device/status');
        if (status.packageWarning) showWarning(status.packageWarning); else clearWarning();
    } catch (e) {
        // advisory only — never block starting a recording over it
    }
    await refreshLocatorIndexStatus();
    await refreshPreview();
}));

finishFlowBtn.addEventListener('click', () => {
    if (!state.recording) return;
    finishModal.classList.remove('hidden');
});

finishCancelBtn.addEventListener('click', () => finishModal.classList.add('hidden'));
finishWithReplayBtn.addEventListener('click', guarded(() => runFinish(false)));
finishSkipReplayBtn.addEventListener('click', guarded(() => runFinish(true)));

/**
 * Generating a test that has never run end to end is how a flaky test reaches the repo, so
 * finish replays first and writes nothing on a failure. The flow stays open in that case —
 * QA fixes the step and finishes again rather than losing the recording.
 */
async function runFinish(skipReplay) {
    finishModal.classList.add('hidden');
    showPane('stepsPane');

    if (!skipReplay) {
        replayBox.classList.remove('hidden');
        replayResults.innerHTML = '';
        replaySummary.textContent = 'Replaying before writing anything\u2026 watch the phone.';
        replaySummary.className = 'replay-summary running';
    }

    setDeviceControlsEnabled(false);
    let response;
    try {
        response = await api('/api/flow/finish', 'POST', {
            allowOverwrite: false,
            skipReplay,
            locatorsFileContent: state.edits.locators,
            pageFileContent: state.edits.page,
            testFileContent: state.edits.test,
        });
    } finally {
        setDeviceControlsEnabled(true);
    }

    if (response.replayReport) {
        renderReplayReport(response.replayReport);
    } else if (!skipReplay) {
        replayBox.classList.add('hidden');
    }

    // Blocked by the gate: nothing written, recording still live, so leave the UI in
    // recording mode and offer the override rather than making QA start over.
    if (response.replayReport && !response.replayReport.success) {
        showResult(response);
        finishSkipReplayBtn.textContent = 'Generate anyway';
        finishModal.classList.remove('hidden');
        return;
    }

    state.edits = {};
    state.editBase = {};
    state.selection = [];
    state.clipboard = [];
    state.collapsed = new Set();
    state.insertBeforeStepId = null;
    exitRecordingUi();
    showResult(response);
}

/** Renders whatever finish came back with — written paths, or why nothing was written. */
function showResult(response) {
    resultBox.classList.remove('hidden');
    const lines = [response.message, ''];
    if (response.locatorsFilePath) lines.push('Locators: ' + response.locatorsFilePath);
    if (response.pageFilePath) lines.push('Page: ' + response.pageFilePath);
    if (response.testFilePath) lines.push('Test: ' + response.testFilePath);

    if (response.verificationWarnings && response.verificationWarnings.length) {
        lines.push('', 'Locator verification:');
        response.verificationWarnings.forEach(w => lines.push('  ' + w));
    }

    const allFindings = [
        ...(response.locatorFindings || []),
        ...(response.pageFindings || []),
        ...(response.testFindings || []),
    ];
    if (allFindings.length) {
        lines.push('', 'Style findings:');
        allFindings.forEach(f => lines.push(`  [${f.severity}] ${f.message}`));
    }
    resultText.textContent = lines.join('\n');
}


// --- Quick actions: existing utilsPackage methods, one click each ---
// The backend is the single source of truth for which methods are offered (only ones it can
// actually execute on the device with no target element), so this list is never hardcoded here.

/**
 * Seven groups covering all 24 catalogued methods. A flat list of pills was impossible to
 * scan once the catalogue passed about ten entries, and the method name alone does not say
 * what it does — so each row carries its description and methods sit under a heading that
 * matches how QA thinks about them ("I need to scroll to something").
 *
 * Any kind not listed falls into "Other", so a new catalogue entry still appears without a
 * change here; it just lands in the catch-all until it is categorised.
 */
const ACTION_GROUPS = [
    { title: 'Navigation', kinds: ['RETURN_TO_HOME', 'NAVIGATE_BACK', 'NAVIGATE_BACK_UNTIL_VISIBLE', 'GO_TO_HOME'] },
    { title: 'Scrolling', kinds: ['SCROLL_DOWN_UNTIL_VISIBLE', 'SCROLL_UP_UNTIL_VISIBLE', 'SCROLL_TILL_END_OF_SECTION'] },
    { title: 'Waiting', kinds: ['WAIT_FOR_VISIBILITY', 'WAIT_FOR_PRESENCE', 'WAIT_FOR_ANY_VISIBLE', 'WAIT_FOR_SECONDS', 'IMPLICIT_WAIT'] },
    { title: 'Gestures', kinds: ['TAP_ELEMENT', 'HOLD_AND_DRAG', 'DRAG_LEFT_TO_RIGHT', 'DRAG_COIN_TO_END'] },
    { title: 'App & context', kinds: ['OPEN_APP', 'CLOSE_APP', 'CLOSE_KEYBOARD', 'SWITCH_TO_WEBVIEW', 'SWITCH_TO_NATIVE'] },
    { title: 'Checks', kinds: ['ASSERT_DOM_LOADED', 'CLICK_AND_VERIFY'] },
    { title: 'Payments & test setup', kinds: ['COMPLETE_PHONEPE_PAYMENT', 'CHANGE_PAYMENT_STATUS'] },
];

let allMethods = [];

/** "ActionUtils.scrollUntilElementFound" -> "scrollUntilElementFound" — the method name is what QA recognises. */
function shortCallName(call) {
    if (!call) return '(unnamed)';
    const dot = call.lastIndexOf('.');
    return dot === -1 ? call : call.slice(dot + 1);
}

async function loadMethodCatalogue() {
    // Both endpoints feed one list; whether a method needs a modal is derived from its own
    // params, not from which endpoint it came from.
    const [quick, parameterised] = await Promise.all([
        api('/api/flow/quick-actions'),
        api('/api/flow/parameterised-actions'),
    ]);
    allMethods = [...quick, ...parameterised];
    actionCount.textContent = String(allMethods.length);
    renderMethods('');
}

function renderMethods(filterText) {
    const needle = (filterText || '').trim().toLowerCase();
    const matches = (m) => !needle
        || displayName(m).toLowerCase().includes(needle)
        || (m.humanDescription || '').toLowerCase().includes(needle)
        || m.kind.toLowerCase().includes(needle);

    const categorised = new Set(ACTION_GROUPS.flatMap(g => g.kinds));
    const groups = ACTION_GROUPS.map(g => ({
        title: g.title,
        methods: g.kinds.map(k => allMethods.find(m => m.kind === k)).filter(Boolean).filter(matches),
    }));
    const leftovers = allMethods.filter(m => !categorised.has(m.kind)).filter(matches);
    if (leftovers.length) groups.push({ title: 'Other', methods: leftovers });

    actionGroups.innerHTML = '';
    let shown = 0;
    groups.filter(g => g.methods.length).forEach(group => {
        shown += group.methods.length;
        const section = document.createElement('div');
        const title = document.createElement('p');
        title.className = 'action-group-title';
        title.textContent = group.title;
        section.appendChild(title);
        group.methods.forEach(method => section.appendChild(buildActionRow(method)));
        actionGroups.appendChild(section);
    });

    actionsEmpty.classList.toggle('hidden', shown > 0);
    setQuickActionsEnabled(state.recording);
}

function buildActionRow(method) {
    const row = document.createElement('button');
    row.className = 'action-row quick-action-btn';
    row.disabled = true;

    const name = document.createElement('span');
    name.className = 'action-name';
    name.textContent = displayName(method);
    row.appendChild(name);

    const desc = document.createElement('span');
    desc.className = 'action-desc';
    desc.textContent = method.humanDescription || '';
    desc.title = method.humanDescription || '';
    row.appendChild(desc);

    // Two things QA needs to know before clicking: will this open a form, and will the tool
    // actually drive the phone or is it only recording what they do by hand.
    if (method.manualOnDevice) {
        row.appendChild(badge('manual', 'manual'));
    }
    if (method.autoResolvedArgs) {
        // Takes an element, but the tool already knows which one — so it is still one click.
        row.appendChild(badge('auto', 'auto'));
    } else if (method.params && method.params.length) {
        row.appendChild(badge('args', method.params.length + ' arg' + (method.params.length > 1 ? 's' : '')));
    }

    row.addEventListener('click', needsModal(method)
        ? () => openParamModal(method)
        : guarded(() => runQuickAction(method)));
    return row;
}

/**
 * A method whose argument is pre-bound shows what it is bound to, e.g.
 * "navigateBackUntilElementFound(profileIcon)". Without it two rows in Navigation read
 * identically, since it genuinely is the same method — only the argument differs.
 */
function displayName(method) {
    const base = shortCallName(method.fullyQualifiedCall);
    return method.presetLocatorField ? base + '(' + method.presetLocatorField + ')' : base;
}

/** A method opens the argument modal only when QA has to supply something themselves. */
function needsModal(method) {
    return !!(method.params && method.params.length) && !method.autoResolvedArgs;
}

function badge(kind, text) {
    const b = document.createElement('span');
    b.className = 'badge ' + kind;
    b.textContent = text;
    return b;
}

/** CLOSE_APP kills the app under test mid-recording — worth a confirm, unlike the rest which are harmless. */
const QUICK_ACTIONS_NEEDING_CONFIRM = {
    CLOSE_APP: 'Close the app? This terminates it on the device — later steps will record against whatever is on screen afterwards.',
};

async function runQuickAction(method) {
    const confirmMessage = QUICK_ACTIONS_NEEDING_CONFIRM[method.kind];
    if (confirmMessage && !window.confirm(confirmMessage)) return;

    const resp = await api('/api/flow/step/utility', 'POST', { methodKind: method.kind });
    await appendStep(resp.step);
    applyPreview(resp.preview);
}

/* ---------------------------------------------------------------------------
 * Assertions and output path
 * ------------------------------------------------------------------------- */

// Live rather than finish-time, so the code preview shows the real output while recording —
// deciding whether to keep an assertion is much easier when you can see the assertion.
assertionsToggle.addEventListener('change', guarded(async () => {
    if (!state.recording) return;
    const resp = await api('/api/flow/assertions', 'POST', { enabled: assertionsToggle.checked });
    applyPreview(resp.preview);
}));

async function refreshOutputPath() {
    const info = await api('/api/flow/output?area=' + encodeURIComponent(targetAreaSelect.value || 'GOLD'));
    setOutputPathText(info.repoPath);
    if (info.warning) showWarning(info.warning);
    return info;
}

changeOutputBtn.addEventListener('click', guarded(async () => {
    const info = await refreshOutputPath();
    outputPathInput.value = info.repoPath || '';
    renderDestinations(info.destinations);
    await renderRecentOutputPaths();
    outputModal.classList.remove('hidden');
}));

outputCancelBtn.addEventListener('click', () => outputModal.classList.add('hidden'));

outputSaveBtn.addEventListener('click', guarded(async () => {
    const info = await api('/api/flow/output', 'POST', {
        repoPath: outputPathInput.value,
        area: targetAreaSelect.value,
    });
    outputModal.classList.add('hidden');
    setOutputPathText(info.repoPath);
    // Advisory only — a brand-new checkout legitimately has none of the folders yet.
    if (info.warning) showWarning(info.warning); else clearWarning();
    await refreshLocatorIndexStatus();
}));

/**
 * Keeps the tail of the path, which is the part that identifies the checkout — two clones
 * differ at the end, not the beginning. Full path stays in the tooltip.
 */
function setOutputPathText(path) {
    const full = path || '(not set)';
    outputPathText.textContent = full.length > 44 ? '\u2026' + full.slice(-43) : full;
    outputPathText.title = full;
}

/** Shows the three exact destinations, so the choice is unambiguous before anything is written. */
function renderDestinations(destinations) {
    if (!destinations || !destinations.locators) { outputDestinations.textContent = ''; return; }
    outputDestinations.textContent =
        'Locators \u2192 ' + destinations.locators + '\n'
        + 'Page \u2192 ' + destinations.page + '\n'
        + 'Test \u2192 ' + destinations.test;
}

// Changing area changes the destination folders, so keep the preview honest.
targetAreaSelect.addEventListener('change', guarded(async () => {
    if (!outputModal.classList.contains('hidden')) {
        renderDestinations((await refreshOutputPath()).destinations);
    }
}));

/* ---------------------------------------------------------------------------
 * Replay
 *
 * Recording proves each step worked once, with a human pausing in between. Replay is
 * what proves the flow runs as a flow — which is what the generated test will do. It is
 * offered before "Finish & Generate" on purpose: a flow that cannot replay is a flaky
 * test waiting to be committed.
 * ------------------------------------------------------------------------- */

const STATUS_MARK = { PASSED: '\u2713', FAILED: '\u2717', FAILED_TOLERATED: '!',
    SKIPPED: '\u2013', NOT_REACHED: '\u00b7' };

replayBtn.addEventListener('click', () => {
    if (!state.recording) return;
    replayModal.classList.remove('hidden');
});

replayCancelBtn.addEventListener('click', () => replayModal.classList.add('hidden'));
replayCloseBtn.addEventListener('click', () => replayBox.classList.add('hidden'));
replayRestartBtn.addEventListener('click', guarded(() => runReplay(true)));
replayHereBtn.addEventListener('click', guarded(() => runReplay(false)));

async function runReplay(restartApp) {
    replayModal.classList.add('hidden');
    showPane('stepsPane');
    replayBox.classList.remove('hidden');
    replayResults.innerHTML = '';
    replaySummary.textContent = 'Running\u2026 watch the phone.';
    replaySummary.className = 'replay-summary running';

    // A long flow can take minutes, and every button that drives the device would race it.
    setDeviceControlsEnabled(false);
    try {
        const report = await api('/api/flow/replay', 'POST', { restartApp });
        renderReplayReport(report);
    } finally {
        setDeviceControlsEnabled(true);
    }
}

/** Replay drives the device for as long as it runs; letting QA tap at the same time would corrupt both. */
function setDeviceControlsEnabled(enabled) {
    replayBtn.disabled = !enabled;
    finishFlowBtn.disabled = !enabled;
    scrollDownBtn.disabled = !enabled;
    scrollUpBtn.disabled = !enabled;
    newScreenBtn.disabled = !enabled;
    undoBtn.disabled = !enabled;
    setQuickActionsEnabled(enabled && state.recording);
}

function renderReplayReport(report) {
    replaySummary.textContent = report.summary;
    replaySummary.className = 'replay-summary ' + (report.success ? 'ok' : 'bad');

    replayResults.innerHTML = '';
    report.results.forEach(result => replayResults.appendChild(buildReplayRow(result)));
}

function buildReplayRow(result) {
    const li = document.createElement('li');
    li.className = 'replay-row ' + result.status.toLowerCase();

    const mark = document.createElement('span');
    mark.className = 'replay-mark';
    mark.textContent = STATUS_MARK[result.status] || '?';
    li.appendChild(mark);

    const body = document.createElement('div');
    body.className = 'replay-body';

    const title = document.createElement('span');
    title.className = 'replay-label';
    title.textContent = result.stepNumber + '. ' + result.label;
    body.appendChild(title);

    if (result.message) {
        const msg = document.createElement('span');
        msg.className = 'replay-message';
        msg.textContent = result.message;
        body.appendChild(msg);
    }
    if (result.elapsedMs > 0) {
        const time = document.createElement('span');
        time.className = 'replay-time';
        time.textContent = (result.elapsedMs / 1000).toFixed(1) + 's';
        body.appendChild(time);
    }
    li.appendChild(body);

    // The screenshot is the point of the whole report when a step fails: it shows the screen
    // the step actually landed on, which is usually enough to explain the failure outright.
    if (result.screenshotBase64) {
        const shot = document.createElement('img');
        shot.className = 'replay-shot';
        shot.src = 'data:image/png;base64,' + result.screenshotBase64;
        shot.alt = 'screen after step ' + result.stepNumber;
        li.appendChild(shot);
    }
    return li;
}

function setQuickActionsEnabled(enabled) {
    document.querySelectorAll('.quick-action-btn').forEach(btn => { btn.disabled = !enabled; });
}

actionSearch.addEventListener('input', () => renderMethods(actionSearch.value));

// --- Pane tabs ---

paneTabs.forEach(tab => {
    tab.addEventListener('click', guarded(async () => {
        paneTabs.forEach(t => t.classList.remove('active'));
        tab.classList.add('active');
        document.querySelectorAll('.pane').forEach(p => p.classList.add('hidden'));
        el(tab.dataset.pane).classList.remove('hidden');
        // Built on open rather than kept in step with every edit: it is a view of the flow, and
        // a stale view of locators is exactly the thing this panel exists to prevent.
        if (tab.dataset.pane === 'locatorsPane') await refreshFlowLocators();
    }));
});

function showPane(paneId) {
    paneTabs.forEach(t => t.classList.toggle('active', t.dataset.pane === paneId));
    document.querySelectorAll('.pane').forEach(p => p.classList.toggle('hidden', p.id !== paneId));
}

async function refreshLocatorIndexStatus() {
    try {
        const stats = await api('/api/flow/locator-index');
        locatorIndexStatus.textContent = stats.locators > 0
            ? `Reuse index: ${stats.locators} locators across ${stats.files} files.`
            : 'Reuse index empty — check target-repo-path.';
    } catch (e) {
        locatorIndexStatus.textContent = '';
    }
}

// --- Parameterised actions: methods that need a target element / timeout / text ---

// Element arguments are collected by tapping the mirror (or describing an off-screen
// element). pendingParam routes the next mirror tap into the modal instead of recording
// a step of its own.
let activeParamMethod = null;
let collected = null;        // {elements: [...], scalars: [...]}
let pendingParam = null;     // the MethodParam currently awaiting a mirror tap

function openParamModal(method) {
    activeParamMethod = method;
    collected = { elements: [], scalars: [] };
    pendingParam = null;
    gesture.pickMode = false;

    paramModalTitle.textContent = shortCallName(method.fullyQualifiedCall);
    paramModalDesc.textContent = method.manualOnDevice
        ? method.humanDescription + ' — recorded only; perform it on the phone yourself.'
        : method.humanDescription;

    paramFields.innerHTML = '';
    method.params.forEach(param => paramFields.appendChild(buildParamField(param)));
    paramModal.classList.remove('hidden');
}

function buildParamField(param) {
    const wrap = document.createElement('div');
    wrap.className = 'param-field';

    const label = document.createElement('label');
    label.textContent = param.prompt;
    wrap.appendChild(label);

    if (param.kind === 'ELEMENT' || param.kind === 'ELEMENT_LIST') {
        wrap.appendChild(buildElementPicker(param));
    } else if (param.kind === 'PAYMENT_STATUS') {
        const select = document.createElement('select');
        select.innerHTML = (param.options || []).map(o => `<option value="${o}">${o}</option>`).join('');
        select.value = param.defaultValue || (param.options || [])[0];
        select.addEventListener('change', () => setScalar(param.name, select.value));
        setScalar(param.name, select.value);
        wrap.appendChild(select);
    } else {
        const input = document.createElement('input');
        input.type = param.kind === 'INT' ? 'number' : 'text';
        if (param.defaultValue) {
            input.value = param.defaultValue;
            setScalar(param.name, param.defaultValue);
        }
        input.addEventListener('input', () => setScalar(param.name, input.value));
        wrap.appendChild(input);
    }
    return wrap;
}

/**
 * An off-screen param cannot be tapped on the mirror — that is the whole reason
 * scrollUntilElementFound exists — so it gets a describe-by-text field instead. On-screen
 * params get a "tap it on the mirror" button.
 */
function buildElementPicker(param) {
    const box = document.createElement('div');
    box.className = 'element-picker';

    const chosen = document.createElement('div');
    chosen.className = 'chosen-elements empty';
    chosen.textContent = 'none chosen yet';

    if (param.offScreen) {
        const kindSelect = document.createElement('select');
        kindSelect.innerHTML = '<option value="TEXT">visible text</option>'
            + '<option value="RESOURCE_ID">resource-id</option>'
            + '<option value="CONTENT_DESC">content-desc</option>';
        const input = document.createElement('input');
        input.placeholder = 'e.g. Rewards';
        const addBtn = document.createElement('button');
        addBtn.textContent = 'Set';
        addBtn.addEventListener('click', guarded(async () => {
            if (!input.value.trim()) { showError('Type something to describe the element'); return; }
            const resp = await api('/api/flow/describe-element', 'POST',
                { kind: kindSelect.value, value: input.value.trim() });
            addElement(param, resp, input.value.trim(), chosen);
        }));
        box.appendChild(kindSelect);
        box.appendChild(input);
        box.appendChild(addBtn);

        // The element is below the fold, which is the whole reason this method exists — but
        // "below the fold" is not "unreachable". Scrolling to it and tapping it gives a real
        // ranked locator with a real match count, where typing its text gives a guess. The
        // scrolling itself is navigation and is deliberately not recorded as a step.
        const scrollPick = document.createElement('button');
        scrollPick.textContent = 'Scroll to it & tap';
        scrollPick.title = 'Drag on the phone to scroll — nothing is recorded — then tap the element';
        scrollPick.addEventListener('click', () => {
            pendingParam = { param, chosenEl: chosen };
            gesture.pickMode = true;
            paramModal.classList.add('hidden');
            pickOverlayText.textContent =
                'Drag to scroll (not recorded), then tap: ' + param.prompt;
            pickOverlay.classList.remove('hidden');
        });
        box.appendChild(scrollPick);
    } else {
        const tapBtn = document.createElement('button');
        tapBtn.textContent = 'Pick on screen';
        tapBtn.addEventListener('click', () => {
            pendingParam = { param, chosenEl: chosen };
            paramModal.classList.add('hidden');
            // The mirror is the target now, so say so ON the mirror rather than in a banner
            // the user has to look away to read.
            pickOverlayText.textContent = param.prompt;
            pickOverlay.classList.remove('hidden');
        });
        box.appendChild(tapBtn);

        // The same choice, made deliberately: the tree shows every attribute and every
        // candidate's match count, which is what you need when the obvious locator is the
        // one that keeps breaking.
        const inspectBtn = document.createElement('button');
        inspectBtn.textContent = 'Pick in inspector';
        inspectBtn.addEventListener('click', guarded(async () => {
            paramModal.classList.add('hidden');
            await openInspectorFor({ type: 'param', param, chosenEl: chosen },
                'Choosing a locator for: ' + param.prompt);
        }));
        box.appendChild(inspectBtn);
    }
    box.appendChild(chosen);
    return box;
}

function addElement(param, resolved, label, chosenEl) {
    if (param.kind === 'ELEMENT') {
        collected.elements = collected.elements.filter(e => e.paramName !== param.name);
    }
    collected.elements.push({
        paramName: param.name,
        fieldName: toFieldName(label),
        candidateLocators: resolved.candidates,
        reusedFrom: resolved.existingLocator || null,
    });
    const mine = collected.elements.filter(e => e.paramName === param.name);
    chosenEl.classList.remove('empty');
    chosenEl.textContent = mine.map(e => e.fieldName).join(', ');
    if (resolved.existingLocator) {
        chosenEl.textContent += ` (reusing ${resolved.existingLocator.locatorsClassName}.${resolved.existingLocator.fieldName})`;
    }
    clearError();
}

/**
 * Mirrors NameUtils.toFieldName, including the camelCase-hump split and acronym handling.
 * This name is sent to the backend and kept, so a mismatch here is not cosmetic: typing
 * "TotalSavings" produced the field "totalsavings" before the split was added.
 */
function toFieldName(label) {
    const spaced = (label || '')
        .replace(/[^a-zA-Z0-9 ]/g, ' ')
        .replace(/(?<=[a-z0-9])(?=[A-Z])/g, ' ')
        .replace(/(?<=[A-Z])(?=[A-Z][a-z])/g, ' ');
    const words = spaced.trim().split(/\s+/).filter(Boolean);
    if (!words.length) return 'element';
    const cap = (w) => (w.length > 1 && w === w.toUpperCase() && /[A-Z]/.test(w))
        ? w
        : w.charAt(0).toUpperCase() + w.slice(1).toLowerCase();
    const head = words[0].toLowerCase();
    const rest = words.slice(1).map(cap).join('');
    return /^[0-9]/.test(head) ? 'el' + head + rest : head + rest;
}

function setScalar(name, value) {
    collected.scalars = collected.scalars.filter(sc => sc.paramName !== name);
    collected.scalars.push({ paramName: name, value: String(value) });
}

paramCancelBtn.addEventListener('click', () => {
    paramModal.classList.add('hidden');
    pickOverlay.classList.add('hidden');
    activeParamMethod = null;
    pendingParam = null;
    gesture.pickMode = false;
});

paramConfirmBtn.addEventListener('click', guarded(async () => {
    const method = activeParamMethod;
    const missing = method.params
        .filter(p => (p.kind === 'ELEMENT' || p.kind === 'ELEMENT_LIST')
            && !collected.elements.some(e => e.paramName === p.name))
        .map(p => p.name);
    if (missing.length) { showError('Still need: ' + missing.join(', ')); return; }

    const resp = await api('/api/flow/step/utility', 'POST',
        { methodKind: method.kind, args: collected });
    paramModal.classList.add('hidden');
    await appendStep(resp.step);
    applyPreview(resp.preview);
    activeParamMethod = null;
}));

// --- Locator reuse prompt ---

let pendingReuse = null; // {stepId, ref}

/** Locator values come back in their Java-source form, so a repo xpath reads as //x[@text=\"Go To Home\"] — show QA the real string instead. */
function unescapeJavaLiteral(value) {
    if (!value) return '';
    return value.replace(/\\"/g, '"').replace(/\\n/g, ' ').replace(/\\\\/g, '\\');
}

/**
 * @param stepId the step this is about. Defaults to the step just recorded, which used to be
 *               read as "the last row in the list" — wrong the moment recording is aimed into
 *               the middle of a flow, where the new step is not the last one.
 */
function maybeShowReuse(existingLocator, stepId) {
    if (!existingLocator) return;
    pendingReuse = { stepId: stepId || state.lastRecordedStepId, ref: existingLocator };
    const also = (existingLocator.alsoDeclaredIn || []);
    const alsoText = also.length ? ` It is also declared in ${also.join(', ')}.` : '';
    const how = existingLocator.equivalentNotExact
        ? ' (declared there with a different strategy that targets the same element)'
        : '';
    reuseDetail.textContent =
        `${unescapeJavaLiteral(existingLocator.locatorValue)} is already declared as `
        + `${existingLocator.locatorsClassName}.${existingLocator.fieldName}${how}.${alsoText} `
        + 'Reuse it instead of declaring this element again?';
    reuseModal.classList.remove('hidden');
}

reuseAcceptBtn.addEventListener('click', guarded(async () => {
    const resp = await api(`/api/flow/step/${pendingReuse.stepId}/reuse-locator`, 'POST', pendingReuse.ref);
    reuseModal.classList.add('hidden');
    applyPreview(resp.preview);
    pendingReuse = null;
}));

reuseDeclineBtn.addEventListener('click', () => {
    reuseModal.classList.add('hidden');
    pendingReuse = null;
});

// --- Click-to-device-pixel mapping ---
// screenImg is rendered with object-fit: contain inside a fixed-aspect wrapper, so the
// rendered image may be letterboxed. We need the actual device resolution to scale a
// click correctly; fetched once per connection via the img's naturalWidth/Height, which
// reflect the real screenshot pixel dimensions since no CSS scaling touches them.
/**
 * Where the mirrored frame is actually drawn inside its box, and what one of its pixels is
 * worth in device pixels. Shared by click mapping and by the inspector's highlight box, so a
 * tap and the rectangle drawn around the element it hits can never disagree.
 */
function imageGeometry() {
    const rect = screenImg.getBoundingClientRect();
    // Aspect ratio comes from the rendered frame (it is correct whatever the scale), but the
    // coordinates themselves are scaled to the REAL device resolution reported by the server.
    const naturalW = screenImg.naturalWidth;
    const naturalH = screenImg.naturalHeight;
    if (!naturalW || !naturalH) return null;

    const renderedAspect = rect.width / rect.height;
    const naturalAspect = naturalW / naturalH;

    let drawnWidth, drawnHeight, offsetX, offsetY;
    if (naturalAspect > renderedAspect) {
        drawnWidth = rect.width;
        drawnHeight = rect.width / naturalAspect;
        offsetX = 0;
        offsetY = (rect.height - drawnHeight) / 2;
    } else {
        drawnHeight = rect.height;
        drawnWidth = rect.height * naturalAspect;
        offsetY = 0;
        offsetX = (rect.width - drawnWidth) / 2;
    }
    return {
        rect, drawnWidth, drawnHeight, offsetX, offsetY,
        deviceW: state.deviceWidth || naturalW,
        deviceH: state.deviceHeight || naturalH,
    };
}

/**
 * A point on the mirror in device pixels, or null when the point is in the letterbox padding
 * rather than on the screen.
 *
 * Pulled out of the click handler so gestures use exactly the same mapping. Two conversions
 * would be two chances for a swipe to start somewhere a tap would not.
 */
function toDevicePoint(clientX, clientY) {
    const geo = imageGeometry();
    if (!geo) return null;
    const { rect, drawnWidth, drawnHeight, offsetX, offsetY, deviceW, deviceH } = geo;
    const xInImage = clientX - rect.left - offsetX;
    const yInImage = clientY - rect.top - offsetY;
    if (xInImage < 0 || yInImage < 0 || xInImage > drawnWidth || yInImage > drawnHeight) return null;
    return {
        x: Math.round((xInImage / drawnWidth) * deviceW),
        y: Math.round((yInImage / drawnHeight) * deviceH),
    };
}

screenImg.addEventListener('click', guarded(async (ev) => {
    if (!state.connected) return;
    // A gesture ends in a click event too. Without this, every swipe would also fire a tap at
    // wherever the finger came to rest.
    if (gesture.suppressNextClick) { gesture.suppressNextClick = false; return; }

    const point = toDevicePoint(ev.clientX, ev.clientY);
    if (!point) return;
    const deviceX = point.x;
    const deviceY = point.y;

    // The inspector is a read-only view of the phone. A click there selects the element under
    // the finger and nothing else: it must not drive the device, because the screen being
    // inspected is the screen the answer is on.
    if (inspectorIsOpen() && !pendingParam) {
        await captureTree(deviceX, deviceY);
        return;
    }

    if (!state.recording) return;

    // When a parameterised action is waiting for an element, this tap only identifies that
    // element — it must NOT become a step of its own, and must not drive the device, or the
    // app would navigate away from the very screen the argument lives on.
    if (pendingParam) {
        const resolved = await api('/api/flow/resolve-element', 'POST', { x: deviceX, y: deviceY });
        const label = window.prompt('Name this element (e.g. proceed CTA):');
        if (label) {
            addElement(pendingParam.param, resolved, label, pendingParam.chosenEl);
        }
        pendingParam = null;
        // Back to recording gestures: a scroll made after this point is a step of the flow
        // again, and leaving pick mode on would silently swallow it.
        gesture.pickMode = false;
        pickOverlay.classList.add('hidden');
        paramModal.classList.remove('hidden');
        return;
    }

    state.pendingClick = { x: deviceX, y: deviceY };
    // Shift+click records a text-input step at this point instead of a tap.
    openLabelModal(ev.shiftKey ? 'input' : 'tap');
}));

function openLabelModal(actionType) {
    state.pendingAction = actionType;
    labelInput.value = '';
    inputValueField.value = '';
    inputValueField.classList.toggle('hidden', actionType !== 'input');
    modalPrompt.textContent = actionType === 'input'
        ? 'Describe this field, and the value to type'
        : 'Describe this action (e.g. "tap abc button")';
    labelModal.classList.remove('hidden');
    labelInput.focus();
}

labelCancelBtn.addEventListener('click', () => {
    labelModal.classList.add('hidden');
    state.pendingClick = null;
});

labelConfirmBtn.addEventListener('click', guarded(async () => {
    const label = labelInput.value.trim();
    if (!label) { showError('Enter a description'); return; }
    const pendingClick = state.pendingClick;
    labelModal.classList.add('hidden');

    try {
        let resp;
        if (state.pendingAction === 'tap') {
            resp = await api('/api/flow/step/tap', 'POST', {
                x: pendingClick.x, y: pendingClick.y, actionLabel: label,
            });
            await appendStep(resp.step);
        } else {
            const value = inputValueField.value;
            resp = await api('/api/flow/step/input', 'POST', {
                x: pendingClick.x, y: pendingClick.y, actionLabel: label, value,
            });
            await appendStep(resp.step);
        }
        maybeShowSuggestion(resp.suggestedExistingMethod);
        maybeShowReuse(resp.existingLocator);
        maybeWarnAboutLocator(resp.locatorWarning);
        applyPreview(resp.preview);
    } finally {
        state.pendingClick = null;
    }
}));

scrollDownBtn.addEventListener('click', guarded(async () => {
    const resp = await api('/api/flow/step/scroll', 'POST', { down: true });
    await appendStep(resp.step);
    maybeShowSuggestion(resp.suggestedExistingMethod);
    applyPreview(resp.preview);
}));

scrollUpBtn.addEventListener('click', guarded(async () => {
    const resp = await api('/api/flow/step/scroll', 'POST', { down: false });
    await appendStep(resp.step);
    maybeShowSuggestion(resp.suggestedExistingMethod);
    applyPreview(resp.preview);
}));

newScreenBtn.addEventListener('click', guarded(async () => {
    const screenName = prompt('Name this screen (e.g. InstantSaveNewScreen):');
    if (!screenName) return;
    const resp = await api('/api/flow/step/screen-boundary', 'POST', { screenName });
    await appendStep(resp.step);
    applyPreview(resp.preview);
}));

undoBtn.addEventListener('click', guarded(async () => {
    const resp = await api('/api/flow/step/undo', 'POST');
    if (stepsList.lastElementChild) stepsList.removeChild(stepsList.lastElementChild);
    updateStepCount();
    applyPreview(resp.preview);
}));

let pendingSuggestionStepId = null;

function maybeShowSuggestion(suggestion) {
    if (!suggestion) return;
    pendingSuggestionStepId = state.lastRecordedStepId;
    suggestionText.textContent = `We already have a method for this: ${suggestion.humanDescription}. Use it instead of writing new logic?`;
    suggestionBox.dataset.methodKind = suggestion.kind;
    suggestionBox.classList.remove('hidden');
}

acceptSuggestionBtn.addEventListener('click', guarded(async () => {
    const kind = suggestionBox.dataset.methodKind;
    await api(`/api/flow/step/${pendingSuggestionStepId}/accept-reuse`, 'POST', { methodKind: kind });
    suggestionBox.classList.add('hidden');
    await refreshPreview();
}));

declineSuggestionBtn.addEventListener('click', () => {
    suggestionBox.classList.add('hidden');
});

// --- The step list, as a tree -----------------------------------------------------------
//
// A flat list of forty rows cannot show what a flow is made of. The structure is real and it
// is already in the data — which named method a step belongs to, which try/catch, which screen
// it happened on — and a list that flattens all of it leaves the reader reconstructing it from
// badges on each row. Rendered as a tree, a method is a thing you can collapse, a try block is
// visibly a block, and a screen is a heading rather than a row of dashes.
//
// Rows address steps by id, never by position. Position changes whenever anybody edits
// anything, and in a tree a row has no single position to read off the DOM at all.

/** Rebuilds the whole tree. Cheap enough at flow sizes, and the only way to get nesting right. */
function renderSteps(flow) {
    const steps = Array.isArray(flow) ? flow : (flow.steps || []);
    if (!Array.isArray(flow)) {
        state.tryBlocks = flow.tryBlocks || [];
        state.methodGroups = flow.methodGroups || [];
        state.loops = flow.loops || [];
        state.insertBeforeStepId = flow.insertBeforeStepId || null;
    }
    state.steps = steps;
    // A selection that survives a re-render must not keep ids that are no longer in the flow,
    // or a later bulk action would silently act on fewer steps than the count says.
    const present = new Set(steps.map(s => s.id));
    state.selection = state.selection.filter(id => present.has(id));

    stepsList.innerHTML = '';
    let rootTarget = stepsList;
    let groupNode = null;
    let groupId = null;
    let loopNodes = new Map();
    const tryNodes = new Map();

    steps.forEach((step, position) => {
        // Level 1: the named method. Steps outside every method sit at the root.
        const stepGroup = step.methodGroup || null;
        if (stepGroup !== groupId) {
            groupId = stepGroup;
            groupNode = groupId ? methodNode(groupId) : null;
            if (groupNode) stepsList.appendChild(groupNode.wrapper);
            tryNodes.clear();
            loopNodes.clear();
        }
        let target = groupNode ? groupNode.body : rootTarget;

        // Level 2: the loop. Outside the try, matching the generated code — the model refuses a
        // selection that would cut either in half, so they can never genuinely interleave.
        if (step.loopGroup) {
            if (!loopNodes.has(step.loopGroup)) {
                const node = loopNode(step.loopGroup);
                target.appendChild(node.wrapper);
                loopNodes.set(step.loopGroup, node);
            }
            target = loopNodes.get(step.loopGroup).body;
        }

        // Level 3: the try/catch. A catch step can sit anywhere in flow order, so blocks are
        // looked up by id rather than assumed to be contiguous.
        const blockId = step.tryGroup || step.catchGroup || null;
        if (blockId) {
            if (!tryNodes.has(blockId)) {
                const node = tryNode(blockId);
                target.appendChild(node.wrapper);
                tryNodes.set(blockId, node);
            }
            const node = tryNodes.get(blockId);
            target = step.catchGroup ? node.catchBody : node.tryBody;
        }

        // Level 3: the screen, as a heading inside whatever container we are in. Not a
        // container of its own: a method can span screens and a screen can span methods, and
        // two overlapping hierarchies cannot both be the tree.
        if (step.actionType === 'SCREEN_BOUNDARY') {
            target.appendChild(screenHeading(step, position));
            return;
        }
        target.appendChild(insertBar(step.id));
        target.appendChild(stepRow(step, position));
    });

    stepsList.appendChild(insertBar(null));
    updateStepCount();
    syncEditingUi();
}

/** The collapsible node for one named method — what becomes a method on the Page class. */
function methodNode(groupId) {
    const group = (state.methodGroups || []).find(g => g.id === groupId);
    const wrapper = document.createElement('div');
    wrapper.className = 'tree-method';
    wrapper.dataset.groupId = groupId;

    const head = document.createElement('div');
    head.className = 'tree-head';

    const twist = document.createElement('button');
    twist.className = 'tree-twist';
    twist.textContent = state.collapsed.has(groupId) ? '▸' : '▾';
    twist.title = 'Collapse or expand this method';
    twist.addEventListener('click', () => {
        if (state.collapsed.has(groupId)) state.collapsed.delete(groupId);
        else state.collapsed.add(groupId);
        renderSteps(state.steps);
    });
    head.appendChild(twist);

    const name = document.createElement('span');
    name.className = 'tree-method-name';
    name.textContent = (group ? methodIdentifier(group.name) : 'method') + '()';
    name.title = group && group.note ? group.note : 'A method of its own on the generated Page class';
    head.appendChild(name);

    const count = document.createElement('span');
    count.className = 'tree-count';
    count.textContent = String(state.steps.filter(s => s.methodGroup === groupId).length);
    head.appendChild(count);

    const rename = document.createElement('button');
    rename.className = 'link-btn tree-act';
    rename.textContent = 'rename';
    rename.addEventListener('click', guarded(async () => {
        const next = window.prompt('Method name:', group ? group.name : '');
        if (!next || !next.trim()) return;
        const resp = await api(`/api/flow/method-group/${groupId}/rename`, 'POST', { name: next.trim() });
        await reloadFlow(resp.preview);
    }));
    head.appendChild(rename);

    const dissolve = document.createElement('button');
    dissolve.className = 'link-btn tree-act';
    dissolve.textContent = 'ungroup';
    dissolve.title = 'Put these steps back in the flow’s own method. The steps stay where they are.';
    dissolve.addEventListener('click', guarded(async () => {
        const resp = await api(`/api/flow/method-group/${groupId}`, 'DELETE');
        await reloadFlow(resp.preview);
    }));
    head.appendChild(dissolve);

    wrapper.appendChild(head);
    const body = document.createElement('div');
    body.className = 'tree-body';
    if (state.collapsed.has(groupId)) body.classList.add('hidden');
    wrapper.appendChild(body);
    return { wrapper, body };
}

/** The node for one loop, showing what it repeats and how many times. */
function loopNode(loopId) {
    const loop = (state.loops || []).find(l => l.id === loopId);
    const wrapper = document.createElement('div');
    wrapper.className = 'tree-loop';

    const head = document.createElement('div');
    head.className = 'tree-head';
    const label = document.createElement('span');
    label.className = 'tree-loop-label';
    label.textContent = `repeat \u00d7${loop ? loop.times : '?'}`;
    head.appendChild(label);

    if (loop && loop.note) {
        const note = document.createElement('span');
        note.className = 'tree-try-note';
        note.textContent = loop.note;
        head.appendChild(note);
    }

    const times = document.createElement('button');
    times.className = 'link-btn tree-act';
    times.textContent = 'how many';
    times.addEventListener('click', guarded(async () => {
        const next = window.prompt('How many times should these steps run?', loop ? loop.times : 3);
        const parsed = parseInt(next, 10);
        if (isNaN(parsed) || parsed < 2) { if (next !== null) showError('Give it 2 or more'); return; }
        const ids = state.steps.filter(s => s.loopGroup === loopId).map(s => s.id);
        await api(`/api/flow/loop/${loopId}`, 'DELETE');
        const resp = await api('/api/flow/loop', 'POST',
            { stepIds: ids, times: parsed, note: loop ? loop.note : null });
        await reloadFlow(resp.preview);
    }));
    head.appendChild(times);

    const remove = document.createElement('button');
    remove.className = 'link-btn tree-act';
    remove.textContent = 'stop repeating';
    remove.addEventListener('click', guarded(async () => {
        const resp = await api(`/api/flow/loop/${loopId}`, 'DELETE');
        await reloadFlow(resp.preview);
    }));
    head.appendChild(remove);

    wrapper.appendChild(head);
    const body = document.createElement('div');
    body.className = 'tree-body tree-loop-body';
    wrapper.appendChild(body);
    return { wrapper, body };
}

/** The node for one try/catch, with its try half and its catch half shown as what they are. */
function tryNode(blockId) {
    const block = (state.tryBlocks || []).find(b => b.id === blockId);
    const wrapper = document.createElement('div');
    wrapper.className = 'tree-try';

    const head = document.createElement('div');
    head.className = 'tree-head';
    const label = document.createElement('span');
    label.className = 'tree-try-label';
    label.textContent = 'try';
    head.appendChild(label);

    const note = document.createElement('span');
    note.className = 'tree-try-note';
    note.textContent = block && block.note ? block.note
        : (block && block.onFailure === 'CONTINUE' ? 'optional — logs and carries on' : 'try/catch');
    head.appendChild(note);

    const onFailure = document.createElement('span');
    onFailure.className = 'tree-badge';
    onFailure.textContent = block ? ({
        CONTINUE: 'carries on',
        FAIL_WITH_MESSAGE: 'fails with your message',
        RUN_RECOVERY_STEPS: 'runs a backup route',
    }[block.onFailure] || block.onFailure) : '';
    head.appendChild(onFailure);

    const remove = document.createElement('button');
    remove.className = 'link-btn tree-act';
    remove.textContent = 'unwrap';
    remove.addEventListener('click', guarded(async () => {
        const resp = await api('/api/flow/try-block/' + blockId, 'DELETE');
        await reloadFlow(resp.preview);
    }));
    head.appendChild(remove);
    wrapper.appendChild(head);

    const tryBody = document.createElement('div');
    tryBody.className = 'tree-body';
    wrapper.appendChild(tryBody);

    const catchHead = document.createElement('div');
    catchHead.className = 'tree-head tree-catch-head';
    catchHead.textContent = 'catch';
    const catchBody = document.createElement('div');
    catchBody.className = 'tree-body tree-catch-body';
    // Only shown when there is a backup route to show: an empty "catch" heading on every
    // optional-screen block would be noise on the commonest case.
    const hasRecovery = state.steps.some(s => s.catchGroup === blockId);
    if (hasRecovery) {
        wrapper.appendChild(catchHead);
        wrapper.appendChild(catchBody);
    }
    return { wrapper, tryBody, catchBody };
}

/** A screen boundary, as a heading rather than a row of dashes. */
function screenHeading(step, position) {
    const row = document.createElement('div');
    row.className = 'tree-screen';
    row.dataset.stepId = step.id;

    const name = document.createElement('span');
    name.className = 'tree-screen-name';
    name.textContent = step.screenName || '(unnamed screen)';
    row.appendChild(name);

    const rename = document.createElement('button');
    rename.className = 'link-btn tree-act';
    rename.textContent = 'rename';
    rename.addEventListener('click', guarded(async () => {
        const next = window.prompt('Screen name:', step.screenName || '');
        if (!next || !next.trim()) return;
        const resp = await api(`/api/flow/step/${step.id}/label`, 'POST', { label: next.trim() });
        await reloadFlow(resp.preview);
    }));
    row.appendChild(rename);

    const remove = document.createElement('button');
    remove.className = 'step-remove';
    remove.textContent = '×';
    remove.title = 'Remove this screen marker';
    remove.addEventListener('click', guarded(async () => {
        const resp = await api('/api/flow/step/' + step.id, 'DELETE');
        await reloadFlow(resp.preview);
    }));
    row.appendChild(remove);
    row.appendChild(insertBarInline(step.id));
    return row;
}

/**
 * The place between two steps where the next recorded action will land.
 *
 * Also the drop target when dragging, so the line you see while dragging and the line you
 * click to aim recording are the same object — one idea, not two.
 */
function insertBar(beforeStepId) {
    const bar = document.createElement('div');
    bar.className = 'insert-bar';
    bar.dataset.before = beforeStepId === null ? '' : beforeStepId;
    if ((state.insertBeforeStepId || null) === (beforeStepId || null) && state.insertBeforeStepId) {
        bar.classList.add('insert-bar-active');
    }
    const hit = document.createElement('button');
    hit.className = 'insert-bar-hit';
    hit.title = beforeStepId
        ? 'Record the next action here instead of at the end'
        : 'Record at the end of the flow (the default)';
    hit.textContent = '+';
    hit.addEventListener('click', guarded(async () => {
        await setInsertCursor(beforeStepId);
    }));
    bar.appendChild(hit);
    return bar;
}

function insertBarInline(beforeStepId) {
    const bar = insertBar(beforeStepId);
    bar.classList.add('insert-bar-inline');
    return bar;
}

/** One step. */
function stepRow(step, position) {
    const li = document.createElement('div');
    li.className = 'step-item';
    li.dataset.stepId = step.id;
    if (state.selection.includes(step.id)) li.classList.add('step-selected');
    if (step.disabled) li.classList.add('step-muted');
    if (step.catchGroup) li.classList.add('step-backup');

    const grip = document.createElement('span');
    grip.className = 'step-grip';
    grip.textContent = '☰';
    grip.title = 'Drag to move. Dragging a selected step moves the whole selection.';
    grip.addEventListener('pointerdown', (ev) => beginDrag(ev, step.id));
    li.appendChild(grip);

    const index = document.createElement('span');
    index.className = 'step-index';
    index.textContent = String(position + 1);
    li.appendChild(index);

    if (step.screenshotThumbnailBase64) {
        const img = document.createElement('img');
        img.className = 'step-thumb';
        img.src = 'data:image/png;base64,' + step.screenshotThumbnailBase64;
        li.appendChild(img);
    }

    const text = document.createElement('span');
    text.className = 'step-text';
    text.textContent = stepLabel(step);
    li.appendChild(text);

    if (step.assertion) {
        const badge = document.createElement('span');
        badge.className = 'tree-badge badge-check';
        badge.textContent = assertionLabel(step.assertion);
        badge.title = 'Checked right here, not only at the end of the flow';
        li.appendChild(badge);
    }

    if (step.parameterName) {
        const badge = document.createElement('span');
        badge.className = 'tree-badge badge-param';
        badge.textContent = step.parameterName;
        badge.title = 'Fed from the data rows instead of the value recorded here';
        li.appendChild(badge);
    }

    if (step.note) {
        const noteMark = document.createElement('span');
        noteMark.className = 'step-note';
        noteMark.textContent = step.note;
        li.appendChild(noteMark);
    }

    // Derived from the step's own data rather than from the response that created it, so the
    // mark survives every re-render.
    const risk = locatorRisk(step);
    if (risk) {
        li.classList.add('step-risky');
        const mark = document.createElement('span');
        mark.className = 'step-warn';
        mark.textContent = '⚠';
        mark.title = risk;
        li.appendChild(mark);
    }

    const tools = document.createElement('span');
    tools.className = 'step-tools';

    if (step.actionType === 'TAP' || step.actionType === 'INPUT'
        || step.actionType === 'CHECK' || step.actionType === 'SCREEN_BOUNDARY') {
        tools.appendChild(toolButton('rename', 'Rename this step — the name becomes the locator field name',
            async () => {
                const next = window.prompt('Step name:', step.actionLabel || '');
                if (!next || !next.trim()) return;
                const resp = await api(`/api/flow/step/${step.id}/label`, 'POST', { label: next.trim() });
                await reloadFlow(resp.preview);
            }));
    }

    if (step.candidateLocators && step.candidateLocators.length) {
        tools.appendChild(toolButton('locator', 'Pick a different locator for this element', async () => {
            await retargetStep(step.id, stepLabel(step));
        }));
    }

    if (step.candidateLocators && step.candidateLocators.length || step.reusedLocator) {
        tools.appendChild(toolButton(step.assertion ? 'check \u2713' : 'check',
            'Assert something here, rather than only at the end of the flow',
            async () => openAssertModal(step)));
    }

    if (step.actionType === 'INPUT') {
        tools.appendChild(toolButton(step.parameterName ? 'param \u2713' : 'param',
            'Make this typed value a parameter, so the flow can run once per row of data',
            async () => {
                const next = window.prompt(
                    'Parameter name (empty to go back to the recorded value):',
                    step.parameterName || '');
                if (next === null) return;
                const resp = await api(`/api/flow/step/${step.id}/parameter`, 'POST', { label: next });
                await reloadFlow(resp.preview);
            }));
    }

    tools.appendChild(toolButton('note', 'Add a comment that appears above this step in the generated code',
        async () => {
            const next = window.prompt('Comment for the generated code:', step.note || '');
            if (next === null) return;
            const resp = await api(`/api/flow/step/${step.id}/note`, 'POST', { label: next });
            await reloadFlow(resp.preview);
        }));

    tools.appendChild(toolButton(step.disabled ? 'unmute' : 'mute',
        step.disabled
            ? 'Put this step back into the test'
            : 'Keep this step but leave it out of the test and out of Replay',
        async () => {
            const resp = await api('/api/flow/steps/disabled', 'POST',
                { stepIds: [step.id], disabled: !step.disabled });
            await reloadFlow(resp.preview);
        }));

    if (!step.tryGroup && !step.catchGroup) {
        tools.appendChild(toolButton('try', 'Wrap this step (and the ones after it) in try/catch',
            async () => openTryModal(step.id)));
    }
    li.appendChild(tools);

    const remove = document.createElement('button');
    remove.className = 'step-remove';
    remove.textContent = '×';
    remove.title = 'Remove this step';
    remove.addEventListener('click', guarded(async () => {
        await deleteStep(step.id);
    }));
    li.appendChild(remove);

    // Selection: plain click selects, cmd/ctrl adds, shift extends. The buttons stop their own
    // clicks, so pressing one never also changes what is selected.
    li.addEventListener('click', (ev) => {
        if (ev.target.closest('button') || ev.target.classList.contains('step-grip')) return;
        selectStep(step.id, ev);
    });
    return li;
}

function toolButton(label, title, handler) {
    const button = document.createElement('button');
    button.className = 'step-tool';
    button.textContent = label;
    button.title = title;
    button.addEventListener('click', guarded(async (ev) => {
        ev.stopPropagation();
        await handler();
    }));
    return button;
}

function assertionLabel(assertion) {
    return {
        VISIBLE: 'is visible',
        ENABLED: 'is enabled',
        TEXT_EQUALS: `= "${assertion.expected || ''}"`,
        TEXT_CONTAINS: `has "${assertion.expected || ''}"`,
    }[assertion.kind] || 'checked';
}

/** Mirrors NameUtils.toMethodName closely enough to show QA the identifier they will get. */
function methodIdentifier(name) {
    const field = toFieldName(name || '');
    return field || 'method';
}

// --- Selection ---------------------------------------------------------------------------

function selectStep(stepId, ev) {
    const order = state.steps.filter(s => s.actionType !== 'SCREEN_BOUNDARY').map(s => s.id);
    if (ev && (ev.metaKey || ev.ctrlKey)) {
        const at = state.selection.indexOf(stepId);
        if (at >= 0) state.selection.splice(at, 1);
        else state.selection.push(stepId);
    } else if (ev && ev.shiftKey && state.selection.length) {
        const anchor = order.indexOf(state.selection[state.selection.length - 1]);
        const here = order.indexOf(stepId);
        if (anchor >= 0 && here >= 0) {
            const [from, to] = anchor <= here ? [anchor, here] : [here, anchor];
            state.selection = order.slice(from, to + 1);
        }
    } else {
        state.selection = state.selection.length === 1 && state.selection[0] === stepId ? [] : [stepId];
    }
    renderSteps(state.steps);
}

/** Selection in flow order, which is the order every bulk action has to apply in. */
function selectedInOrder() {
    const chosen = new Set(state.selection);
    return state.steps.filter(s => chosen.has(s.id)).map(s => s.id);
}

function syncEditingUi() {
    const n = state.selection.length;
    selectionCount.textContent = n === 1 ? '1 step selected' : `${n} steps selected`;
    selectionCount.classList.toggle('hidden', n === 0);
    [groupSelectedBtn, copySelectedBtn, muteSelectedBtn, deleteSelectedBtn, clearSelectionBtn,
        loopSelectedBtn, saveFragmentBtn]
        .forEach(button => { button.disabled = n === 0; });
    pasteSelectedBtn.disabled = !state.clipboard.length;
    pasteSelectedBtn.textContent = state.clipboard.length
        ? `Paste ${state.clipboard.length}` : 'Paste';

    const cursorStep = state.steps.find(s => s.id === state.insertBeforeStepId);
    insertCursorNote.classList.toggle('hidden', !cursorStep);
    if (cursorStep) {
        insertCursorNote.textContent =
            `Recording into the flow before step ${state.steps.indexOf(cursorStep) + 1} — ${stepLabel(cursorStep)}`;
    }
    refreshHistoryButtons();
}

async function setInsertCursor(beforeStepId) {
    const resp = await api('/api/flow/insert-cursor', 'POST', { beforeStepId: beforeStepId || null });
    state.insertBeforeStepId = resp.insertBeforeStepId || null;
    renderSteps(state.steps);
}

/** The flow as the server has it. Every edit goes through here, so the tree is never a guess. */
async function reloadFlow(preview) {
    const current = await api('/api/flow/current');
    renderSteps(current);
    if (preview) applyPreview(preview);
    else await refreshPreview();
}

async function refreshHistoryButtons() {
    if (!state.recording) {
        historyUndoBtn.disabled = true;
        historyRedoBtn.disabled = true;
        return;
    }
    try {
        const h = await api('/api/flow/history');
        historyUndoBtn.disabled = !h.canUndo;
        historyRedoBtn.disabled = !h.canRedo;
    } catch (e) {
        historyUndoBtn.disabled = true;
        historyRedoBtn.disabled = true;
    }
}

/**
 * Whether this step's element can be found again reliably.
 *
 * A locator that matches many elements resolves to whichever the driver returns first, which
 * is how a tap can "succeed" without touching the thing it was named after. A step reusing a
 * repo locator is not flagged: that declaration is what the generated test will use, and it
 * is the repo's call, not this tool's.
 */
function locatorRisk(step) {
    if (!step || step.reusedLocator) return null;
    const candidates = step.candidateLocators || [];
    if (!candidates.length) return null;
    const best = candidates.find(c => c.strategy !== 'INDEX_BASED');
    if (!best) {
        return 'No usable locator — only an index placeholder. Press "locator" to pick one in the Inspector.';
    }
    if (best.matchCount > 1) {
        return `This element's locator matches ${best.matchCount} elements on the screen it was `
            + 'captured from, so a click can land on the wrong one. Press "locator" to pick a unique one.';
    }
    return null;
}

/** Said once, loudly, at the moment of capture — the screen is still there to fix it on. */
function maybeWarnAboutLocator(warning) {
    if (warning) showWarning(warning);
}

function updateStepCount() {
    const n = (state.steps || []).length;
    stepCount.textContent = String(n);
    appendWaitBtn.classList.toggle('hidden', n === 0);
    stepsEmpty.classList.toggle('hidden', n > 0);
}

function stepLabel(step) {
    if (step.actionType === 'SCREEN_BOUNDARY') {
        return `--- Screen: ${step.screenName || '(unnamed)'} ---`;
    }
    if (step.actionType === 'UTILITY_CALL') {
        // actionLabel here is the catalogue's full humanDescription, far too long for the log
        // line — resolve the method name from the loaded catalogue instead.
        const method = allMethods.find(m => m.kind === step.utilityMethodKind);
        return method ? displayName(method) : 'Utility call';
    }
    if (step.actionType === 'INPUT') {
        return `INPUT "${step.inputValue || ''}" into: ${step.actionLabel || ''}`;
    }
    return `${step.actionType}: ${step.actionLabel || ''}`;
}

/**
 * Appends a freshly recorded step.
 *
 * Re-reads the flow when recording is aimed into the middle of it, because then the server has
 * put the step somewhere a local push to the end would get wrong — and a step list that
 * disagrees with the generated code is worse than a slower one.
 */
async function appendStep(step) {
    if (step) state.lastRecordedStepId = step.id;
    if (state.insertBeforeStepId) {
        await reloadFlow(null);
        return;
    }
    state.steps = (state.steps || []).concat([step]);
    renderSteps(state.steps);
}

/**
 * Removing a step in the middle can leave the ones after it depending on state that no
 * longer gets produced, so this warns once and then points at Replay — which is the only
 * thing that can actually tell you whether the flow still works. Removing the last step is
 * just undo, so it needs no warning.
 */
async function deleteStep(stepId) {
    const position = state.steps.findIndex(s => s.id === stepId);
    const total = state.steps.length;
    if (position >= 0 && position < total - 1) {
        const ok = window.confirm(
            `Remove step ${position + 1} of ${total}?\n\n`
            + 'Later steps may depend on what this one did. Nothing is changed on the phone — '
            + 'run Replay afterwards to check the flow still works. Undo is available if this '
            + 'turns out to be wrong.');
        if (!ok) return;
    }
    const resp = await api('/api/flow/step/' + stepId, 'DELETE');
    await reloadFlow(resp.preview);
}

// --- Bulk actions on a selection ---------------------------------------------------------

const selectionCount = el('selectionCount');
const groupSelectedBtn = el('groupSelectedBtn');
const copySelectedBtn = el('copySelectedBtn');
const pasteSelectedBtn = el('pasteSelectedBtn');
const muteSelectedBtn = el('muteSelectedBtn');
const deleteSelectedBtn = el('deleteSelectedBtn');
const clearSelectionBtn = el('clearSelectionBtn');
const historyUndoBtn = el('historyUndoBtn');
const historyRedoBtn = el('historyRedoBtn');
const insertCursorNote = el('insertCursorNote');

clearSelectionBtn.addEventListener('click', () => {
    state.selection = [];
    renderSteps(state.steps);
});

copySelectedBtn.addEventListener('click', () => {
    state.clipboard = selectedInOrder();
    showWarning(`${state.clipboard.length} step(s) copied. Click a "+" between two steps, or Paste, to put them in.`);
    syncEditingUi();
});

pasteSelectedBtn.addEventListener('click', guarded(async () => {
    if (!state.clipboard.length) return;
    const resp = await api('/api/flow/steps/copy', 'POST',
        { stepIds: state.clipboard, beforeStepId: state.insertBeforeStepId || null });
    clearWarning();
    await reloadFlow(resp.preview);
}));

muteSelectedBtn.addEventListener('click', guarded(async () => {
    const ids = selectedInOrder();
    // Whatever the first selected step is, the whole selection follows it — a per-step toggle
    // applied to six steps at once would leave the selection in two different states.
    const first = state.steps.find(s => s.id === ids[0]);
    const resp = await api('/api/flow/steps/disabled', 'POST',
        { stepIds: ids, disabled: !(first && first.disabled) });
    await reloadFlow(resp.preview);
}));

deleteSelectedBtn.addEventListener('click', guarded(async () => {
    const ids = selectedInOrder();
    const ok = window.confirm(`Remove ${ids.length} step(s)?\n\nUndo is available if this is wrong.`);
    if (!ok) return;
    const resp = await api('/api/flow/steps/delete', 'POST', { stepIds: ids });
    state.selection = [];
    await reloadFlow(resp.preview);
}));

historyUndoBtn.addEventListener('click', guarded(async () => {
    const resp = await api('/api/flow/history/undo', 'POST');
    await reloadFlow(resp.preview);
}));

historyRedoBtn.addEventListener('click', guarded(async () => {
    const resp = await api('/api/flow/history/redo', 'POST');
    await reloadFlow(resp.preview);
}));

// Keyboard, because the whole point of this panel is editing and reaching for the mouse for
// every move is what made editing feel worse than re-recording.
document.addEventListener('keydown', (ev) => {
    if (!state.recording) return;
    const typing = ['INPUT', 'TEXTAREA', 'SELECT'].includes(document.activeElement.tagName);
    const modal = [...document.querySelectorAll('.modal')].some(m => !m.classList.contains('hidden'));
    if (typing || modal) return;
    const mod = ev.metaKey || ev.ctrlKey;

    if (mod && ev.key.toLowerCase() === 'z') {
        ev.preventDefault();
        (ev.shiftKey ? historyRedoBtn : historyUndoBtn).click();
        return;
    }
    if (!state.selection.length) return;
    if (mod && ev.key.toLowerCase() === 'c') { ev.preventDefault(); copySelectedBtn.click(); return; }
    if (mod && ev.key.toLowerCase() === 'v') { ev.preventDefault(); pasteSelectedBtn.click(); return; }
    if (ev.key === 'Backspace' || ev.key === 'Delete') { ev.preventDefault(); deleteSelectedBtn.click(); return; }
    if (ev.key === 'Escape') { clearSelectionBtn.click(); return; }
    if (ev.altKey && (ev.key === 'ArrowUp' || ev.key === 'ArrowDown')) {
        ev.preventDefault();
        nudgeSelection(ev.key === 'ArrowUp' ? -1 : 1);
    }
});

/**
 * Moves the selection one place up or down.
 *
 * The keyboard path exists because dragging is a bad fit for the commonest move there is —
 * "this step belongs one earlier" — and because a drag cannot be done at all without a mouse.
 */
async function nudgeSelection(direction) {
    const ids = selectedInOrder();
    if (!ids.length) return;
    const positions = ids.map(id => state.steps.findIndex(s => s.id === id));
    const first = Math.min(...positions);
    const last = Math.max(...positions);
    let beforeStepId;
    if (direction < 0) {
        if (first === 0) return;
        beforeStepId = state.steps[first - 1].id;
    } else {
        const after = state.steps[last + 1];
        if (!after) return;
        const beyond = state.steps[last + 2];
        beforeStepId = beyond ? beyond.id : null;
    }
    const resp = await api('/api/flow/steps/move', 'POST', { stepIds: ids, beforeStepId });
    await reloadFlow(resp.preview);
}

// --- Grouping a selection into a named method --------------------------------------------

const methodModal = el('methodModal');
const methodName = el('methodName');
const methodNote = el('methodNote');
const methodPreview = el('methodPreview');
const methodConfirmBtn = el('methodConfirmBtn');
const methodCancelBtn = el('methodCancelBtn');

groupSelectedBtn.addEventListener('click', () => {
    if (!state.selection.length) return;
    const ids = selectedInOrder();
    methodName.value = '';
    methodNote.value = '';
    methodPreview.textContent = `${ids.length} step(s) will become their own method.`;
    methodModal.classList.remove('hidden');
    methodName.focus();
});

methodName.addEventListener('input', () => {
    const identifier = methodIdentifier(methodName.value);
    const ids = selectedInOrder();
    methodPreview.textContent = methodName.value.trim()
        ? `public void ${identifier}()  — ${ids.length} step(s)`
        : `${ids.length} step(s) will become their own method.`;
});

methodCancelBtn.addEventListener('click', () => methodModal.classList.add('hidden'));

methodConfirmBtn.addEventListener('click', guarded(async () => {
    if (!methodName.value.trim()) { showError('Name the method'); return; }
    const resp = await api('/api/flow/method-group', 'POST', {
        name: methodName.value.trim(),
        note: methodNote.value.trim() || null,
        stepIds: selectedInOrder(),
    });
    methodModal.classList.add('hidden');
    state.selection = [];
    await reloadFlow(resp.preview);
}));

// --- Dragging steps into a different order -----------------------------------------------
//
// Pointer events rather than HTML5 drag-and-drop. The old version turned `draggable` on at
// mousedown on the grip and off again at mouseup, and mouseup can arrive before drop, which is
// why a drag sometimes did nothing at all. It also had no way to show where the step would
// land and no auto-scroll, so moving a step past the visible part of a long flow was not
// possible. None of that is fixable within drag-and-drop's event model; all of it is
// straightforward with pointer capture.

let drag = null;

function beginDrag(ev, stepId) {
    if (ev.button !== 0) return;
    ev.preventDefault();
    // Dragging a step that is part of the selection moves the whole selection; dragging one
    // outside it moves just that step, and does not silently discard the selection either.
    const ids = state.selection.includes(stepId) ? selectedInOrder() : [stepId];
    drag = { ids, ghost: null, target: null, lastY: ev.clientY };

    const ghost = document.createElement('div');
    ghost.className = 'drag-ghost';
    ghost.textContent = ids.length === 1
        ? stepLabel(state.steps.find(s => s.id === ids[0]) || {})
        : `${ids.length} steps`;
    document.body.appendChild(ghost);
    drag.ghost = ghost;
    moveGhost(ev);

    document.addEventListener('pointermove', onDragMove);
    document.addEventListener('pointerup', onDragEnd, { once: true });
    document.body.classList.add('dragging-steps');
}

function moveGhost(ev) {
    if (!drag || !drag.ghost) return;
    drag.ghost.style.left = (ev.clientX + 12) + 'px';
    drag.ghost.style.top = (ev.clientY - 8) + 'px';
}

function onDragMove(ev) {
    if (!drag) return;
    moveGhost(ev);
    autoScroll(ev);

    // Nearest insert bar by vertical distance — the bars are the drop targets, which is why
    // the line you see while dragging is the same element you click to aim recording.
    let best = null;
    let bestDistance = Infinity;
    stepsList.querySelectorAll('.insert-bar').forEach(bar => {
        const box = bar.getBoundingClientRect();
        const distance = Math.abs((box.top + box.bottom) / 2 - ev.clientY);
        if (distance < bestDistance) { bestDistance = distance; best = bar; }
    });
    stepsList.querySelectorAll('.insert-bar').forEach(bar => bar.classList.remove('drop-here'));
    if (best) {
        best.classList.add('drop-here');
        drag.target = best.dataset.before || null;
    }
}

/** A drag that cannot reach past the visible rows cannot move a step in a long flow. */
function autoScroll(ev) {
    const box = stepsPane.getBoundingClientRect();
    const margin = 40;
    if (ev.clientY < box.top + margin) stepsPane.scrollTop -= 14;
    else if (ev.clientY > box.bottom - margin) stepsPane.scrollTop += 14;
}

const onDragEnd = guarded(async () => {
    document.removeEventListener('pointermove', onDragMove);
    document.body.classList.remove('dragging-steps');
    if (!drag) return;
    const { ids, target, ghost } = drag;
    if (ghost) ghost.remove();
    stepsList.querySelectorAll('.insert-bar').forEach(bar => bar.classList.remove('drop-here'));
    drag = null;

    const resp = await api('/api/flow/steps/move', 'POST', { stepIds: ids, beforeStepId: target });
    await reloadFlow(resp.preview);
});

// --- Live preview ---

previewTabs.forEach(tab => {
    tab.addEventListener('click', () => {
        previewTabs.forEach(t => t.classList.remove('active'));
        tab.classList.add('active');
        state.activePreviewTab = tab.dataset.file;
        renderActivePreviewTab();
    });
});

function applyPreview(preview) {
    if (!preview) return;
    state.lastPreview = preview;
    renderActivePreviewTab();
}

function generatedFor(tab) {
    if (!state.lastPreview) return '';
    return {
        locators: state.lastPreview.locatorsFileContent,
        page: state.lastPreview.pageFileContent,
        test: state.lastPreview.testFileContent,
    }[tab] || '';
}

function renderActivePreviewTab() {
    const tab = state.activePreviewTab;
    const edited = Object.prototype.hasOwnProperty.call(state.edits, tab);
    previewCode.value = edited ? state.edits[tab] : generatedFor(tab);
    editedFlag.classList.toggle('hidden', !edited);
    revertPreviewBtn.classList.toggle('hidden', !edited);

    // The bug this exists for: an edited file is pinned to the text that was in the box at the
    // time, and it is that text which gets written on finish. Every step recorded afterwards
    // was therefore silently discarded — the step list said one thing and the file on disk
    // said another. The edit is still honoured; it is no longer honoured in silence.
    const moved = edited && generatedFor(tab) !== (state.editBase[tab] || '');
    previewStale.classList.toggle('hidden', !moved);
    if (moved) {
        previewStaleText.textContent =
            'You edited this file, and the generator has moved on since. Your version is what '
            + 'will be written — the newer steps are not in it.';
    }
}

previewKeepMineBtn.addEventListener('click', () => {
    // Taking the current generated text as the new baseline: the edit stands, and the warning
    // comes back the next time the generator moves again rather than staying on for ever.
    state.editBase[state.activePreviewTab] = generatedFor(state.activePreviewTab);
    renderActivePreviewTab();
});

previewTakeNewBtn.addEventListener('click', () => {
    delete state.edits[state.activePreviewTab];
    delete state.editBase[state.activePreviewTab];
    renderActivePreviewTab();
});

// Typing in the panel takes ownership of that file: it stops tracking the generator and is
// what gets written on finish. Recording can continue — later steps still update the other
// files, and the generated version is one click away.
previewCode.addEventListener('input', () => {
    const tab = state.activePreviewTab;
    // Recorded at the moment the edit starts, so "has the generator moved on since?" has an
    // answer. Without a baseline the only options were to discard the edit or discard the
    // steps, and it discarded the steps.
    if (!Object.prototype.hasOwnProperty.call(state.edits, tab)) {
        state.editBase[tab] = generatedFor(tab);
    }
    state.edits[tab] = previewCode.value;
    editedFlag.classList.remove('hidden');
    revertPreviewBtn.classList.remove('hidden');
});

revertPreviewBtn.addEventListener('click', () => {
    delete state.edits[state.activePreviewTab];
    delete state.editBase[state.activePreviewTab];
    renderActivePreviewTab();
});

async function refreshPreview() {
    try {
        const preview = await api('/api/flow/preview');
        applyPreview(preview);
    } catch (e) {
        // no active flow yet — fine, preview stays at its placeholder text
    }
}

// --- Inspector -------------------------------------------------------------
//
// A read-only view of the device's element tree, with every attribute and — the part the
// ranker cannot decide for you — how many elements each candidate locator actually matches
// on this screen. The generator's first choice is a guess about which attribute survives the
// next release; this is where the person who knows the app overrules it.

const inspectorPane = el('inspectorPane');
const inspectRefreshBtn = el('inspectRefreshBtn');
const inspectSearch = el('inspectSearch');
const inspectRawBtn = el('inspectRawBtn');
const inspectTarget = el('inspectTarget');
const inspectTree = el('inspectTree');
const inspectDetail = el('inspectDetail');
const highlightBox = el('highlightBox');
const benchStrategy = el('benchStrategy');
const benchValue = el('benchValue');
const benchRunBtn = el('benchRunBtn');
const benchResult = el('benchResult');
const rawModal = el('rawModal');
const rawXml = el('rawXml');
const rawCloseBtn = el('rawCloseBtn');

const inspect = {
    nodes: new Map(),   // id -> node
    selectedId: null,
    collapsed: new Set(),
    // What a chosen locator should be applied to: a step being re-pointed, or an element
    // argument a parameterised method is waiting for. Null means "just looking".
    target: null,
};

function inspectorIsOpen() {
    return !inspectorPane.classList.contains('hidden');
}

async function openInspectorFor(target, message) {
    inspect.target = target;
    inspectTarget.textContent = message;
    inspectTarget.classList.remove('hidden');
    showPane('inspectorPane');
    await captureTree();
}

/** Opens the inspector aimed at one recorded step, so picking a locator re-points that step. */
async function retargetStep(stepId, label) {
    const position = state.steps.findIndex(s => s.id === stepId);
    await openInspectorFor({ type: 'step', stepId },
        `Choosing a locator for step ${position + 1} — ${label}`);
}

/**
 * Opens the inspector aimed at every step that shares one locator.
 *
 * The per-step version fixes one step. A locator used by six steps needed six visits, and
 * missing one leaves a flow that finds the same element two different ways — which passes
 * until the day one of them stops matching.
 */
async function retargetLocator(key, description, uses) {
    await openInspectorFor({ type: 'locatorKey', key },
        `Choosing a locator for ${description} — used by ${uses} step(s)`);
}

function clearInspectorTarget() {
    inspect.target = null;
    inspectTarget.classList.add('hidden');
    inspectTarget.textContent = '';
}

async function captureTree(x, y) {
    if (!state.connected) { showError('Connect the device first'); return; }
    const query = (x === undefined || y === undefined) ? '' : `?x=${x}&y=${y}`;
    const tree = await api('/api/flow/inspect/tree' + query);
    inspect.nodes.clear();
    indexNode(tree.root);
    inspect.selectedId = tree.selectedId !== null && tree.selectedId !== undefined
        ? tree.selectedId
        : (inspect.nodes.has(inspect.selectedId) ? inspect.selectedId : null);
    renderTree();
    if (inspect.selectedId !== null) selectNode(inspect.selectedId, { scroll: true });
    if (!tree.candidatesComputed) {
        showWarning(`This screen has ${tree.nodeCount} elements — too many to pre-count locators for `
            + 'every one. Use the locator bench at the bottom to test a selector instead.');
    }
}

function indexNode(node) {
    inspect.nodes.set(node.id, node);
    node.children.forEach(indexNode);
}

function renderTree() {
    const filter = inspectSearch.value.trim().toLowerCase();
    inspectTree.innerHTML = '';
    const root = inspect.nodes.get(0);
    if (!root) {
        inspectTree.innerHTML = '<p class="empty-note">Press "Capture screen" to read the phone\'s element tree.</p>';
        return;
    }
    if (filter) {
        // A filtered tree is a list of hits, not a shape: hiding non-matching parents while
        // keeping the indentation would be a tree with holes in it, which reads worse than
        // the flat answer to "where is the thing I typed".
        [...inspect.nodes.values()]
            .filter(node => matchesFilter(node, filter))
            .slice(0, 300)
            .forEach(node => inspectTree.appendChild(treeRow(node, true)));
        if (!inspectTree.children.length) {
            inspectTree.innerHTML = '<p class="empty-note">Nothing on this screen matches that.</p>';
        }
        return;
    }
    appendRows(root);
}

function appendRows(node) {
    inspectTree.appendChild(treeRow(node, false));
    if (inspect.collapsed.has(node.id)) return;
    node.children.forEach(appendRows);
}

function matchesFilter(node, filter) {
    return [node.resourceId, node.contentDesc, node.text, node.className]
        .some(v => (v || '').toLowerCase().includes(filter));
}

function treeRow(node, flat) {
    const row = document.createElement('div');
    row.className = 'tree-row';
    if (node.id === inspect.selectedId) row.classList.add('selected');
    row.style.paddingLeft = (flat ? 6 : 6 + node.depth * 11) + 'px';

    const caret = document.createElement('span');
    caret.className = 'tree-caret';
    caret.textContent = node.children.length ? (inspect.collapsed.has(node.id) ? '▸' : '▾') : '';
    if (node.children.length && !flat) {
        caret.addEventListener('click', (ev) => {
            ev.stopPropagation();
            if (inspect.collapsed.has(node.id)) inspect.collapsed.delete(node.id);
            else inspect.collapsed.add(node.id);
            renderTree();
        });
    }
    row.appendChild(caret);

    row.appendChild(span('tree-tag', shortClass(node.className || node.tag)));
    if (node.resourceId) row.appendChild(span('tree-id', '#' + shortId(node.resourceId)));
    const label = node.text || node.contentDesc;
    if (label) row.appendChild(span('tree-text', '"' + truncate(label, 28) + '"'));
    if (!node.resourceId && !label && node.children.length) {
        row.appendChild(span('tree-count', '(' + node.children.length + ')'));
    }

    row.addEventListener('click', () => selectNode(node.id));
    return row;
}

function span(className, text) {
    const s = document.createElement('span');
    s.className = className;
    s.textContent = text;
    return s;
}

/** "android.widget.TextView" reads as "TextView" here; the full value is in the attribute table. */
function shortClass(value) {
    if (!value) return '?';
    const cut = value.lastIndexOf('.');
    return cut >= 0 ? value.slice(cut + 1) : value;
}

/** Drops the "com.app.pkg:id/" prefix so the part that identifies the element is what you read. */
function shortId(value) {
    const cut = value.indexOf(':id/');
    return cut >= 0 ? value.slice(cut + 4) : value;
}

function truncate(value, max) {
    return value.length > max ? value.slice(0, max - 1) + '…' : value;
}

function selectNode(id, options = {}) {
    inspect.selectedId = id;
    [...inspectTree.children].forEach(row => row.classList.remove('selected'));
    renderTree();
    if (options.scroll) {
        const selected = inspectTree.querySelector('.tree-row.selected');
        if (selected) selected.scrollIntoView({ block: 'center' });
    }
    const node = inspect.nodes.get(id);
    renderDetail(node);
    drawHighlight(node);
}

function renderDetail(node) {
    inspectDetail.innerHTML = '';
    if (!node) { inspectDetail.classList.add('hidden'); return; }
    inspectDetail.classList.remove('hidden');

    const title = document.createElement('p');
    title.className = 'detail-title';
    title.textContent = shortClass(node.className || node.tag)
        + (node.resourceId ? ' · ' + shortId(node.resourceId) : '');
    inspectDetail.appendChild(title);

    const attrs = document.createElement('div');
    attrs.className = 'attr-table';
    Object.entries(node.attributes)
        .filter(([, value]) => value !== '' && value !== 'false')
        .forEach(([name, value]) => {
            attrs.appendChild(span('attr-name', name));
            attrs.appendChild(span('attr-value', value));
        });
    attrs.appendChild(span('attr-name', 'xpath'));
    attrs.appendChild(span('attr-value', node.xpath));
    inspectDetail.appendChild(attrs);

    const list = document.createElement('div');
    list.className = 'cand-list';
    const candidates = [...(node.candidates || [])];
    // The absolute path always works right now and almost never survives a release, so it is
    // offered last and labelled for what it is rather than left out — sometimes it is the
    // only thing that identifies an unlabelled Compose node.
    candidates.push({
        strategy: 'EXACT_TEXT_XPATH', value: node.xpath,
        elementClass: node.className, matchCount: 1, absolutePath: true,
    });
    candidates.forEach(candidate => list.appendChild(candidateRow(candidate)));
    inspectDetail.appendChild(list);
}

function candidateRow(candidate) {
    const row = document.createElement('div');
    row.className = 'cand-row';
    const placeholder = candidate.strategy === 'INDEX_BASED';
    if (!placeholder && candidate.matchCount === 1) row.classList.add('unique');
    if (candidate.matchCount > 1) row.classList.add('ambiguous');

    const body = document.createElement('div');
    body.className = 'cand-body';
    body.appendChild(span('cand-value', candidate.value));
    body.appendChild(span('cand-meta ' + metaClass(candidate), candidateMeta(candidate)));
    row.appendChild(body);

    const actions = document.createElement('div');
    actions.className = 'cand-actions';

    const testBtn = document.createElement('button');
    testBtn.textContent = 'Test';
    testBtn.title = 'Run this locator against the device right now';
    testBtn.addEventListener('click', guarded(async () => {
        benchStrategy.value = candidate.strategy;
        benchValue.value = candidate.value;
        await runBench();
    }));
    actions.appendChild(testBtn);

    const useBtn = document.createElement('button');
    useBtn.className = 'primary';
    useBtn.textContent = 'Use';
    useBtn.disabled = placeholder;
    useBtn.title = placeholder
        ? 'Fill in the instance index first'
        : 'Use this locator for the step or argument being chosen';
    useBtn.addEventListener('click', guarded(() => applyLocator(candidate)));
    actions.appendChild(useBtn);

    row.appendChild(actions);
    return row;
}

function metaClass(candidate) {
    if (candidate.strategy === 'INDEX_BASED') return 'bad';
    if (candidate.absolutePath) return 'bad';
    if (candidate.matchCount === 1) return 'good';
    return 'bad';
}

function candidateMeta(candidate) {
    const strategy = candidate.strategy.toLowerCase().replace(/_/g, ' ');
    if (candidate.absolutePath) return strategy + ' · absolute path, breaks on any layout change';
    if (candidate.strategy === 'INDEX_BASED') return strategy + ' · needs an instance number, brittle';
    if (candidate.matchCount === 1) return strategy + ' · matches exactly 1 element';
    if (candidate.matchCount === 0) return strategy + ' · matches nothing on this screen';
    return strategy + ' · matches ' + candidate.matchCount + ' elements — resolves to an arbitrary one';
}

/**
 * Applies the chosen locator wherever the inspector was opened from. With no target it goes
 * into the bench instead of being silently dropped — the user still wanted that string.
 */
async function applyLocator(candidate) {
    const chosen = {
        strategy: candidate.strategy,
        value: candidate.value,
        elementClass: candidate.elementClass || null,
        matchCount: candidate.matchCount || 0,
    };
    const target = inspect.target;

    if (target && target.type === 'step') {
        const resp = await api(`/api/flow/step/${target.stepId}/locator`, 'POST', chosen);
        clearInspectorTarget();
        showPane('stepsPane');
        await reloadFlow(resp.preview);
        maybeShowReuse(resp.existingLocator, target.stepId);
        maybeWarnAboutLocator(resp.locatorWarning);
        return;
    }

    if (target && target.type === 'locatorKey') {
        const resp = await api('/api/flow/flow-locators/repoint', 'POST',
            { key: target.key, chosen });
        clearInspectorTarget();
        showPane('locatorsPane');
        await reloadFlow(resp.preview);
        await refreshFlowLocators();
        return;
    }

    if (target && target.type === 'param') {
        const label = window.prompt('Name this element (e.g. proceed CTA):');
        if (!label) return;
        const resolved = await api('/api/flow/adopt-locator', 'POST', chosen);
        addElement(target.param, resolved, label, target.chosenEl);
        clearInspectorTarget();
        paramModal.classList.remove('hidden');
        return;
    }

    benchStrategy.value = chosen.strategy;
    benchValue.value = chosen.value;
    await runBench();
}

function drawHighlight(node) {
    const geo = imageGeometry();
    if (!node || !node.rect || !geo) { highlightBox.classList.add('hidden'); return; }
    const [left, top, right, bottom] = node.rect;
    const scaleX = geo.drawnWidth / geo.deviceW;
    const scaleY = geo.drawnHeight / geo.deviceH;
    highlightBox.style.left = (geo.offsetX + left * scaleX) + 'px';
    highlightBox.style.top = (geo.offsetY + top * scaleY) + 'px';
    highlightBox.style.width = Math.max(2, (right - left) * scaleX) + 'px';
    highlightBox.style.height = Math.max(2, (bottom - top) * scaleY) + 'px';
    highlightBox.classList.remove('hidden');
}

async function runBench() {
    const value = benchValue.value.trim();
    if (!value) { showError('Type a locator to test'); return; }
    benchResult.className = 'bench-result';
    benchResult.textContent = 'Testing on the device…';
    const result = await api('/api/flow/inspect/test-locator', 'POST',
        { strategy: benchStrategy.value, value, elementClass: null, matchCount: 0 });
    benchResult.className = 'bench-result ' + (result.matchCount === 1 ? 'good' : 'bad');
    benchResult.textContent = `${result.verdict} · ${result.elapsedMs} ms · ${result.resolvedAs}`;
}

inspectRefreshBtn.addEventListener('click', guarded(() => captureTree()));
inspectSearch.addEventListener('input', () => renderTree());
benchRunBtn.addEventListener('click', guarded(runBench));
benchValue.addEventListener('keydown', (ev) => { if (ev.key === 'Enter') benchRunBtn.click(); });

inspectRawBtn.addEventListener('click', guarded(async () => {
    const resp = await api('/api/flow/inspect/source');
    rawXml.value = resp.xml;
    rawModal.classList.remove('hidden');
}));
rawCloseBtn.addEventListener('click', () => rawModal.classList.add('hidden'));

// The highlight is drawn in rendered-image pixels, so it has to be redrawn whenever the
// mirror changes size — otherwise it keeps pointing at where the element used to be.
window.addEventListener('resize', () => {
    if (inspect.selectedId !== null) drawHighlight(inspect.nodes.get(inspect.selectedId));
});

paneTabs.forEach(tab => {
    tab.addEventListener('click', async () => {
        if (tab.dataset.pane === 'inspectorPane') {
            if (!inspect.nodes.size && state.connected) await captureTree();
        } else {
            highlightBox.classList.add('hidden');
        }
    });
});

// --- Inserting a wait between steps ----------------------------------------
//
// Recording can only append, because it follows a person using a phone. Editing is the other
// half: the commonest repair after a replay is "this screen needs a moment", and that belongs
// between two steps that already exist. Nothing runs on the device when a step is inserted —
// the phone is not on that screen — so Replay is what says whether the wait actually helped.

const insertModal = el('insertModal');
const insertModalTitle = el('insertModalTitle');
const insertKind = el('insertKind');
const insertSecondsField = el('insertSecondsField');
const insertSeconds = el('insertSeconds');
const insertElementField = el('insertElementField');
const insertElementKind = el('insertElementKind');
const insertElementValue = el('insertElementValue');
const insertConfirmBtn = el('insertConfirmBtn');
const insertCancelBtn = el('insertCancelBtn');

let insertAt = null;

function openInsertModal(at) {
    if (!state.recording) { showError('Start or resume a recording first'); return; }
    insertAt = at;
    insertModalTitle.textContent = at >= (state.steps || []).length
        ? 'Add a wait at the end'
        : `Insert a wait before step ${at + 1}`;
    insertElementValue.value = '';
    syncInsertFields();
    insertModal.classList.remove('hidden');
    insertElementValue.focus();
}

function syncTryFields() {
    const backup = tryOnFailure.value === 'RUN_RECOVERY_STEPS';
    tryCatchRange.classList.toggle('hidden', !backup);
}

function syncInsertFields() {
    const fixed = insertKind.value === 'WAIT_FOR_SECONDS';
    insertSecondsField.classList.toggle('hidden', !fixed);
    insertElementField.classList.toggle('hidden', fixed);
}

insertKind.addEventListener('change', syncInsertFields);
insertCancelBtn.addEventListener('click', () => {
    insertModal.classList.add('hidden');
    insertAt = null;
});
appendWaitBtn.addEventListener('click', () => openInsertModal((state.steps || []).length));

insertConfirmBtn.addEventListener('click', guarded(async () => {
    const kind = insertKind.value;
    const args = { elements: [], scalars: [] };

    if (kind === 'WAIT_FOR_SECONDS') {
        const seconds = parseInt(insertSeconds.value, 10);
        if (!seconds || seconds < 1) { showError('Enter how many seconds to wait'); return; }
        args.scalars.push({ paramName: 'seconds', value: String(seconds) });
    } else {
        const described = insertElementValue.value.trim();
        if (!described) { showError('Describe the element to wait for'); return; }
        // The same resolver the off-screen element picker uses: the element cannot be tapped
        // on the mirror, because the screen it belongs to is not the one in front of us.
        const resolved = await api('/api/flow/describe-element', 'POST',
            { kind: insertElementKind.value, value: described });
        args.elements.push({
            paramName: 'element',
            fieldName: toFieldName(described),
            candidateLocators: resolved.candidates,
            reusedFrom: resolved.existingLocator || null,
        });
    }

    const resp = await api('/api/flow/step/insert', 'POST',
        { at: insertAt, methodKind: kind, args });
    insertModal.classList.add('hidden');
    insertAt = null;

    const current = await api('/api/flow/current');
    renderSteps(current);
    applyPreview(resp.preview);
}));

// --- Past flows ------------------------------------------------------------
//
// Finishing used to be the end of a recording: the Java landed in the repo and the steps
// that produced it were dropped, so changing one step later meant walking the whole journey
// on the phone again. A finished flow is now kept, and re-opening it puts the steps back in
// front of you — edit, insert a wait, regenerate.

const openLibraryBtn = el('openLibraryBtn');
const libraryModal = el('libraryModal');
const libraryList = el('libraryList');
const libraryEmpty = el('libraryEmpty');
const libraryCloseBtn = el('libraryCloseBtn');

openLibraryBtn.addEventListener('click', guarded(async () => {
    const flows = await api('/api/flow/library');
    libraryList.innerHTML = '';
    libraryEmpty.classList.toggle('hidden', flows.length > 0);
    flows.forEach(flow => libraryList.appendChild(libraryRow(flow)));
    libraryModal.classList.remove('hidden');
}));

libraryCloseBtn.addEventListener('click', () => libraryModal.classList.add('hidden'));

function libraryRow(summary) {
    const row = document.createElement('div');
    row.className = 'library-row';

    const body = document.createElement('div');
    body.className = 'library-body';
    const name = document.createElement('span');
    name.className = 'library-name';
    name.textContent = summary.flowName;
    body.appendChild(name);
    const meta = document.createElement('span');
    meta.className = 'library-meta';
    meta.textContent = `${summary.stepCount} step${summary.stepCount === 1 ? '' : 's'}`
        + ` · ${summary.targetArea} · ${whenText(summary.finishedAt)}`;
    body.appendChild(meta);
    row.appendChild(body);

    const open = document.createElement('button');
    open.className = 'primary';
    open.textContent = 'Open';
    open.addEventListener('click', guarded(() => openSavedFlow(summary)));
    row.appendChild(open);

    const forget = document.createElement('button');
    forget.textContent = 'Forget';
    // Says what it does, because the obvious reading of a delete button next to a generated
    // test is that it deletes the test. It does not: the Java stays exactly where it is.
    forget.title = 'Remove it from this list. The generated files in the repo are left alone.';
    forget.addEventListener('click', guarded(async () => {
        await api('/api/flow/library/' + summary.id, 'DELETE');
        openLibraryBtn.click();
    }));
    row.appendChild(forget);

    return row;
}

async function openSavedFlow(summary) {
    const resp = await api('/api/flow/library/' + summary.id + '/open', 'POST');
    libraryModal.classList.add('hidden');
    enterRecordingUi(resp.flow.flowName);
    if (resp.flow.targetArea) targetAreaSelect.value = resp.flow.targetArea;
    assertionsToggle.checked = resp.flow.generateAssertions !== false;
    renderSteps(resp.flow);
    applyPreview(resp.preview);
    if (resp.filesStillUntouched === false) {
        showWarning('The generated files for this flow have changed on disk since it was written. '
            + 'Generating again will leave a *GeneratedDraft.java beside them rather than '
            + 'overwriting whatever is there now.');
    }
}

function whenText(instant) {
    if (!instant) return 'unknown date';
    const then = new Date(instant);
    const minutes = Math.round((Date.now() - then.getTime()) / 60000);
    if (minutes < 1) return 'just now';
    if (minutes < 60) return `${minutes} min ago`;
    if (minutes < 60 * 24) return `${Math.round(minutes / 60)} h ago`;
    return then.toLocaleDateString();
}

// --- Wrapping steps in try/catch -------------------------------------------
//
// The optional-screen problem: a coupon sheet, a permission prompt, a dialog that shows on
// some runs and not others. Without this the honest options are to record two flows or to
// let the whole test fail on a dialog nobody cares about. The repo already solves it by hand
// — HandlingBottomSheets is nothing but try/catch around dismissals — so this generates the
// shape that is already house style, and Replay honours it so the two agree.

const tryModal = el('tryModal');
const tryModalTitle = el('tryModalTitle');
const tryFrom = el('tryFrom');
const tryTo = el('tryTo');
const tryOnFailure = el('tryOnFailure');
const tryNote = el('tryNote');
const tryCatchRange = el('tryCatchRange');
const tryCatchFrom = el('tryCatchFrom');
const tryCatchTo = el('tryCatchTo');
const tryConfirmBtn = el('tryConfirmBtn');
const tryCancelBtn = el('tryCancelBtn');

/** The block a step belongs to, or null. */
function blockFor(step) {
    if (!step || !step.tryGroup) return null;
    return (state.tryBlocks || []).find(b => b.id === step.tryGroup) || null;
}

function openTryModal(stepId) {
    if (!state.recording) { showError('Start or resume a recording first'); return; }
    const index = state.steps.findIndex(s => s.id === stepId);
    const total = state.steps.length;
    tryModalTitle.textContent = `Wrap step ${index + 1} in try/catch`;
    tryFrom.value = String(index + 1);
    tryTo.value = String(index + 1);
    tryFrom.max = String(total);
    tryTo.max = String(total);
    tryNote.value = '';
    tryOnFailure.value = 'CONTINUE';
    tryCatchFrom.value = '';
    tryCatchTo.value = '';
    syncTryFields();
    tryModal.classList.remove('hidden');
    tryNote.focus();
}

tryCancelBtn.addEventListener('click', () => tryModal.classList.add('hidden'));
tryOnFailure.addEventListener('change', syncTryFields);

tryConfirmBtn.addEventListener('click', guarded(async () => {
    const from = parseInt(tryFrom.value, 10) - 1;
    const to = parseInt(tryTo.value, 10) - 1;
    if (isNaN(from) || isNaN(to) || from < 0 || to < from || to >= state.steps.length) {
        showError('Pick a range inside the flow, with "from" no later than "to"');
        return;
    }
    const payload = { from, to, onFailure: tryOnFailure.value, note: tryNote.value.trim() || null };
    if (tryOnFailure.value === 'RUN_RECOVERY_STEPS') {
        const catchFrom = parseInt(tryCatchFrom.value, 10) - 1;
        const catchTo = parseInt(tryCatchTo.value, 10) - 1;
        if (isNaN(catchFrom) || isNaN(catchTo) || catchFrom < 0 || catchTo < catchFrom) {
            showError('Pick the steps that should run instead when the try fails');
            return;
        }
        payload.catchFrom = catchFrom;
        payload.catchTo = catchTo;
    }
    const resp = await api('/api/flow/try-block', 'POST', payload);
    tryModal.classList.add('hidden');
    await reloadFlow(resp.preview);
}));

// --- Verify for real -------------------------------------------------------
//
// Step replay checks the step list. Once a flow carries a try/catch or a hand edit, the step
// list is no longer the program that was written, and replay can never see a missing import,
// a class that forgets to extend BaseSetup, or a locator PageFactory resolves differently
// from findElements. This runs the actual TestNG class through Maven. It is slow and it takes
// the phone away from the studio, which is why it is a deliberate button and not the default.

const verifyBtn = el('verifyBtn');
const verifyModal = el('verifyModal');
const verifyClass = el('verifyClass');
const verifyEnv = el('verifyEnv');
const verifyRunBtn = el('verifyRunBtn');
const verifyCancelBtn = el('verifyCancelBtn');
const verifyBox = el('verifyBox');
const verifySummary = el('verifySummary');
const verifyOutput = el('verifyOutput');
const verifyStop = el('verifyStop');
const verifyCloseBtn = el('verifyCloseBtn');

let verifyPoll = null;

verifyBtn.addEventListener('click', () => {
    if (!verifyClass.value) verifyClass.value = guessTestClass();
    verifyModal.classList.remove('hidden');
});
verifyCancelBtn.addEventListener('click', () => verifyModal.classList.add('hidden'));
verifyCloseBtn.addEventListener('click', () => verifyBox.classList.add('hidden'));
verifyStop.addEventListener('click', guarded(() => api('/api/flow/verify/stop', 'POST')));

/** The class this flow generates, so the common case needs no typing. */
function guessTestClass() {
    const name = (flowNameInput.value || '').trim();
    if (!name) return '';
    const area = (targetAreaSelect.value || 'GOLD').toLowerCase();
    const className = name.charAt(0).toUpperCase() + name.slice(1) + 'Test';
    return `com.jar.testCases.${area}TestCase.${className}`;
}

verifyRunBtn.addEventListener('click', guarded(async () => {
    const testClass = verifyClass.value.trim();
    if (!testClass) { showError('Which test class should run?'); return; }
    const resp = await api('/api/flow/verify', 'POST', { testClass, env: verifyEnv.value });
    verifyModal.classList.add('hidden');
    verifyBox.classList.remove('hidden');
    verifySummary.className = 'replay-summary running';
    verifySummary.textContent = 'Starting Maven…';
    verifyOutput.textContent = '';
    if (resp.releasedDeviceSession) {
        // Said plainly rather than left for the user to discover when the mirror goes dark.
        setConnected(false);
        showWarning('The device session was handed to the test run. Reconnect when it finishes.');
    }
    startVerifyPolling();
}));

function startVerifyPolling() {
    stopVerifyPolling();
    verifyPoll = setInterval(async () => {
        try {
            renderVerifyStatus(await api('/api/flow/verify/status'));
        } catch (e) {
            stopVerifyPolling();
        }
    }, 2000);
}

function stopVerifyPolling() {
    if (verifyPoll) { clearInterval(verifyPoll); verifyPoll = null; }
}

function renderVerifyStatus(status) {
    const running = status.state === 'RUNNING';
    verifyStop.classList.toggle('hidden', !running);

    const seconds = Math.round((status.elapsedMs || 0) / 1000);
    const head = status.summary ? status.summary + ' · ' : '';
    verifySummary.className = 'replay-summary '
        + (running ? 'running' : (status.state === 'PASSED' ? 'ok' : 'bad'));
    verifySummary.textContent = running
        ? `${head}running ${status.testClass || ''} — ${seconds}s`
        : `${head}${status.message || status.state} (${seconds}s)`;

    verifyOutput.textContent = (status.output || []).join('\n');
    verifyOutput.scrollTop = verifyOutput.scrollHeight;

    if (!running) stopVerifyPolling();
}

// --- Gestures on the mirror ---------------------------------------------------------------
//
// The mirror used to understand one thing: a click. Everything else was a button — Scrolled
// down, Scrolled up — which meant a screen needing a flick, a half-swipe or a drag could not
// be walked through at all, and the recording stopped at the point where the app wanted a
// finger. Dragging on the mirror now performs the gesture on the device as drawn, and records
// the repo helper that actually does that gesture.
//
// The gesture is sent only on release, with the real timings: how long the finger was held
// before moving is the difference between a drag and a long-press-and-drag, and apps care.

const gesture = { from: null, startedAt: null, movedAt: null, suppressNextClick: false, pickMode: false };

screenImg.addEventListener('pointerdown', (ev) => {
    if (!state.connected || ev.button !== 0) return;
    const point = toDevicePoint(ev.clientX, ev.clientY);
    if (!point) return;
    gesture.from = point;
    gesture.client = { x: ev.clientX, y: ev.clientY };
    gesture.startedAt = performance.now();
    gesture.movedAt = null;
});

screenImg.addEventListener('pointermove', (ev) => {
    if (!gesture.from) return;
    // First real movement marks the end of the hold, so a deliberate press-and-hold followed
    // by a drag is sent as exactly that rather than as a fast swipe.
    const far = Math.abs(ev.clientX - gesture.client.x) > 6 || Math.abs(ev.clientY - gesture.client.y) > 6;
    if (far && !gesture.movedAt) gesture.movedAt = performance.now();
});

screenImg.addEventListener('pointerup', guarded(async (ev) => {
    const from = gesture.from;
    gesture.from = null;
    if (!from || !state.connected) return;

    const to = toDevicePoint(ev.clientX, ev.clientY);
    // Released in the letterbox: no end point worth sending. Treated as a cancelled gesture
    // rather than guessing where the finger meant to go.
    if (!to) return;

    const travelled = Math.abs(to.x - from.x) > 30 || Math.abs(to.y - from.y) > 30;
    if (!travelled) return;   // a tap; the click handler deals with it

    gesture.suppressNextClick = true;
    const now = performance.now();
    const holdMs = Math.round((gesture.movedAt || now) - gesture.startedAt);
    const moveMs = Math.max(Math.round(now - (gesture.movedAt || gesture.startedAt)), 50);

    // While picking an element for "scroll until this is visible", scrolling is how you get to
    // the element — it is navigation, not a step of the flow.
    if (gesture.pickMode || inspectorIsOpen()) {
        await api('/api/flow/device/swipe', 'POST',
            { startX: from.x, startY: from.y, endX: to.x, endY: to.y, holdMs, moveMs });
        if (inspectorIsOpen()) await captureTree();
        return;
    }

    if (!state.recording) {
        showError('Start or resume a recording before moving the app — otherwise the step is lost');
        return;
    }

    const horizontal = Math.abs(to.x - from.x) > Math.abs(to.y - from.y);
    let label = null;
    if (horizontal) {
        label = window.prompt('What are you dragging? (becomes the element’s field name)');
        if (!label) return;
    }

    const resp = await api('/api/flow/step/gesture', 'POST', {
        startX: from.x, startY: from.y, endX: to.x, endY: to.y, holdMs, moveMs, actionLabel: label,
    });
    await appendStep(resp.step);
    applyPreview(resp.preview);
    maybeShowSuggestion(resp.suggestedExistingMethod);
    maybeWarnAboutLocator(resp.locatorWarning);
}));

// A pointer that leaves the mirror mid-drag would otherwise leave a stale start point, and the
// next release anywhere would be read as the end of a gesture nobody is still making.
screenImg.addEventListener('pointercancel', () => { gesture.from = null; });

// --- The flow's locators, in one place ----------------------------------------------------

const locatorsPane = el('locatorsPane');
const flowLocatorList = el('flowLocatorList');
const flowLocatorEmpty = el('flowLocatorEmpty');
const flowLocatorCount = el('flowLocatorCount');
const flowLocatorRefreshBtn = el('flowLocatorRefreshBtn');
const flowLocatorCheckBtn = el('flowLocatorCheckBtn');

flowLocatorRefreshBtn.addEventListener('click', guarded(refreshFlowLocators));

async function refreshFlowLocators() {
    if (!state.recording) {
        flowLocatorList.innerHTML = '';
        flowLocatorEmpty.textContent = 'Start or resume a recording to see its locators.';
        flowLocatorEmpty.classList.remove('hidden');
        flowLocatorCount.textContent = '0';
        return;
    }
    const entries = await api('/api/flow/flow-locators');
    flowLocatorList.innerHTML = '';
    flowLocatorCount.textContent = String(entries.length);
    flowLocatorEmpty.classList.toggle('hidden', entries.length > 0);
    flowLocatorEmpty.textContent = 'No locators yet.';
    entries.forEach(entry => flowLocatorList.appendChild(flowLocatorRow(entry)));
}

function flowLocatorRow(entry) {
    const row = document.createElement('div');
    row.className = 'locator-row';
    if (entry.source === 'repo') row.classList.add('locator-reused');

    const head = document.createElement('div');
    head.className = 'locator-head';

    const name = document.createElement('span');
    name.className = 'locator-name';
    name.textContent = entry.description || '(unnamed)';
    head.appendChild(name);

    const uses = document.createElement('span');
    uses.className = 'locator-uses';
    uses.textContent = entry.stepIds.length === 1 ? '1 step' : `${entry.stepIds.length} steps`;
    uses.title = (entry.labels || []).join(', ');
    head.appendChild(uses);

    if (entry.source === 'repo') {
        const badge = document.createElement('span');
        badge.className = 'tree-badge';
        badge.textContent = 'from the repo';
        badge.title = 'Declared in the automation repo already — this flow calls through to it.';
        head.appendChild(badge);
    } else if (entry.matchCount > 1) {
        const badge = document.createElement('span');
        badge.className = 'tree-badge badge-risk';
        badge.textContent = `matches ${entry.matchCount}`;
        badge.title = 'More than one element on the screen matches, so a tap can land on the wrong one.';
        head.appendChild(badge);
    }
    row.appendChild(head);

    if (entry.source !== 'repo') {
        const value = document.createElement('code');
        value.className = 'locator-value';
        value.textContent = `${entry.strategy}: ${unescapeJavaLiteral(entry.value)}`;
        row.appendChild(value);
    }

    const tools = document.createElement('div');
    tools.className = 'locator-tools';

    const repoint = document.createElement('button');
    repoint.className = 'step-tool';
    repoint.textContent = entry.stepIds.length > 1 ? `re-point all ${entry.stepIds.length}` : 're-point';
    repoint.title = 'Pick a different locator in the Inspector — applied to every step that uses this one';
    repoint.addEventListener('click', guarded(async () => {
        await retargetLocator(entry.key, entry.description || 'this element', entry.stepIds.length);
    }));
    tools.appendChild(repoint);

    const select = document.createElement('button');
    select.className = 'step-tool';
    select.textContent = 'show steps';
    select.addEventListener('click', () => {
        state.selection = entry.stepIds.slice();
        showPane('stepsPane');
        renderSteps(state.steps);
    });
    tools.appendChild(select);

    const result = document.createElement('span');
    result.className = 'locator-check';
    tools.appendChild(result);
    row.dataset.key = entry.key;
    row._result = result;
    row.appendChild(tools);
    return row;
}

/**
 * Resolves every locator in the flow against the phone as it is right now.
 *
 * Worth doing in one pass rather than per step: the failure this catches is a locator that
 * found its element when it was recorded and does not any more, and finding that out one step
 * at a time is how a flow reaches CI with one of them broken.
 */
flowLocatorCheckBtn.addEventListener('click', guarded(async () => {
    if (!state.connected) { showError('Connect the device first'); return; }
    const rows = [...flowLocatorList.children];
    if (!rows.length) { showError('Nothing to check yet'); return; }
    let unresolved = 0;
    for (const row of rows) {
        const key = row.dataset.key;
        if (!key || !key.startsWith('flow:')) {
            row._result.textContent = 'from the repo — not checked here';
            continue;
        }
        const divider = key.indexOf('|');
        const strategy = key.slice('flow:'.length, divider);
        const value = key.slice(divider + 1);
        row._result.textContent = 'checking…';
        try {
            const bench = await api('/api/flow/inspect/test-locator', 'POST',
                { strategy, value, elementClass: null, matchCount: 0 });
            const count = bench.matchCount;
            row._result.textContent = count === 1 ? '1 match ✓' : `${count} matches`;
            row._result.className = 'locator-check ' + (count === 1 ? 'check-ok' : 'check-bad');
            if (count !== 1) unresolved++;
        } catch (e) {
            row._result.textContent = 'could not check';
            row._result.className = 'locator-check check-bad';
            unresolved++;
        }
    }
    if (unresolved) {
        showWarning(`${unresolved} locator(s) do not resolve to exactly one element on the screen `
            + 'in front of the phone right now. That is expected for locators on other screens — '
            + 'but on this screen it means the step would not work.');
    } else {
        clearWarning();
    }
}));

// --- Picking the output folder in Finder --------------------------------------------------

const outputBrowseBtn = el('outputBrowseBtn');
const outputRecent = el('outputRecent');

outputBrowseBtn.addEventListener('click', guarded(async () => {
    const resp = await api('/api/flow/output/browse', 'POST',
        { area: targetAreaSelect.value || null });
    // Cancelling a dialog is an answer, not a failure.
    if (resp.cancelled) return;
    outputModal.classList.add('hidden');
    setOutputPathText(resp.repoPath);
    renderDestinations(resp.destinations);
    if (resp.warning) showWarning(resp.warning); else clearWarning();
    await refreshLocatorIndexStatus();
}));

/** The last few checkouts, because switching between two or three of them is the normal case. */
async function renderRecentOutputPaths() {
    outputRecent.innerHTML = '';
    let recent = [];
    try {
        recent = await api('/api/flow/output/recent');
    } catch (e) {
        return;
    }
    if (recent.length < 2) return;
    const label = document.createElement('span');
    label.className = 'output-recent-label';
    label.textContent = 'Recent';
    outputRecent.appendChild(label);
    recent.forEach(path => {
        const button = document.createElement('button');
        button.className = 'link-btn';
        button.textContent = path.split('/').slice(-2).join('/');
        button.title = path;
        button.addEventListener('click', () => { outputPathInput.value = path; });
        outputRecent.appendChild(button);
    });
}

// --- Is the server the same build as this page? -------------------------------------------
//
// Specific to how this tool runs: `mvn spring-boot:run` serves these files straight from
// target/classes, while the JVM keeps the Java classes it started with. Rebuild without
// restarting and the dashboard is new while the server is old — the page sends a step id to
// an endpoint that still wants a number, and what the user sees is "Failed to convert value
// of type 'java.lang.String' to required type 'int'". That message is true and useless. This
// turns it into the sentence that actually helps.

const EXPECTED_API_VERSION = 6;
const staleServerBanner = el('staleServerBanner');

async function checkServerBuild() {
    let version = 0;
    try {
        const capabilities = await api('/api/flow/capabilities');
        version = capabilities.apiVersion || 0;
    } catch (e) {
        // A 404 here means the endpoint does not exist yet, which is itself the answer.
        version = 0;
    }
    const stale = version < EXPECTED_API_VERSION;
    staleServerBanner.classList.toggle('hidden', !stale);
    return !stale;
}

checkServerBuild();

// --- Loops --------------------------------------------------------------------------------

const loopSelectedBtn = el('loopSelectedBtn');
const loopModal = el('loopModal');
const loopDesc = el('loopDesc');
const loopTimes = el('loopTimes');
const loopNote = el('loopNote');
const loopPreview = el('loopPreview');
const loopConfirmBtn = el('loopConfirmBtn');
const loopCancelBtn = el('loopCancelBtn');

loopSelectedBtn.addEventListener('click', () => {
    if (!state.selection.length) return;
    loopDesc.textContent = `${selectedInOrder().length} step(s) will repeat.`;
    loopTimes.value = '3';
    loopNote.value = '';
    syncLoopPreview();
    loopModal.classList.remove('hidden');
    loopTimes.focus();
});

loopTimes.addEventListener('input', syncLoopPreview);

function syncLoopPreview() {
    const times = parseInt(loopTimes.value, 10);
    loopPreview.textContent = times >= 2
        ? `for (int i = 1; i <= ${times}; i++) { … }`
        : 'A loop that runs once is not a loop.';
}

loopCancelBtn.addEventListener('click', () => loopModal.classList.add('hidden'));

loopConfirmBtn.addEventListener('click', guarded(async () => {
    const times = parseInt(loopTimes.value, 10);
    if (isNaN(times) || times < 2) { showError('Give it 2 or more'); return; }
    const resp = await api('/api/flow/loop', 'POST', {
        stepIds: selectedInOrder(), times, note: loopNote.value.trim() || null,
    });
    loopModal.classList.add('hidden');
    state.selection = [];
    await reloadFlow(resp.preview);
}));

// --- Fragments ----------------------------------------------------------------------------

const saveFragmentBtn = el('saveFragmentBtn');
const fragmentsBtn = el('fragmentsBtn');
const fragmentSaveModal = el('fragmentSaveModal');
const fragmentName = el('fragmentName');
const fragmentNote = el('fragmentNote');
const fragmentSaveConfirmBtn = el('fragmentSaveConfirmBtn');
const fragmentSaveCancelBtn = el('fragmentSaveCancelBtn');
const fragmentsModal = el('fragmentsModal');
const fragmentsList = el('fragmentsList');
const fragmentsEmpty = el('fragmentsEmpty');
const fragmentsCloseBtn = el('fragmentsCloseBtn');
const fragmentAsMethod = el('fragmentAsMethod');

saveFragmentBtn.addEventListener('click', () => {
    if (!state.selection.length) return;
    fragmentName.value = '';
    fragmentNote.value = '';
    fragmentSaveModal.classList.remove('hidden');
    fragmentName.focus();
});

fragmentSaveCancelBtn.addEventListener('click', () => fragmentSaveModal.classList.add('hidden'));

fragmentSaveConfirmBtn.addEventListener('click', guarded(async () => {
    if (!fragmentName.value.trim()) { showError('Name the fragment'); return; }
    const resp = await api('/api/flow/fragments', 'POST', {
        name: fragmentName.value.trim(),
        note: fragmentNote.value.trim() || null,
        stepIds: selectedInOrder(),
    });
    fragmentSaveModal.classList.add('hidden');
    showWarning(`Saved "${resp.name}" (${resp.steps} steps). Press Fragments to drop it into any flow.`);
}));

fragmentsBtn.addEventListener('click', guarded(async () => {
    await renderFragments();
    fragmentsModal.classList.remove('hidden');
}));

fragmentsCloseBtn.addEventListener('click', () => fragmentsModal.classList.add('hidden'));

async function renderFragments() {
    const fragments = await api('/api/flow/fragments');
    fragmentsList.innerHTML = '';
    fragmentsEmpty.classList.toggle('hidden', fragments.length > 0);
    fragments.forEach(fragment => {
        const row = document.createElement('div');
        row.className = 'locator-row';

        const head = document.createElement('div');
        head.className = 'locator-head';
        const name = document.createElement('span');
        name.className = 'locator-name';
        name.textContent = fragment.name;
        head.appendChild(name);
        const uses = document.createElement('span');
        uses.className = 'locator-uses';
        uses.textContent = `${fragment.steps} step(s)` + (fragment.fromFlow ? ` · from ${fragment.fromFlow}` : '');
        head.appendChild(uses);
        row.appendChild(head);

        if (fragment.note) {
            const note = document.createElement('span');
            note.className = 'locator-uses';
            note.textContent = fragment.note;
            row.appendChild(note);
        }

        const tools = document.createElement('div');
        tools.className = 'locator-tools';
        const insert = document.createElement('button');
        insert.className = 'step-tool';
        insert.textContent = state.insertBeforeStepId ? 'insert here' : 'insert at the end';
        insert.addEventListener('click', guarded(async () => {
            if (!state.recording) { showError('Start or resume a recording first'); return; }
            const resp = await api(`/api/flow/fragments/${fragment.id}/insert`, 'POST', {
                beforeStepId: state.insertBeforeStepId || null,
                asMethod: fragmentAsMethod.checked,
            });
            fragmentsModal.classList.add('hidden');
            await reloadFlow(resp.preview);
        }));
        tools.appendChild(insert);

        const remove = document.createElement('button');
        remove.className = 'step-tool';
        remove.textContent = 'forget';
        remove.addEventListener('click', guarded(async () => {
            if (!window.confirm(`Forget the fragment "${fragment.name}"?`)) return;
            await api(`/api/flow/fragments/${fragment.id}`, 'DELETE');
            await renderFragments();
        }));
        tools.appendChild(remove);
        row.appendChild(tools);
        fragmentsList.appendChild(row);
    });
}

// --- Per-step assertions --------------------------------------------------------------------

const assertModal = el('assertModal');
const assertDesc = el('assertDesc');
const assertKind = el('assertKind');
const assertExpected = el('assertExpected');
const assertMessage = el('assertMessage');
const assertConfirmBtn = el('assertConfirmBtn');
const assertRemoveBtn = el('assertRemoveBtn');
const assertCancelBtn = el('assertCancelBtn');

let assertingStepId = null;

function openAssertModal(step) {
    assertingStepId = step.id;
    assertDesc.textContent = `After "${stepLabel(step)}", check that the element…`;
    const existing = step.assertion;
    assertKind.value = existing ? existing.kind : 'VISIBLE';
    assertExpected.value = existing && existing.expected ? existing.expected : '';
    assertMessage.value = existing && existing.message ? existing.message : '';
    assertRemoveBtn.classList.toggle('hidden', !existing);
    syncAssertFields();
    assertModal.classList.remove('hidden');
}

function syncAssertFields() {
    const needsText = assertKind.value === 'TEXT_EQUALS' || assertKind.value === 'TEXT_CONTAINS';
    assertExpected.classList.toggle('hidden', !needsText);
}

assertKind.addEventListener('change', syncAssertFields);
assertCancelBtn.addEventListener('click', () => assertModal.classList.add('hidden'));

assertConfirmBtn.addEventListener('click', guarded(async () => {
    const resp = await api(`/api/flow/step/${assertingStepId}/assertion`, 'POST', {
        kind: assertKind.value,
        expected: assertExpected.value.trim() || null,
        message: assertMessage.value.trim() || null,
    });
    assertModal.classList.add('hidden');
    await reloadFlow(resp.preview);
}));

assertRemoveBtn.addEventListener('click', guarded(async () => {
    const resp = await api(`/api/flow/step/${assertingStepId}/assertion`, 'POST', {});
    assertModal.classList.add('hidden');
    await reloadFlow(resp.preview);
}));

// --- Data-driven flows ----------------------------------------------------------------------

const dataRowsBtn = el('dataRowsBtn');
const dataModal = el('dataModal');
const dataDesc = el('dataDesc');
const dataGrid = el('dataGrid');
const dataAddRowBtn = el('dataAddRowBtn');
const dataSaveBtn = el('dataSaveBtn');
const dataCancelBtn = el('dataCancelBtn');

let dataParameters = [];
let dataRows = [];

dataRowsBtn.addEventListener('click', guarded(async () => {
    if (!state.recording) { showError('Start or resume a recording first'); return; }
    const info = await api('/api/flow/data-rows');
    dataParameters = info.parameters || [];
    dataRows = (info.rows || []).map(row => Object.assign({}, row));
    if (!dataParameters.length) {
        showError('Name a typed value as a parameter first — press "param" on an input step');
        return;
    }
    // Seeded from what was recorded, so the first row is always a row that is known to work.
    if (!dataRows.length) dataRows.push(recordedValues());
    dataDesc.textContent = `One run per row, feeding ${dataParameters.join(', ')}.`;
    renderDataGrid();
    dataModal.classList.remove('hidden');
}));

/** The values that were actually typed while recording — the row that is known to pass. */
function recordedValues() {
    const row = {};
    dataParameters.forEach(name => {
        const step = state.steps.find(s => s.parameterName === name);
        row[name] = step && step.inputValue ? step.inputValue : '';
    });
    return row;
}

function renderDataGrid() {
    dataGrid.innerHTML = '';
    const header = document.createElement('div');
    header.className = 'data-row data-head';
    dataParameters.forEach(name => {
        const cell = document.createElement('span');
        cell.textContent = name;
        header.appendChild(cell);
    });
    header.appendChild(document.createElement('span'));
    dataGrid.appendChild(header);

    dataRows.forEach((row, index) => {
        const line = document.createElement('div');
        line.className = 'data-row';
        dataParameters.forEach(name => {
            const input = document.createElement('input');
            input.value = row[name] === undefined ? '' : row[name];
            input.addEventListener('input', () => { row[name] = input.value; });
            line.appendChild(input);
        });
        const remove = document.createElement('button');
        remove.className = 'step-remove';
        remove.textContent = '×';
        remove.title = 'Remove this row';
        remove.addEventListener('click', () => {
            dataRows.splice(index, 1);
            renderDataGrid();
        });
        line.appendChild(remove);
        dataGrid.appendChild(line);
    });
}

dataAddRowBtn.addEventListener('click', () => {
    const row = {};
    dataParameters.forEach(name => { row[name] = ''; });
    dataRows.push(row);
    renderDataGrid();
});

dataCancelBtn.addEventListener('click', () => dataModal.classList.add('hidden'));

dataSaveBtn.addEventListener('click', guarded(async () => {
    const resp = await api('/api/flow/data-rows', 'POST', { rows: dataRows });
    dataModal.classList.add('hidden');
    await reloadFlow(resp.preview);
}));

// --- What finishing would change on disk -----------------------------------------------------

const reviewDiffBtn = el('reviewDiffBtn');
const diffModal = el('diffModal');
const diffBody = el('diffBody');
const diffCloseBtn = el('diffCloseBtn');

diffCloseBtn.addEventListener('click', () => diffModal.classList.add('hidden'));

reviewDiffBtn.addEventListener('click', guarded(async () => {
    const diffs = await api('/api/flow/diff');
    diffBody.innerHTML = '';
    diffs.forEach(file => diffBody.appendChild(diffSection(file)));
    diffModal.classList.remove('hidden');
}));

function diffSection(file) {
    const section = document.createElement('div');
    section.className = 'diff-file';

    const head = document.createElement('div');
    head.className = 'diff-file-head';
    const label = document.createElement('span');
    label.className = 'locator-name';
    label.textContent = file.label;
    head.appendChild(label);

    const summary = document.createElement('span');
    summary.className = 'locator-uses';
    summary.textContent = file.newFile ? 'new file'
        : file.identical ? 'no change'
        : `+${file.added} / −${file.removed}`;
    head.appendChild(summary);

    const path = document.createElement('span');
    path.className = 'locator-uses';
    path.textContent = file.path;
    path.title = file.path;
    head.appendChild(path);
    section.appendChild(head);

    if (file.identical) return section;

    const pre = document.createElement('pre');
    pre.className = 'diff-lines';
    // Unchanged lines far from any change are what makes a diff unreadable in a panel this
    // size, so they are collapsed to a marker rather than shown in full.
    const kept = contextWindow(file.lines, 3);
    kept.forEach(entry => {
        const line = document.createElement('div');
        if (entry === null) {
            line.className = 'diff-gap';
            line.textContent = '⋯';
        } else {
            line.className = 'diff-line diff-' + entry.type.toLowerCase();
            const marker = entry.type === 'ADDED' ? '+' : entry.type === 'REMOVED' ? '−' : ' ';
            line.textContent = marker + ' ' + entry.text;
        }
        pre.appendChild(line);
    });
    section.appendChild(pre);
    return section;
}

/** Changed lines plus a few either side; everything else becomes one gap marker. */
function contextWindow(lines, context) {
    const keep = new Set();
    lines.forEach((line, index) => {
        if (line.type === 'UNCHANGED') return;
        for (let i = index - context; i <= index + context; i++) {
            if (i >= 0 && i < lines.length) keep.add(i);
        }
    });
    const out = [];
    let gap = false;
    lines.forEach((line, index) => {
        if (keep.has(index)) {
            out.push(line);
            gap = false;
        } else if (!gap) {
            out.push(null);
            gap = true;
        }
    });
    return out;
}

// --- Autopilot: a written test case, driven on the device -----------------------------------
//
// A run takes minutes — one model call per action — so starting one returns immediately and
// this polls. The step list fills in as it goes on purpose: watching it is how somebody
// decides to press stop at turn 3 rather than reading a wrong flow at turn 30.

const autopilotBtn = el('autopilotBtn');
const autopilotModal = el('autopilotModal');
const autopilotNameInput = el('autopilotName');
const autopilotStepsInput = el('autopilotSteps');
const autopilotBudget = el('autopilotBudget');
const autopilotStopUnsure = el('autopilotStopUnsure');
const autopilotRunBtn = el('autopilotRunBtn');
const autopilotCancelBtn = el('autopilotCancelBtn');

const autopilotBanner = el('autopilotBanner');
const autopilotState = el('autopilotState');
const autopilotNameLabel = el('autopilotRunName');
const autopilotStopBtn = el('autopilotStopBtn');
const autopilotDismissBtn = el('autopilotDismissBtn');
const autopilotTurns = el('autopilotTurns');

let autopilotPoll = null;
let autopilotTurnCount = 0;

autopilotBtn.addEventListener('click', () => {
    autopilotNameInput.value = '';
    autopilotStepsInput.value = '';
    autopilotModal.classList.remove('hidden');
    autopilotNameInput.focus();
});

autopilotCancelBtn.addEventListener('click', () => autopilotModal.classList.add('hidden'));

autopilotRunBtn.addEventListener('click', guarded(async () => {
    const name = autopilotNameInput.value.trim();
    const steps = autopilotStepsInput.value.split('\n').map(line => line.trim()).filter(Boolean);
    if (!name) { showError('Name the flow — it becomes the generated class name'); return; }
    if (!steps.length) { showError('Write at least one step'); return; }

    await api('/api/flow/autonomous/run', 'POST', {
        name,
        steps,
        targetArea: targetAreaSelect.value || null,
        stepBudget: parseInt(autopilotBudget.value, 10) || null,
        stopOnLowConfidence: autopilotStopUnsure.checked,
    });

    autopilotModal.classList.add('hidden');
    autopilotTurnCount = 0;
    autopilotTurns.innerHTML = '';
    autopilotBanner.classList.remove('hidden');
    autopilotDismissBtn.classList.add('hidden');
    autopilotStopBtn.classList.remove('hidden');
    startAutopilotPolling();
}));

autopilotStopBtn.addEventListener('click', guarded(async () => {
    autopilotStopBtn.disabled = true;
    // One Stop button, two things it might be stopping. Telling both is simpler than tracking
    // which is live, and stopping something already stopped does nothing.
    await api('/api/flow/autonomous/stop', 'POST', {});
    await api('/api/flow/autonomous/batch/stop', 'POST', {});
    autopilotState.textContent = 'stopping…';
    autopilotStopBtn.disabled = false;
}));

autopilotDismissBtn.addEventListener('click', () => autopilotBanner.classList.add('hidden'));

function startAutopilotPolling() {
    if (autopilotPoll) clearInterval(autopilotPoll);
    autopilotPoll = setInterval(pollAutopilot, 2000);
    pollAutopilot();
}

async function pollAutopilot() {
    let status;
    try {
        status = await api('/api/flow/autonomous/status');
    } catch (e) {
        // A failed poll is not a failed run. Keep polling; the next one usually lands.
        return;
    }
    if (status.idle) return;

    autopilotNameLabel.textContent = status.testCaseName || '';
    renderAutopilotTurns(status.turns || []);

    if (!status.finished) {
        autopilotState.textContent = 'running';
        autopilotState.className = 'autopilot-state state-running';
        // The step list is the point: it fills in as the device is driven.
        await reloadFlow();
        return;
    }

    clearInterval(autopilotPoll);
    autopilotPoll = null;
    autopilotStopBtn.classList.add('hidden');
    autopilotDismissBtn.classList.remove('hidden');
    autopilotStopBtn.disabled = false;

    autopilotState.textContent = outcomeWording(status);
    autopilotState.className = 'autopilot-state ' + (status.success ? 'state-done' : 'state-stopped');
    autopilotNameLabel.textContent = status.reason || '';
    await reloadFlow();

    // Deliberately no banner at the top: the autopilot panel sits right above the step list
    // and already says what happened and why. Saying it twice reads as two problems.
}

/** Said as what happened, not as an enum name. */
function outcomeWording(status) {
    return {
        DONE: 'finished',
        FAILED: 'failed — the app did not do what the case expects',
        STUCK: 'stopped — it was not sure',
        NO_PROGRESS: 'stopped — nothing was changing',
        LOOPING: 'stopped — going in circles',
        LEFT_THE_APP: 'stopped — it left the app',
        BUDGET_EXHAUSTED: 'stopped — ran out of actions',
        MODEL_UNAVAILABLE: 'stopped — no usable answer',
        MODEL_REFUSED: 'stopped — the AI key was refused',
        CANCELLED: 'stopped by you',
    }[status.outcome] || 'stopped';
}

function renderAutopilotTurns(turns) {
    if (turns.length === autopilotTurnCount) return;
    autopilotTurnCount = turns.length;
    autopilotTurns.innerHTML = '';
    turns.forEach(turn => {
        const row = document.createElement('div');
        row.className = 'autopilot-turn' + (turn.action === 'rejected' ? ' turn-rejected' : '');

        const number = document.createElement('span');
        number.className = 'turn-number';
        number.textContent = turn.number;
        row.appendChild(number);

        const action = document.createElement('span');
        action.className = 'turn-action';
        action.textContent = turn.action;
        row.appendChild(action);

        const why = document.createElement('span');
        why.className = 'turn-why';
        why.textContent = turn.reasoning || '';
        row.appendChild(why);

        if (turn.note) {
            const note = document.createElement('span');
            note.className = 'turn-note';
            note.textContent = '· ' + turn.note;
            row.appendChild(note);
        }
        autopilotTurns.appendChild(row);
    });
    autopilotTurns.scrollTop = autopilotTurns.scrollHeight;
}

// A run outlives the page: reloading mid-run should pick it back up rather than lose it.
(async () => {
    try {
        const status = await api('/api/flow/autonomous/status');
        if (status && status.running) {
            autopilotBanner.classList.remove('hidden');
            startAutopilotPolling();
        }
    } catch (e) {
        // No server yet, or an older build — the stale-build banner covers that case.
    }
})();

// --- Autopilot: drafting test cases from a ticket -------------------------------------------
//
// Drafting and running are kept apart deliberately. A tool that read a ticket and immediately
// started driving the phone would be impressive once and untrusted after that; this writes the
// cases, and a person reads them, edits them and picks one.

const autopilotDraftBtn = el('autopilotDraftBtn');
const autopilotDraftHint = el('autopilotDraftHint');
const autopilotDraftArea = el('autopilotDraftArea');
const autopilotTicket = el('autopilotTicket');
const autopilotDraftGo = el('autopilotDraftGo');
const autopilotDraftCancel = el('autopilotDraftCancel');
const autopilotDraftStatus = el('autopilotDraftStatus');
const autopilotDraftResults = el('autopilotDraftResults');

autopilotDraftBtn.addEventListener('click', () => {
    autopilotDraftArea.classList.remove('hidden');
    autopilotDraftBtn.classList.add('hidden');
    autopilotDraftHint.classList.add('hidden');
    autopilotTicket.focus();
});

autopilotDraftCancel.addEventListener('click', () => closeDraftArea());

function closeDraftArea() {
    autopilotDraftArea.classList.add('hidden');
    autopilotDraftBtn.classList.remove('hidden');
    autopilotDraftHint.classList.remove('hidden');
    autopilotDraftStatus.textContent = '';
}

autopilotDraftGo.addEventListener('click', guarded(async () => {
    const text = autopilotTicket.value.trim();
    if (!text) { showError('Paste a ticket, a PRD section, or describe the feature'); return; }

    autopilotDraftGo.disabled = true;
    autopilotDraftStatus.textContent = 'reading…';
    autopilotDraftResults.innerHTML = '';
    try {
        const resp = await api('/api/flow/autonomous/draft', 'POST', { text });
        if (!resp.ok) {
            // Not an error dialog: "nothing here a phone can do" is a real answer to a ticket
            // that turned out to be a copy change.
            autopilotDraftStatus.textContent = resp.message || 'nothing came back';
            return;
        }
        autopilotDraftStatus.textContent = resp.cases.length + ' case(s) — click one to use it';
        draftedCases = resp.cases;
        autopilotBatchBar.classList.toggle('hidden', resp.cases.length < 2);
        renderDrafts(resp.cases);
    } finally {
        autopilotDraftGo.disabled = false;
    }
}));

function renderDrafts(cases) {
    autopilotDraftResults.innerHTML = '';
    cases.forEach(c => {
        const card = document.createElement('div');
        card.className = 'draft-case';
        card.title = 'Use this one';

        const head = document.createElement('div');
        const name = document.createElement('span');
        name.className = 'draft-case-name';
        name.textContent = c.name;
        head.appendChild(name);
        if (c.covers) {
            const covers = document.createElement('span');
            covers.className = 'draft-case-covers';
            covers.textContent = c.covers;
            head.appendChild(covers);
        }
        card.appendChild(head);

        const preconditions = c.preconditions || [];
        if (preconditions.length) {
            const given = document.createElement('div');
            given.className = 'draft-case-given';
            given.textContent = 'Given: ' + preconditions.join('; ');
            card.appendChild(given);
        }

        const expected = c.expected || [];
        const list = document.createElement('ol');
        c.steps.forEach((step, i) => {
            const li = document.createElement('li');
            li.textContent = step;
            // The expected result is what the run must check on screen before it can pass, so
            // it is shown with its step rather than left for the reader to infer.
            if (expected[i]) {
                const expect = document.createElement('div');
                expect.className = 'draft-case-expect';
                expect.textContent = '→ ' + expected[i];
                li.appendChild(expect);
            }
            list.appendChild(li);
        });
        card.appendChild(list);

        // Chosen, not run: the steps land in the form so they can still be edited — in the
        // same "step => expected" and "Precondition:" lines a person would type.
        card.addEventListener('click', () => {
            autopilotNameInput.value = c.name;
            autopilotStepsInput.value = preconditions.map(p => 'Precondition: ' + p)
                .concat(c.steps.map((step, i) => expected[i] ? step + ' => ' + expected[i] : step))
                .join('\n');
            closeDraftArea();
        });
        autopilotDraftResults.appendChild(card);
    });
}

// --- Autopilot: running a whole ticket ------------------------------------------------------
//
// One case at a time was still somebody clicking Run, reading the result, resetting the phone
// and clicking Run again — six times for the six cases a ticket produces. This is the half of
// the job that was left.

let draftedCases = [];
const autopilotBatchBar = el('autopilotBatchBar');
const autopilotBatchGo = el('autopilotBatchGo');
const autopilotCases = el('autopilotCases');
let batchPoll = null;

autopilotBatchGo.addEventListener('click', guarded(async () => {
    if (!draftedCases.length) return;

    await api('/api/flow/autonomous/batch', 'POST', {
        cases: draftedCases,
        targetArea: targetAreaSelect.value || null,
        stepBudget: parseInt(autopilotBudget.value, 10) || null,
        stopOnLowConfidence: autopilotStopUnsure.checked,
    });

    autopilotModal.classList.add('hidden');
    closeDraftArea();
    autopilotTurns.innerHTML = '';
    autopilotTurnCount = 0;
    autopilotBanner.classList.remove('hidden');
    autopilotDismissBtn.classList.add('hidden');
    autopilotStopBtn.classList.remove('hidden');
    startBatchPolling();
}));

function startBatchPolling() {
    if (batchPoll) clearInterval(batchPoll);
    // Slower than the single-case poll: a batch runs for many minutes and the per-case list
    // changes far less often than the turn log inside one case.
    batchPoll = setInterval(pollBatch, 3000);
    pollBatch();
}

async function pollBatch() {
    let status;
    try {
        status = await api('/api/flow/autonomous/batch/status');
    } catch (e) {
        return;
    }
    if (status.idle) return;

    renderBatchCases(status.cases || []);
    renderAutopilotTurns(status.currentTurns || []);

    const done = status.cases.filter(c => c.state === 'finished').length;
    if (!status.finished) {
        autopilotState.textContent = 'running';
        autopilotState.className = 'autopilot-state state-running';
        autopilotNameLabel.textContent = `${done} of ${status.cases.length} done`;
        await reloadFlow();
        return;
    }

    clearInterval(batchPoll);
    batchPoll = null;
    autopilotStopBtn.classList.add('hidden');
    autopilotDismissBtn.classList.remove('hidden');

    const all = status.cases.length;
    autopilotState.textContent = `${status.passed} of ${all} passed`;
    autopilotState.className = 'autopilot-state ' + (status.passed === all ? 'state-done' : 'state-stopped');
    autopilotNameLabel.textContent = 'each case is saved under Past flows';
    await reloadFlow();
}

function renderBatchCases(cases) {
    autopilotCases.innerHTML = '';
    cases.forEach(c => {
        const row = document.createElement('div');
        let cls = 'batch-case';
        if (c.state === 'running') cls += ' case-running';
        else if (c.success === true) cls += ' case-passed';
        else if (c.state === 'finished') cls += ' case-failed';
        row.className = cls;

        const state = document.createElement('span');
        state.className = 'case-state';
        // "failed" is the app being wrong, "stopped" is the run not getting there: a QA lead
        // reading the batch acts on them completely differently.
        state.textContent = c.state === 'finished'
            ? (c.success ? 'passed' : (c.outcome === 'FAILED' ? 'failed' : 'stopped'))
            : c.state;
        row.appendChild(state);

        const name = document.createElement('span');
        name.className = 'case-name';
        name.textContent = c.name;
        row.appendChild(name);

        if (c.reason) {
            const why = document.createElement('span');
            why.className = 'case-why';
            // Why it stopped matters more than that it stopped: BUDGET_EXHAUSTED and
            // LEFT_THE_APP mean completely different things about the feature.
            why.textContent = c.reason;
            row.appendChild(why);
        }
        if (c.note) {
            // Where the case started: a skipped case says why it was not run, and a run one
            // says when its starting screen was not what its steps assume.
            const where = document.createElement('span');
            where.className = 'case-why case-note';
            where.textContent = c.note;
            row.appendChild(where);
        }
        autopilotCases.appendChild(row);
    });
}

// A batch outlives the page too, and it outlives it for much longer than a single case.
(async () => {
    try {
        const status = await api('/api/flow/autonomous/batch/status');
        if (status && status.running) {
            autopilotBanner.classList.remove('hidden');
            startBatchPolling();
        }
    } catch (e) {
        // Covered by the stale-build banner.
    }
})();
