package com.jar.flowcapture.codegen;

import com.jar.flowcapture.capture.ExistingLocatorRef;
import com.jar.flowcapture.capture.LoopBlock;
import com.jar.flowcapture.capture.MethodGroup;
import com.jar.flowcapture.capture.RecordedFlow;
import com.jar.flowcapture.capture.RecordedStep;
import com.jar.flowcapture.capture.StepAssertion;
import com.jar.flowcapture.capture.TryBlock;
import com.jar.flowcapture.capture.UtilityArgs;
import com.jar.flowcapture.catalog.MethodCatalogService;
import com.jar.flowcapture.catalog.MethodParam;
import com.jar.flowcapture.catalog.ReusableMethod;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Emits a *Page.java file in the shape of MonthlySavingsPage.java: locator object
 * instantiated as a field, flow steps turned into one method body calling
 * waitForClick(x.getY()).click() per tap, matching the exact call shape already
 * used throughout pageObjectModel.gold.*.
 *
 * Every real tap in the target repo is wrapped in waitForClick(...) — there is no
 * case in the repo where a click is NOT wait-wrapped — so that wrapping is applied
 * unconditionally here rather than offered as a per-step "use existing method?"
 * suggestion; that suggestion flow is reserved for genuinely optional reuse (e.g.
 * scroll-then-tap), not for something that's mandatory repo convention.
 *
 * Catalogued utility calls render with their real argument lists, and elements whose
 * locator already exists elsewhere in the repo are called through that existing class
 * rather than redeclared — both aimed at the same problem: Daily/Weekly/Monthly
 * currently duplicate near-identical logic and locators.
 */
@Service
public class PageClassGenerator {

    private final MethodCatalogService methodCatalog;

    public PageClassGenerator(MethodCatalogService methodCatalog) {
        this.methodCatalog = methodCatalog;
    }

    /**
     * @param namedMethods   the generated named methods, in the order the flow runs them
     * @param fullyGrouped   true when every step belongs to a named method, so a caller can
     *                       invoke them one by one instead of the single entry point. False
     *                       when some steps sit outside every group: those have no name to
     *                       call, so only the entry point runs the whole flow.
     */
    public record Result(String className, String fileContent,
                         List<String> namedMethods, boolean fullyGrouped,
                         List<String> parameters, Map<String, List<String>> methodParameters) {

        /** Kept so existing callers and tests that only want the file do not have to change. */
        public Result(String className, String fileContent) {
            this(className, fileContent, List.of(), false, List.of(), Map.of());
        }

        public Result(String className, String fileContent, List<String> namedMethods, boolean fullyGrouped) {
            this(className, fileContent, namedMethods, fullyGrouped, List.of(), Map.of());
        }
    }

    public Result generate(RecordedFlow flow, String locatorsClassName, String locatorsPackage, String pagePackage) {
        String pageClassName = NameUtils.toClassName(flow.getFlowName()) + "Page";
        String methodName = NameUtils.toMethodName(flow.getFlowName()) + "Flow";
        String locatorFieldName = Character.toLowerCase(locatorsClassName.charAt(0)) + locatorsClassName.substring(1);

        // LinkedHashSet/LinkedHashMap so a method or locator class referenced by several
        // steps only contributes one import and one field — this, plus never duplicating the
        // unconditional waitForClick import below, is what fixes the "import static ...
        // waitForClick;" appearing twice in a previously generated file.
        Set<String> extraImports = new LinkedHashSet<>();
        Map<String, String> instanceFields = new LinkedHashMap<>();   // fieldName -> className
        Map<String, ExistingLocatorRef> reusedLocatorClasses = new LinkedHashMap<>();
        // Muted steps are still in the flow and still in front of QA in the step list, but they
        // are not part of the program — so they are filtered out here, once, before anything
        // reads a neighbour. Filtering later would leave the scroll-target look-ahead reading
        // a tap that the generated code never performs.
        List<RecordedStep> steps = flow.getSteps().stream()
                .filter(step -> !step.isDisabled())
                .toList();

        // A flow is cut into segments: consecutive runs of steps belonging to the same named
        // method. Runs rather than ranges, because a step inserted into the middle of a group
        // splits it, and two runs of one group still generate one method — the alternative,
        // two methods with the same name, does not compile.
        List<Segment> segments = segmentsOf(steps);
        Map<String, String> methodNames = methodNames(flow, segments, methodName);

        StringBuilder methods = new StringBuilder();
        StringBuilder body = new StringBuilder();
        Set<String> emitted = new LinkedHashSet<>();

        for (Segment segment : segments) {
            if (segment.groupId() == null) {
                body.append(renderSequence(flow, steps, segment.indexes(), locatorFieldName,
                        extraImports, reusedLocatorClasses, instanceFields));
                continue;
            }
            // The call goes where the group first appears; the method itself collects every run
            // of that group, so a group whose steps got split still reads as one unit.
            if (emitted.add(segment.groupId())) {
                body.append("        ").append(methodNames.get(segment.groupId())).append("(")
                        .append(String.join(", ", parametersOf(steps, segment.groupId()))).append(");\n");
            }
        }

        for (String groupId : emitted) {
            List<Integer> all = segments.stream()
                    .filter(seg -> groupId.equals(seg.groupId()))
                    .flatMap(seg -> seg.indexes().stream())
                    .toList();
            MethodGroup group = flow.methodGroup(groupId).orElse(null);
            methods.append("\n");
            if (group != null && group.getNote() != null && !group.getNote().isBlank()) {
                methods.append("    /** ").append(commentSafe(group.getNote())).append(" */\n");
            }
            methods.append("    public void ").append(methodNames.get(groupId)).append("(")
                    .append(signature(parametersOf(steps, groupId))).append(") {\n");
            methods.append(renderSequence(flow, steps, all, locatorFieldName,
                    extraImports, reusedLocatorClasses, instanceFields));
            methods.append("    }\n");
        }

        StringBuilder sb = new StringBuilder();
        sb.append("package ").append(pagePackage).append(";\n\n");
        sb.append("import ").append(locatorsPackage).append(".").append(locatorsClassName).append(";\n");
        for (ExistingLocatorRef ref : reusedLocatorClasses.values()) {
            sb.append("import ").append(ref.getLocatorsPackage()).append(".")
                    .append(ref.getLocatorsClassName()).append(";\n");
        }
        for (String imp : extraImports) sb.append("import ").append(imp).append(";\n");
        boolean logsInACatch = flow.getTryBlocks().stream()
                .anyMatch(b -> b.getOnFailure() == TryBlock.OnFailure.CONTINUE);
        if (logsInACatch) sb.append("import lombok.extern.slf4j.Slf4j;\n");
        sb.append("\nimport static utilsPackage.WaitUtils.waitForClick;\n\n");
        // Matches HandlingBottomSheets, which is this repo's own answer to the optional-screen
        // problem: @Slf4j on the class, log.info in the catch.
        if (logsInACatch) sb.append("@Slf4j\n");
        sb.append("public class ").append(pageClassName).append(" {\n");
        sb.append("    ").append(locatorsClassName).append(" ").append(locatorFieldName)
                .append(" = new ").append(locatorsClassName).append("(null);\n");
        for (ExistingLocatorRef ref : reusedLocatorClasses.values()) {
            sb.append("    ").append(ref.getLocatorsClassName()).append(" ").append(ref.instanceFieldName())
                    .append(" = new ").append(ref.getLocatorsClassName()).append("(null);\n");
        }
        for (var field : instanceFields.entrySet()) {
            sb.append("    ").append(field.getValue()).append(" ").append(field.getKey())
                    .append(" = new ").append(field.getValue()).append("();\n");
        }
        // The top-level method still exists and still runs the whole flow in order — the test
        // calls it and nothing about the entry point changes. The named methods are additions:
        // the point of them is that another test can call one third of this recording without
        // re-recording it.
        sb.append("\n    public void ").append(methodName).append("(")
                .append(signature(parametersOf(steps, ANY_GROUP))).append(") {\n");
        sb.append(body);
        sb.append("    }\n");
        sb.append(methods);
        sb.append("}\n");

        List<String> orderedNames = emitted.stream().map(methodNames::get).toList();
        boolean fullyGrouped = !orderedNames.isEmpty()
                && segments.stream().noneMatch(seg -> seg.groupId() == null);
        Map<String, List<String>> perMethod = new LinkedHashMap<>();
        emitted.forEach(groupId -> perMethod.put(methodNames.get(groupId), parametersOf(steps, groupId)));
        return new Result(pageClassName, sb.toString(), orderedNames, fullyGrouped,
                parametersOf(steps, ANY_GROUP), perMethod);
    }


    /** A run of consecutive steps belonging to the same named method (or to none). */
    private record Segment(String groupId, List<Integer> indexes) {}

    /** Sentinel for "every step, whichever method it is in" when collecting parameters. */
    private static final String ANY_GROUP = "\u0000every-group";

    /**
     * The parameters a method takes, in the order its steps first need them.
     *
     * Per method rather than one list for the whole class: a method that does not type
     * anything should not take an amount it never uses, or nobody can call it without
     * inventing a value.
     */
    private List<String> parametersOf(List<RecordedStep> steps, String groupId) {
        return steps.stream()
                .filter(step -> ANY_GROUP.equals(groupId) || java.util.Objects.equals(groupId, step.getMethodGroup()))
                .map(RecordedStep::getParameterName)
                .filter(name -> name != null && !name.isBlank())
                .map(NameUtils::toFieldName)
                .distinct()
                .toList();
    }

    private String signature(List<String> parameters) {
        return parameters.stream().map(name -> "String " + name).collect(java.util.stream.Collectors.joining(", "));
    }

    /**
     * Cuts the step list into runs by named method.
     *
     * Catch steps are left out: they are not part of the main sequence, they are emitted inside
     * the catch of whichever block owns them, and putting them in a segment would run them
     * twice.
     */
    private List<Segment> segmentsOf(List<RecordedStep> steps) {
        List<Segment> segments = new ArrayList<>();
        List<Integer> current = new ArrayList<>();
        String currentGroup = null;
        boolean started = false;
        for (int i = 0; i < steps.size(); i++) {
            if (steps.get(i).getCatchGroup() != null) continue;
            String group = steps.get(i).getMethodGroup();
            if (!started || !java.util.Objects.equals(group, currentGroup)) {
                if (started && !current.isEmpty()) segments.add(new Segment(currentGroup, List.copyOf(current)));
                current.clear();
                currentGroup = group;
                started = true;
            }
            current.add(i);
        }
        if (started && !current.isEmpty()) segments.add(new Segment(currentGroup, List.copyOf(current)));
        return segments;
    }

    /**
     * A legal, unique Java method name per group.
     *
     * QA names groups in their own words, and two of them can reduce to the same identifier
     * ("refer and earn" / "Refer & Earn"), as can a group named after the flow itself. A
     * numeric suffix is ugly; a file that does not compile is worse, and the duplicate is
     * visible in the preview before anything is written.
     */
    private Map<String, String> methodNames(RecordedFlow flow, List<Segment> segments, String flowMethodName) {
        Map<String, String> names = new LinkedHashMap<>();
        Set<String> taken = new LinkedHashSet<>();
        taken.add(flowMethodName);
        for (Segment segment : segments) {
            String groupId = segment.groupId();
            if (groupId == null || names.containsKey(groupId)) continue;
            String raw = flow.methodGroup(groupId).map(MethodGroup::getName).orElse(null);
            String base = raw == null || raw.isBlank() ? "step" : NameUtils.toMethodName(raw);
            if (base.isBlank()) base = "step";
            String candidate = base;
            int suffix = 2;
            while (!taken.add(candidate)) {
                candidate = base + suffix++;
            }
            names.put(groupId, candidate);
        }
        return names;
    }

    /**
     * One run of steps as a method body, try/catch and all.
     *
     * Extracted from generate() so a named method, the flow's own method and a recovery route
     * are all rendered by the same code. Three rendering paths for the same thing would drift,
     * and the drift would show up as generated Java that compiles in one place and not another.
     */
    private String renderSequence(RecordedFlow flow, List<RecordedStep> steps, List<Integer> indexes,
                                  String locatorFieldName, Set<String> extraImports,
                                  Map<String, ExistingLocatorRef> reusedLocatorClasses,
                                  Map<String, String> instanceFields) {
        StringBuilder out = new StringBuilder();
        // Loops and try/catch are both emitted by watching the run for a change of block rather
        // than from a pair of indexes on the block: steps move, and a block that slid onto the
        // wrong ones would be a silent change of meaning. A loop always wraps a try rather than
        // the other way round — the model refuses a selection that would cut either in half, so
        // the two can never genuinely interleave.
        String openLoop = null;
        String openTry = null;
        for (int i : indexes) {
            RecordedStep step = steps.get(i);

            String loopId = step.getLoopGroup();
            if (!java.util.Objects.equals(loopId, openLoop)) {
                if (openTry != null) {
                    out.append(indentBy(renderCatch(flow, openTry, locatorFieldName,
                            extraImports, reusedLocatorClasses, instanceFields), 1));
                    openTry = null;
                }
                if (openLoop != null) out.append("        }\n");
                if (loopId != null) {
                    LoopBlock loop = flow.loop(loopId).orElse(null);
                    if (loop != null && loop.getNote() != null && !loop.getNote().isBlank()) {
                        out.append("        // ").append(commentSafe(loop.getNote())).append("\n");
                    }
                    int times = loop == null ? 2 : loop.getTimes();
                    out.append("        for (int i = 1; i <= ").append(times).append("; i++) {\n");
                }
                openLoop = loopId;
            }
            int depth = openLoop == null ? 0 : 1;

            String tryId = step.getTryGroup();
            if (!java.util.Objects.equals(tryId, openTry)) {
                if (openTry != null) {
                    out.append(indentBy(renderCatch(flow, openTry, locatorFieldName,
                            extraImports, reusedLocatorClasses, instanceFields), depth));
                }
                if (tryId != null) out.append(indentBy("        try {\n", depth));
                openTry = tryId;
            }

            StringBuilder stepOut = new StringBuilder();
            renderStep(step, steps, i, stepOut, locatorFieldName, extraImports,
                    reusedLocatorClasses, instanceFields);
            out.append(indentBy(stepOut, depth + (openTry == null ? 0 : 1)));
        }
        if (openTry != null) {
            out.append(indentBy(renderCatch(flow, openTry, locatorFieldName,
                    extraImports, reusedLocatorClasses, instanceFields), openLoop == null ? 0 : 1));
        }
        if (openLoop != null) out.append("        }\n");
        return out.toString();
    }

    /** Pushes generated lines in by whole levels, so a block reads as a block. */
    private String indentBy(CharSequence lines, int levels) {
        if (levels <= 0) return lines.toString();
        StringBuilder out = new StringBuilder();
        for (String line : lines.toString().split("\n", -1)) {
            if (line.isEmpty()) continue;
            out.append("    ".repeat(levels)).append(line).append("\n");
        }
        return out.toString();
    }

    /**
     * One step's generated lines, at the method's own indent.
     *
     * Extracted so the catch of a RUN_RECOVERY_STEPS block can render its backup steps with
     * exactly the same code as the main sequence — a second rendering path would drift, and
     * the whole point of a recovery step is that it is an ordinary step.
     *
     * @param index this step's position for look-ahead, or -1 when rendering inside a catch,
     *              where "the next tap" is not a meaningful question
     */
    private void renderStep(RecordedStep step, List<RecordedStep> steps, int index, StringBuilder stepOut,
                            String locatorFieldName, Set<String> extraImports,
                            Map<String, ExistingLocatorRef> reusedLocatorClasses,
                            Map<String, String> instanceFields) {
            if (step.getNote() != null && !step.getNote().isBlank()) {
                stepOut.append("        // ").append(commentSafe(step.getNote())).append("\n");
            }
            switch (step.getActionType()) {
                case SCREEN_BOUNDARY -> stepOut.append("        // --- screen: ")
                        .append(commentSafe(step.getScreenName() == null ? "(unnamed)" : step.getScreenName()))
                        .append(" ---\n");

                // Nothing to emit: the assertion renderer below is the whole of this step.
                case CHECK -> { }

                case TAP -> stepOut.append("        waitForClick(")
                        .append(elementRef(step, locatorFieldName, extraImports, reusedLocatorClasses))
                        .append(").click();\n");

                // A parameterised input takes its value from the method's argument instead of
                // the literal that happened to be typed while recording — the difference
                // between one flow covering three amounts and three flows differing by one
                // character.
                case INPUT -> {
                    String ref = elementRef(step, locatorFieldName, extraImports, reusedLocatorClasses);
                    String value = step.getParameterName() == null || step.getParameterName().isBlank()
                            ? "\"" + JavaLiteralEscaper.escape(step.getInputValue()) + "\""
                            : NameUtils.toFieldName(step.getParameterName());
                    if (isWebStep(step)) {
                        // Inside the WebView, chromedriver's sendKeys behaves as in a browser.
                        stepOut.append("        waitForClick(").append(ref).append(").sendKeys(")
                                .append(value).append(");\n");
                    } else {
                        // Native: sendKeys ADDS to the field (2000 + "5" = 20005 on the Instant
                        // Save amount box) and clear() does nothing on that Compose field. The
                        // driver's replace sets exactly the value. The locator is an
                        // AppiumFieldDecorator proxy: a RemoteWebElement subclass whose getId()
                        // is forwarded to the element it finds, so the cast and the id are real.
                        extraImports.add("basePackage.DriverFactory");
                        extraImports.add("java.util.Map");
                        extraImports.add("org.openqa.selenium.remote.RemoteWebElement");
                        stepOut.append("        DriverFactory.driver.executeScript(\"mobile: replaceElementValue\", Map.of(\n")
                                .append("                \"elementId\", ((RemoteWebElement) waitForClick(").append(ref)
                                .append(")).getId(), \"text\", ").append(value).append("));\n");
                    }
                }

                case SCROLL_DOWN, SCROLL_UP -> {
                    ReusableMethod reused = matchedMethod(step);
                    // scrollUntilElementFound(WebElement)/scrollUpUntilElementFound(WebElement) need a target —
                    // that target is whatever the QA engineer tapped right after scrolling to reveal it, i.e.
                    // the next TAP step in the recorded sequence. Falls back to a TODO only when the scroll
                    // is the last step or isn't immediately followed by a tap (nothing to infer a target from).
                    // -1 means "inside a catch", where there is no following step to read a
                    // scroll target from; the TODO branch below says so in the generated code.
                    RecordedStep nextTap = index < 0 ? null : nextTapStep(steps, index);
                    if (reused != null && nextTap != null) {
                        extraImports.add(reused.getImportStatement());
                        stepOut.append("        ").append(reused.getFullyQualifiedCall()).append("(")
                                .append(elementRef(nextTap, locatorFieldName, extraImports, reusedLocatorClasses))
                                .append(");\n");
                    } else if (reused != null) {
                        extraImports.add(reused.getImportStatement());
                        stepOut.append("        ").append(reused.getFullyQualifiedCall())
                                .append("(/* TODO: no tap follows this scroll — set the target element */);\n");
                    } else {
                        stepOut.append("        // TODO: ")
                                .append(step.getActionType() == RecordedStep.ActionType.SCROLL_DOWN ? "scroll down" : "scroll up")
                                .append(" — no existing helper matched, verify ActionUtils\n");
                    }
                }

                case UTILITY_CALL -> {
                    ReusableMethod method = utilityMethod(step);
                    if (method == null) {
                        stepOut.append("        // TODO: unrecognized utility action \"")
                                .append(commentSafe(step.getActionLabel())).append("\"\n");
                        break;
                    }
                    extraImports.add(method.getImportStatement());
                    if (method.isInstanceMethod()) {
                        // Matches MonthlySavingsPage's own `PaymentHelper payment = new PaymentHelper();`
                        // style — calling an instance method statically would not compile.
                        instanceFields.put(method.getInstanceFieldName(), method.getInstanceClassName());
                    }
                    if (method.isNeedsDriverArg()) {
                        extraImports.add("basePackage.DriverFactory");
                    }
                    stepOut.append("        ").append(method.getFullyQualifiedCall()).append("(")
                            .append(renderArgs(method, step, locatorFieldName, extraImports, reusedLocatorClasses))
                            .append(");\n");
                }
            }
            renderAssertion(step, stepOut, locatorFieldName, extraImports, reusedLocatorClasses);
    }

    /**
     * The check made right after a step, if the author asked for one.
     *
     * Written in the shape the repo already uses by hand — CommonAssertionPage asserts inside
     * the page object with TestNG's Assert, and WaitUtils.isVisible is how everything else in
     * the repo waits for an element to appear. A generated assertion in a different style
     * would be the first thing a reviewer argued with instead of reading.
     */
    private void renderAssertion(RecordedStep step, StringBuilder stepOut, String locatorFieldName,
                                 Set<String> extraImports, Map<String, ExistingLocatorRef> reusedClasses) {
        StepAssertion assertion = step.getAssertion();
        if (assertion == null) return;
        if (step.getCandidateLocators() == null && step.getReusedLocator() == null) return;

        extraImports.add("org.testng.Assert");
        String element = elementRef(step, locatorFieldName, extraImports, reusedClasses);
        String message = assertion.getMessage() == null || assertion.getMessage().isBlank()
                ? defaultMessage(assertion, step)
                : assertion.getMessage();
        String quotedMessage = "\"" + JavaLiteralEscaper.escape(message) + "\"";

        switch (assertion.getKind()) {
            case VISIBLE -> {
                extraImports.add("utilsPackage.WaitUtils");
                stepOut.append("        Assert.assertTrue(WaitUtils.isVisible(10, ").append(element)
                        .append("), ").append(quotedMessage).append(");\n");
            }
            case ENABLED -> stepOut.append("        Assert.assertTrue(").append(element)
                    .append(".isEnabled(), ").append(quotedMessage).append(");\n");
            case TEXT_EQUALS -> stepOut.append("        Assert.assertEquals(").append(element)
                    .append(".getText(), \"").append(JavaLiteralEscaper.escape(expectedOf(assertion)))
                    .append("\", ").append(quotedMessage).append(");\n");
            case TEXT_CONTAINS -> stepOut.append("        Assert.assertTrue(").append(element)
                    .append(".getText().contains(\"").append(JavaLiteralEscaper.escape(expectedOf(assertion)))
                    .append("\"), ").append(quotedMessage).append(");\n");
        }
    }

    private String expectedOf(StepAssertion assertion) {
        return assertion.getExpected() == null ? "" : assertion.getExpected();
    }

    /** A failure with no message tells a reviewer "expected true", which tells them nothing. */
    private String defaultMessage(StepAssertion assertion, RecordedStep step) {
        String what = step.getActionLabel() == null || step.getActionLabel().isBlank()
                ? "the element" : step.getActionLabel();
        return switch (assertion.getKind()) {
            case VISIBLE -> what + " was not visible";
            case ENABLED -> what + " was not enabled";
            case TEXT_EQUALS -> what + " did not read \"" + expectedOf(assertion) + "\"";
            case TEXT_CONTAINS -> what + " did not contain \"" + expectedOf(assertion) + "\"";
        };
    }

    /**
     * The closing half of a try block, in the shape the repo already writes by hand.
     *
     * CONTINUE logs and carries on, which is what makes an optional screen optional.
     * FAIL_WITH_MESSAGE still fails, but with the flow author's sentence instead of
     * "no such element", which is the difference between a reviewer understanding a CI
     * failure and having to reproduce it.
     */
    private String renderCatch(RecordedFlow flow, String groupId, String locatorFieldName,
                               Set<String> extraImports, Map<String, ExistingLocatorRef> reusedClasses,
                               Map<String, String> instanceFields) {
        TryBlock block = flow.tryBlock(groupId).orElse(null);
        String note = (block == null || block.getNote() == null || block.getNote().isBlank())
                ? "optional steps did not run"
                : commentSafe(block.getNote());
        StringBuilder out = new StringBuilder("        } catch (Exception e) {\n");

        if (block != null && block.getOnFailure() == TryBlock.OnFailure.FAIL_WITH_MESSAGE) {
            out.append("            throw new AssertionError(\"")
                    .append(JavaLiteralEscaper.escape(note)).append("\", e);\n");
            return out.append("        }\n").toString();
        }

        out.append("            log.info(\"").append(JavaLiteralEscaper.escape(note)).append("\");\n");
        out.append("            log.info(e.getMessage());\n");

        // The backup route. These steps only run because the first way through failed, so the
        // log line above them is what tells a reviewer why the test took this path.
        List<RecordedStep> recovery = flow.recoveryStepsFor(groupId);
        for (RecordedStep step : recovery) {
            StringBuilder stepOut = new StringBuilder();
            renderStep(step, flow.getSteps(), -1, stepOut, locatorFieldName,
                    extraImports, reusedClasses, instanceFields);
            out.append(indentOneLevel(stepOut));
        }
        return out.append("        }\n").toString();
    }

    /** Pushes a step's generated lines one level in, so the try block reads as a block. */
    private String indentOneLevel(CharSequence lines) {
        return indentBy(lines, 1);
    }

    /**
     * Renders one element reference, pointing either at this flow's own Locators class or
     * at an existing class QA chose to reuse. Reuse also registers the other class so it
     * gets an import and a page field.
     */
    private String elementRef(RecordedStep step, String locatorFieldName,
                              Set<String> extraImports, Map<String, ExistingLocatorRef> reusedClasses) {
        return elementRef(step.getReusedLocator(), step.getElementFieldName(), locatorFieldName, reusedClasses);
    }

    private String elementRef(ExistingLocatorRef reused, String ownFieldName, String locatorFieldName,
                              Map<String, ExistingLocatorRef> reusedClasses) {
        if (reused != null) {
            reusedClasses.putIfAbsent(reused.getLocatorsClassName(), reused);
            return reused.instanceFieldName() + "." + reused.getterName() + "()";
        }
        if (ownFieldName == null) return "/* TODO: element */";
        return locatorFieldName + ".get" + capitalize(ownFieldName) + "()";
    }

    /** Builds the argument list for a catalogued call, in declared MethodParam order. */
    private String renderArgs(ReusableMethod method, RecordedStep step, String locatorFieldName,
                              Set<String> extraImports, Map<String, ExistingLocatorRef> reusedClasses) {
        List<String> rendered = new ArrayList<>();
        if (method.isNeedsDriverArg()) {
            rendered.add("DriverFactory.driver");
        }

        UtilityArgs args = step.getUtilityArgs();
        for (MethodParam param : method.getParams() == null ? List.<MethodParam>of() : method.getParams()) {
            switch (param.getKind()) {
                case ELEMENT, ELEMENT_LIST -> {
                    List<UtilityArgs.ElementTarget> targets =
                            args == null ? List.of() : args.elementsFor(param.getName());
                    if (targets.isEmpty()) {
                        rendered.add("/* TODO: " + commentSafe(param.getName()) + " */");
                    } else {
                        for (UtilityArgs.ElementTarget target : targets) {
                            rendered.add(elementRef(target.getReusedFrom(), target.getFieldName(),
                                    locatorFieldName, reusedClasses));
                        }
                    }
                }
                case INT -> rendered.add(intLiteral(args, param));
                case STRING -> rendered.add("\"" + JavaLiteralEscaper.escape(
                        value(args, param) == null ? "" : value(args, param)) + "\"");
                case PAYMENT_STATUS -> {
                    extraImports.add("enums.PaymentStatus");
                    String raw = value(args, param);
                    rendered.add("PaymentStatus." + (raw == null || raw.isBlank() ? "SUCCESS" : raw.trim()));
                }
            }
        }
        return String.join(", ", rendered);
    }

    /** A non-numeric value here would emit code that does not compile, so fall back to the declared default. */
    private String intLiteral(UtilityArgs args, MethodParam param) {
        String raw = value(args, param);
        String fallback = param.getDefaultValue() == null ? "0" : param.getDefaultValue();
        if (raw == null || raw.isBlank()) return fallback;
        try {
            return String.valueOf(Integer.parseInt(raw.trim()));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    private String value(UtilityArgs args, MethodParam param) {
        return args == null ? null : args.scalarFor(param.getName());
    }

    /** Scans forward from a scroll step to the next TAP, stopping at a screen boundary (a new screen means the scroll's target isn't on this one). */
    private RecordedStep nextTapStep(List<RecordedStep> steps, int fromIndex) {
        for (int j = fromIndex + 1; j < steps.size(); j++) {
            RecordedStep candidate = steps.get(j);
            if (candidate.getActionType() == RecordedStep.ActionType.TAP) {
                return candidate;
            }
            if (candidate.getActionType() == RecordedStep.ActionType.SCREEN_BOUNDARY) {
                return null;
            }
        }
        return null;
    }

    /**
     * RecordedStep.matchedExistingMethod holds the ReusableMethod.Kind name() the QA
     * engineer accepted in the dashboard's "use existing method?" prompt (set by
     * FlowSessionController when the suggestion is confirmed). Null means no suggestion
     * was accepted for this step, so codegen falls back to a raw call + TODO comment.
     */
    private ReusableMethod matchedMethod(RecordedStep step) {
        return methodCatalog.byKind(step.getMatchedExistingMethod()).orElse(null);
    }

    /** UTILITY_CALL steps record which catalog entry they invoke directly via utilityMethodKind, set at record time rather than via the reuse-suggestion popup (these are deliberate explicit actions, not inferred suggestions). */
    private ReusableMethod utilityMethod(RecordedStep step) {
        return methodCatalog.byKind(step.getUtilityMethodKind()).orElse(null);
    }

    private String capitalize(String s) {
        if (s == null || s.isEmpty()) return s;
        return Character.toUpperCase(s.charAt(0)) + s.substring(1);
    }

    /** A "//" line comment cannot safely contain a raw newline — anything after it would silently fall out of the comment and become uncommented (potentially non-compiling) code. */
    private String commentSafe(String s) {
        if (s == null) return "";
        return s.replace("\n", " ").replace("\r", " ");
    }

    /** A step recorded inside the WebView: its locators are web ones (id, CSS, XPath on the DOM). */
    static boolean isWebStep(RecordedStep step) {
        return step.getCandidateLocators() != null && step.getCandidateLocators().stream()
                .anyMatch(c -> c.getStrategy() != null && c.getStrategy().name().startsWith("WEB_"));
    }
}
