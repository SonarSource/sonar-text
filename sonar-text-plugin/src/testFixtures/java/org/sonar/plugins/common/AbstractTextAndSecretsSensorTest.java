/*
 * SonarQube Text Plugin
 * Copyright (C) SonarSource Sàrl
 * mailto:info AT sonarsource DOT com
 *
 * You can redistribute and/or modify this program under the terms of
 * the Sonar Source-Available License Version 1, as published by SonarSource Sàrl.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.
 * See the Sonar Source-Available License for more details.
 *
 * You should have received a copy of the Sonar Source-Available License
 * along with this program; if not, see https://sonarsource.com/license/ssal/
 */
package org.sonar.plugins.common;

import com.sonarsource.scanner.engine.sensor.test.fixtures.SensorContextTester;
import java.io.File;
import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.lang.management.ThreadInfo;
import java.lang.management.ThreadMXBean;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.stream.Stream;
import javax.annotation.Nullable;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.RegisterExtension;
import org.junit.jupiter.api.parallel.Isolated;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.slf4j.event.Level;
import org.sonar.api.SonarRuntime;
import org.sonar.api.batch.fs.InputFile;
import org.sonar.api.batch.sensor.Sensor;
import org.sonar.api.batch.sensor.SensorContext;
import org.sonar.api.batch.sensor.SensorDescriptor;
import org.sonar.api.batch.sensor.error.AnalysisError;
import org.sonar.api.batch.sensor.issue.Issue;
import org.sonar.api.rule.RuleKey;
import org.sonar.api.testfixtures.log.LogTesterJUnit5;
import org.sonar.check.Rule;
import org.sonar.plugins.common.analyzer.Analyzer;
import org.sonar.plugins.common.git.GitService;
import org.sonar.plugins.common.measures.CiVendorFilesTelemetry;
import org.sonar.plugins.common.measures.TelemetryReporter;
import org.sonar.plugins.common.predicates.TextAndSecretsPredicates;
import org.sonar.plugins.secrets.AbstractBinaryFileCheck;
import org.sonar.plugins.secrets.SecretsRulesDefinition;
import org.sonar.plugins.secrets.api.SecretsSpecificationLoader;
import org.sonar.plugins.secrets.api.SpecificationBasedCheck;
import org.sonar.plugins.secrets.api.filters.SkippedFilter;
import org.sonar.plugins.secrets.api.task.RegexMatchingManager;
import org.sonar.plugins.text.api.TextCheck;
import org.sonar.plugins.text.checks.BIDICharacterCheck;
import org.sonar.scanner.plugin.api.impl.config.MapSettings;
import org.sonar.scanner.plugin.api.impl.rule.ActiveRulesBuilder;
import org.sonar.scanner.plugin.api.impl.rule.NewActiveRule;
import org.sonar.scanner.plugin.api.impl.sensor.DefaultSensorDescriptor;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Fail.fail;
import static org.awaitility.Awaitility.await;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.sonar.plugins.common.TestUtils.SONARCLOUD_RUNTIME;
import static org.sonar.plugins.common.TestUtils.SONARLINT_RUNTIME;
import static org.sonar.plugins.common.TestUtils.SONARQUBE_RUNTIME;
import static org.sonar.plugins.common.TestUtils.SONARQUBE_RUNTIME_WITHOUT_HIDDEN_FILES_SUPPORT;
import static org.sonar.plugins.common.TestUtils.SONARQUBE_RUNTIME_WITHOUT_TELEMETRY_SUPPORT;
import static org.sonar.plugins.common.TestUtils.asString;
import static org.sonar.plugins.common.TestUtils.inputFile;
import static org.sonar.plugins.common.TestUtils.inputFileFromPath;
import static org.sonar.plugins.common.TestUtils.sensorContext;
import static org.sonar.plugins.common.TextAndSecretsSensor.DEBUG_LOG_REJECTED_CANDIDATES_KEY;
import static org.sonar.plugins.common.TextAndSecretsSensor.DEBUG_LOG_REJECTED_CANDIDATES_LIMIT_KEY;
import static org.sonar.plugins.common.TextAndSecretsSensor.DEMO_MODE_KEY;
import static org.sonar.plugins.common.TextAndSecretsSensor.DISABLE_ENTROPY_FILTER_KEY;
import static org.sonar.plugins.common.TextAndSecretsSensor.DISABLE_KNOWN_FAKE_SECRET_FILTER_KEY;
import static org.sonar.plugins.common.TextAndSecretsSensor.DISABLE_TEST_FILE_DETECTION_KEY;
import static org.sonar.plugins.common.TextAndSecretsSensor.SONAR_TESTS_KEY;
import static org.sonarsource.analyzer.commons.appsec.TestFileClassifier.HEURISTIC_DISABLED_KEY;

// The class is executed in isolation from other test classes, because of shouldNotLeakThreads() method.
@Isolated
public abstract class AbstractTextAndSecretsSensorTest {

  private static final String DEMO_MODE_TELEMETRY_KEY = "text.secrets.demo_mode";
  private static final String DISABLE_ENTROPY_FILTER_TELEMETRY_KEY = "text.secrets.disable_entropy_filter";
  private static final String DISABLE_TEST_FILE_DETECTION_TELEMETRY_KEY = "text.secrets.disable_test_file_detection";
  private static final String DISABLE_KNOWN_FAKE_SECRET_FILTER_TELEMETRY_KEY = "text.secrets.disable_known_fake_secret_filter";
  private static final String SENSITIVE_BIDI_CHARS = "\u0002\u0004";
  private static final int AVAILABLE_PROCESSORS = Runtime.getRuntime().availableProcessors();
  private static final String EXPECTED_PROCESSOR_LOG_LINE = "Available processors: " + AVAILABLE_PROCESSORS;
  private static final String DEFAULT_THREAD_USAGE_LOG_LINE = "Using " + AVAILABLE_PROCESSORS + " threads for analysis.";

  private static final String EXPECTED_SONAR_TEST_NOT_SET_LOG_LINE = """
    The property "sonar.tests" is not set. To improve the analysis accuracy, we categorize a file as a test file if any of the following is true:
      * The filename starts with "test"
      * The filename contains "test." or "tests."
      * Any directory in the file path is named: "doc", "docs", "test", "tests", "mock" or "mocks"
      * Any directory in the file path has a name ending in "test" or "tests"
    """;

  @RegisterExtension
  protected LogTesterJUnit5 logTester = new LogTesterJUnit5();

  @AfterEach
  public void cleanUp() {
    int defaultTimeout = 10_000;
    // due to running other tests, this property can be changed. That's why we need to set the default after each test.
    RegexMatchingManager.setTimeoutMs(defaultTimeout);
    RegexMatchingManager.setUninterruptibleTimeoutMs(defaultTimeout);
  }

  protected abstract TextAndSecretsSensor sensor(Check... check);

  protected abstract TextAndSecretsSensor sensor(SensorContext sensorContext);

  protected abstract TestUtils testUtils();

  protected abstract String sensorName();

  @Test
  public void shouldDescribeWithoutErrors() {
    DefaultSensorDescriptor descriptor = new DefaultSensorDescriptor();
    SensorContextTester sensorContext = testUtils().defaultSensorContext();
    sensorContext.setRuntime(SONARQUBE_RUNTIME_WITHOUT_HIDDEN_FILES_SUPPORT);
    sensor(sensorContext).describe(descriptor);

    assertThat(descriptor.name()).isEqualTo(sensorName());
    assertThat(descriptor.languages()).isEmpty();
    assertThat(descriptor.isProcessesFilesIndependently()).isTrue();
    assertThat(descriptor.ruleRepositories()).containsExactlyInAnyOrder("text", "secrets");
    assertThat(logTester.logs()).isEmpty();
  }

  @Test
  public void descriptorShouldNotSignalHiddenFileProcessingWhenAPIDoesNotSupportIt() {
    // After release of SQS 25.3, we can use new DefaultSensorDescriptor() for this test, as then the mocking of SensorDescriptor is not needed
    // anymore.
    SensorDescriptor descriptor = mock(SensorDescriptor.class);
    SensorContextTester sensorContext = testUtils().defaultSensorContext();
    sensorContext.setRuntime(SONARQUBE_RUNTIME_WITHOUT_HIDDEN_FILES_SUPPORT);

    when(descriptor.name(any())).thenReturn(descriptor);
    when(descriptor.createIssuesForRuleRepository(any())).thenReturn(descriptor);
    when(descriptor.createIssuesForRuleRepositories(any(), any())).thenReturn(descriptor);
    when(descriptor.processesFilesIndependently()).thenReturn(descriptor);
    when(descriptor.global()).thenReturn(descriptor);
    sensor(sensorContext).describe(descriptor);

    verify(descriptor, never()).processesHiddenFiles();
    assertThat(logTester.logs()).isEmpty();
  }

  @Test
  public void descriptorShouldNotSignalHiddenFileProcessingInSonarQubeIde() {
    SensorDescriptor descriptor = mock(SensorDescriptor.class);
    SensorContextTester sensorContext = testUtils().defaultSensorContext();
    sensorContext.setRuntime(SONARLINT_RUNTIME);

    when(descriptor.name(any())).thenReturn(descriptor);
    when(descriptor.createIssuesForRuleRepository(any())).thenReturn(descriptor);
    when(descriptor.createIssuesForRuleRepositories(any(), any())).thenReturn(descriptor);
    when(descriptor.processesFilesIndependently()).thenReturn(descriptor);
    when(descriptor.global()).thenReturn(descriptor);
    sensor(sensorContext).describe(descriptor);

    verify(descriptor, never()).processesHiddenFiles();
    assertThat(logTester.logs()).isEmpty();
  }

  @Test
  public void descriptorShouldSignalHiddenFileProcessingWhenAPIDoesSupportIt() {
    // After release of SQS 25.3, we can integrate this test into shouldDescribeWithoutErrors(), as then the mocking of SensorDescriptor is not
    // needed anymore.
    SensorDescriptor descriptor = mock(SensorDescriptor.class);
    SensorContextTester sensorContext = testUtils().defaultSensorContext();

    when(descriptor.name(any())).thenReturn(descriptor);
    when(descriptor.createIssuesForRuleRepository(any())).thenReturn(descriptor);
    when(descriptor.createIssuesForRuleRepositories(any(), any())).thenReturn(descriptor);
    when(descriptor.processesFilesIndependently()).thenReturn(descriptor);
    when(descriptor.global()).thenReturn(descriptor);
    sensor(sensorContext).describe(descriptor);

    verify(descriptor).processesHiddenFiles();
    assertThat(logTester.logs()).isEmpty();
  }

  @Test
  void shouldNotStartAnalysisWhenNoRuleIsActive() {
    String[] emptyActiveRuleList = {};
    SensorContextTester context = sensorContext(emptyActiveRuleList);
    context.fileSystem().add(inputFileFromPath(Path.of("src", "test", "resources", "checks", "GoogleCloudAccountKeyCheck",
      "GoogleCloudAccountPositive.json")));
    sensor(context).execute(context);

    assertThat(context.allIssues()).isEmpty();
    assertCorrectLogsForTextAndSecretsAnalysis(0, false);
  }

  @Test
  void shouldNotStartAnalysisWhenNoFileToAnalyze() {
    SensorContextTester context = testUtils().defaultSensorContext();
    sensor(context).execute(context);

    assertThat(context.allIssues()).isEmpty();
    assertCorrectLogsForTextAndSecretsAnalysis(0, false);
  }

  @Test
  void shouldNotRaiseAnIssueOrErrorWhenTheInputFileDoesNotExist() {
    SensorContextTester context = testUtils().defaultSensorContext();
    context.fileSystem().add(inputFileFromPath(Path.of("invalid-path.txt")));

    sensor(context).execute(context);

    assertThat(context.allIssues()).isEmpty();
    assertThat(logTester.logs()).anyMatch(log -> log.startsWith("Unable to analyze file") && log.contains("invalid-path.txt"));
  }

  @Test
  void emptyFileShouldRaiseNoIssue() {
    SensorContextTester context = testUtils().defaultSensorContext();
    analyse(sensor(context), context, inputFile(""));
    assertThat(context.allIssues()).isEmpty();
    assertCorrectLogsForTextAndSecretsAnalysis(1, false);
  }

  @Test
  void emptyFileShouldRaiseNoIssueWithAutoTestDetectionEnabledBecauseSonarqube() {
    SensorContextTester context = testUtils().sonarqubeSensorContext();
    analyse(sensor(context), context, inputFile(""));
    assertThat(context.allIssues()).isEmpty();
    assertCorrectLogsForTextAndSecretsAnalysis(1, true);
  }

  @Rule(key = "IssueAtLineOne")
  public static class ReportIssueAtLineOneCheck extends TextCheck {
    public void analyze(InputFileContext ctx) {
      ctx.reportTextIssue(getRuleKey(), 1, "testIssue");
    }
  }

  @Test
  void validCheckOnValidFileShouldRaiseIssue() {
    Check check = new ReportIssueAtLineOneCheck();
    InputFile inputFile = inputFile("foo");
    SensorContextTester context = testUtils().defaultSensorContext();
    analyse(sensor(check), context, inputFile);

    assertThatIssuesRaisedOnFiles(context.allIssues(), inputFile);
    assertCorrectLogsForTextAndSecretsAnalysis(1, false);
  }

  @Test
  void shouldStopOnCancellation() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    MapSettings mapSettings = context.settings();
    mapSettings.setProperty("sonar.text.analyzeAllFiles", true);
    context.setCancelled(true);
    analyse(sensor(check), context, inputFile("{}"));
    assertThat(context.allIssues()).isEmpty();
    assertThat(logTester.logs()).containsExactly(
      EXPECTED_PROCESSOR_LOG_LINE,
      DEFAULT_THREAD_USAGE_LOG_LINE,
      EXPECTED_SONAR_TEST_NOT_SET_LOG_LINE,
      "Start fetching files for the text and secrets analysis",
      "Retrieving all except binary files",
      "Starting the text and secrets analysis",
      "1 source file to be analyzed for the text and secrets analysis");
  }

  @Test
  void analysisErrorShouldBeRaisedOnFailureInCheck() {
    @Rule(key = "Crash")
    class CrashCheck extends Check {
      protected String repositoryKey() {
        return SecretsRulesDefinition.REPOSITORY_KEY;
      }

      public void analyze(InputFileContext ctx) {
        throw new IllegalStateException("Crash");
      }
    }
    Check check = new CrashCheck();
    SensorContextTester context = sensorContext(check);
    InputFile inputFile = inputFile("foo");
    analyse(sensor(check), context, inputFile);

    Collection<AnalysisError> analysisErrors = context.allAnalysisErrors();
    assertThat(analysisErrors).hasSize(1);
    AnalysisError analysisError = analysisErrors.iterator().next();
    assertThat(analysisError.inputFile()).isEqualTo(inputFile);
    assertThat(analysisError.message()).startsWith("Unable to analyze");
    assertThat(logTester.logs()).anyMatch(log -> log.startsWith("Unable to analyze"));
  }

  @Test
  void specificationBasedCheckShouldBeInitializedAndReportErrorLog() {
    @Rule(key = "SecretKey")
    class SpecificationLoadingCheck extends SpecificationBasedCheck {
    }
    SpecificationLoadingCheck check = spy(new SpecificationLoadingCheck());
    SensorContextTester context = sensorContext(check);
    InputFile inputFile = inputFile("foo");
    analyse(sensor(check), context, inputFile);

    verify(check).initialize(any(), any(), any());
    assertThat(logTester.logs()).contains("Found no rule specification for rule with key: SecretKey");
  }

  @Rule(key = "Boom")
  static class BoomCheck extends TextCheck {
    public void analyze(InputFileContext ctx) {
      throw new IllegalStateException("Should not occurs because there are only binary files");
    }
  }

  @Test
  void shouldNotAnalyzeNonLanguageAssignedFilesInSonarQubeContext() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    analyse(sensor(check), context, inputFile(Path.of("Foo.java"), SENSITIVE_BIDI_CHARS, null));
    assertCorrectLogsForTextAndSecretsAnalysis(0);
  }

  @Test
  void shouldAnalyzeLanguageAssignedFilesInSonarQubeContext() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    analyse(sensor(check), context, inputFile(Path.of("Foo.java"), SENSITIVE_BIDI_CHARS, "java"));
    assertCorrectLogsForTextAndSecretsAnalysis(1);
  }

  @Test
  void shouldNotAnalyzeNonLanguageAssignedFilesInSonarQubeContextWhenPropertyIsSet() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    context.setSettings(context.settings().setProperty("sonar.text.analyzeAllFiles", true));
    analyse(sensor(check), context, inputFile(Path.of("Foo.java"), SENSITIVE_BIDI_CHARS, null));
    assertCorrectLogsForTextAndSecretsAnalysis(0,
      "The file 'Foo.java' contains binary data and will not be included in the text and secrets analysis.",
      "Please check this file and/or remove the extension from the 'sonar.text.inclusions' property.");
  }

  @Test
  void shouldNotExecuteChecksOnBinaryFileNames() {
    Check check = new BoomCheck();
    SensorContextTester context = sensorContext(check);
    analyse(sensor(check), context, inputFile(Path.of("Foo.class"), "abc", null));

    // does not even contain "1/1 source file has been analyzed"
    assertCorrectLogsForTextAndSecretsAnalysis(0, false);
  }

  @Test
  void shouldExecuteChecksOnIncludedTextFileNames() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    analyse(sensor(check), context, inputFile(Path.of("Foo.txt"), "abc", null));
    assertCorrectLogsForTextAndSecretsAnalysis(1);
  }

  @Test
  void shouldNotExecuteChecksOnNonIncludedTextFileNames() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    analyse(sensor(check), context, inputFile(Path.of("Foo.csv"), "abc", null));
    assertCorrectLogsForTextAndSecretsAnalysis(0);
  }

  @Test
  void shouldExecuteChecksOnMultipleIncludedTextFileNames() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    MapSettings mapSettings = context.settings();
    mapSettings.setProperty(TextAndSecretsPredicates.TEXT_INCLUSIONS_KEY, "*.txt,*.csv");
    context.setSettings(mapSettings);
    analyse(sensor(check), context,
      inputFile(Path.of("Foo.txt"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of("Foo.csv"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of("Foo.nope"), "abc", null));
    assertCorrectLogsForTextAndSecretsAnalysis(0,
      "The file 'Foo.txt' contains binary data and will not be included in the text and secrets analysis.",
      "Please check this file and/or remove the extension from the 'sonar.text.inclusions' property.",
      "The file 'Foo.csv' contains binary data and will not be included in the text and secrets analysis.",
      "Please check this file and/or remove the extension from the 'sonar.text.inclusions' property.");
  }

  @Test
  void shouldNotExecuteChecksOnMultipleIncludedTextFileNamesWithoutAstrix() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    MapSettings mapSettings = context.settings();
    mapSettings.setProperty(TextAndSecretsPredicates.TEXT_INCLUSIONS_KEY, ".txt,.csv");
    context.setSettings(mapSettings);
    analyse(sensor(check), context,
      inputFile(Path.of("Foo.txt"), "abc", null),
      inputFile(Path.of("Foo.csv"), "abc", null),
      inputFile(Path.of("Foo.nope"), "abc", null));
    assertCorrectLogsForTextAndSecretsAnalysis(0);
  }

  @Test
  void shouldExecuteChecksOnDotEnvFile() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    MapSettings mapSettings = context.settings();
    mapSettings.setProperty(TextAndSecretsPredicates.TEXT_INCLUSIONS_KEY, ".env");
    context.setSettings(mapSettings);
    analyse(sensor(check), context,
      inputFile(Path.of(".env"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of("Foo.env"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of(".environment"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of("Foo.environment"), SENSITIVE_BIDI_CHARS, null));
    assertCorrectLogsForTextAndSecretsAnalysis(0,
      "The file '.env' contains binary data and will not be included in the text and secrets analysis.",
      "Please check this file and/or remove the extension from the 'sonar.text.inclusions' property.");
  }

  @Test
  void shouldExecuteChecksOnDotAwsConfig() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    MapSettings mapSettings = context.settings();
    mapSettings.setProperty(TextAndSecretsPredicates.TEXT_INCLUSIONS_KEY, ".aws/config");
    context.setSettings(mapSettings);
    analyse(sensor(check), context,
      inputFile(Path.of(".aws", "config"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of(".aws-config"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of(".aws/configuration"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of("config"), SENSITIVE_BIDI_CHARS, null));
    assertCorrectLogsForTextAndSecretsAnalysis(0,
      "The file '.aws/config' contains binary data and will not be included in the text and secrets analysis.",
      "Please check this file and/or remove the extension from the 'sonar.text.inclusions' property.");
  }

  @Test
  void shouldExecuteChecksOnDefaults() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    MapSettings mapSettings = context.settings();
    // INCLUDED_FILE_SUFFIXES_KEY is set to default value
    mapSettings.setProperty(TextAndSecretsPredicates.TEXT_INCLUSIONS_KEY, TextAndSecretsPredicates.TEXT_INCLUSIONS_DEFAULT_VALUE);
    context.setSettings(mapSettings);
    analyse(sensor(check), context,
      inputFile(Path.of("script", "start.sh"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of("run.bash"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of("a.zsh"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of("b.ksh"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of("win.ps1"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of("my.properties"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of("config", "some.conf"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of("my.pem"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of("ccc.config"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of(".env"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of("something.env"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of("something", ".env"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of(".aws", "config"), SENSITIVE_BIDI_CHARS, null),
      // doesn't match the pattern
      inputFile(Path.of("foo", "bar"), SENSITIVE_BIDI_CHARS, null));
    assertThat(logTester.logs()).contains(
      "Please check this file and/or remove the extension from the 'sonar.text.inclusions' property.",
      "The file 'config/some.conf' contains binary data and will not be included in the text and secrets analysis.",
      "The file '.aws/config' contains binary data and will not be included in the text and secrets analysis.",
      "The file 'script/start.sh' contains binary data and will not be included in the text and secrets analysis.",
      "The file 'my.pem' contains binary data and will not be included in the text and secrets analysis.",
      "The file '.env' contains binary data and will not be included in the text and secrets analysis.",
      "The file 'something.env' contains binary data and will not be included in the text and secrets analysis.",
      "The file 'something/.env' contains binary data and will not be included in the text and secrets analysis.",
      "The file 'win.ps1' contains binary data and will not be included in the text and secrets analysis.",
      "The file 'run.bash' contains binary data and will not be included in the text and secrets analysis.",
      "The file 'ccc.config' contains binary data and will not be included in the text and secrets analysis.",
      "The file 'a.zsh' contains binary data and will not be included in the text and secrets analysis.",
      "The file 'b.ksh' contains binary data and will not be included in the text and secrets analysis.",
      "The file 'my.properties' contains binary data and will not be included in the text and secrets analysis.");
  }

  @Test
  void shouldAdviceUsersToRemoveTheFileFromSonarTextInclusionsIfThereIsNoLanguageAssigned() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    analyse(sensor(check), context, inputFile(Path.of("Foo.txt"), SENSITIVE_BIDI_CHARS, null));
    assertCorrectLogsForTextAndSecretsAnalysis(0,
      "The file 'Foo.txt' contains binary data and will not be included in the text and secrets analysis.",
      "Please check this file and/or remove the extension from the 'sonar.text.inclusions' property.");
  }

  @Test
  void shouldExecuteChecksOnIncludedTextFileNamesWithBidiCharacters() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    analyse(sensor(check), context, inputFile(Path.of("Foo.java"), SENSITIVE_BIDI_CHARS, "java"));
    assertCorrectLogsForTextAndSecretsAnalysis(1);
  }

  @Test
  void shouldNotExcludeBinaryFileContentIfLanguageIsNotNull() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = testUtils().defaultSensorContext();
    InputFile binaryFileWithLanguage = inputFile(Path.of("Foo.java"), SENSITIVE_BIDI_CHARS, "java");
    analyse(sensor(check), context, binaryFileWithLanguage);

    assertThatIssuesRaisedOnFiles(context.allIssues(), binaryFileWithLanguage);
    assertCorrectLogsForTextAndSecretsAnalysis(1);
  }

  @Test
  void shouldNotExcludeBinaryFileContentIfLanguageIsNullAndExtensionIncludedWithSonarqube() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = testUtils().defaultSensorContext();
    analyse(sensor(check), context,
      inputFile(Path.of("Foo.txt"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of("FileWithoutExtension"), SENSITIVE_BIDI_CHARS, null));

    assertCorrectLogsForTextAndSecretsAnalysis(0,
      "The file 'Foo.txt' contains binary data and will not be included in the text and secrets analysis.",
      "Please check this file and/or remove the extension from the 'sonar.text.inclusions' property.");
  }

  @Test
  void shouldExcludeBinaryFileContentIfLanguageIsNullWithSonarlint() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = testUtils().defaultSensorContext();
    context.setRuntime(SONARLINT_RUNTIME);
    analyse(sensor(check), context,
      inputFile(Path.of("Foo.txt"), SENSITIVE_BIDI_CHARS, null),
      inputFile(Path.of("FileWithoutExtension"), SENSITIVE_BIDI_CHARS, null));

    assertThat(asString(context.allIssues())).isEmpty();
    assertCorrectLogsForTextAndSecretsAnalysis(0, false,
      "The file 'Foo.txt' contains binary data and will not be included in the text and secrets analysis.");
  }

  @Test
  public void shouldNotExcludeBinaryFileExtensionDynamically() throws IOException {
    Check check = new BoomCheck();
    SensorContextTester context = sensorContext(check);
    MapSettings mapSettings = context.settings();
    mapSettings.setProperty("sonar.text.analyzeAllFiles", true);
    analyseDirectory(sensor(check), context, Path.of("src", "test", "resources", "binary-files"));
    assertCorrectLogsForTextAndSecretsAnalysis(0, false);

    assertThat(logTester.logs())
      .contains("The file 'src/test/resources/binary-files/Foo.unknown1' contains binary data and will not be included in the text and secrets analysis.")
      .contains("The file 'src/test/resources/binary-files/Foo.unknown2' contains binary data and will not be included in the text and secrets analysis.")
      .contains("The file 'src/test/resources/binary-files/Bar.unknown1' contains binary data and will not be included in the text and secrets analysis.");
  }

  @Test
  void analysisErrorShouldBeRaisedOnCorruptedFile() throws IOException {
    Check check = new BIDICharacterCheck();
    SensorContextTester context = sensorContext(check);
    InputFile inputFile = spy(inputFile(Path.of("a.txt"), "{}", "secrets"));
    when(inputFile.inputStream()).thenThrow(new IOException("Fail to read file input stream"));
    analyse(sensor(check), context, inputFile);

    Collection<AnalysisError> analysisErrors = context.allAnalysisErrors();
    assertThat(analysisErrors).hasSize(1);
    AnalysisError analysisError = analysisErrors.iterator().next();
    assertThat(analysisError.inputFile()).isEqualTo(inputFile);
    assertThat(analysisError.message()).startsWith("Unable to analyze").endsWith("Fail to read file input stream");
    assertThat(analysisError.location()).isNull();
    // It looks like org.eclipse.jgit.util.FS_POSIX call LOG.warn(null) or similar
    assertThat(logTester.logs()).anyMatch(log -> log != null && log.startsWith("Unable to analyze"));
  }

  @Test
  void shouldNotAnalyzeUntrackedFilesNotBelongingToALanguage() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    var sensor = sensor(check);
    var sensorSpy = spy(sensor);
    String relativePathFooJava = "src" + File.pathSeparator + "foo.java";
    var gitService = mock(GitService.class);
    when(gitService.retrieveDirtyFileNames())
      .thenReturn(new GitService.DirtyFileNamesResult(true, Set.of("c.txt", "d.txt", relativePathFooJava)));
    when(sensorSpy.createGitService(any())).thenReturn(gitService);

    var trackedFileWithLanguage = inputFile(Path.of("a.txt"), "{}", "secrets");
    var trackedFileWithoutLanguage = inputFile(Path.of("b.txt"), "{}");
    var untrackedFileWithLanguage = inputFile(Path.of("c.txt"), "{}", "secrets");

    analyse(sensorSpy, context,
      // tracked files
      trackedFileWithLanguage,
      trackedFileWithoutLanguage,

      // untracked files
      untrackedFileWithLanguage,
      inputFile(Path.of("d.txt"), "{}"),
      // no language assigned to file and not part of the included path patterns
      inputFile(Path.of("src", "foo.java"), "{}"));

    assertThatIssuesRaisedOnFiles(context.allIssues(), trackedFileWithLanguage, trackedFileWithoutLanguage, untrackedFileWithLanguage);
    assertCorrectLogsForTextAndSecretsAnalysis(3, "1 file is ignored because it is untracked by git or has been modified");
  }

  static Set<SonarRuntime> shouldNotLeakThreads() {
    return TestUtils.sonarRuntimes();
  }

  @ParameterizedTest
  @MethodSource
  void shouldNotLeakThreads(SonarRuntime sonarRuntime) {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    context.setRuntime(sonarRuntime);
    var sensor = sensor(check);

    var threadsBefore = activeCreatedThreadsNames();
    analyse(sensor, context,
      inputFile(Path.of("a.txt"), "{}", "secrets"),
      inputFile(Path.of("b.txt"), "{}", "secrets"),
      inputFileFromPath(Path.of("src", "foo.java")));

    Callable<Boolean> noThreadsAreStillRunning = () -> {
      var threadsAfter = activeCreatedThreadsNames();
      threadsAfter.removeAll(threadsBefore);
      return threadsAfter.isEmpty();
    };

    await().atMost(Duration.of(2, ChronoUnit.SECONDS)).until(noThreadsAreStillRunning);
    try {
      assertThat(noThreadsAreStillRunning.call()).isTrue();
    } catch (Exception e) {
      fail("Unexpected exception occurred: " + e.getMessage(), e);
    }
  }

  static List<String> activeCreatedThreadsNames() {
    var result = new ArrayList<String>();
    ThreadMXBean threadMXBean = ManagementFactory.getThreadMXBean();
    for (ThreadInfo threadInfo : threadMXBean.dumpAllThreads(true, true)) {
      // the demon threads don't block the application termination
      // the "awaitility-thread" threads are created by the Awaitility test library
      if (!threadInfo.isDaemon() && !threadInfo.getThreadName().equals("awaitility-thread")) {
        result.add(threadInfo.getThreadName());
      }
    }
    return result;
  }

  @Test
  void shouldNotCallGitFilePredicateInSonarlintContext() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    context.setRuntime(SONARLINT_RUNTIME);
    var sensor = sensor(check);
    var sensorSpy = spy(sensor);
    var gitService = mock(GitService.class);
    when(sensorSpy.createGitService(any())).thenReturn(gitService);

    analyse(sensorSpy, context,
      inputFile(Path.of("a.txt"), "{}"),
      inputFile(Path.of("b.txt"), "{}"));

    Collection<Issue> issues = context.allIssues();
    assertThat(issues).hasSize(2);
    assertCorrectLogsForTextAndSecretsAnalysis(2, false);
    verify(gitService, times(0)).retrieveDirtyFileNames();
  }

  @Test
  void shouldCallGitFilePredicateOnDefault() {
    logTester.setLevel(Level.DEBUG);
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    var sensor = sensor(check);
    var sensorSpy = spy(sensor);
    var gitService = mock(GitService.class);
    when(gitService.retrieveDirtyFileNames())
      .thenReturn(new GitService.DirtyFileNamesResult(true, Set.of("a.txt", "c.txt", "d.txt")));
    when(sensorSpy.createGitService(any())).thenReturn(gitService);

    var trackedFile = inputFile(Path.of("b.txt"), "{}");

    analyse(sensorSpy, context,
      inputFile(Path.of("a.txt"), "{}"),
      trackedFile,
      inputFile(Path.of("c.txt"), "{}"),
      inputFile(Path.of("d.txt"), "{}"));

    assertThatIssuesRaisedOnFiles(context.allIssues(), trackedFile);
    assertCorrectLogsForTextAndSecretsAnalysis(1,
      "Retrieving language associated files and files included via \"sonar.text.inclusions\" that are tracked by git",
      "3 files are ignored because they are untracked by git or has been modified",
      """
        Files untracked by git or modified:
        \ta.txt
        \tc.txt
        \td.txt""");
  }

  @Test
  void shouldNotCallGitFilePredicate() {
    logTester.setLevel(Level.DEBUG);
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    MapSettings settings = context.settings();
    settings.setProperty(TextAndSecretsPredicates.INCLUSIONS_ACTIVATION_KEY, "false");
    var sensor = sensor(check);
    var sensorSpy = spy(sensor);
    var gitService = mock(GitService.class);
    when(gitService.retrieveDirtyFileNames()).thenReturn(new GitService.DirtyFileNamesResult(true, Set.of("a.txt")));
    when(sensorSpy.createGitService(any())).thenReturn(gitService);

    analyse(sensorSpy, context,
      inputFile(Path.of("a.txt"), "{}", "secrets"),
      inputFile(Path.of("b.txt"), "{}", "secrets"),
      hiddenInputFile(Path.of("c.txt"), "{}", "secrets"),
      hiddenInputFile(Path.of("d.txt"), "{}"));

    Collection<Issue> issues = context.allIssues();
    assertThat(issues).hasSize(2);
    assertCorrectLogsForTextAndSecretsAnalysis(2,
      "Retrieving only language associated files, \"sonar.text.inclusions.activate\" property is deactivated");
    verify(gitService, times(0)).retrieveDirtyFileNames();
  }

  @Test
  void shouldOnlyAnalyzeFilesBelongingToALanguageNoGitRepositoryIsFoundEvenIfInclusionsKeySet() {
    logTester.setLevel(Level.DEBUG);
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    var sensor = sensor(check);
    var sensorSpy = spy(sensor);
    var gitService = mock(GitService.class);
    when(gitService.retrieveDirtyFileNames()).thenReturn(new GitService.DirtyFileNamesResult(false, Set.of()));
    when(sensorSpy.createGitService(any())).thenReturn(gitService);

    var fileWithLanguage = inputFile(Path.of("a.txt"), "{}", "secrets");

    analyse(sensorSpy, context,
      fileWithLanguage,
      inputFile(Path.of("b.txt"), "{}"),
      hiddenInputFile(Path.of("c.txt"), "{}", "secrets"),
      hiddenInputFile(Path.of("d.txt"), "{}"));

    assertThatIssuesRaisedOnFiles(context.allIssues(), fileWithLanguage);
    assertCorrectLogsForTextAndSecretsAnalysis(1,
      "Retrieving only language associated files, make sure to run the analysis " +
        "inside a git repository to make use of inclusions specified via \"sonar.text.inclusions\"");
  }

  @Test
  void shouldUsePropertyDefinedTimeoutValues() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    MapSettings mapSettings = context.settings();
    mapSettings.setProperty(TextAndSecretsSensor.REGEX_MATCH_TIMEOUT_KEY, "1");
    mapSettings.setProperty(TextAndSecretsSensor.REGEX_EXECUTION_TIMEOUT_KEY, "2");
    context.setSettings(mapSettings);
    analyse(sensor(check), context,
      inputFile(Path.of(".txt"), "{}"));
    assertThat(RegexMatchingManager.getTimeoutMs()).isEqualTo(1);
    assertThat(RegexMatchingManager.getUninterruptibleTimeoutMs()).isEqualTo(2);
  }

  @ParameterizedTest
  @ValueSource(strings = {
    "-1",
    "4.5",
    "0",
    "no-number",
    "null"
  })
  void shouldUseDefaultTimeoutWhenPropertyNotInAValidFormat(String propertyValue) {
    int defaultTimeout = 10_000;
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    MapSettings mapSettings = context.settings();
    mapSettings.setProperty(TextAndSecretsSensor.REGEX_MATCH_TIMEOUT_KEY, propertyValue);
    mapSettings.setProperty(TextAndSecretsSensor.REGEX_EXECUTION_TIMEOUT_KEY, propertyValue);
    context.setSettings(mapSettings);
    // actual behavior to test
    analyse(sensor(check), context,
      inputFile(Path.of(".txt"), "{}"));
    assertThat(RegexMatchingManager.getTimeoutMs()).isEqualTo(defaultTimeout);
    assertThat(RegexMatchingManager.getUninterruptibleTimeoutMs()).isEqualTo(defaultTimeout);
  }

  @Test
  void shouldNotStartAnalysisWhenAnalysisIsDeactivated() {
    Check check = new ReportIssueAtLineOneCheck();
    InputFile inputFile = inputFile("foo");

    SensorContextTester context = spy(sensorContext(check));
    MapSettings mapSettings = context.settings();
    mapSettings.setProperty(TextAndSecretsSensor.ANALYZER_ACTIVATION_KEY, "false");
    context.setSettings(mapSettings);
    analyse(sensor(check), context, inputFile);

    assertThat(context.allIssues()).isEmpty();
    assertThat(logTester.logs()).containsExactly(
      "The text and secrets analysis was deactivated using the property \"sonar.text.activate\"",
      "Experiencing any issues with the text and secrets analysis? Please report them at https://community.sonarsource.com/tag/secrets - your feedback helps us improve the product!");
    verify(context).addTelemetryProperty(TelemetryReporter.KEY_PREFIX + TelemetryReporter.SENSOR_DISABLED_MEASURE_KEY, "1");
  }

  @Test
  void shouldReportPluginVersionAsTelemetry() {
    Check check = new ReportIssueAtLineOneCheck();
    InputFile inputFile = inputFile("foo");

    SensorContextTester context = spy(sensorContext(check));
    analyse(sensor(check), context, inputFile);

    verify(context).addTelemetryProperty(eq(TelemetryReporter.KEY_PREFIX + "pluginVersion"), argThat(value -> value != null && !value.isBlank()));
  }

  @Test
  void shouldExecuteAnalysisWithOneThread() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    MapSettings mapSettings = context.settings();
    mapSettings.setProperty(TextAndSecretsSensor.THREAD_NUMBER_KEY, "1");
    context.setSettings(mapSettings);
    analyse(sensor(check), context,
      inputFile(Path.of("a.txt"), "foo", "secrets"),
      inputFile(Path.of("b.java"), "bar", "java"),
      inputFile(Path.of("c.c"), "abc", "c"));
    assertThat(logTester.logs()).containsExactlyInAnyOrder(
      EXPECTED_SONAR_TEST_NOT_SET_LOG_LINE,
      "Available processors: " + Runtime.getRuntime().availableProcessors(),
      "Using 1 thread for analysis, according to the value of \"sonar.text.threads\" property.",
      "Start fetching files for the text and secrets analysis",
      "Starting the text and secrets analysis",
      "Using Git CLI to retrieve dirty files",
      "Retrieving language associated files and files included via \"sonar.text.inclusions\" that are tracked by git",
      "3 source files to be analyzed for the text and secrets analysis",
      "3/3 source files have been analyzed for the text and secrets analysis");
  }

  @Test
  void shouldExecuteAnalysisWithMoreThreadsThanAvailableProcessors() {
    int availableProcessors = Runtime.getRuntime().availableProcessors();
    String usedThreads = String.valueOf(availableProcessors + 1);
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    MapSettings mapSettings = context.settings();
    mapSettings.setProperty(TextAndSecretsSensor.THREAD_NUMBER_KEY, usedThreads);
    context.setSettings(mapSettings);
    analyse(sensor(check), context,
      inputFile(Path.of("a.txt"), "foo", "secrets"),
      inputFile(Path.of("b.java"), "bar", "java"),
      inputFile(Path.of("c.c"), "abc", "c"));
    assertThat(logTester.logs()).containsExactlyInAnyOrder(
      EXPECTED_SONAR_TEST_NOT_SET_LOG_LINE,
      "Available processors: " + availableProcessors,
      "Using " + usedThreads + " threads for analysis, according to the value of \"sonar.text.threads\" property.",
      "\"sonar.text.threads\" property was set to " + usedThreads + ", which is greater than the number of available processors: " + availableProcessors + ".\n" +
        "It is recommended to let the analyzer detect the number of threads automatically by not setting the property.\n" +
        "For more information, visit the documentation page.",
      "Start fetching files for the text and secrets analysis",
      "Starting the text and secrets analysis",
      "Using Git CLI to retrieve dirty files",
      "Retrieving language associated files and files included via \"sonar.text.inclusions\" that are tracked by git",
      "3 source files to be analyzed for the text and secrets analysis",
      "3/3 source files have been analyzed for the text and secrets analysis");
  }

  @Test
  void shouldExecuteAnalysisInSonarCloudRuntime() {
    int availableProcessors = Runtime.getRuntime().availableProcessors();
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    MapSettings mapSettings = context.settings();
    mapSettings.setProperty(TextAndSecretsSensor.THREAD_NUMBER_KEY, String.valueOf(availableProcessors + 1));
    context.setSettings(mapSettings);
    context.setRuntime(SONARCLOUD_RUNTIME);
    analyse(sensor(check), context,
      inputFile(Path.of("a.txt"), "foo", "secrets"),
      inputFile(Path.of("b.java"), "bar", "java"),
      inputFile(Path.of("c.c"), "abc", "c"));
    assertThat(logTester.logs()).containsExactlyInAnyOrder(
      "Available processors: " + availableProcessors,
      "Using " + availableProcessors + " threads for analysis, \"sonar.text.threads\" is ignored.",
      "Start fetching files for the text and secrets analysis",
      "Starting the text and secrets analysis",
      "Using Git CLI to retrieve dirty files",
      "Retrieving language associated files and files included via \"sonar.text.inclusions\" that are tracked by git",
      "3 source files to be analyzed for the text and secrets analysis",
      "3/3 source files have been analyzed for the text and secrets analysis",
      EXPECTED_SONAR_TEST_NOT_SET_LOG_LINE);
  }

  @Test
  void shouldNotLogMessageWhenSonarTestIsNotSetWithSonarlint() {
    SensorContextTester context = testUtils().defaultSensorContext();
    context.setRuntime(SONARLINT_RUNTIME);
    var settings = context.settings().setProperty(SONAR_TESTS_KEY, "");
    context.setSettings(settings);
    analyse(sensor(context), context, inputFile(""));
    assertThat(logTester.logs(Level.INFO)).doesNotContain(EXPECTED_SONAR_TEST_NOT_SET_LOG_LINE);
  }

  @Test
  void shouldLogMessageWhenSonarTestIsNotSetWithSonarqube() {
    SensorContextTester context = testUtils().sonarqubeSensorContext();
    var settings = context.settings().setProperty(SONAR_TESTS_KEY, "");
    context.setSettings(settings);
    analyse(sensor(context), context, inputFile(""));
    assertThat(logTester.logs(Level.INFO)).contains(EXPECTED_SONAR_TEST_NOT_SET_LOG_LINE);
  }

  @Test
  void shouldNotLogMessageWhenSonarTestIsSet() {
    SensorContextTester context = testUtils().defaultSensorContext();
    var settings = context.settings().setProperty(SONAR_TESTS_KEY, "src/test");
    context.setSettings(settings);
    analyse(sensor(context), context, inputFile(""));
    assertThat(logTester.logs(Level.INFO)).doesNotContain(EXPECTED_SONAR_TEST_NOT_SET_LOG_LINE);
  }

  @Test
  void numberOfSecretChecksShouldBeIdenticalToLoadedSecretSpecificationRSPECKeys() {
    var sensor = sensor(testUtils().defaultSensorContext());
    SecretsSpecificationLoader secretsSpecificationLoader = sensor.constructSpecificationLoader();
    int numberOfSecretSpecificationRSPECKeys = secretsSpecificationLoader.getRulesMappedToKey().size();

    // TemplateRule is an interface that is not implemented by the secret checks that are loaded from the secret specification
    var numberOfSecretChecksWithoutTemplateRules = testUtils().secretCheckClassList().stream()
      .filter(check -> Arrays.stream(check.getInterfaces())
        .noneMatch(i -> i.getName().contains("TemplateRule")))
      .filter(check -> !AbstractBinaryFileCheck.class.isAssignableFrom(check))
      .count();

    assertThat(numberOfSecretSpecificationRSPECKeys).isEqualTo(numberOfSecretChecksWithoutTemplateRules);
  }

  @Test
  void numberOfActiveChecksShouldMatchNumberOfChecksInCheckLists() {
    var sensor = sensor(testUtils().defaultSensorContext());
    var numberOfActiveChecks = sensor.getActiveChecks().size();
    var numberOfChecksInCheckLists = testUtils().secretCheckClassList().size() + testUtils().textCheckClassList().size();

    assertThat(numberOfActiveChecks).isEqualTo(numberOfChecksInCheckLists);
  }

  @Rule(key = "BinaryCheck")
  public static class TestBinaryFileCheck extends AbstractBinaryFileCheck {
    public void analyze(InputFileContext ctx) {
      ctx.reportIssueOnFile(getRuleKey(), "binaryIssue");
    }
  }

  @Test
  void shouldAnalyzeKeystoreAndJksFilesInBinaryFileAnalysis() {
    Check binaryFileCheck = new TestBinaryFileCheck();
    SensorContextTester context = sensorContext(binaryFileCheck);
    var sensor = sensor(binaryFileCheck);

    analyse(sensor, context,
      inputFile(Path.of("a.jks"), SENSITIVE_BIDI_CHARS),
      inputFile(Path.of("b.keystore"), SENSITIVE_BIDI_CHARS),
      inputFileFromPath(Path.of("src", "test", "resources", "keystoreFiles", "myKeystoreFile.jks")));

    var expectedIssuesSize = 0;
    var expectedLogs = List.of(
      EXPECTED_PROCESSOR_LOG_LINE,
      DEFAULT_THREAD_USAGE_LOG_LINE,
      EXPECTED_SONAR_TEST_NOT_SET_LOG_LINE);

    if (!isPublicSensor()) {
      expectedIssuesSize = 3;

      expectedLogs = new ArrayList<>(expectedLogs);
      expectedLogs.addAll(List.of(
        "Start fetching files for the binary file analysis",
        "Starting the binary file analysis",
        "3 source files to be analyzed for the binary file analysis",
        "3/3 source files have been analyzed for the binary file analysis"));
    }

    assertThat(asString(context.allIssues())).hasSize(expectedIssuesSize);
    assertThat(logTester.logs()).containsExactly(expectedLogs.toArray(new String[0]));
  }

  @Test
  void retrievalOfBinaryFilesShouldNotBeInfluencedByFailedGitStatusCall() {
    Check binaryFileCheck = new TestBinaryFileCheck();
    SensorContextTester context = sensorContext(binaryFileCheck);
    var sensorSpy = spy(sensor(binaryFileCheck));
    var gitService = mock(GitService.class);
    when(gitService.retrieveDirtyFileNames()).thenReturn(new GitService.DirtyFileNamesResult(false, Set.of()));
    when(sensorSpy.createGitService(any())).thenReturn(gitService);

    analyse(sensorSpy, context,
      inputFile(Path.of("a.jks"), SENSITIVE_BIDI_CHARS),
      inputFile(Path.of("b.keystore"), SENSITIVE_BIDI_CHARS));

    var expectedIssuesSize = 0;
    var expectedLogs = List.of(
      EXPECTED_PROCESSOR_LOG_LINE,
      DEFAULT_THREAD_USAGE_LOG_LINE,
      EXPECTED_SONAR_TEST_NOT_SET_LOG_LINE);

    if (!isPublicSensor()) {
      expectedIssuesSize = 2;

      expectedLogs = new ArrayList<>(expectedLogs);
      expectedLogs.addAll(List.of(
        "Start fetching files for the binary file analysis",
        "Starting the binary file analysis",
        "2 source files to be analyzed for the binary file analysis",
        "2/2 source files have been analyzed for the binary file analysis"));
    }

    assertThat(asString(context.allIssues())).hasSize(expectedIssuesSize);
    assertThat(logTester.logs()).containsExactly(expectedLogs.toArray(new String[0]));
  }

  @Test
  void shouldNotFilterOutGitUntrackedKeystoreAndJksFilesInBinaryFileAnalysis() {
    Check binaryFileCheck = new TestBinaryFileCheck();
    SensorContextTester context = sensorContext(binaryFileCheck);
    var sensorSpy = spy(sensor(binaryFileCheck));
    var gitService = mock(GitService.class);
    when(gitService.retrieveDirtyFileNames()).thenReturn(new GitService.DirtyFileNamesResult(true, Set.of("a.jks", "b.keystore")));
    when(sensorSpy.createGitService(any())).thenReturn(gitService);

    analyse(sensorSpy, context,
      // untracked files
      inputFile(Path.of("a.jks"), SENSITIVE_BIDI_CHARS),
      inputFile(Path.of("b.keystore"), SENSITIVE_BIDI_CHARS));

    var expectedIssuesSize = 0;
    var expectedLogs = List.of(
      EXPECTED_PROCESSOR_LOG_LINE,
      DEFAULT_THREAD_USAGE_LOG_LINE,
      EXPECTED_SONAR_TEST_NOT_SET_LOG_LINE);

    if (!isPublicSensor()) {
      expectedIssuesSize = 2;

      expectedLogs = new ArrayList<>(expectedLogs);
      expectedLogs.addAll(List.of(
        "Start fetching files for the binary file analysis",
        "Starting the binary file analysis",
        "2 source files to be analyzed for the binary file analysis",
        "2/2 source files have been analyzed for the binary file analysis"));
    }

    assertThat(asString(context.allIssues())).hasSize(expectedIssuesSize);
    assertThat(logTester.logs()).containsExactly(expectedLogs.toArray(new String[0]));
  }

  @Test
  void shouldAnalyzeTheCorrectAmountOfFilesPerAnalyzer() {
    Check binaryFileCheck = new TestBinaryFileCheck();
    Check reportIssueAtLineOneCheck = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(binaryFileCheck, reportIssueAtLineOneCheck);
    var sensor = sensor(binaryFileCheck, reportIssueAtLineOneCheck);

    analyse(sensor, context,
      inputFile(Path.of("a.jks"), SENSITIVE_BIDI_CHARS),
      inputFile(Path.of("b.keystore"), SENSITIVE_BIDI_CHARS),
      inputFile(Path.of("c.java"), "{}", "java"),
      inputFile(Path.of("d.txt"), "{}"));

    var expectedIssues = List.of(
      "text:IssueAtLineOne [1:0-1:2] testIssue",
      "text:IssueAtLineOne [1:0-1:2] testIssue");
    var expectedLogs = List.of(
      EXPECTED_PROCESSOR_LOG_LINE,
      DEFAULT_THREAD_USAGE_LOG_LINE,
      EXPECTED_SONAR_TEST_NOT_SET_LOG_LINE,
      "Start fetching files for the text and secrets analysis",
      "Using Git CLI to retrieve dirty files",
      "Retrieving language associated files and files included via \"sonar.text.inclusions\" that are tracked by git",
      "Starting the text and secrets analysis",
      "2 source files to be analyzed for the text and secrets analysis",
      "2/2 source files have been analyzed for the text and secrets analysis");

    if (!isPublicSensor()) {
      expectedIssues = new ArrayList<>(expectedIssues);
      expectedIssues.add("secrets:BinaryCheck [] binaryIssue");
      expectedIssues.add("secrets:BinaryCheck [] binaryIssue");

      expectedLogs = new ArrayList<>(expectedLogs);
      expectedLogs.addAll(List.of(
        "Start fetching files for the binary file analysis",
        "Starting the binary file analysis",
        "2 source files to be analyzed for the binary file analysis",
        "2/2 source files have been analyzed for the binary file analysis"));
    }

    assertThat(asString(context.allIssues())).containsExactly(expectedIssues.toArray(new String[0]));
    assertThat(logTester.logs()).containsExactly(expectedLogs.toArray(new String[0]));
  }

  @Test
  void shouldInitializeBinaryFileCheck() {
    AbstractBinaryFileCheck binaryFileCheck = spy(new TestBinaryFileCheck());
    SensorContextTester context = sensorContext(binaryFileCheck);
    var sensor = sensor(binaryFileCheck);

    analyse(sensor, context,
      inputFile(Path.of("a.jks"), SENSITIVE_BIDI_CHARS));

    var wantedInitialization = 0;

    if (!isPublicSensor()) {
      wantedInitialization = 1;
    }

    verify(binaryFileCheck, times(wantedInitialization)).initialize(any(), any());
  }

  @Test
  void shouldAnalyzeAllNonBinaryFilesInSonarlintContext() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    context.setRuntime(SONARLINT_RUNTIME);
    analyse(sensor(check), context,
      inputFile(Path.of("a.txt"), "{}"),
      inputFile(Path.of("b.txt"), "{}"));
    assertThat(context.allIssues()).hasSize(2);
    assertCorrectLogsForTextAndSecretsAnalysis(2, false);
  }

  @Test
  void shouldAnalyzeOnlyLanguageAssignedFilesWhenInclusionsIsDeactivated() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    context.settings().setProperty("sonar.text.inclusions.activate", "false");
    analyse(sensor(check), context,
      inputFile(Path.of("a.txt"), "{}", "secrets"),
      inputFile(Path.of("b.txt"), "{}", "secrets"),
      hiddenInputFile(Path.of("c.txt"), "{}", "secrets"),
      hiddenInputFile(Path.of("d.txt"), "{}"));
    assertThat(context.allIssues()).hasSize(2);
    assertCorrectLogsForTextAndSecretsAnalysis(2,
      "Retrieving only language associated files, \"sonar.text.inclusions.activate\" property is deactivated");
  }

  @Test
  void shouldAnalyzeOnlyLanguageAssignedFilesWhenGitIsUnavailable() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    var sensorSpy = spy(sensor(check));
    var gitService = mock(GitService.class);
    when(gitService.retrieveDirtyFileNames()).thenReturn(new GitService.DirtyFileNamesResult(false, Set.of()));
    when(sensorSpy.createGitService(any())).thenReturn(gitService);
    var fileWithLanguage = inputFile(Path.of("a.txt"), "{}", "secrets");
    analyse(sensorSpy, context,
      fileWithLanguage,
      inputFile(Path.of("b.txt"), "{}"),
      hiddenInputFile(Path.of("c.txt"), "{}", "secrets"),
      hiddenInputFile(Path.of("d.txt"), "{}"));

    assertThatIssuesRaisedOnFiles(context.allIssues(), fileWithLanguage);
    assertCorrectLogsForTextAndSecretsAnalysis(1,
      "Retrieving only language associated files, make sure to run the analysis " +
        "inside a git repository to make use of inclusions specified via \"sonar.text.inclusions\"");
  }

  @Test
  void shouldAnalyzeAllTrackedHiddenFiles() {
    Check binaryFileCheck = new TestBinaryFileCheck();
    Check reportIssueAtLineOneCheck = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(binaryFileCheck, reportIssueAtLineOneCheck);

    var sensor = spy(sensor(binaryFileCheck, reportIssueAtLineOneCheck));
    var gitService = mock(GitService.class);
    when(gitService.retrieveDirtyFileNames())
      .thenReturn(new GitService.DirtyFileNamesResult(true, Set.of(".untracked", ".hidden" + File.separator + "untracked.jks", ".untrackedSecrets")));
    when(sensor.createGitService(any())).thenReturn(gitService);

    var hiddenFile = hiddenInputFile(Path.of(".a"), "{}");
    var hiddenDirectoryFile = hiddenInputFile(Path.of(".hidden", "b.txt"), "{}");
    var untrackedHiddenFile = hiddenInputFile(Path.of(".untracked"), "{}");
    var untrackedHiddenFileWithLanguage = hiddenInputFile(Path.of(".untrackedSecrets"), "{}", "secrets");
    var hiddenBinaryFile = hiddenInputFile(Path.of(".keystore"), SENSITIVE_BIDI_CHARS);
    var untrackedHiddenBinaryFile = hiddenInputFile(Path.of(".hidden", "untracked.jks"), SENSITIVE_BIDI_CHARS);

    analyse(sensor, context, hiddenFile, untrackedHiddenFile, hiddenDirectoryFile, untrackedHiddenFileWithLanguage, hiddenBinaryFile, untrackedHiddenBinaryFile);

    if (isPublicSensor()) {
      assertThatIssuesRaisedOnFiles(context.allIssues(), hiddenFile, hiddenDirectoryFile);
    } else {
      // Binary files are analyzed based on extensions and do not have the file inclusions logic
      // As long as the hidden keystore file is picked up by the sensor, it will be analyzed by the binary analyzer
      // So ".hidden/untracked.jks" is analyzed
      assertThatIssuesRaisedOnFiles(context.allIssues(), hiddenFile, hiddenDirectoryFile, hiddenBinaryFile, untrackedHiddenBinaryFile);
    }

    assertThat(logTester.logs()).contains("The file '.keystore' contains binary data and will not be included in the text and secrets analysis.");
    assertCorrectLogsForTextAndSecretsAnalysis(3);
  }

  @Test
  void shouldNotAnalyzeTrackedHiddenBinaryFilesInTextAndSecretsAnalysis() {
    Check reportIssueAtLineOneCheck = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(reportIssueAtLineOneCheck);

    var sensor = spy(sensor(reportIssueAtLineOneCheck));
    var gitService = mock(GitService.class);
    when(gitService.retrieveDirtyFileNames())
      .thenReturn(new GitService.DirtyFileNamesResult(true, Set.of()));
    when(sensor.createGitService(any())).thenReturn(gitService);

    var hiddenBinaryFile = hiddenInputFile(Path.of(".keystore"), SENSITIVE_BIDI_CHARS);

    analyse(sensor, context, hiddenBinaryFile);

    assertThat(asString(context.allIssues())).isEmpty();
    assertCorrectLogsForTextAndSecretsAnalysis(0);
  }

  @Test
  void shouldNotAnalyzeTrackedHiddenFilesWhenRuntimeDoesNotSupportIt() {
    Check binaryFileCheck = new TestBinaryFileCheck();
    Check reportIssueAtLineOneCheck = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(binaryFileCheck, reportIssueAtLineOneCheck);
    context.setRuntime(SONARQUBE_RUNTIME_WITHOUT_HIDDEN_FILES_SUPPORT);

    var sensor = spy(sensor(binaryFileCheck, reportIssueAtLineOneCheck));
    var gitService = mock(GitService.class);
    when(gitService.retrieveDirtyFileNames())
      .thenReturn(new GitService.DirtyFileNamesResult(true, Set.of()));
    when(sensor.createGitService(any())).thenReturn(gitService);

    var hiddenNonIncludedFile = hiddenInputFile(Path.of(".a"), "{}");
    var hiddenNonIncludedDirectoryFile = hiddenInputFile(Path.of(".hidden", "a.random"), "{}");
    var hiddenNonIncludedFileWithLanguage = hiddenInputFile(Path.of(".hidden", "b.random"), "{}", "secrets");
    var hiddenNonIncludedBinaryFile = hiddenInputFile(Path.of(".random"), SENSITIVE_BIDI_CHARS);
    var hiddenIncludedFile = hiddenInputFile(Path.of(".hidden", "a.txt"), "{}");
    var hiddenBinaryKeystore = hiddenInputFile(Path.of(".keystore"), SENSITIVE_BIDI_CHARS);

    analyse(sensor, context, hiddenNonIncludedFile, hiddenNonIncludedDirectoryFile, hiddenNonIncludedFileWithLanguage,
      hiddenNonIncludedBinaryFile, hiddenIncludedFile, hiddenBinaryKeystore);

    // When runtime does not support hidden files, hidden files are analyzed as regular files.
    // In reality, these hidden files would not get picked up by the scanner at all, so they would not be analyzed.
    if (isPublicSensor()) {
      // Keystores are not analyzed in public edition
      assertThatIssuesRaisedOnFiles(context.allIssues(), hiddenNonIncludedFileWithLanguage, hiddenIncludedFile);
    } else {
      assertThatIssuesRaisedOnFiles(context.allIssues(), hiddenNonIncludedFileWithLanguage, hiddenIncludedFile, hiddenBinaryKeystore);
    }

    verify(hiddenNonIncludedFile, never()).isHidden();
    verify(hiddenNonIncludedDirectoryFile, never()).isHidden();
    verify(hiddenNonIncludedFileWithLanguage, never()).isHidden();
    verify(hiddenNonIncludedBinaryFile, never()).isHidden();
    verify(hiddenIncludedFile, never()).isHidden();
    verify(hiddenBinaryKeystore, never()).isHidden();
  }

  @Test
  void shouldNotAnalyzeGitInternalFiles() {
    var reportIssueAtLineOneCheck = new ReportIssueAtLineOneCheck();
    var context = sensorContext(reportIssueAtLineOneCheck);

    var sensor = spy(sensor(reportIssueAtLineOneCheck));
    var gitService = mock(GitService.class);
    when(gitService.retrieveDirtyFileNames()).thenReturn(new GitService.DirtyFileNamesResult(true, Collections.emptySet()));
    when(sensor.createGitService(any())).thenReturn(gitService);

    var regularFile = inputFile(Path.of("a.txt"), "{}");
    var regularFileInGitLookingDirectory = inputFile(Path.of("workspace", ".github", "b.txt"), "{}");
    var gitInternalFile = hiddenInputFile(Path.of(".git", "config"), "{}");
    var gitNestedInternalFile = hiddenInputFile(Path.of("workspace", ".git", "config"), "{}");

    analyse(sensor, context, regularFile, regularFileInGitLookingDirectory, gitInternalFile, gitNestedInternalFile);

    assertThatIssuesRaisedOnFiles(context.allIssues(), regularFile, regularFileInGitLookingDirectory);
    assertCorrectLogsForTextAndSecretsAnalysis(2);
  }

  @Test
  void shouldSendTelemetryWhenRuntimeSupportsIt() {
    var check = new ReportIssueAtLineOneCheck();
    var binaryCheck = new TestBinaryFileCheck();
    var context = spy(sensorContext(check, binaryCheck));
    var sensor = sensor(check, binaryCheck);

    analyse(sensor, context,
      inputFile(Path.of("a.txt"), "{}", "secrets"),
      inputFile(Path.of("android.keystore"), SENSITIVE_BIDI_CHARS),
      inputFile(Path.of("a.bc"), "{}"),
      hiddenInputFile(Path.of(".env"), "{}", "secrets"),
      hiddenInputFile(Path.of(".keystore"), SENSITIVE_BIDI_CHARS));

    var analysisTimeMeasureKey = TelemetryReporter.KEY_PREFIX + "sensor_time_ms_" + sensor.getEditionName().toLowerCase(Locale.ROOT);
    var fileMeasureKey = TelemetryReporter.KEY_PREFIX + Analyzer.ANALYZED_FILES_MEASURE_KEY;
    var hiddenFileMeasureKey = TelemetryReporter.KEY_PREFIX + Analyzer.ANALYZED_HIDDEN_FILES_MEASURE_KEY;
    var allTrackedTextFilesMeasureKey = TelemetryReporter.KEY_PREFIX + TelemetryReporter.ALL_TRACKED_TEXT_FILES_MEASURE_KEY;
    var expectedFilesCount = isPublicSensor() ? "2" : "4";
    var expectedHiddenFilesCount = isPublicSensor() ? "1" : "2";
    verify(context).addTelemetryProperty(eq(analysisTimeMeasureKey), argThat(value -> Integer.parseInt(value) > 0));
    verify(context).addTelemetryProperty(fileMeasureKey, expectedFilesCount);
    verify(context).addTelemetryProperty(hiddenFileMeasureKey, expectedHiddenFilesCount);
    verify(context).addTelemetryProperty(allTrackedTextFilesMeasureKey, "3");
  }

  @Test
  void shouldSendFileTelemetryWhenRuntimeSupportsItAndThereIsNoHiddenFile() {
    var check = new ReportIssueAtLineOneCheck();
    var binaryCheck = new TestBinaryFileCheck();
    var context = spy(sensorContext(check, binaryCheck));
    var sensor = sensor(check, binaryCheck);

    analyse(sensor, context, inputFile(Path.of("a.txt"), "{}", "secrets"));

    var fileMeasureKey = TelemetryReporter.KEY_PREFIX + Analyzer.ANALYZED_FILES_MEASURE_KEY;
    var hiddenFileMeasureKey = TelemetryReporter.KEY_PREFIX + Analyzer.ANALYZED_HIDDEN_FILES_MEASURE_KEY;
    verify(context).addTelemetryProperty(fileMeasureKey, "1");
    verify(context).addTelemetryProperty(hiddenFileMeasureKey, "0");
  }

  @Test
  void shouldNotSendTelemetryWhenRuntimeDoesNotSupportTelemetry() {
    var check = new ReportIssueAtLineOneCheck();
    var binaryCheck = new TestBinaryFileCheck();
    var context = spy(sensorContext(check, binaryCheck));
    context.setRuntime(SONARQUBE_RUNTIME_WITHOUT_TELEMETRY_SUPPORT);
    var sensor = sensor(check, binaryCheck);

    var hiddenFile = hiddenInputFile(Path.of(".env"), "{}", "secrets");
    var hiddenBinaryFile = hiddenInputFile(Path.of(".keystore"), SENSITIVE_BIDI_CHARS);
    analyse(sensor, context,
      inputFile(Path.of("a.txt"), "{}", "secrets"),
      hiddenFile,
      hiddenBinaryFile);

    verify(context, never()).addTelemetryProperty(any(), any());
  }

  @Test
  void shouldOnlySendRegularFileTelemetryWhenRuntimeDoesNotSupportHiddenFiles() {
    var check = new ReportIssueAtLineOneCheck();
    var binaryCheck = new TestBinaryFileCheck();
    var context = spy(sensorContext(check, binaryCheck));
    context.setRuntime(SONARQUBE_RUNTIME_WITHOUT_HIDDEN_FILES_SUPPORT);
    var sensor = sensor(check, binaryCheck);

    var hiddenFile = hiddenInputFile(Path.of(".env"), "{}", "secrets");
    var hiddenBinaryFile = hiddenInputFile(Path.of(".keystore"), SENSITIVE_BIDI_CHARS);
    analyse(sensor, context,
      inputFile(Path.of("a.txt"), "{}", "secrets"),
      hiddenFile,
      hiddenBinaryFile);

    var fileMeasure = TelemetryReporter.KEY_PREFIX + Analyzer.ANALYZED_FILES_MEASURE_KEY;
    var hiddenFileMeasure = TelemetryReporter.KEY_PREFIX + Analyzer.ANALYZED_HIDDEN_FILES_MEASURE_KEY;
    verify(hiddenFile, never()).isHidden();
    verify(hiddenBinaryFile, never()).isHidden();
    verify(context, never()).addTelemetryProperty(eq(hiddenFileMeasure), any());

    var expectedFilesCount = isPublicSensor() ? "2" : "3";
    verify(context).addTelemetryProperty(fileMeasure, expectedFilesCount);
  }

  @Test
  void shouldReportZeroTrackedTextFilesWhenGitStatusIsUnsuccessful() {
    var check = new ReportIssueAtLineOneCheck();
    var context = spy(sensorContext(check));
    var sensor = spy(sensor(check));
    var gitService = mock(GitService.class);
    when(gitService.retrieveDirtyFileNames()).thenReturn(new GitService.DirtyFileNamesResult(false, Set.of()));
    when(sensor.createGitService(any())).thenReturn(gitService);

    analyse(sensor, context,
      inputFile(Path.of("a.txt"), "{}", "secrets"),
      inputFile(Path.of("b.txt"), "{}"),
      hiddenInputFile(Path.of("c.txt"), "{}", "secrets"),
      hiddenInputFile(Path.of("d.txt"), "{}"));

    verify(context).addTelemetryProperty(TelemetryReporter.KEY_PREFIX + TelemetryReporter.ALL_TRACKED_TEXT_FILES_MEASURE_KEY, "0");
  }

  @Test
  void shouldSendCIVendorTelemetryWhenCIVendorFilesArePresent() {
    var check = new ReportIssueAtLineOneCheck();
    var binaryCheck = new TestBinaryFileCheck();
    var context = spy(sensorContext(check, binaryCheck));
    var sensor = sensor(check, binaryCheck);

    var analyzedFile = inputFile(Path.of("a.txt"), "{}", "secrets");

    var vendorKeys = Stream.concat(CiVendorFilesTelemetry.CI_VENDOR_TO_REL_FILE_PATHS.keySet().stream(),
      CiVendorFilesTelemetry.CI_VENDOR_TO_GLOB_PATTERNS.keySet().stream()).toList();
    var relFiles = CiVendorFilesTelemetry.CI_VENDOR_TO_REL_FILE_PATHS.values().stream()
      .map(p -> inputFile(Path.of(p.iterator().next()), "{}"));
    var globFiles = CiVendorFilesTelemetry.CI_VENDOR_TO_GLOB_PATTERNS.values().stream()
      .map(p -> {
        var name = p.iterator().next().substring("**/".length());
        return inputFile(Path.of("sub", name.startsWith("*") ? "main" + name.substring(1) : name), "{}");
      });
    var inputFiles = Stream.of(Stream.of(analyzedFile), relFiles, globFiles).flatMap(s -> s).toArray(InputFile[]::new);

    analyse(sensor, context, inputFiles);

    for (String vendorKey : vendorKeys) {
      var telemetryKey = TelemetryReporter.KEY_PREFIX + "civendor_" + vendorKey;
      verify(context).addTelemetryProperty(telemetryKey, "1");
    }
  }

  @Test
  void shouldNotSendCIVendorTelemetryWhenCIVendorFilesAreNotPresent() {
    var check = new ReportIssueAtLineOneCheck();
    var binaryCheck = new TestBinaryFileCheck();
    var context = spy(sensorContext(check, binaryCheck));
    var sensor = sensor(check, binaryCheck);

    var vendorKeys = Stream.concat(CiVendorFilesTelemetry.CI_VENDOR_TO_REL_FILE_PATHS.keySet().stream(),
      CiVendorFilesTelemetry.CI_VENDOR_TO_GLOB_PATTERNS.keySet().stream()).toList();

    var analyzedFile = inputFile(Path.of("a.txt"), "{}", "secrets");
    analyse(sensor, context, analyzedFile);

    for (String vendorKey : vendorKeys) {
      var telemetryKey = TelemetryReporter.KEY_PREFIX + "civendor_" + vendorKey;
      verify(context).addTelemetryProperty(telemetryKey, "0");
    }
  }

  @ParameterizedTest
  @MethodSource("provideUserExcludedSuffixesData")
  void shouldReportCleanedExcludedUserSuffixes(String suffixes, String result) {
    var context = spy(testUtils().defaultSensorContext());
    context.settings().setProperty("sonar.secrets.excluded.file.suffixes", suffixes);
    Check check = new ReportIssueAtLineOneCheck();
    var sensor = sensor(check);

    sensor.execute(context);

    assertThat(context.getTelemetryProperties()).containsEntry("text.secrets.excluded.user.suffix", result);
    verify(context).addTelemetryProperty("text.secrets.excluded.user.suffix", result);
  }

  static Stream<Arguments> provideUserExcludedSuffixesData() {
    return Stream.of(
      Arguments.of(".adoc", "[\".adoc\"]"),
      Arguments.of("a,b", "[\"a\", \"b\"]"),
      Arguments.of("a,b,b", "[\"a\", \"b\"]"),
      Arguments.of("a,.b, ,", "[\"a\", \".b\"]"));
  }

  @ParameterizedTest
  @MethodSource("provideDeprecatedUserExcludedSuffixesData")
  void shouldReportCleanedDeprecatedExcludedUserSuffixes(String suffixes, String result) {
    var context = spy(testUtils().defaultSensorContext());
    context.settings().setProperty("sonar.text.excluded.file.suffixes", suffixes);
    Check check = new ReportIssueAtLineOneCheck();
    var sensor = sensor(check);

    sensor.execute(context);

    assertThat(context.getTelemetryProperties()).containsEntry("text.excluded.user.suffix", result);
    verify(context).addTelemetryProperty("text.excluded.user.suffix", result);
  }

  static Stream<Arguments> provideDeprecatedUserExcludedSuffixesData() {
    return Stream.of(
      Arguments.of("dll,exe,zip", "[\"dll\", \"exe\", \"zip\"]"),
      Arguments.of("dll,exe,dll,zip,dll", "[\"dll\", \"exe\", \"zip\"]"),
      Arguments.of("dll,exe,dll,zip,dll", "[\"dll\", \"exe\", \"zip\"]"),
      Arguments.of("dll,exe,dll, zip ,dll, ,", "[\"dll\", \"exe\", \"zip\"]"),
      Arguments.of("dll,$e$$$xe$$,dll, zip ,dll, ,", "[\"dll\", \"exe\", \"zip\"]"),
      Arguments.of("dll,$$$$$$$,$e$$$xe$$,dll, zip ,dll, ,", "[\"dll\", \"exe\", \"zip\"]"),
      Arguments.of("dll,$,,$e$$$xe$$,dll, zip ,dll, ,", "[\"dll\", \"exe\", \"zip\"]"));
  }

  @Test
  void shouldNotReportUserExcludedSuffixesWhenDefaultValue() {
    var context = spy(SensorContextTester.create(Path.of(".")).setRuntime(SONARQUBE_RUNTIME));
    context.settings().setProperty(TextAndSecretsPredicates.EXCLUDED_FILE_SUFFIXES_KEY, TextAndSecretsPredicates.EXCLUDED_FILE_SUFFIXES_DEFAULT_VALUE);
    Check check = new ReportIssueAtLineOneCheck();
    var sensor = sensor(check);

    sensor.execute(context);

    assertThat(context.getTelemetryProperties()).doesNotContainKey("text.secrets.excluded.user.suffix");
    verify(context, never()).addTelemetryProperty(eq("text.secrets.excluded.user.suffix"), any());
  }

  @Test
  void shouldNotReportDeprecatedUserExcludedSuffixesWhenEmpty() {
    var context = spy(SensorContextTester.create(Path.of(".")).setRuntime(SONARQUBE_RUNTIME));
    context.settings().setProperty(TextAndSecretsPredicates.DEPRECATED_EXCLUDED_BINARY_FILE_SUFFIXES_KEY, "");
    Check check = new ReportIssueAtLineOneCheck();
    var sensor = sensor(check);

    sensor.execute(context);

    assertThat(context.getTelemetryProperties()).doesNotContainKey("text.excluded.user.suffix");
    verify(context, never()).addTelemetryProperty(eq("text.excluded.user.suffix"), any());
  }

  @ParameterizedTest
  @CsvSource(value = {
    "text.excluded.user.suffix",
    "text.secrets.excluded.user.suffix"
  })
  void shouldNotReportUserExcludedSuffixesNotProvided(String telemetryKey) {
    var context = spy(SensorContextTester.create(Path.of(".")).setRuntime(SONARQUBE_RUNTIME));
    Check check = new ReportIssueAtLineOneCheck();
    var sensor = sensor(check);

    sensor.execute(context);

    assertThat(context.getTelemetryProperties()).doesNotContainKey(telemetryKey);
    verify(context, never()).addTelemetryProperty(eq(telemetryKey), any());
  }

  @ParameterizedTest
  @CsvSource({
    "false, false, false",
    "true,  false, false",
    "false, true,  false",
    "true,  true,  false",
    "false, false, true",
    "true,  false, true",
    "false, true,  true",
    "true,  true,  true"
  })
  void shouldReportDisabledFilters(boolean disableEntropy, boolean disableTestFileDetection, boolean disableKnownFakeSecretFilter) {
    var context = testUtils().defaultSensorContext();
    if (disableEntropy) {
      context.settings().setProperty(DISABLE_ENTROPY_FILTER_KEY, "true");
    }
    if (disableTestFileDetection) {
      context.settings().setProperty(DISABLE_TEST_FILE_DETECTION_KEY, "true");
    }
    if (disableKnownFakeSecretFilter) {
      context.settings().setProperty(DISABLE_KNOWN_FAKE_SECRET_FILTER_KEY, "true");
    }
    sensor(new ReportIssueAtLineOneCheck()).execute(context);

    assertThat(context.getTelemetryProperties())
      .containsEntry(DISABLE_ENTROPY_FILTER_TELEMETRY_KEY, disableEntropy ? "1" : "0")
      .containsEntry(DISABLE_TEST_FILE_DETECTION_TELEMETRY_KEY, disableTestFileDetection ? "1" : "0")
      .containsEntry(DISABLE_KNOWN_FAKE_SECRET_FILTER_TELEMETRY_KEY, disableKnownFakeSecretFilter ? "1" : "0");
  }

  @ParameterizedTest
  @CsvSource({"S2068, true", "S2068, false", "S6418, true", "S6418, false"})
  void shouldRefreshLanguageRuleCoverageOnRepeatedIdeAnalyses(String ruleKey, boolean initiallyCovered) {
    if (isPublicSensor()) {
      return;
    }
    logTester.setLevel(Level.DEBUG);
    var sensor = sensor(genericCoverageContext(ruleKey, initiallyCovered));
    var content = """
      password = "V1Vu1kkTwGAQJqz0szrBqQ9LYg0K4rpi"
      token = "V1Vu1kkTwGAQJqz0szrBqQ9LYg0K4rpi"
      """;

    for (boolean covered : List.of(initiallyCovered, !initiallyCovered, initiallyCovered)) {
      var context = genericCoverageContext(ruleKey, covered);

      analyse(sensor, context, inputFile(Path.of("credentials.cs"), content, "cs"));

      assertThat(context.allIssues()).hasSize(covered ? 0 : 1);
    }
    assertThat(logTester.logs(Level.DEBUG)).filteredOn(message -> message.contains("trie construction")).hasSize(1);
  }

  private static SensorContextTester genericCoverageContext(String ruleKey, boolean covered) {
    var context = sensorContext("secrets:" + ruleKey).setRuntime(SONARLINT_RUNTIME);
    if (covered) {
      var builder = new ActiveRulesBuilder();
      builder.addRule(new NewActiveRule.Builder().setRuleKey(RuleKey.of("secrets", ruleKey)).build());
      builder.addRule(new NewActiveRule.Builder().setRuleKey(RuleKey.of("csharpsquid", ruleKey)).setLanguage("cs").build());
      context.setActiveRules(builder.build());
    }
    return context;
  }

  @Test
  void shouldRefreshLanguageRuleCoverageForEachAnalysis() {
    var context = testUtils().defaultSensorContext();
    var builder = new ActiveRulesBuilder();
    builder.addRule(new NewActiveRule.Builder().setRuleKey(RuleKey.of("csharpsquid", "S2068")).setLanguage("cs").build());
    context.setActiveRules(builder.build());
    var sensor = sensor(context);
    var firstConfiguration = sensor.createSpecificationConfiguration(context);
    assertThat(firstConfiguration.genericSecretRuleCoverage().isRuleActiveForLanguage("S2068", "cs")).isTrue();

    context.setActiveRules(new ActiveRulesBuilder().build());
    var secondConfiguration = sensor.createSpecificationConfiguration(context);

    assertThat(firstConfiguration.genericSecretRuleCoverage().isRuleActiveForLanguage("S2068", "cs")).isFalse();
    assertThat(secondConfiguration.genericSecretRuleCoverage().isRuleActiveForLanguage("S2068", "cs")).isFalse();
  }

  @Test
  void createSpecificationConfigurationShouldHaveEntropyFilterDisabledWhenPropertyIsTrue() {
    var context = testUtils().sonarqubeSensorContext();
    context.settings().setProperty(DISABLE_ENTROPY_FILTER_KEY, "true");

    assertThat(sensor(context).createSpecificationConfiguration(context).skippedFilters()).contains(SkippedFilter.ENTROPY_FILTER);
    assertThat(logTester.logs()).contains("The secret analysis will skip the following filters per user configuration: entropy");
  }

  @Test
  void createSpecificationConfigurationShouldNotDisableFilterByDefault() {
    var context = testUtils().sonarqubeSensorContext();

    assertThat(sensor(context).createSpecificationConfiguration(context).skippedFilters()).isEmpty();
    assertThat(logTester.logs()).noneMatch(log -> log.startsWith("The secret analysis will skip the following filters per user configuration"));
  }

  @Test
  void createSpecificationConfigurationShouldHaveTestFilesFilterSkippedWhenDisableTestFileDetectionIsTrue() {
    var context = testUtils().sonarqubeSensorContext();
    context.settings().setProperty(DISABLE_TEST_FILE_DETECTION_KEY, "true");

    assertThat(sensor(context).createSpecificationConfiguration(context).skippedFilters()).contains(SkippedFilter.TEST_FILES_FILTER);
    assertThat(logTester.logs()).contains("The secret analysis will skip the following filters per user configuration: automatic test file detection");
  }

  @Test
  void createSpecificationConfigurationShouldHaveTestFilesFilterSkippedWhenGenericTestFileHeuristicIsDisabled() {
    var context = testUtils().sonarqubeSensorContext();
    context.settings().setProperty(HEURISTIC_DISABLED_KEY, "true");

    assertThat(sensor(context).createSpecificationConfiguration(context).skippedFilters()).contains(SkippedFilter.TEST_FILES_FILTER);
    assertThat(logTester.logs()).contains("The secret analysis will skip the following filters per user configuration: automatic test file detection");
  }

  @Test
  void createSpecificationConfigurationShouldSkipBothFiltersWhenBothAreDisabledByConfiguration() {
    var context = testUtils().sonarqubeSensorContext();
    context.settings().setProperty(DISABLE_ENTROPY_FILTER_KEY, "true");
    context.settings().setProperty(DISABLE_TEST_FILE_DETECTION_KEY, "true");

    assertThat(sensor(context).createSpecificationConfiguration(context).skippedFilters()).containsExactlyInAnyOrder(SkippedFilter.ENTROPY_FILTER, SkippedFilter.TEST_FILES_FILTER);
    assertThat(logTester.logs()).contains("The secret analysis will skip the following filters per user configuration: entropy, automatic test file detection");
  }

  @Test
  void createSpecificationConfigurationShouldHaveKnownFakeSecretFilterSkippedWhenPropertyIsTrue() {
    var context = testUtils().sonarqubeSensorContext();
    context.settings().setProperty(DISABLE_KNOWN_FAKE_SECRET_FILTER_KEY, "true");

    assertThat(sensor(context).createSpecificationConfiguration(context).skippedFilters()).contains(SkippedFilter.KNOWN_FAKE_SECRET_FILTER);
    assertThat(logTester.logs()).contains("The secret analysis will skip the following filters per user configuration: known fake secrets");
  }

  @Test
  void createSpecificationConfigurationShouldSkipAllFiltersWhenAllAreDisabledByConfiguration() {
    var context = testUtils().sonarqubeSensorContext();
    context.settings().setProperty(DISABLE_ENTROPY_FILTER_KEY, "true");
    context.settings().setProperty(DISABLE_TEST_FILE_DETECTION_KEY, "true");
    context.settings().setProperty(DISABLE_KNOWN_FAKE_SECRET_FILTER_KEY, "true");

    assertThat(sensor(context).createSpecificationConfiguration(context).skippedFilters())
      .containsExactlyInAnyOrder(SkippedFilter.ENTROPY_FILTER, SkippedFilter.KNOWN_FAKE_SECRET_FILTER, SkippedFilter.TEST_FILES_FILTER);
    assertThat(logTester.logs()).contains("The secret analysis will skip the following filters per user configuration: entropy, known fake secrets, automatic test file detection");
  }

  @Test
  void createSpecificationConfigurationShouldSkipAllFiltersWhenDemoModeIsEnabled() {
    var context = testUtils().sonarqubeSensorContext();
    context.settings().setProperty(DEMO_MODE_KEY, "true");

    assertThat(sensor(context).createSpecificationConfiguration(context).skippedFilters())
      .containsExactlyInAnyOrder(SkippedFilter.ENTROPY_FILTER, SkippedFilter.KNOWN_FAKE_SECRET_FILTER, SkippedFilter.TEST_FILES_FILTER);
    assertThat(logTester.logs()).contains("The secret analysis will skip the following filters per user configuration: entropy, known fake secrets, automatic test file detection");
  }

  @Test
  void createSpecificationConfigurationShouldNotSkipFiltersWhenDemoModeIsExplicitlyDisabled() {
    var context = testUtils().sonarqubeSensorContext();
    context.settings().setProperty(DEMO_MODE_KEY, "false");

    assertThat(sensor(context).createSpecificationConfiguration(context).skippedFilters()).isEmpty();
  }

  @Test
  void shouldLogWarningWhenDemoModeIsEnabled() {
    var context = testUtils().defaultSensorContext();
    context.settings().setProperty(DEMO_MODE_KEY, "true");

    sensor(new ReportIssueAtLineOneCheck()).execute(context);

    assertThat(logTester.logs(Level.WARN)).anyMatch(log -> log.contains("Demo mode is enabled through the property \"sonar.secrets.demoMode\"")
      && log.contains("as if \"sonar.text.analyzeAllFiles\" was enabled")
      && log.contains("ignore \"sonar.secrets.excluded.file.suffixes\""));
  }

  @Test
  void shouldNotStartTheWarningWithAnEmptyLineWhenDemoModeIsEnabled() {
    var context = testUtils().defaultSensorContext();
    context.settings().setProperty(DEMO_MODE_KEY, "true");

    sensor(new ReportIssueAtLineOneCheck()).execute(context);

    assertThat(logTester.logs(Level.WARN))
      .filteredOn(log -> log.contains("Demo mode is enabled"))
      .allSatisfy(log -> assertThat(log).startsWith("Demo mode is enabled").doesNotEndWith("\n"));
  }

  @Test
  void shouldAnalyzeAllFilesWhenDemoModeIsEnabled() {
    var context = testUtils().defaultSensorContext();
    context.settings().setProperty(DEMO_MODE_KEY, "true");

    sensor(new ReportIssueAtLineOneCheck()).execute(context);

    // Demo mode implies "sonar.text.analyzeAllFiles", so the predicate pipeline short-circuits to "non-binary only"
    // without the user having to set a second property.
    assertThat(logTester.logs()).contains("Retrieving all except binary files");
  }

  @Test
  void shouldNotAnalyzeAllFilesWhenDemoModeIsDisabled() {
    var context = testUtils().defaultSensorContext();

    sensor(new ReportIssueAtLineOneCheck()).execute(context);

    assertThat(logTester.logs()).doesNotContain("Retrieving all except binary files");
  }

  @Test
  void shouldNotLogDemoModeWarningWhenDemoModeIsDisabled() {
    var context = testUtils().defaultSensorContext();

    sensor(new ReportIssueAtLineOneCheck()).execute(context);

    assertThat(logTester.logs()).noneMatch(log -> log.contains("Demo mode is enabled"));
  }

  @ParameterizedTest
  @CsvSource({
    "true, 1",
    "false, 0"
  })
  void shouldReportEveryFilterTelemetryMeasureAccordingToDemoMode(boolean demoMode, String expectedMeasure) {
    var context = testUtils().defaultSensorContext();
    context.settings().setProperty(DEMO_MODE_KEY, String.valueOf(demoMode));

    sensor(new ReportIssueAtLineOneCheck()).execute(context);

    assertThat(context.getTelemetryProperties())
      .containsEntry(DEMO_MODE_TELEMETRY_KEY, expectedMeasure)
      .containsEntry(DISABLE_ENTROPY_FILTER_TELEMETRY_KEY, expectedMeasure)
      .containsEntry(DISABLE_TEST_FILE_DETECTION_TELEMETRY_KEY, expectedMeasure)
      .containsEntry(DISABLE_KNOWN_FAKE_SECRET_FILTER_TELEMETRY_KEY, expectedMeasure);
  }

  @Test
  void shouldNotLogSummaryWhenAutomaticTestFileDetectionIsSkippedByDemoMode() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    context.settings().setProperty("sonar.text.analyzeAllFiles", true);
    context.settings().setProperty(DEMO_MODE_KEY, "true");

    analyse(sensor(check), context,
      inputFile(Path.of("test_one.txt"), "secret 1", null),
      inputFile(Path.of("src/Three.txt"), "secret 3", null));

    assertThat(logTester.logs()).noneMatch(log -> log.startsWith("Skipped ") && log.contains("automatic test file detection"));
  }

  @Test
  void shouldLogSummaryWhenAutomaticTestFileDetectionRejectsFiles() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    context.settings().setProperty("sonar.text.analyzeAllFiles", true);

    analyse(sensor(check), context,
      inputFile(Path.of("test_one.txt"), "secret 1", null),
      inputFile(Path.of("tests/two.txt"), "secret 2", null),
      inputFile(Path.of("src/Three.txt"), "secret 3", null));

    assertThat(logTester.logs()).contains("Skipped 2 file(s) in the secrets analysis due to automatic test file detection");
  }

  @Test
  void shouldNotLogSummaryWhenAutomaticTestFileDetectionIsActiveButRejectsNothing() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    context.settings().setProperty("sonar.text.analyzeAllFiles", true);

    analyse(sensor(check), context,
      inputFile(Path.of("src/Three.txt"), "secret 3", null));

    assertThat(logTester.logs()).noneMatch(log -> log.startsWith("Skipped ") && log.contains("automatic test file detection"));
  }

  @Test
  void shouldNotLogSummaryWhenAutomaticTestFileDetectionIsSkippedByDisableProperty() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    context.settings().setProperty("sonar.text.analyzeAllFiles", true);
    context.settings().setProperty(DISABLE_TEST_FILE_DETECTION_KEY, "true");

    analyse(sensor(check), context,
      inputFile(Path.of("test_one.txt"), "secret 1", null),
      inputFile(Path.of("src/Three.txt"), "secret 3", null));

    assertThat(logTester.logs()).noneMatch(log -> log.startsWith("Skipped ") && log.contains("automatic test file detection"));
  }

  @Test
  void shouldNotLogSummaryWhenSonarTestsIsSet() {
    Check check = new ReportIssueAtLineOneCheck();
    SensorContextTester context = sensorContext(check);
    context.settings().setProperty("sonar.text.analyzeAllFiles", true);
    context.settings().setProperty(SONAR_TESTS_KEY, "test");

    analyse(sensor(check), context,
      inputFile(Path.of("test_one.txt"), "secret 1", null));

    assertThat(logTester.logs()).noneMatch(log -> log.startsWith("Skipped ") && log.contains("automatic test file detection"));
  }

  @Rule(key = "FileIssue")
  public static class SpecCheck extends SpecificationBasedCheck {
    public void analyze(InputFileContext ctx) {
      ctx.reportIssueOnFile(getRuleKey(), "testIssue");
    }
  }

  @ParameterizedTest
  @CsvSource(value = {
    // rejected extensions
    "file.md, false",
    "file.adoc, false",
    "file.html, false",
    "file.example, false",
    "file.sample, false",
    "file.template, false",
    "file.dist, false",
    "file.mdx, false",
    ".env.dist, false",
    "foo.bar.md, false",

    // control file
    "foo.txt, true"
  })
  void shouldNotAnalyzeSpecCheckOnRejectedFiles(String fileName, boolean shouldRaiseSpecificationBasedIssue) {
    Check specCheck = new SpecCheck();
    InputFile inputFile = inputFile(Path.of(fileName), "");
    SensorContextTester context = testUtils().defaultSensorContext();
    context.settings().setProperty(TextAndSecretsPredicates.TEXT_INCLUSIONS_KEY, "**/" + fileName);
    analyse(sensor(specCheck), context, inputFile);

    Collection<Issue> issues = context.allIssues();
    if (shouldRaiseSpecificationBasedIssue) {
      assertThatIssuesRaisedOnFiles(issues, inputFile);
    } else {
      assertThat(issues).isEmpty();
    }

    assertCorrectLogsForTextAndSecretsAnalysis(1, false);
  }

  @ParameterizedTest
  @ValueSource(strings = {
    "file.md",
    "file.adoc",
    "file.html",
    "file.example",
    "file.sample",
    "file.template",
    "file.dist",
    "file.mdx",
    ".env.dist",
    "foo.bar.md"
  })
  void shouldAnalyzeSpecCheckOnFilesWithExcludedSuffixWhenDemoModeIsEnabled(String fileName) {
    Check specCheck = new SpecCheck();
    InputFile inputFile = inputFile(Path.of(fileName), "");
    SensorContextTester context = testUtils().defaultSensorContext();
    context.settings().setProperty(TextAndSecretsPredicates.TEXT_INCLUSIONS_KEY, "**/" + fileName);
    context.settings().setProperty(DEMO_MODE_KEY, "true");
    analyse(sensor(specCheck), context, inputFile);

    assertThatIssuesRaisedOnFiles(context.allIssues(), inputFile);
  }

  @Test
  void shouldAnalyzeSpecCheckOnUserConfiguredExcludedSuffixWhenDemoModeIsEnabled() {
    Check specCheck = new SpecCheck();
    InputFile inputFile = inputFile(Path.of("foo.custom"), "");
    SensorContextTester context = testUtils().defaultSensorContext();
    context.settings().setProperty(TextAndSecretsPredicates.TEXT_INCLUSIONS_KEY, "**/foo.custom");
    context.settings().setProperty(TextAndSecretsPredicates.EXCLUDED_FILE_SUFFIXES_KEY, ".custom");
    context.settings().setProperty(DEMO_MODE_KEY, "true");
    analyse(sensor(specCheck), context, inputFile);

    assertThatIssuesRaisedOnFiles(context.allIssues(), inputFile);
  }

  @Test
  void shouldStillRunTextCheckOnRejectedFileWhileSkippingSpecCheck() {
    Check textCheck = new ReportIssueAtLineOneCheck();
    Check specCheck = new SpecCheck();
    InputFile inputFile = inputFile(Path.of("readme.md"), "");
    SensorContextTester context = testUtils().defaultSensorContext();
    context.settings().setProperty(TextAndSecretsPredicates.TEXT_INCLUSIONS_KEY, "**/readme.md");
    analyse(sensor(textCheck, specCheck), context, inputFile);

    Collection<Issue> issues = context.allIssues();
    assertThat(issues)
      .extracting(issue -> issue.ruleKey().rule())
      .containsExactly("IssueAtLineOne");
  }

  @ParameterizedTest
  @CsvSource(value = {
    // configured suffix overrides the default list, so .md is no longer excluded but .custom now is
    ".custom, foo.custom, false",
    ".custom, foo.md, true",
    "CustomSuffix, fooCustomSuffix, false"
  })
  void shouldExcludeSpecCheckBasedOnUserConfiguredSuffix(String configuredSuffix, String fileName, boolean shouldRaiseIssue) {
    Check specCheck = new SpecCheck();
    InputFile inputFile = inputFile(Path.of(fileName), "");
    SensorContextTester context = testUtils().defaultSensorContext();
    context.settings().setProperty(TextAndSecretsPredicates.TEXT_INCLUSIONS_KEY, "**/" + fileName);
    context.settings().setProperty(TextAndSecretsPredicates.EXCLUDED_FILE_SUFFIXES_KEY, configuredSuffix);
    analyse(sensor(specCheck), context, inputFile);

    if (shouldRaiseIssue) {
      assertThatIssuesRaisedOnFiles(context.allIssues(), inputFile);
    } else {
      assertThat(context.allIssues()).isEmpty();
    }
  }

  @Test
  void shouldExcludeSpecCheckOnSuffixFromDeprecatedKeyAndLogWarning() {
    Check specCheck = new SpecCheck();
    InputFile inputFile = inputFile(Path.of("foo.legacy"), "");
    SensorContextTester context = testUtils().defaultSensorContext();
    context.settings().setProperty(TextAndSecretsPredicates.TEXT_INCLUSIONS_KEY, "**/foo.legacy");
    context.settings().setProperty(TextAndSecretsPredicates.DEPRECATED_EXCLUDED_BINARY_FILE_SUFFIXES_KEY, ".legacy");
    analyse(sensor(specCheck), context, inputFile);

    assertThat(context.allIssues()).isEmpty();
    assertThat(logTester.logs(Level.WARN))
      .anyMatch(log -> log.contains("\"sonar.text.excluded.file.suffixes\" is deprecated"));
  }

  @Test
  void rejectionLoggerDisabledByDefault() {
    var context = testUtils().sonarqubeSensorContext();

    var config = sensor(context).createSpecificationConfiguration(context);

    assertThat(config.rejectionLogger().isEnabled()).isFalse();
  }

  @Test
  void rejectionLoggerEnabledWhenPropertyIsTrue() {
    var context = testUtils().sonarqubeSensorContext();
    context.settings().setProperty(DEBUG_LOG_REJECTED_CANDIDATES_KEY, "true");
    context.settings().setProperty(DEBUG_LOG_REJECTED_CANDIDATES_LIMIT_KEY, "7");

    var config = sensor(context).createSpecificationConfiguration(context);

    assertThat(config.rejectionLogger().isEnabled()).isTrue();
    assertThat(logTester.logs()).anyMatch(log -> log.contains("Post-filter rejection logging is enabled")
      && log.contains("max 7 entries per variant per file"));
  }

  private static void assertThatIssuesRaisedOnFiles(Collection<Issue> issues, InputFile... expectedFilesWithIssues) {
    assertThat(issues).hasSize(expectedFilesWithIssues.length);
    assertThat(issues)
      .extracting(issue -> issue.primaryLocation().inputComponent())
      .containsExactlyInAnyOrder(expectedFilesWithIssues);
  }

  protected void assertCorrectLogsForTextAndSecretsAnalysis(int numberOfAnalyzedFiles, String... additionalLogs) {
    assertCorrectLogsForTextAndSecretsAnalysis(numberOfAnalyzedFiles, true, additionalLogs);
  }

  protected void assertCorrectLogsForTextAndSecretsAnalysis(int numberOfAnalyzedFiles, boolean withAutoTestDetection, String... additionalLogs) {
    List<String> logs = logTester.logs();

    assertThat(logs).contains(
      EXPECTED_PROCESSOR_LOG_LINE,
      DEFAULT_THREAD_USAGE_LOG_LINE);

    int numberOfMemoryLogs = 0;

    if (withAutoTestDetection) {
      assertThat(logs).contains(EXPECTED_SONAR_TEST_NOT_SET_LOG_LINE);
    }
    assertThat(logs).containsAll(Arrays.asList(additionalLogs));

    int lineAutoTest = withAutoTestDetection ? 1 : 0;
    if (numberOfAnalyzedFiles == 0) {
      assertThat(logs).hasSizeGreaterThanOrEqualTo(additionalLogs.length + numberOfMemoryLogs + lineAutoTest + 2);
    } else if (numberOfAnalyzedFiles == 1) {
      assertThat(logs).hasSizeGreaterThanOrEqualTo(additionalLogs.length + numberOfMemoryLogs + lineAutoTest + 6);
      assertThat(logs).contains(
        "1 source file to be analyzed for the text and secrets analysis",
        "1/1 source file has been analyzed for the text and secrets analysis");
    } else {
      assertThat(logs).hasSizeGreaterThanOrEqualTo(additionalLogs.length + numberOfMemoryLogs + lineAutoTest + 6);
      assertThat(logs).contains(
        numberOfAnalyzedFiles + " source files to be analyzed for the text and secrets analysis",
        numberOfAnalyzedFiles + "/" + numberOfAnalyzedFiles + " source files have been analyzed for the text and secrets analysis");
    }
  }

  private void analyseDirectory(Sensor sensor, SensorContextTester context, Path directory) throws IOException {
    try (Stream<Path> list = Files.list(directory)) {
      list.sorted().forEach(file -> context.fileSystem().add(inputFileFromPath(file)));
    }
    sensor.execute(context);
  }

  protected void analyse(Sensor sensor, SensorContextTester context, InputFile... inputFiles) {
    for (InputFile inputFile : inputFiles) {
      context.fileSystem().add(inputFile);
    }
    sensor.execute(context);
  }

  private boolean isPublicSensor() {
    return this.getClass().getName().startsWith("org");
  }

  private InputFile hiddenInputFile(Path path, @Nullable String content, @Nullable String language) {
    var inputFile = spy(inputFile(path, content, language));
    when(inputFile.isHidden()).thenReturn(true);
    return inputFile;
  }

  private InputFile hiddenInputFile(Path path, @Nullable String content) {
    return hiddenInputFile(path, content, null);
  }
}
