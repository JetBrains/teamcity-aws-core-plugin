package jetbrains.buildServer.clouds.amazon.connector;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import jetbrains.buildServer.agent.*;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsConnBuildFeatureParams;
import jetbrains.buildServer.util.EventDispatcher;
import jetbrains.buildServer.util.FileUtil;
import jetbrains.buildServer.util.PasswordReplacer;
import org.jetbrains.annotations.NotNull;
import org.testng.annotations.AfterMethod;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;

public class AwsCredentialsHandlerTest {
  private static final String START_CREDENTIALS = profile("default", "KEY_START", "SECRET_START", "TOKEN_START");
  private static final String REFRESHED_CREDENTIALS_1 = profile("default", "KEY_1", "SECRET_1", "TOKEN_1");
  private static final String REFRESHED_CREDENTIALS_2 = profile("default", "KEY_2", "SECRET_2", "TOKEN_2");

  private AwsCredentialsRefreshClient myRefreshClient;
  private AwsCredentialsHandler myHandler;
  private AgentRunningBuild myBuild;
  private BuildRunnerContext myRunner;
  private BuildProgressLogger myLogger;
  private PasswordReplacer myPasswordReplacer;
  private Map<String, String> mySharedConfigParameters;
  private File myTempDirectory;

  @BeforeMethod
  public void setUp() throws IOException {
    myRefreshClient = mock(AwsCredentialsRefreshClient.class);
    @SuppressWarnings("unchecked")
    EventDispatcher<AgentLifeCycleListener> dispatcher = mock(EventDispatcher.class);
    myHandler = new AwsCredentialsHandler(dispatcher, myRefreshClient);

    myTempDirectory = Files.createTempDirectory("aws-credentials-handler-test").toFile();
    mySharedConfigParameters = new HashMap<>();
    myLogger = mock(BuildProgressLogger.class);
    myPasswordReplacer = mock(PasswordReplacer.class);

    myBuild = mock(AgentRunningBuild.class);
    when(myBuild.getSharedConfigParameters()).thenReturn(mySharedConfigParameters);
    when(myBuild.getBuildLogger()).thenReturn(myLogger);
    when(myBuild.getPasswordReplacer()).thenReturn(myPasswordReplacer);
    when(myBuild.getAgentTempDirectory()).thenReturn(myTempDirectory);
    doAnswer(invocation -> mySharedConfigParameters.put(invocation.getArgument(0), invocation.getArgument(1)))
      .when(myBuild).addSharedConfigParameter(anyString(), anyString());

    myRunner = mock(BuildRunnerContext.class);
    when(myRunner.getBuild()).thenReturn(myBuild);
  }

  @AfterMethod
  public void tearDown() {
    FileUtil.delete(myTempDirectory);
  }

  @Test
  public void parameter_off_never_refreshes_and_writes_build_start_credentials_before_each_step() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");

    myHandler.buildStarted(myBuild);
    for (int step = 0; step < 3; step++) {
      myHandler.beforeRunnerStart(myRunner);
      assertEquals(credentialsFileContent(), START_CREDENTIALS);
    }

    verify(myRefreshClient, never()).requestEncodedCredentials(any());
  }

  @Test
  public void parameter_on_refreshes_before_every_step_after_the_first() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshParameter("true");
    when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(REFRESHED_CREDENTIALS_1), encode(REFRESHED_CREDENTIALS_2));

    myHandler.buildStarted(myBuild);

    myHandler.beforeRunnerStart(myRunner);
    verify(myRefreshClient, never()).requestEncodedCredentials(any());
    assertEquals(credentialsFileContent(), START_CREDENTIALS);

    myHandler.beforeRunnerStart(myRunner);
    assertEquals(credentialsFileContent(), REFRESHED_CREDENTIALS_1);

    myHandler.beforeRunnerStart(myRunner);
    assertEquals(credentialsFileContent(), REFRESHED_CREDENTIALS_2);

    verify(myRefreshClient, times(2)).requestEncodedCredentials(myBuild);
  }

  @Test
  public void parameter_value_is_case_insensitive() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshParameter("TRUE");
    when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(REFRESHED_CREDENTIALS_1));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    assertEquals(credentialsFileContent(), REFRESHED_CREDENTIALS_1);
  }

  @Test
  public void refreshed_secrets_are_masked() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshParameter("true");
    when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(REFRESHED_CREDENTIALS_1));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    verify(myPasswordReplacer).addPassword("SECRET_START");
    verify(myPasswordReplacer).addPassword("TOKEN_START");
    verify(myPasswordReplacer).addPassword("SECRET_1");
    verify(myPasswordReplacer).addPassword("TOKEN_1");
    verify(myPasswordReplacer, never()).addPassword("KEY_1");
  }

  @Test
  public void failed_refresh_keeps_previous_credentials_and_warns() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshParameter("true");
    when(myRefreshClient.requestEncodedCredentials(myBuild))
      .thenThrow(new IOException("The server answered the AWS credentials refresh request with HTTP 403 Forbidden"));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    assertEquals(credentialsFileContent(), START_CREDENTIALS);
    verify(myLogger, times(1)).warning(contains("HTTP 403"));
    verify(myBuild, never()).stopBuild(anyString());
  }

  @Test
  public void refresh_with_invalid_content_keeps_previous_credentials() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshParameter("true");
    when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn("not base64 !");

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    assertEquals(credentialsFileContent(), START_CREDENTIALS);
    verify(myLogger, times(1)).warning(contains("Failed to refresh the AWS Credentials"));
  }

  @Test
  public void single_profile_sets_aws_profile_env_var() {
    givenBuildStartCredentials(START_CREDENTIALS, "default");

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);

    verify(myRunner).addEnvironmentVariable(AwsConnBuildFeatureParams.AWS_PROFILE_NAME_ENV, "default");
    verify(myRunner).addEnvironmentVariable(eq(AwsConnBuildFeatureParams.AWS_SHARED_CREDENTIALS_FILE_ENV), anyString());
  }

  @Test
  public void two_profiles_do_not_set_aws_profile_env_var() throws IOException {
    String twoProfiles = profile("first", "KEY_A", "SECRET_A", "TOKEN_A") + profile("second", "KEY_B", "SECRET_B", "TOKEN_B");
    givenBuildStartCredentials(twoProfiles, "first, second");
    givenRefreshParameter("true");
    when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(twoProfiles));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    verify(myRunner, never()).addEnvironmentVariable(eq(AwsConnBuildFeatureParams.AWS_PROFILE_NAME_ENV), anyString());
    verify(myRunner, times(2)).addEnvironmentVariable(eq(AwsConnBuildFeatureParams.AWS_SHARED_CREDENTIALS_FILE_ENV), anyString());
  }

  @Test
  public void build_without_credentials_writes_no_file_and_never_refreshes() throws IOException {
    givenRefreshParameter("true");

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    assertFalse(credentialsFile().exists());
    verify(myRefreshClient, never()).requestEncodedCredentials(any());
    verify(myRunner, never()).addEnvironmentVariable(anyString(), anyString());
  }

  @Test
  public void build_start_parameter_is_cleared() {
    givenBuildStartCredentials(START_CREDENTIALS, "default");

    myHandler.buildStarted(myBuild);

    assertEquals(mySharedConfigParameters.get(AwsConnBuildFeatureParams.AWS_INTERNAL_ENCODED_CREDENTIALS_CONTENT), "");
  }

  @Test
  public void no_state_remains_after_build_finished() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshParameter("true");
    when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(REFRESHED_CREDENTIALS_1));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.buildFinished(myBuild, BuildFinishedStatus.FINISHED_SUCCESS);
    FileUtil.delete(credentialsFile());

    // The next build has neither credentials nor the parameter.
    mySharedConfigParameters.clear();
    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    assertFalse(credentialsFile().exists());
    verify(myRefreshClient, times(1)).requestEncodedCredentials(myBuild);
  }

  @Test
  public void step_count_restarts_with_each_build() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshParameter("true");
    when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(REFRESHED_CREDENTIALS_1));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.buildFinished(myBuild, BuildFinishedStatus.FINISHED_SUCCESS);

    givenBuildStartCredentials(START_CREDENTIALS, "default");
    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);

    // The first step of the second build uses its build-start credentials.
    assertEquals(credentialsFileContent(), START_CREDENTIALS);
    verify(myRefreshClient, times(1)).requestEncodedCredentials(myBuild);
  }

  private void givenBuildStartCredentials(@NotNull String content, @NotNull String profileNames) {
    mySharedConfigParameters.put(AwsConnBuildFeatureParams.AWS_INTERNAL_ENCODED_CREDENTIALS_CONTENT, encode(content));
    mySharedConfigParameters.put(AwsConnBuildFeatureParams.AWS_PROFILE_NAME_PARAM, profileNames);
    mySharedConfigParameters.put(AwsConnBuildFeatureParams.INJECTED_AWS_ACCESS_KEYS, "KEY_START");
  }

  private void givenRefreshParameter(@NotNull String value) {
    mySharedConfigParameters.put(AwsCredentialsRefreshParams.REFRESH_BEFORE_EACH_STEP_PARAM, value);
  }

  @NotNull
  private File credentialsFile() {
    return new File(myTempDirectory, AwsCredentialsHandler.AWS_CREDENTIALS_FILE_NAME);
  }

  @NotNull
  private String credentialsFileContent() throws IOException {
    return new String(Files.readAllBytes(credentialsFile().toPath()), StandardCharsets.UTF_8);
  }

  @NotNull
  private static String profile(@NotNull String name, @NotNull String accessKey, @NotNull String secretKey, @NotNull String sessionToken) {
    return "[" + name + "]\n" +
           AwsConnBuildFeatureParams.AWS_REGION_CONFIG_FILE_PARAM + "=eu-west-1\n" +
           AwsConnBuildFeatureParams.AWS_ACCESS_KEY_CONFIG_FILE_PARAM + "=" + accessKey + "\n" +
           AwsConnBuildFeatureParams.AWS_SECRET_KEY_CONFIG_FILE_PARAM + "=" + secretKey + "\n" +
           AwsConnBuildFeatureParams.AWS_SESSION_TOKEN_CONFIG_FILE_PARAM + "=" + sessionToken + "\n";
  }

  @NotNull
  private static String encode(@NotNull String content) {
    return Base64.getEncoder().encodeToString(content.getBytes(StandardCharsets.UTF_8));
  }
}
