package jetbrains.buildServer.clouds.amazon.connector;

import com.intellij.openapi.diagnostic.Logger;

import com.intellij.openapi.util.io.StreamUtil;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;

import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import jetbrains.buildServer.agent.*;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsConnBuildFeatureParams;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCredentialsRefreshParams;
import jetbrains.buildServer.messages.DefaultMessagesInfo;
import jetbrains.buildServer.util.EventDispatcher;
import jetbrains.buildServer.util.FileUtil;
import jetbrains.buildServer.util.StringUtil;
import org.apache.logging.log4j.util.Strings;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.ParamUtil.getAwsProfileNameOrDefault;

public class AwsCredentialsHandler extends AgentLifeCycleAdapter {
  private static final Logger LOG = Logger.getInstance(AwsCredentialsHandler.class);
  public static final String AWS_CREDENTIALS_FILE_NAME = "aws.credentials";
  public static final String EMPTY_STRING = "";
  /** The answer of a refresh whose profiles are all duplicated names of the build-start file, which the refresh leaves as they are. */
  private static final byte[] NOTHING_TO_REFRESH = new byte[0];

  @NotNull
  private final AwsCredentialsRefreshClient myRefreshClient;

  private String myAwsProfileNames;
  private byte[] myCredentialsData;
  private File myCredentialsFile;
  private boolean myRefreshBeforeEachStep;
  private int myStartedSteps;
  private final Set<String> myWarnedDuplicatedProfiles = new HashSet<>();

  public AwsCredentialsHandler(@NotNull EventDispatcher<AgentLifeCycleListener> agentDispatcher,
                               @NotNull AwsCredentialsRefreshClient refreshClient) {
    myRefreshClient = refreshClient;
    agentDispatcher.addListener(this);
  }

  @Override
  public void buildStarted(@NotNull AgentRunningBuild runningBuild) {
    String encodedCredentials = runningBuild.getSharedConfigParameters()
                                            .get(AwsConnBuildFeatureParams.AWS_INTERNAL_ENCODED_CREDENTIALS_CONTENT);

    String awsAccessKeys = runningBuild.getSharedConfigParameters()
                                       .get(AwsConnBuildFeatureParams.INJECTED_AWS_ACCESS_KEYS);

    myAwsProfileNames = runningBuild.getSharedConfigParameters()
                                    .get(AwsConnBuildFeatureParams.AWS_PROFILE_NAME_PARAM);

    // Only the server's grant counts: the server resolved the build configuration parameter at build start, and the
    // refresh endpoint answers from that decision.
    myRefreshBeforeEachStep = "true".equals(runningBuild.getSharedConfigParameters().get(AwsCredentialsRefreshParams.REFRESH_GRANTED_PARAM));
    myStartedSteps = 0;
    myWarnedDuplicatedProfiles.clear();

    if (Strings.isBlank(encodedCredentials)) {
      return;
    }
    LOG.debug(String.format("Encoded AWS credentials were provided in build with id <%s>", runningBuild.getBuildId()));
    runningBuild.getBuildLogger().logMessage(
      DefaultMessagesInfo.createTextMessage(String.format("Found AWS Credentials with Access Key ID(s): %s and AWS Profile name(s): %s", awsAccessKeys, myAwsProfileNames)));

    try {
      myCredentialsData = Base64.getDecoder().decode(encodedCredentials);
      maskCredentialsSecrets(runningBuild, myCredentialsData);
    } catch (Exception e) {
      String msg = "Parsing of AWS credentials failed. Error: " + e.getMessage();
      LOG.warn(msg, e);
      runningBuild.getBuildLogger().warning(msg);
    } finally {
      runningBuild.addSharedConfigParameter(AwsConnBuildFeatureParams.AWS_INTERNAL_ENCODED_CREDENTIALS_CONTENT, EMPTY_STRING);
    }
  }

  private void maskCredentialsSecrets(@NotNull AgentRunningBuild runningBuild, @NotNull byte[] credentialsData) {
    try {
      final String textStream = StreamUtil.readText(new ByteArrayInputStream(credentialsData));
      final List<String> textByLines = Arrays.asList(textStream.split("\\r?\\n"));
      // Ignoring the profile name line prefix
      for (String line : textByLines) {
        if (line.contains(AwsConnBuildFeatureParams.AWS_SECRET_KEY_CONFIG_FILE_PARAM) || line.contains(AwsConnBuildFeatureParams.AWS_SESSION_TOKEN_CONFIG_FILE_PARAM)) {
          final String secretAccessKey = line.substring(line.indexOf("=") + 1);
          runningBuild.getPasswordReplacer().addPassword(secretAccessKey);
        }
      }
    } catch (IOException e) {
      LOG.warnAndDebugDetails("Failed to mask AWS credentials secrets", e);
    }
  }

  @Override
  public void beforeRunnerStart(@NotNull BuildRunnerContext runner) {
    final AgentRunningBuild build = runner.getBuild();
    final boolean hasBuildStartCredentials = myCredentialsData != null;
    // In executor mode every step runs in its own agent process, which receives the build-start parameters with the
    // credentials already removed. The profile names remain, so the process asks the server for the credentials.
    final boolean needsCredentialsFromServer = !hasBuildStartCredentials && myRefreshBeforeEachStep && StringUtil.isNotEmpty(myAwsProfileNames);
    if (!hasBuildStartCredentials && !needsCredentialsFromServer) {
      return;
    }

    byte[] credentialsData = myCredentialsData;
    boolean refreshed = false;
    boolean nothingToRefresh = false;
    if (myRefreshBeforeEachStep && (myStartedSteps > 0 || needsCredentialsFromServer)) {
      byte[] refreshedData = requestRefreshedCredentials(build);
      if (refreshedData == NOTHING_TO_REFRESH) {
        nothingToRefresh = true;
      } else if (refreshedData != null) {
        credentialsData = refreshedData;
        refreshed = true;
      }
    }
    myStartedSteps++;
    if (credentialsData == null) {
      // An executor runner process whose request failed. A file in the temp directory may be of another build, so the
      // step runs without AWS credentials, as the warning of the request says.
      return;
    }
    if (nothingToRefresh && myCredentialsFile != null && myCredentialsFile.isFile()) {
      configureRunner(runner, myCredentialsFile);
      return;
    }

    build.getBuildLogger().message("Creating a file with AWS Credentials...");
    File awsCredentialsFile;
    try {
      awsCredentialsFile = writeCredentialsFile(build, credentialsData);
      myCredentialsData = credentialsData;
      myCredentialsFile = awsCredentialsFile;
      if (refreshed) {
        build.getBuildLogger().message("Refreshed the AWS Credentials");
      }
      build.getBuildLogger().message("Created the AWS Credentials file");
    } catch (Exception e) {
      String msg = "Failed to create temporary file for AWS credentials, reason: " + e.getMessage();
      LOG.warn(msg, e);
      build.getBuildLogger().warning(msg);
      // The file of the previous step is complete, because the write replaces it only after it succeeds.
      awsCredentialsFile = myCredentialsFile;
      if (awsCredentialsFile == null || !awsCredentialsFile.isFile()) {
        return;
      }
      build.getBuildLogger().message("The step uses the AWS Credentials file of the previous step");
    }
    configureRunner(runner, awsCredentialsFile);
  }

  private void configureRunner(@NotNull BuildRunnerContext runner, @NotNull File awsCredentialsFile) {
    setAwsProfileNameEnvVarForSingleConnectionOnly(runner);

    runner.addEnvironmentVariable(
      AwsConnBuildFeatureParams.AWS_SHARED_CREDENTIALS_FILE_ENV,
      awsCredentialsFile.getAbsolutePath()
    );
    runner.getBuild().getBuildLogger().message(
      String.format("Added Environment Variable <%s> which points to the AWS Credentials file", AwsConnBuildFeatureParams.AWS_SHARED_CREDENTIALS_FILE_ENV));
  }

  /**
   * TW-98735 Requests a new session from the server, so a build longer than one session keeps working. A single step
   * longer than the session still fails: the file changes only between steps.
   *
   * @return the new credentials file content, {@link #NOTHING_TO_REFRESH}, or {@code null} when the refresh failed and the
   * step keeps the previous credentials
   */
  @Nullable
  private byte[] requestRefreshedCredentials(@NotNull AgentRunningBuild build) {
    try {
      String refreshed = new String(Base64.getDecoder().decode(myRefreshClient.requestEncodedCredentials(build)), StandardCharsets.UTF_8);
      String current = myCredentialsData == null ? "" : new String(myCredentialsData, StandardCharsets.UTF_8);
      Map<String, Map<String, String>> refreshedProfiles = parseProfiles(refreshed);
      validateRefreshedCredentials(parseProfiles(current), refreshedProfiles);
      Set<String> duplicated = duplicatedProfileNames(splitSections(current));
      warnAboutDuplicatedProfiles(build, duplicated, refreshedProfiles.keySet());
      if (duplicated.containsAll(refreshedProfiles.keySet())) {
        return NOTHING_TO_REFRESH;
      }
      byte[] credentialsData = mergeProfiles(current, refreshed).getBytes(StandardCharsets.UTF_8);
      maskCredentialsSecrets(build, credentialsData);
      return credentialsData;
    } catch (AwsCredentialsRefreshClient.NoCredentialsToRefreshException e) {
      // The refresh endpoint itself said that the build has no refresh, which holds for the rest of the build.
      myRefreshBeforeEachStep = false;
      String msg = "The server does not refresh the AWS Credentials of this build, the next steps use the current ones. Reason: " + e.getMessage();
      LOG.info(msg);
      build.getBuildLogger().message(msg);
      return null;
    } catch (Exception e) {
      String fallback = myCredentialsData == null ? "the step runs without AWS Credentials" : "the step uses the previous ones";
      String msg = "Failed to refresh the AWS Credentials, " + fallback + ". Reason: " + e.getMessage();
      LOG.warn(msg, e);
      build.getBuildLogger().warning(msg);
      return null;
    }
  }

  /**
   * Warns once per build about each profile that the server refreshed but that the current file has more than once.
   */
  private void warnAboutDuplicatedProfiles(@NotNull AgentRunningBuild build, @NotNull Set<String> duplicatedProfileNames, @NotNull Set<String> refreshedProfileNames) {
    for (String profile : duplicatedProfileNames) {
      if (refreshedProfileNames.contains(profile) && myWarnedDuplicatedProfiles.add(profile)) {
        String msg = "The AWS Credentials file of the build has profile <" + profile + "> more than once, so the refresh leaves those sections " +
                     "as the build started with them. Use a different profile name in the AWS Credentials build feature to refresh it";
        LOG.warn(msg);
        build.getBuildLogger().warning(msg);
      }
    }
  }

  /**
   * Requires at least one profile, each with a non-empty access key ID and secret access key, so a response that decodes
   * but is not such a credentials file keeps the previous credentials. A session token is optional: a connection with
   * static keys has none, also when the previous credentials were a session. A profile the build did not start with is
   * rejected. The message names the profile and the key, never a value.
   */
  static void validateRefreshedCredentials(@NotNull Map<String, Map<String, String>> currentProfiles,
                                           @NotNull Map<String, Map<String, String>> refreshedProfiles) throws IOException {
    if (refreshedProfiles.isEmpty()) {
      throw new IOException("The refreshed AWS Credentials have no profile");
    }
    for (Map.Entry<String, Map<String, String>> refreshed : refreshedProfiles.entrySet()) {
      String profile = refreshed.getKey();
      if (!currentProfiles.isEmpty() && !currentProfiles.containsKey(profile)) {
        throw new IOException("The refreshed AWS Credentials have profile <" + profile + ">, which the build did not start with");
      }
      for (String requiredKey : Arrays.asList(AwsConnBuildFeatureParams.AWS_ACCESS_KEY_CONFIG_FILE_PARAM, AwsConnBuildFeatureParams.AWS_SECRET_KEY_CONFIG_FILE_PARAM)) {
        if (Strings.isBlank(refreshed.getValue().get(requiredKey))) {
          throw new IOException("The refreshed AWS Credentials have no " + requiredKey + " in profile <" + profile + ">");
        }
      }
    }
  }

  /**
   * Replaces the profiles the server refreshed and keeps the other profiles of the current file. The server refreshes
   * the profiles of the AWS Credentials build features; other build-start processors, such as the Amazon Image Builder
   * runner, add profiles of their own to the same file.
   */
  @NotNull
  static String mergeProfiles(@NotNull String current, @NotNull String refreshed) {
    List<Map.Entry<String, String>> currentSections = splitSections(current);
    Set<String> duplicated = duplicatedProfileNames(currentSections);
    Map<String, String> refreshedSections = new LinkedHashMap<>();
    for (Map.Entry<String, String> section : splitSections(refreshed)) {
      refreshedSections.putIfAbsent(section.getKey(), section.getValue());
    }
    if (duplicated.isEmpty() && currentSections.stream().allMatch(section -> refreshedSections.containsKey(section.getKey()))) {
      return refreshed;
    }
    StringBuilder merged = new StringBuilder();
    for (Map.Entry<String, String> section : currentSections) {
      String name = section.getKey();
      appendSection(merged, duplicated.contains(name) ? section.getValue() : refreshedSections.getOrDefault(name, section.getValue()));
    }
    return merged.toString();
  }

  @NotNull
  private static Set<String> duplicatedProfileNames(@NotNull List<Map.Entry<String, String>> sections) {
    Set<String> seen = new HashSet<>();
    Set<String> duplicated = new LinkedHashSet<>();
    for (Map.Entry<String, String> section : sections) {
      if (!seen.add(section.getKey())) {
        duplicated.add(section.getKey());
      }
    }
    return duplicated;
  }

  private static void appendSection(@NotNull StringBuilder content, @NotNull String section) {
    if (content.length() > 0 && content.charAt(content.length() - 1) != '\n') {
      content.append('\n');
    }
    content.append(section);
  }

  /**
   * Splits a credentials file into its {@code [name]} sections in file order, each with its lines as they are in the
   * file. A name that the file has more than once gives one entry per section.
   */
  @NotNull
  private static List<Map.Entry<String, String>> splitSections(@NotNull String content) {
    List<Map.Entry<String, String>> sections = new ArrayList<>();
    String currentName = null;
    StringBuilder currentSection = null;
    for (String line : content.split("(?<=\n)")) {
      String name = sectionName(line);
      if (name != null) {
        if (currentSection != null) {
          sections.add(new AbstractMap.SimpleImmutableEntry<>(currentName, currentSection.toString()));
        }
        currentName = name;
        currentSection = new StringBuilder();
      }
      if (currentSection != null) {
        currentSection.append(line);
      }
    }
    if (currentSection != null) {
      sections.add(new AbstractMap.SimpleImmutableEntry<>(currentName, currentSection.toString()));
    }
    return sections;
  }

  /**
   * Reads the {@code [name]} sections of a credentials file with their {@code key=value} lines. A profile name may
   * contain any character but whitespace, a comma included.
   */
  @NotNull
  static Map<String, Map<String, String>> parseProfiles(@NotNull String content) {
    Map<String, Map<String, String>> profiles = new LinkedHashMap<>();
    Map<String, String> currentProfile = null;
    for (String line : content.split("\\r?\\n")) {
      String name = sectionName(line);
      String trimmed = line.trim();
      if (name != null) {
        currentProfile = profiles.computeIfAbsent(name, n -> new HashMap<>());
      } else if (currentProfile != null && trimmed.contains("=")) {
        int separator = trimmed.indexOf('=');
        currentProfile.put(trimmed.substring(0, separator).trim(), trimmed.substring(separator + 1).trim());
      }
    }
    return profiles;
  }

  @Nullable
  private static String sectionName(@NotNull String line) {
    String trimmed = line.trim();
    return trimmed.startsWith("[") && trimmed.endsWith("]") ? trimmed.substring(1, trimmed.length() - 1).trim() : null;
  }

  @Override
  public void buildFinished(@NotNull AgentRunningBuild build, @NotNull BuildFinishedStatus buildStatus) {
    myCredentialsData = null;
    myCredentialsFile = null;
    myAwsProfileNames = null;
    myRefreshBeforeEachStep = false;
    myStartedSteps = 0;
    myWarnedDuplicatedProfiles.clear();
  }

  /**
   * Writes the content next to the target and moves it over the target, so the file of the previous step stays
   * complete when the write fails.
   */
  @NotNull
  private static File writeCredentialsFile(@NotNull AgentBuildSettings build, @NotNull byte[] credentialsData) throws IOException {
    //NOTE: Agent temp will be cleaned by one of build stages.
    final File tempDirectory = build.getAgentTempDirectory();
    //This directory may not exist.
    tempDirectory.mkdirs();

    final File file = new File(tempDirectory, AWS_CREDENTIALS_FILE_NAME);
    final File partFile = File.createTempFile(AWS_CREDENTIALS_FILE_NAME, ".part", tempDirectory);
    try {
      try (FileOutputStream os = new FileOutputStream(partFile)) {
        os.write(credentialsData);
      }
      try {
        Files.move(partFile.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(partFile.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING);
      }
      return FileUtil.getCanonicalFile(file);
    } finally {
      FileUtil.delete(partFile);
    }
  }

  /**
   * TW-77603 If multiple AWS Connections are injected - user should manage the named profiles in scripts or etc, we should not enforce any env var for it
   */
  private void setAwsProfileNameEnvVarForSingleConnectionOnly(@NotNull BuildRunnerContext runner) {
    if (!myAwsProfileNames.contains(", ")) {
      runner.addEnvironmentVariable(
        AwsConnBuildFeatureParams.AWS_PROFILE_NAME_ENV,
        getAwsProfileNameOrDefault(myAwsProfileNames)
      );
    }
  }
}
