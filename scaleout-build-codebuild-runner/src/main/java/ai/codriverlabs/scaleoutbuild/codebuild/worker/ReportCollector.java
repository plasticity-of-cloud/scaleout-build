/*
 * Copyright © 2026 Plasticity.Cloud Limited & CoDriverLabs Limited. All rights reserved.
 */
package ai.codriverlabs.scaleoutbuild.codebuild.worker;

import ai.codriverlabs.scaleoutbuild.codebuild.Json;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.ExecutionPlan;
import ai.codriverlabs.scaleoutbuild.codebuild.plan.ReportPlan;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import software.amazon.awssdk.core.sync.RequestBody;
import software.amazon.awssdk.services.s3.S3Client;
import software.amazon.awssdk.services.s3.model.PutObjectRequest;

/** Parses JUnit XML reports, uploads raw files and writes the runner-owned report.json. */
public final class ReportCollector {

    private static final ObjectMapper MAPPER = Json.jsonMapper();

    private ReportCollector() {
    }

    public record ReportDocument(
            String group,
            String status,
            long total,
            long passed,
            long failed,
            long skipped,
            long errors,
            long durationMillis,
            List<JUnitXmlParser.SuiteResult> suites,
            List<String> diagnostics) {
        public ReportDocument {
            suites = suites == null ? List.of() : List.copyOf(suites);
            diagnostics = diagnostics == null ? List.of() : List.copyOf(diagnostics);
        }
    }

    public record CollectionResult(List<String> keys, List<String> errors) {
        public CollectionResult {
            keys = keys == null ? List.of() : List.copyOf(keys);
            errors = errors == null ? List.of() : List.copyOf(errors);
        }
    }

    public static CollectionResult collect(S3Client s3, String bucket, String runId,
            ExecutionPlan plan, Path workspace) {
        List<String> keys = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        String runPrefix = plan.reportPrefix() + "/";

        for (ReportPlan report : plan.reports()) {
            String group = S3Keys.safeReportGroup(report.group());
            List<String> diagnostics = new ArrayList<>();
            List<JUnitXmlParser.SuiteResult> suites = new ArrayList<>();
            long total = 0;
            long passed = 0;
            long failed = 0;
            long skipped = 0;
            long errorCount = 0;
            long duration = 0;

            List<WorkspaceFiles.MatchedFile> files;
            try {
                files = WorkspaceFiles.matchingFiles(workspace, report.baseDirectory(),
                        report.files(), List.of());
            } catch (RuntimeException e) {
                errors.add("report " + group + ": " + e.getMessage());
                continue;
            }
            for (WorkspaceFiles.MatchedFile file : files) {
                String relative = report.discardPaths()
                        ? file.path().getFileName().toString() : file.relativePath();
                String rawKey = runPrefix + group + "/raw/" + relative;
                try {
                    s3.putObject(PutObjectRequest.builder()
                            .bucket(bucket)
                            .key(rawKey)
                            .build(), RequestBody.fromFile(file.path()));
                } catch (RuntimeException e) {
                    errors.add("report " + group + " raw file (" + relative + "): "
                            + e.getMessage());
                }
                try {
                    JUnitXmlParser.FileReport parsed = JUnitXmlParser.parse(file.path());
                    suites.addAll(parsed.suites());
                    total += parsed.tests();
                    passed += parsed.passed();
                    failed += parsed.failed();
                    skipped += parsed.skipped();
                    errorCount += parsed.errors();
                    duration += parsed.durationMillis();
                } catch (Exception e) {
                    diagnostics.add(file.relativePath() + ": malformed JUnit XML: "
                            + e.getMessage());
                }
            }

            String status = diagnostics.isEmpty() ? "SUCCEEDED" : "FAILED";
            ReportDocument document = new ReportDocument(group, status, total, passed, failed,
                    skipped, errorCount, duration, suites, diagnostics);
            String reportKey = runPrefix + group + "/report.json";
            try {
                byte[] json = MAPPER.writeValueAsBytes(document);
                s3.putObject(PutObjectRequest.builder()
                        .bucket(bucket)
                        .key(reportKey)
                        .contentType("application/json")
                        .build(), RequestBody.fromBytes(json));
                keys.add(reportKey);
                WorkerLog.info("Uploaded report s3://" + bucket + "/" + reportKey);
            } catch (Exception e) {
                errors.add("report " + group + ": failed to write report.json: " + e.getMessage());
            }
        }
        return new CollectionResult(keys, errors);
    }
}