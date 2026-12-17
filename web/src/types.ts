export type Kind = 'AUTOMATE' | 'MANUAL' | 'DEFERRED';
export type Status = 'NOT_RUN' | 'PASS' | 'SOFT_FAIL' | 'FAIL' | 'BLOCKED' | 'SKIPPED';

export interface Flag { name: string; enabled: boolean; variant?: string | null; payload?: string | null; sign?: string | null }
export interface PaymentMock { autoPay: string; manualPay: string }
export interface RunResult {
    outcome: string; success: boolean; reason?: string | null; modelCalls: number; remembered: number;
    quickCalls: number; dollars: number; finishedAt?: string | null; softFailures?: string[] | null;
}
export interface PlanCase {
    id: string | null; name: string; module?: string | null; title?: string | null; expectedResult?: string | null;
    covers?: string[] | null; screen?: string | null; kind: Kind; kindReason?: string | null;
    preconditions?: string[] | null; paymentMock?: PaymentMock | null; flags?: Flag[] | null;
    steps: string[]; expected?: string[] | null; lastRun?: RunResult | null;
    qaResult?: { status: Status; note?: string | null } | null; status?: Status | null; statusSource?: 'QA' | 'automation' | null;
}
export interface Requirement { id: string; text: string; source?: string | null; testable: boolean; note?: string | null }
export interface Experiment { name: string; purpose?: string | null; context?: string | null; changeable?: string[] | null }
export interface CaseChange { caseId: string; why?: string | null; after: PlanCase }
export interface Revision { state: 'WORKING' | 'READY' | 'FAILED'; instruction: string; message?: string | null; changes: CaseChange[] }
export interface Plan {
    id: string; title?: string | null; status: 'DRAFTING' | 'READY' | 'FAILED'; statusMessage?: string | null;
    prdName?: string | null; figmaUrl?: string | null; screenshots: string[]; techDocs: string[]; entryPath?: string | null;
    figmaScreens: string[]; figmaSkipped: string[]; notes: string[]; revision?: Revision | null;
    requirements: Requirement[]; openQuestions: string[]; cases: PlanCase[]; experiments: Experiment[];
}
export interface PlanSummary {
    id: string; title?: string | null; status: Plan['status']; statusMessage?: string | null;
    cases: number; requirements: number; results?: Partial<Record<Status, number>>;
}
export interface Batch { running: boolean; cases?: { name: string; state: string; note?: string }[] }
export interface Spend { dollars: number; calls: number; budget: number; cheaperAvailable: boolean }
export interface LiveFlag {
    environment: string; enabled: boolean;
    strategies: { variants?: { name: string; weight: number; payload?: { type: string; value: string } | null }[] }[];
}
