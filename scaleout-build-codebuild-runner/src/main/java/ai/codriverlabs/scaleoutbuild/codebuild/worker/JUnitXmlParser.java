/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import javax.xml.XMLConstants;
import javax.xml.parsers.DocumentBuilderFactory;
import javax.xml.parsers.ParserConfigurationException;
import org.w3c.dom.Document;
import org.w3c.dom.Element;
import org.w3c.dom.Node;
import org.w3c.dom.NodeList;
import org.xml.sax.SAXException;

/** Parses JUnit XML into the runner-owned report model. */
public final class JUnitXmlParser {

    private JUnitXmlParser() {
    }

    public record TestCaseResult(
            String name,
            String className,
            String status,
            long durationMillis,
            String message) {
    }

    public record SuiteResult(
            String file,
            String name,
            long tests,
            long passed,
            long failed,
            long skipped,
            long errors,
            long durationMillis,
            List<TestCaseResult> testCases) {
        public SuiteResult {
            testCases = testCases == null ? List.of() : List.copyOf(testCases);
        }
    }

    public record FileReport(
            String file,
            long tests,
            long passed,
            long failed,
            long skipped,
            long errors,
            long durationMillis,
            List<SuiteResult> suites) {
        public FileReport {
            suites = suites == null ? List.of() : List.copyOf(suites);
        }
    }

    public static FileReport parse(Path xmlFile) throws IOException, SAXException,
            ParserConfigurationException {
        DocumentBuilderFactory factory = DocumentBuilderFactory.newInstance();
        factory.setFeature(XMLConstants.FEATURE_SECURE_PROCESSING, true);
        // Allow an internal doctype (some JUnit producers emit one) but never resolve external
        // DTDs/entities, which is the XXE vector.
        factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", false);
        factory.setFeature("http://apache.org/xml/features/nonvalidating/load-external-dtd", false);
        factory.setFeature("http://xml.org/sax/features/external-general-entities", false);
        factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false);
        factory.setXIncludeAware(false);
        factory.setExpandEntityReferences(false);
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_DTD, "");
        factory.setAttribute(XMLConstants.ACCESS_EXTERNAL_SCHEMA, "");

        Document document = factory.newDocumentBuilder().parse(xmlFile.toFile());
        Element root = document.getDocumentElement();
        List<SuiteResult> suites = new ArrayList<>();
        if ("testsuite".equals(root.getTagName())) {
            parseSuiteElement(xmlFile, root, suites);
        } else if ("testsuites".equals(root.getTagName())) {
            List<Element> children = childElements(root, "testsuite");
            if (children.isEmpty()) {
                suites.add(parseSuite(xmlFile, root));
            } else {
                for (Element child : children) {
                    parseSuiteElement(xmlFile, child, suites);
                }
            }
        } else {
            suites.add(parseSuite(xmlFile, root));
        }

        long tests = 0;
        long passed = 0;
        long failed = 0;
        long skipped = 0;
        long errors = 0;
        long duration = 0;
        for (SuiteResult suite : suites) {
            tests += suite.tests();
            passed += suite.passed();
            failed += suite.failed();
            skipped += suite.skipped();
            errors += suite.errors();
            duration += suite.durationMillis();
        }
        return new FileReport(xmlFile.toString(), tests, passed, failed, skipped, errors, duration,
                suites);
    }

    private static void parseSuiteElement(Path file, Element suite, List<SuiteResult> suites) {
        List<Element> nested = childElements(suite, "testsuite");
        if (nested.isEmpty()) {
            suites.add(parseSuite(file, suite));
            return;
        }
        // A suite with nested suites is an aggregate; parse only the children to avoid counting
        // the same tests twice.
        List<Element> directCases = childElements(suite, "testcase");
        if (!directCases.isEmpty()) {
            suites.add(parseSuite(file, suite));
        }
        for (Element child : nested) {
            parseSuiteElement(file, child, suites);
        }
    }

    private static SuiteResult parseSuite(Path file, Element suite) {
        String name = attribute(suite, "name", file.getFileName().toString());
        long attrTests = longAttribute(suite, "tests", -1);
        long attrFailures = longAttribute(suite, "failures", -1);
        long attrErrors = longAttribute(suite, "errors", -1);
        long attrSkipped = longAttribute(suite, "skipped", -1);
        long attrTime = durationAttribute(suite, "time", -1);

        List<TestCaseResult> cases = new ArrayList<>();
        for (Element testCase : childElements(suite, "testcase")) {
            cases.add(parseTestCase(testCase));
        }

        long tests;
        long failed;
        long errors;
        long skipped;
        long passed;
        long duration;
        if (!cases.isEmpty()) {
            tests = cases.size();
            failed = cases.stream().filter(c -> "FAILED".equals(c.status())).count();
            errors = cases.stream().filter(c -> "ERROR".equals(c.status())).count();
            skipped = cases.stream().filter(c -> "SKIPPED".equals(c.status())).count();
            passed = tests - failed - errors - skipped;
            long caseDuration = cases.stream().mapToLong(TestCaseResult::durationMillis).sum();
            duration = attrTime >= 0 ? attrTime : caseDuration;
        } else {
            tests = Math.max(0, attrTests);
            failed = Math.max(0, attrFailures);
            errors = Math.max(0, attrErrors);
            skipped = Math.max(0, attrSkipped);
            passed = Math.max(0, tests - failed - errors - skipped);
            duration = Math.max(0, attrTime);
        }
        return new SuiteResult(file.toString(), name, tests, passed, failed, skipped, errors,
                duration, cases);
    }

    private static TestCaseResult parseTestCase(Element testCase) {
        String name = attribute(testCase, "name", "unnamed");
        String className = attribute(testCase, "classname", "");
        long duration = durationAttribute(testCase, "time", 0);
        for (Element child : childElements(testCase, null)) {
            String tag = child.getTagName();
            if ("failure".equals(tag)) {
                return new TestCaseResult(name, className, "FAILED", duration,
                        attribute(child, "message", ""));
            }
            if ("error".equals(tag)) {
                return new TestCaseResult(name, className, "ERROR", duration,
                        attribute(child, "message", ""));
            }
            if ("skipped".equals(tag)) {
                return new TestCaseResult(name, className, "SKIPPED", duration,
                        attribute(child, "message", ""));
            }
        }
        return new TestCaseResult(name, className, "PASSED", duration, "");
    }

    private static List<Element> childElements(Element parent, String tagName) {
        List<Element> result = new ArrayList<>();
        NodeList children = parent.getChildNodes();
        for (int i = 0; i < children.getLength(); i++) {
            Node node = children.item(i);
            if (node.getNodeType() == Node.ELEMENT_NODE
                    && (tagName == null || tagName.equals(node.getNodeName()))) {
                result.add((Element) node);
            }
        }
        return result;
    }

    private static String attribute(Element element, String name, String defaultValue) {
        String value = element.getAttribute(name);
        return value == null || value.isEmpty() ? defaultValue : value;
    }

    private static long longAttribute(Element element, String name, long defaultValue) {
        String value = element.getAttribute(name);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    private static long durationAttribute(Element element, String name, long defaultValue) {
        String value = element.getAttribute(name);
        if (value == null || value.isBlank()) {
            return defaultValue;
        }
        try {
            return Math.round(Double.parseDouble(value.trim()) * 1000.0);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}