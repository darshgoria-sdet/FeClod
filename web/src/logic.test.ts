import { test } from 'node:test';
import assert from 'node:assert/strict';
import { byModule, caseTitle, diff, flagToSave, jsonFields, likelyCost, matches, NO_FILTER, parseLines } from './logic.ts';
import type { LiveFlag, PlanCase } from './types.ts';

const a = (more: Partial<PlanCase> = {}): PlanCase => ({ id: 'C1', name: 'PauseEntryPointInManageSavings', kind: 'AUTOMATE', steps: ['Tap Pause'], expected: [''], ...more });
const ran = (dollars: number) => ({ outcome: 'DONE', success: true, modelCalls: 1, remembered: 0, quickCalls: 0, dollars });

test('a code name is made readable, and a written title is kept', () => {
    assert.equal(caseTitle(a()), 'Pause entry point in manage savings');
    assert.equal(caseTitle(a({ name: 'LockerCtaPt100ShowsSBC' })), 'Locker cta Pt100 shows SBC');
    assert.equal(caseTitle(a({ title: 'Verify Pause' })), 'Verify Pause');
});

test('filters by result, kind, copy issues and words', () => {
    assert.ok(matches(a(), NO_FILTER));
    assert.ok(matches(a(), { ...NO_FILTER, status: 'NOT_RUN' }));
    assert.ok(!matches(a({ status: 'PASS' }), { ...NO_FILTER, status: 'FAIL' }));
    assert.ok(!matches(a(), { ...NO_FILTER, kind: 'MANUAL' }));
    assert.ok(matches(a({ lastRun: { ...ran(0), softFailures: ['x'] } }), { ...NO_FILTER, status: 'COPY' }));
    assert.ok(!matches(a(), { ...NO_FILTER, status: 'COPY' }));
    assert.ok(matches(a(), { ...NO_FILTER, text: 'tap pause' }));
});

test('cases of one module stay together even when they are not next to each other', () => {
    const groups = byModule([a({ module: 'X' }), a({ module: 'Y' }), a({ module: 'X' })]);
    assert.deepEqual(groups.map(([m, c]) => [m, c.length]), [['X', 2], ['Y', 1]]);
});

test('likely cost uses the last run, then the average, then a rough figure', () => {
    const known = a({ lastRun: ran(0.2) }), unknown = a();
    assert.equal(likelyCost([known, unknown], [known, unknown]), 0.4);
    assert.equal(likelyCost([unknown], [unknown]), 0.1);
});

test('lines with => become a step and its expected result', () => {
    assert.deepEqual(parseLines('Open home\n\n Tap Pause => Sheet is visible '),
        [{ step: 'Open home', expected: '' }, { step: 'Tap Pause', expected: 'Sheet is visible' }]);
});

test('a difference shows only the lines that changed', () => {
    assert.deepEqual(diff(a(), a({ kind: 'MANUAL' })), { removed: ['Kind: AUTOMATE'], added: ['Kind: MANUAL'] });
});

test('JSON fields are listed by path', () => {
    assert.deepEqual(jsonFields('{"a":{"b":1},"c":[true]}'), { 'a.b': 1, 'c[0]': true });
    assert.deepEqual(jsonFields('plain'), { '': 'plain' });
});

test('a flag is saved as edited, without a value that Unleash already has', () => {
    const live: LiveFlag = { environment: 'development', enabled: true, strategies: [{ variants: [{ name: 'TEST', weight: 1000, payload: { type: 'json', value: '{"a":1}' } }] }] };
    const flag = { name: 'cta', enabled: true, variant: 'TEST', payload: '{"a":1}', sign: ' ' };
    assert.deepEqual(flagToSave(flag, live), { name: 'cta', enabled: true, variant: 'TEST', payload: null, sign: null });
    assert.equal(flagToSave({ ...flag, payload: '{"a":2}' }, live)?.payload, '{"a":2}');
    assert.equal(flagToSave({ ...flag, enabled: false }, live)?.variant, null);
    assert.equal(flagToSave({ ...flag, name: '' }, live), null);
    assert.throws(() => flagToSave({ ...flag, payload: '{a' }, live), /not valid JSON/);
    // Unleash could not be reached: what was saved before stays.
    assert.equal(flagToSave({ ...flag, payload: '{"a":3}' }, null)?.payload, '{"a":3}');
});
