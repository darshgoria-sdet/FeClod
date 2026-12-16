package com.jar.flowcapture.plan;

import lombok.Data;
import lombok.NoArgsConstructor;

import java.util.ArrayList;
import java.util.List;

/**
 * A feature's test plan: what the PRD requires, the cases that test it, and how each run went.
 *
 * The requirements are numbered and every case says which ones it covers, so the plan can show
 * the gap that matters most — a requirement nothing tests — instead of a pile of cases nobody
 * can check against the PRD.
 */
@Data
@NoArgsConstructor
public class TestPlan {

    public enum Status { DRAFTING, READY, FAILED }

    private String id;
    private String title;
    private String createdAt;
    private Status status;
    /** What drafting is doing, or why it failed. */
    private String statusMessage;

    private String prdName;
    private String figmaUrl;
    /** How a tester gets to the feature from the home screen, as QA wrote it. */
    private String entryPath;
    private List<String> figmaScreens = new ArrayList<>();
    /** Screens past the limit, named so nobody assumes they were read. */
    private List<String> figmaSkipped = new ArrayList<>();
    /**
     * What a reader should know about how the plan was made, when it changes what the plan
     * can be trusted for: an old copy of the design used, screens without pictures,
     * requirements beyond what a plan keeps.
     */
    private List<String> notes = new ArrayList<>();

    private List<Requirement> requirements = new ArrayList<>();
    /** Things the PRD leaves undecided. Listed for a person to answer, never guessed. */
    private List<String> openQuestions = new ArrayList<>();
    private List<PlanCase> cases = new ArrayList<>();

    @Data
    @NoArgsConstructor
    public static class Requirement {
        /** R1, R2, ... */
        private String id;
        private String text;
        /** Where it came from: "page 9", "Figma: Coupon applied". */
        private String source;
        /** False for what a phone cannot show: analytics events, metrics, backend config. */
        private boolean testable = true;
        private String note;
    }

    @Data
    @NoArgsConstructor
    public static class PlanCase {

        /**
         * AUTOMATE: the autopilot can drive it. MANUAL: a person has to look (layout, colour,
         * animation, analytics). DEFERRED: the PRD puts it on hold.
         */
        public enum Kind { AUTOMATE, MANUAL, DEFERRED }

        /** C1, C2, ... */
        private String id;
        private String name;
        private List<String> covers = new ArrayList<>();
        /** The Figma screen it is about, when there is one. */
        private String screen;
        private Kind kind = Kind.AUTOMATE;
        private String kindReason;
        /** What QA has to set by hand first: Unleash flags, the account's state. */
        private List<String> preconditions = new ArrayList<>();
        /** Set when the case reaches a payment; the studio sets the mock before running it. */
        private PaymentMock paymentMock;
        private List<String> steps = new ArrayList<>();
        /** One per step; blank where a step has nothing to check. */
        private List<String> expected = new ArrayList<>();
        private RunResult lastRun;
        /** A result QA set by hand: for a manual case, or to overrule or stand in for a run. */
        private QaResult qaResult;

        /**
         * The case's result: whichever came last of QA's verdict and the automated run.
         * Derived, so it can never disagree with the two it comes from; ignored when read back.
         */
        public CaseStatus getStatus() {
            return qaDecides() ? qaResult.getStatus() : CaseStatus.of(lastRun);
        }

        /** "QA" or "automation": who decided the status shown; null when nothing has. */
        public String getStatusSource() {
            if (qaDecides()) return "QA";
            return lastRun == null ? null : "automation";
        }

        /** QA's verdict stands unless a run finished after it was given. */
        private boolean qaDecides() {
            if (qaResult == null || qaResult.getStatus() == null) return false;
            if (lastRun == null || lastRun.getFinishedAt() == null || qaResult.getSetAt() == null) return true;
            return qaResult.getSetAt().compareTo(lastRun.getFinishedAt()) >= 0;
        }
    }

    /**
     * The staging payment mock, as ActionUtils.changePaymentStatus takes it. With it on, the pay
     * button goes straight to the result screen and no payment app opens.
     */
    @Data
    @NoArgsConstructor
    public static class PaymentMock {
        public static final List<String> STATUSES = List.of("SUCCESS", "PENDING", "FAILED", "FAILURE");

        private String autoPay = "SUCCESS";
        private String manualPay = "SUCCESS";

        public PaymentMock(String autoPay, String manualPay) {
            this.autoPay = autoPay;
            this.manualPay = manualPay;
        }

        /** Null when either status is not one the repo's PaymentStatus enum has. */
        public static PaymentMock of(String autoPay, String manualPay) {
            String a = autoPay == null ? "SUCCESS" : autoPay.trim().toUpperCase();
            String m = manualPay == null ? "SUCCESS" : manualPay.trim().toUpperCase();
            return STATUSES.contains(a) && STATUSES.contains(m) ? new PaymentMock(a, m) : null;
        }

        public String describe() {
            return "Payment mock: autopay " + autoPay + ", manual pay " + manualPay;
        }
    }

    @Data
    @NoArgsConstructor
    public static class RunResult {
        private String outcome;
        private boolean success;
        private String reason;
        private int stepsRecorded;
        private String finishedAt;
        /** Copy differences in a run where the feature worked: a soft fail, not a fail. */
        private List<String> softFailures = new ArrayList<>();
    }

    /** What a case's result can be, whoever decides it. */
    public enum CaseStatus {
        NOT_RUN, PASS, SOFT_FAIL, FAIL, BLOCKED, SKIPPED;

        /**
         * From an automated run. A run that could not finish (stuck, looping, out of steps, no
         * model, stopped) says nothing about the feature: that is BLOCKED, never FAIL.
         */
        static CaseStatus of(RunResult run) {
            if (run == null || run.getOutcome() == null) return NOT_RUN;
            return switch (run.getOutcome()) {
                case "DONE" -> run.getSoftFailures() == null || run.getSoftFailures().isEmpty() ? PASS : SOFT_FAIL;
                case "FAILED" -> FAIL;
                case "SKIPPED" -> SKIPPED;
                default -> BLOCKED;
            };
        }
    }

    @Data
    @NoArgsConstructor
    public static class QaResult {
        private CaseStatus status;
        private String note;
        private String setAt;
    }
}
