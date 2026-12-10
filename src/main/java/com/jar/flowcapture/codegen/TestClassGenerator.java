package com.jar.flowcapture.codegen;

import com.jar.flowcapture.capture.ExistingLocatorRef;
import com.jar.flowcapture.capture.RecordedFlow;
import com.jar.flowcapture.capture.RecordedStep;
import com.jar.flowcapture.config.FlowCaptureProperties;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Emits a *Test.java file in the shape of the real TestNG tests (e.g. TrustSafetyCentreTest):
 * extends BaseSetup, page object as a field, one @Test method invoking the generated flow
 * method.
 *
 * Assertions are opt-in and narrow by design. The generator cannot know what a test is for,
 * so it asserts only what the recording itself established — see AssertionPlanner. With the
 * option off, the TODO stub comes back, because a test that silently asserts nothing while
 * looking complete is the worse of the two failures.
 */
@Service
public class TestClassGenerator {

    private final AssertionPlanner assertionPlanner;
    private final FlowCaptureProperties properties;

    public TestClassGenerator(AssertionPlanner assertionPlanner, FlowCaptureProperties properties) {
        this.assertionPlanner = assertionPlanner;
        this.properties = properties;
    }

    public record Result(String className, String fileContent) {}

    public Result generate(RecordedFlow flow, String pageClassName, String pagePackage, String testPackage) {
        return generate(flow, pageClassName, pagePackage, testPackage, null);
    }

    /**
     * @param page the generated page class, when it is available. With named methods on it the
     *             test calls them one per line, which is the readable version of the same run:
     *             a reviewer sees redirectToRewards() then spinTheWheel() instead of one opaque
     *             call. Null, or a page with steps outside every group, falls back to the
     *             single entry point — those loose steps have no name to call.
     */
    public Result generate(RecordedFlow flow, String pageClassName, String pagePackage, String testPackage,
                           PageClassGenerator.Result page) {
        String testClassName = NameUtils.toClassName(flow.getFlowName()) + "Test";
        String testMethodName = NameUtils.toMethodName(flow.getFlowName()) + "Test";
        String flowMethodName = NameUtils.toMethodName(flow.getFlowName()) + "Flow";
        String pageFieldName = Character.toLowerCase(pageClassName.charAt(0)) + pageClassName.substring(1);
        String lastScreenName = lastScreenReached(flow);

        var endState = assertionPlanner.endStateFor(flow);
        boolean assertions = flow.isGenerateAssertions();
        // Parameter names are taken from the page's own signature when there is one, so the
        // test and the page cannot disagree about the order of the arguments.
        List<String> parameters = page != null && !page.parameters().isEmpty()
                ? page.parameters()
                : flow.parameterNames().stream().map(NameUtils::toFieldName).toList();
        boolean dataDriven = !parameters.isEmpty() && !flow.getDataRows().isEmpty();
        String dataProviderName = NameUtils.toMethodName(flow.getFlowName()) + "Data";

        // Collected first, because what gets asserted decides what has to be imported.
        Set<String> imports = new LinkedHashSet<>();
        imports.add("basePackage.BaseSetup");
        imports.add("org.testng.annotations.Test");
        imports.add(pagePackage + "." + pageClassName);
        if (assertions) {
            imports.add("basePackage.DriverFactory");
            imports.add("org.testng.Assert");
        }
        if (dataDriven) imports.add("org.testng.annotations.DataProvider");
        if (endState.isPresent()) {
            imports.add("utilsPackage.WaitUtils");
            ExistingLocatorRef reused = endState.get().reusedLocator();
            if (reused != null) {
                imports.add(reused.getLocatorsPackage() + "." + reused.getLocatorsClassName());
            }
        }

        StringBuilder sb = new StringBuilder();
        sb.append("package ").append(testPackage).append(";\n\n");
        for (String imp : imports) sb.append("import ").append(imp).append(";\n");
        sb.append("\n");

        // BaseSetup carries the TestNG lifecycle that creates the driver. A generated test
        // without it compiles and then fails at runtime with no session, which is how earlier
        // generated tests (FestiveSavingsTest) ended up differing from every hand-written one.
        sb.append("public class ").append(testClassName).append(" extends BaseSetup {\n");
        sb.append("    ").append(pageClassName).append(" ").append(pageFieldName)
                .append(" = new ").append(pageClassName).append("();\n");

        if (endState.isPresent() && endState.get().reusedLocator() != null) {
            ExistingLocatorRef reused = endState.get().reusedLocator();
            sb.append("    ").append(reused.getLocatorsClassName()).append(" ").append(reused.instanceFieldName())
                    .append(" = new ").append(reused.getLocatorsClassName()).append("(null);\n");
        }
        sb.append("\n");

        if (dataDriven) {
            // One recording, every row. The alternative people actually use is three copies of
            // the same flow differing by one literal, and then two of them rot.
            sb.append("    @DataProvider(name = \"").append(dataProviderName).append("\")\n");
            sb.append("    public Object[][] ").append(dataProviderName).append("() {\n");
            sb.append("        return new Object[][] {\n");
            for (java.util.Map<String, String> row : flow.getDataRows()) {
                sb.append("                { ");
                sb.append(parameters.stream()
                        .map(name -> "\"" + JavaLiteralEscaper.escape(valueFor(row, name, flow)) + "\"")
                        .collect(java.util.stream.Collectors.joining(", ")));
                sb.append(" },\n");
            }
            sb.append("        };\n");
            sb.append("    }\n\n");
        }

        sb.append("    @Test(").append(dataDriven ? "dataProvider = \"" + dataProviderName + "\", " : "")
                .append("description = \"").append(JavaLiteralEscaper.escape(describe(flow, lastScreenName)))
                .append("\")\n");
        sb.append("    public void ").append(testMethodName).append("(")
                .append(parameters.stream().map(name -> "String " + name)
                        .collect(java.util.stream.Collectors.joining(", ")))
                .append(") {\n");
        if (page != null && page.fullyGrouped()) {
            for (String named : page.namedMethods()) {
                sb.append("        ").append(pageFieldName).append(".").append(named).append("(")
                        .append(String.join(", ", page.methodParameters().getOrDefault(named, List.of())))
                        .append(");\n");
            }
        } else {
            sb.append("        ").append(pageFieldName).append(".").append(flowMethodName).append("(")
                    .append(String.join(", ", parameters)).append(");\n");
        }

        if (!assertions) {
            sb.append("        // TODO: add assertions here — this flow reached")
                    .append(lastScreenName != null ? " \"" + commentSafe(lastScreenName) + "\"" : " an unnamed final screen")
                    .append(".\n");
            sb.append("        // e.g. AssertionUtils / Assert.assertTrue(...) against the expected end state,\n");
            sb.append("        // using an externalized string from src/main/resources/assertions/ per repo convention.\n");
        } else {
            sb.append("\n");
            sb.append("        Assert.assertNotNull(DriverFactory.driver, \"Driver session lost during the ")
                    .append(JavaLiteralEscaper.escape(NameUtils.toClassName(flow.getFlowName()))).append(" flow\");\n");
            endState.ifPresent(assertion -> sb.append("        Assert.assertTrue(WaitUtils.isVisible(10, ")
                    .append(elementRef(assertion)).append("),\n                \"")
                    .append(JavaLiteralEscaper.escape(assertion.description())).append("\");\n"));
            if (endState.isEmpty()) {
                // Said plainly rather than hidden: the session check alone is a weak test, and
                // QA should know the tool declined to invent the assertion that matters.
                sb.append("        // TODO: assert the expected end state — this flow ends on an action\n");
                sb.append("        // whose intended result only you know")
                        .append(lastScreenName != null ? " (last screen: \"" + commentSafe(lastScreenName) + "\")" : "")
                        .append(".\n");
            }
        }

        sb.append("    }\n");
        sb.append("}\n");

        return new Result(testClassName, sb.toString());
    }

    /**
     * A row's value for one parameter.
     *
     * A row missing a column falls back to what was recorded, rather than generating an empty
     * string: an empty amount is a test that fails for a reason that has nothing to do with
     * the app.
     */
    private String valueFor(java.util.Map<String, String> row, String parameter, RecordedFlow flow) {
        String value = row.get(parameter);
        if (value != null) return value;
        for (java.util.Map.Entry<String, String> entry : row.entrySet()) {
            if (NameUtils.toFieldName(entry.getKey()).equals(parameter)) return entry.getValue();
        }
        return flow.getSteps().stream()
                .filter(step -> step.getParameterName() != null
                        && NameUtils.toFieldName(step.getParameterName()).equals(parameter))
                .map(RecordedStep::getInputValue)
                .filter(java.util.Objects::nonNull)
                .findFirst()
                .orElse("");
    }

    private String elementRef(AssertionPlanner.EndStateAssertion assertion) {
        ExistingLocatorRef reused = assertion.reusedLocator();
        if (reused != null) {
            return reused.instanceFieldName() + "." + reused.getterName() + "()";
        }
        return "/* TODO: " + commentSafe(assertion.ownFieldName()) + " */";
    }

    private String describe(RecordedFlow flow, String lastScreenName) {
        String base = NameUtils.toClassName(flow.getFlowName()) + " flow";
        return lastScreenName == null ? base : base + " — ends on " + lastScreenName;
    }

    private String lastScreenReached(RecordedFlow flow) {
        String last = null;
        for (RecordedStep step : flow.getSteps()) {
            if (step.getActionType() == RecordedStep.ActionType.SCREEN_BOUNDARY && step.getScreenName() != null) {
                last = step.getScreenName();
            }
        }
        return last;
    }

    private String commentSafe(String s) {
        if (s == null) return "";
        return s.replace("\n", " ").replace("\r", " ");
    }
}
