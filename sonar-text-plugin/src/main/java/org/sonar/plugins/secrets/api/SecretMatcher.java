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
package org.sonar.plugins.secrets.api;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.sonar.api.rule.RuleKey;
import org.sonar.plugins.common.InputFileContext;
import org.sonar.plugins.common.measures.DurationStatistics;
import org.sonar.plugins.secrets.api.filters.FilterOutcome;
import org.sonar.plugins.secrets.api.filters.PostFilter;
import org.sonar.plugins.secrets.api.filters.PostFilterFactory;
import org.sonar.plugins.secrets.api.filters.PreFilter;
import org.sonar.plugins.secrets.api.filters.PreFilterFactory;
import org.sonar.plugins.secrets.api.filters.RejectionLogContext;
import org.sonar.plugins.secrets.api.filters.SkippedFilter;
import org.sonar.plugins.secrets.configuration.model.Rule;
import org.sonar.plugins.secrets.configuration.model.Selectivity;
import org.sonar.plugins.secrets.configuration.model.matching.filter.NamedPostModule;

import static java.util.stream.Collectors.toMap;

/**
 * Checks if the file contains some secrets.
 */
public class SecretMatcher implements Matcher {

  private final RuleKey ruleKey;
  private final String ruleId;
  private final Selectivity ruleSelectivity;
  private final String ruleMessage;
  private final PatternMatcher patternMatcher;
  private final AuxiliaryPatternMatcher auxiliaryPatternMatcher;
  private final PreFilter preFilter;
  private final PostFilter postFilter;
  private final Map<String, PostFilter> postFilterByGroup;

  private final DurationStatistics durationStatistics;

  SecretMatcher(RuleKey ruleKey,
    String ruleId,
    String ruleMessage,
    Selectivity ruleSelectivity,
    SecretPatternMatchers patternMatchers,
    SecretFilters filters,
    DurationStatistics durationStatistics) {
    this.ruleKey = ruleKey;
    this.ruleId = ruleId;
    this.ruleSelectivity = ruleSelectivity;
    this.ruleMessage = ruleMessage;
    this.patternMatcher = patternMatchers.patternMatcher();
    this.auxiliaryPatternMatcher = patternMatchers.auxiliaryPatternMatcher();
    this.preFilter = filters.preFilter();
    this.postFilter = filters.postFilter();
    this.postFilterByGroup = filters.postFilterByGroup();
    this.durationStatistics = durationStatistics;
  }

  /**
   * Groups the primary and auxiliary matchers that together produce candidate secret matches.
   */
  record SecretPatternMatchers(PatternMatcher patternMatcher, AuxiliaryPatternMatcher auxiliaryPatternMatcher) {
  }

  /**
   * Groups the pre-filter, post-filter and per-group post-filters applied to a candidate match.
   */
  record SecretFilters(PreFilter preFilter, PostFilter postFilter, Map<String, PostFilter> postFilterByGroup) {
  }

  /**
   * Creates a new SecretMatcher from provided Rule
   *
   * @param ruleKey                    key the check reports issues under, for example {@code secrets:S6290}
   * @param rule                       rule to extract matcher logic from
   * @param durationStatistics         instance to collect performance statistics
   * @param specificationConfiguration configuration of specification
   * @param shouldExecuteContentPreFilters    whether content pre-filters should be executed or they have been executed earlier
   * @return a new SecretMatcher
   */
  public static SecretMatcher build(
    RuleKey ruleKey,
    Rule rule,
    DurationStatistics durationStatistics,
    SpecificationConfiguration specificationConfiguration,
    boolean shouldExecuteContentPreFilters) {
    var patternMatcher = PatternMatcher.build(rule.getDetection().getMatching());
    var preFilter = PreFilterFactory.createFilter(
      rule.getDetection().getPre(), rule.getSelectivity(), rule.getRspecKey(), specificationConfiguration, shouldExecuteContentPreFilters);
    var skippedFilters = specificationConfiguration.skippedFilters();
    var rejectionLogger = specificationConfiguration.rejectionLogger();
    var postFilter = PostFilterFactory.createFilter(rule.getDetection().getPost(), skippedFilters, rejectionLogger);
    var postFilterByGroup = Optional.ofNullable(rule.getDetection().getPost()).stream()
      .flatMap(it -> it.getGroups().stream())
      .collect(toMap(NamedPostModule::getName, namedPost -> PostFilterFactory.createFilter(namedPost, skippedFilters, rejectionLogger)));

    var auxiliaryMatcher = AuxiliaryPatternMatcherFactory.build(rule.getDetection().getMatching());
    var ruleMessage = specificationConfiguration.messageFormatter().format(rule.getMetadata());
    return new SecretMatcher(
      ruleKey,
      rule.getId(),
      ruleMessage,
      rule.getSelectivity(),
      new SecretPatternMatchers(patternMatcher, auxiliaryMatcher),
      new SecretFilters(preFilter, postFilter, postFilterByGroup),
      durationStatistics);
  }

  @Override
  public List<MatchResult> findIn(InputFileContext fileContext) {
    var preOutcome = durationStatistics.timed(
      getRuleId() + DurationStatistics.SUFFIX_PRE,
      () -> preFilter.apply(fileContext));
    if (!preOutcome.passed()) {
      return Collections.emptyList();
    }

    var content = fileContext.content();
    var secretsFilteredOnContext = durationStatistics.timed(
      getRuleId() + DurationStatistics.SUFFIX_MATCHER,
      () -> {
        List<CandidateMatch> candidateSecrets = patternMatcher.findMatches(content, getRuleId(), postFilterByGroup.keySet());
        return auxiliaryPatternMatcher.filter(candidateSecrets, fileContext, getRuleId());
      });

    return secretsFilteredOnContext.stream()
      .map(match -> {
        var outcome = durationStatistics.timed(
          getRuleId() + DurationStatistics.SUFFIX_POST,
          () -> preOutcome.combine(applyPostFilters(match, fileContext)));
        return new MatchResult(match, outcome);
      })
      .filter(accepted -> accepted.outcome().passed())
      .toList();
  }

  private FilterOutcome applyPostFilters(CandidateMatch match, InputFileContext fileContext) {
    var context = new RejectionLogContext(ruleKey.toString(), getRuleId(), fileContext, match.fileStartOffset());
    FilterOutcome outcome = postFilter.apply(match.text(), context);
    if (!outcome.passed()) {
      return outcome;
    }
    for (var entry : match.groups().entrySet()) {
      PostFilter groupFilter = postFilterByGroup.getOrDefault(entry.getKey(), PostFilter.ACCEPT_ALL);
      // Reuses the primary match's offset for group rejections as a diagnostic approximation; the actual group offset
      // may differ but the primary location is enough for a specifier to find the spot in their file.
      outcome = outcome.combine(groupFilter.apply(entry.getValue().text(), context));
    }
    return outcome;
  }

  public String getRuleId() {
    return ruleId;
  }

  /**
   * Returns the issue message for a specific filtered match. When any filter was skipped, the message is
   * amended with a suffix that combines a single {@link SkippedFilter#LOW_CONFIDENCE_PREFIX} with the
   * comma-separated names (from {@link SkippedFilter#filterName()}) of the skipped filters, so the finding is
   * surfaced as low-confidence.
   *
   * @param outcome the filter outcome for a candidate match
   * @return the issue message, potentially amended with a low-confidence suffix
   */
  public String getMessageForCandidate(FilterOutcome outcome) {
    return SkippedFilter.appendLowConfidenceSuffix(ruleMessage, outcome.skipped());
  }

  PostFilter getPostFilter() {
    return postFilter;
  }

  public Map<String, PostFilter> getPostFilterByGroup() {
    return postFilterByGroup;
  }

  AuxiliaryPatternMatcher getAuxiliaryPatternMatcher() {
    return auxiliaryPatternMatcher;
  }

  public Selectivity getRuleSelectivity() {
    return ruleSelectivity;
  }
}
