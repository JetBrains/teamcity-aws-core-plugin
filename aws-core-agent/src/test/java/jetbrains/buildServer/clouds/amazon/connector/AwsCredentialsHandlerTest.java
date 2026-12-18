package jetbrains.buildServer.clouds.amazon.connector;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import jetbrains.buildServer.BaseTestCase;
import jetbrains.buildServer.agent.*;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsConnBuildFeatureParams;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCredentialsRefreshParams;
import jetbrains.buildServer.util.EventDispatcher;
import jetbrains.buildServer.util.FileUtil;
import jetbrains.buildServer.util.PasswordReplacer;
import org.jetbrains.annotations.NotNull;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCredentialsRefreshParams.REFRESH_BEFORE_EACH_STEP_PARAM;
import static org.assertj.core.api.BDDAssertions.then;

public class AwsCredentialsHandlerTest extends BaseTestCase {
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

  @BeforeMethod(alwaysRun = true)
  @Override
  protected void setUp() throws Exception {
    super.setUp();
    myRefreshClient = Mockito.mock(AwsCredentialsRefreshClient.class);
    @SuppressWarnings("unchecked")
    EventDispatcher<AgentLifeCycleListener> dispatcher = Mockito.mock(EventDispatcher.class);
    myHandler = new AwsCredentialsHandler(dispatcher, myRefreshClient);

    myTempDirectory = createTempDir();
    mySharedConfigParameters = new HashMap<>();
    myLogger = Mockito.mock(BuildProgressLogger.class);
    myPasswordReplacer = Mockito.mock(PasswordReplacer.class);

    myBuild = Mockito.mock(AgentRunningBuild.class);
    Mockito.when(myBuild.getSharedConfigParameters()).thenReturn(mySharedConfigParameters);
    Mockito.when(myBuild.getBuildLogger()).thenReturn(myLogger);
    Mockito.when(myBuild.getPasswordReplacer()).thenReturn(myPasswordReplacer);
    Mockito.when(myBuild.getAgentTempDirectory()).thenReturn(myTempDirectory);
    Mockito.doAnswer(invocation -> mySharedConfigParameters.put(invocation.getArgument(0), invocation.getArgument(1)))
           .when(myBuild).addSharedConfigParameter(ArgumentMatchers.anyString(), ArgumentMatchers.anyString());

    myRunner = Mockito.mock(BuildRunnerContext.class);
    Mockito.when(myRunner.getBuild()).thenReturn(myBuild);
  }

  @Test
  public void parameter_off_never_refreshes_and_writes_build_start_credentials_before_each_step() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");

    myHandler.buildStarted(myBuild);
    for (int step = 0; step < 3; step++) {
      myHandler.beforeRunnerStart(myRunner);
      then(credentialsFileContent()).isEqualTo(START_CREDENTIALS);
    }

    Mockito.verify(myRefreshClient, Mockito.never()).requestEncodedCredentials(ArgumentMatchers.any());
  }

  @Test
  public void parameter_on_refreshes_before_every_step_after_the_first() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshGranted();
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(REFRESHED_CREDENTIALS_1), encode(REFRESHED_CREDENTIALS_2));

    myHandler.buildStarted(myBuild);

    myHandler.beforeRunnerStart(myRunner);
    Mockito.verify(myRefreshClient, Mockito.never()).requestEncodedCredentials(ArgumentMatchers.any());
    then(credentialsFileContent()).isEqualTo(START_CREDENTIALS);

    myHandler.beforeRunnerStart(myRunner);
    then(credentialsFileContent()).isEqualTo(REFRESHED_CREDENTIALS_1);

    myHandler.beforeRunnerStart(myRunner);
    then(credentialsFileContent()).isEqualTo(REFRESHED_CREDENTIALS_2);

    Mockito.verify(myRefreshClient, Mockito.times(2)).requestEncodedCredentials(myBuild);
    Mockito.verify(myLogger, Mockito.times(2)).message("Refreshed the AWS Credentials");
  }

  @Test
  public void build_configuration_parameter_without_the_server_grant_never_refreshes() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    // The server decides at build start and does not pass the internal parameter; even when it arrives, it does not turn the refresh on.
    mySharedConfigParameters.put(REFRESH_BEFORE_EACH_STEP_PARAM, "true");

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    then(credentialsFileContent()).isEqualTo(START_CREDENTIALS);
    Mockito.verify(myRefreshClient, Mockito.never()).requestEncodedCredentials(ArgumentMatchers.any());
  }

  @Test
  public void executor_process_with_the_build_configuration_parameter_but_without_the_grant_requests_nothing() throws IOException {
    givenProfileNamesOnly("default");
    mySharedConfigParameters.put(REFRESH_BEFORE_EACH_STEP_PARAM, "true");

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);

    then(credentialsFile()).doesNotExist();
    Mockito.verify(myRefreshClient, Mockito.never()).requestEncodedCredentials(ArgumentMatchers.any());
  }

  @Test
  public void executor_process_without_build_start_credentials_requests_them_before_its_step() throws IOException {
    givenProfileNamesOnly("default");
    givenRefreshGranted();
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(REFRESHED_CREDENTIALS_1));

    // An executor runner process starts with buildStarted and then runs its one step.
    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);

    then(credentialsFileContent()).isEqualTo(REFRESHED_CREDENTIALS_1);
    Mockito.verify(myPasswordReplacer).addPassword("SECRET_1");
    Mockito.verify(myRunner).addEnvironmentVariable(ArgumentMatchers.eq(AwsConnBuildFeatureParams.AWS_SHARED_CREDENTIALS_FILE_ENV), ArgumentMatchers.anyString());
  }

  @Test
  public void executor_process_whose_request_fails_writes_no_file() throws IOException {
    givenProfileNamesOnly("default");
    givenRefreshGranted();
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild))
           .thenThrow(new IOException("The server answered the AWS credentials refresh request with HTTP 502 Bad Gateway"));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);

    then(credentialsFile()).doesNotExist();
    Mockito.verify(myLogger).warning(ArgumentMatchers.contains("the step runs without AWS Credentials. Reason: The server answered the AWS credentials refresh request with HTTP 502"));
    Mockito.verify(myRunner, Mockito.never()).addEnvironmentVariable(ArgumentMatchers.anyString(), ArgumentMatchers.anyString());
  }

  @Test
  public void executor_process_without_the_parameter_requests_nothing() throws IOException {
    givenProfileNamesOnly("default");

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);

    then(credentialsFile()).doesNotExist();
    Mockito.verify(myRefreshClient, Mockito.never()).requestEncodedCredentials(ArgumentMatchers.any());
  }

  @Test
  public void build_with_nothing_to_refresh_stops_asking() throws IOException {
    // Such as a build whose credentials file holds only the profile of the Amazon Image Builder runner.
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshGranted();
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild))
           .thenThrow(new AwsCredentialsRefreshClient.NoCredentialsToRefreshException("HTTP 404 Not Found: The build has no AWS Credentials build feature"));

    myHandler.buildStarted(myBuild);
    for (int step = 0; step < 4; step++) {
      myHandler.beforeRunnerStart(myRunner);
    }

    then(credentialsFileContent()).isEqualTo(START_CREDENTIALS);
    Mockito.verify(myRefreshClient, Mockito.times(1)).requestEncodedCredentials(myBuild);
    Mockito.verify(myLogger, Mockito.times(1)).message(ArgumentMatchers.startsWith("The server does not refresh the AWS Credentials"));
    Mockito.verify(myLogger, Mockito.never()).warning(ArgumentMatchers.anyString());
  }

  @Test
  public void not_found_without_the_refresh_header_warns_and_is_retried_before_the_next_step() throws IOException {
    // Such as the error page of a reverse proxy, which the client reports as a temporary failure.
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshGranted();
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild))
           .thenThrow(new IOException("The server answered the AWS credentials refresh request with HTTP 404 Not Found"))
           .thenReturn(encode(REFRESHED_CREDENTIALS_1));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);
    then(credentialsFileContent()).isEqualTo(START_CREDENTIALS);

    myHandler.beforeRunnerStart(myRunner);

    then(credentialsFileContent()).isEqualTo(REFRESHED_CREDENTIALS_1);
    Mockito.verify(myRefreshClient, Mockito.times(2)).requestEncodedCredentials(myBuild);
    Mockito.verify(myLogger, Mockito.times(1)).warning(ArgumentMatchers.contains("the step uses the previous ones. Reason: The server answered the AWS credentials refresh request with HTTP 404"));
  }

  @Test
  public void refreshed_secrets_are_masked() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshGranted();
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(REFRESHED_CREDENTIALS_1));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    Mockito.verify(myPasswordReplacer).addPassword("SECRET_START");
    Mockito.verify(myPasswordReplacer).addPassword("TOKEN_START");
    Mockito.verify(myPasswordReplacer).addPassword("SECRET_1");
    Mockito.verify(myPasswordReplacer).addPassword("TOKEN_1");
    Mockito.verify(myPasswordReplacer, Mockito.never()).addPassword("KEY_1");
  }

  @Test
  public void failed_refresh_keeps_previous_credentials_and_warns() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshGranted();
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild))
           .thenThrow(new IOException("The server answered the AWS credentials refresh request with HTTP 502 Bad Gateway"));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    then(credentialsFileContent()).isEqualTo(START_CREDENTIALS);
    Mockito.verify(myLogger, Mockito.times(1)).warning(ArgumentMatchers.contains("HTTP 502"));
    Mockito.verify(myBuild, Mockito.never()).stopBuild(ArgumentMatchers.anyString());
  }

  @Test
  public void refresh_with_invalid_content_keeps_previous_credentials() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshGranted();
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn("not base64 !");

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    then(credentialsFileContent()).isEqualTo(START_CREDENTIALS);
    Mockito.verify(myLogger, Mockito.times(1)).warning(ArgumentMatchers.contains("Failed to refresh the AWS Credentials"));
  }

  @Test
  public void refresh_with_a_profile_the_build_did_not_start_with_keeps_previous_credentials() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshGranted();
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(profile("other", "KEY_1", "SECRET_1", "TOKEN_1")));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    then(credentialsFileContent()).isEqualTo(START_CREDENTIALS);
    Mockito.verify(myLogger, Mockito.times(1)).warning(ArgumentMatchers.contains("profile <other>, which the build did not start with"));
    Mockito.verify(myPasswordReplacer, Mockito.never()).addPassword("SECRET_1");
  }

  @Test
  public void refresh_without_a_secret_key_keeps_previous_credentials() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshGranted();
    String noSecretKey = "[default]\n" + AwsConnBuildFeatureParams.AWS_ACCESS_KEY_CONFIG_FILE_PARAM + "=KEY_1\n";
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(noSecretKey));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    then(credentialsFileContent()).isEqualTo(START_CREDENTIALS);
    Mockito.verify(myLogger, Mockito.times(1)).warning(ArgumentMatchers.contains("no " + AwsConnBuildFeatureParams.AWS_SECRET_KEY_CONFIG_FILE_PARAM + " in profile <default>"));
  }

  @Test
  public void refresh_with_an_empty_secret_key_keeps_previous_credentials() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshGranted();
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(profile("default", "KEY_1", "", "TOKEN_1")));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    then(credentialsFileContent()).isEqualTo(START_CREDENTIALS);
    Mockito.verify(myLogger, Mockito.times(1)).warning(ArgumentMatchers.contains("no " + AwsConnBuildFeatureParams.AWS_SECRET_KEY_CONFIG_FILE_PARAM + " in profile <default>"));
  }

  @Test
  public void static_keys_replace_session_credentials() throws IOException {
    // Such as a connection that an administrator switched from STS sessions to static keys during the build.
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshGranted();
    String staticKeys = "[default]\n" +
                        AwsConnBuildFeatureParams.AWS_ACCESS_KEY_CONFIG_FILE_PARAM + "=KEY_1\n" +
                        AwsConnBuildFeatureParams.AWS_SECRET_KEY_CONFIG_FILE_PARAM + "=SECRET_1\n";
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(staticKeys));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    then(credentialsFileContent()).isEqualTo(staticKeys);
    Mockito.verify(myLogger, Mockito.never()).warning(ArgumentMatchers.anyString());
  }

  @Test
  public void refresh_of_static_keys_needs_no_session_token() throws IOException {
    String staticKeys = "[default]\n" +
                        AwsConnBuildFeatureParams.AWS_ACCESS_KEY_CONFIG_FILE_PARAM + "=KEY_START\n" +
                        AwsConnBuildFeatureParams.AWS_SECRET_KEY_CONFIG_FILE_PARAM + "=SECRET_START\n";
    givenBuildStartCredentials(staticKeys, "default");
    givenRefreshGranted();
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(staticKeys));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    Mockito.verify(myLogger, Mockito.never()).warning(ArgumentMatchers.anyString());
  }

  @Test
  public void refresh_with_text_that_is_not_a_credentials_file_keeps_previous_credentials() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshGranted();
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode("<html>not credentials</html>"));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    then(credentialsFileContent()).isEqualTo(START_CREDENTIALS);
    Mockito.verify(myLogger, Mockito.times(1)).warning(ArgumentMatchers.contains("Failed to refresh the AWS Credentials"));
  }

  @Test
  public void profile_that_the_server_does_not_refresh_stays_in_the_file() throws IOException {
    // The Amazon Image Builder runner adds its "default" profile to the build-start file; the server refreshes only the
    // profiles of the AWS Credentials build features.
    String imageBuilderProfile = profile("default", "KEY_IMAGE_BUILDER", "SECRET_IMAGE_BUILDER", "TOKEN_IMAGE_BUILDER");
    givenBuildStartCredentials(profile("deploy", "KEY_START", "SECRET_START", "TOKEN_START") + imageBuilderProfile, "deploy, default");
    givenRefreshGranted();
    String refreshedDeploy = profile("deploy", "KEY_1", "SECRET_1", "TOKEN_1");
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(refreshedDeploy));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    then(credentialsFileContent()).isEqualTo(refreshedDeploy + imageBuilderProfile);
    Mockito.verify(myLogger, Mockito.never()).warning(ArgumentMatchers.anyString());
  }

  @Test
  public void duplicated_profile_stays_as_the_build_started_with_it_and_the_other_profiles_refresh() throws IOException {
    // An AWS Credentials feature on the "default" profile and an Amazon Image Builder step, which adds its own "default".
    String featureDefault = profile("default", "KEY_FEATURE", "SECRET_FEATURE", "TOKEN_FEATURE");
    String imageBuilderDefault = "[default]\n" +
                                 AwsConnBuildFeatureParams.AWS_REGION_CONFIG_FILE_PARAM + "=us-east-2\n" +
                                 AwsConnBuildFeatureParams.AWS_ACCESS_KEY_CONFIG_FILE_PARAM + "=KEY_IMAGE_BUILDER\n" +
                                 AwsConnBuildFeatureParams.AWS_SECRET_KEY_CONFIG_FILE_PARAM + "=SECRET_IMAGE_BUILDER\n";
    givenBuildStartCredentials(profile("deploy", "KEY_START", "SECRET_START", "TOKEN_START") + featureDefault + imageBuilderDefault, "deploy, default");
    givenRefreshGranted();
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild))
           .thenReturn(encode(profile("deploy", "KEY_1", "SECRET_1", "TOKEN_1") + profile("default", "KEY_1D", "SECRET_1D", "TOKEN_1D")),
                       encode(profile("deploy", "KEY_2", "SECRET_2", "TOKEN_2") + profile("default", "KEY_2D", "SECRET_2D", "TOKEN_2D")));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    then(credentialsFileContent()).isEqualTo(profile("deploy", "KEY_2", "SECRET_2", "TOKEN_2") + featureDefault + imageBuilderDefault);
    Mockito.verify(myLogger, Mockito.times(1)).warning(ArgumentMatchers.anyString());
    Mockito.verify(myLogger).warning(ArgumentMatchers.contains("profile <default> more than once"));
  }

  @Test
  public void refresh_of_only_duplicated_profiles_leaves_the_file_as_it_is() throws IOException {
    String featureDefault = profile("default", "KEY_FEATURE", "SECRET_FEATURE", "TOKEN_FEATURE");
    String imageBuilderDefault = profile("default", "KEY_IMAGE_BUILDER", "SECRET_IMAGE_BUILDER", "TOKEN_IMAGE_BUILDER");
    givenBuildStartCredentials(featureDefault + imageBuilderDefault, "default");
    givenRefreshGranted();
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(profile("default", "KEY_1", "SECRET_1", "TOKEN_1")));
    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    long writtenAtMs = 1_000_000_000_000L;
    then(credentialsFile().setLastModified(writtenAtMs)).isTrue();

    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    then(credentialsFileContent()).isEqualTo(featureDefault + imageBuilderDefault);
    then(credentialsFile().lastModified()).as("the file was not rewritten").isEqualTo(writtenAtMs);
    Mockito.verify(myRefreshClient, Mockito.times(2)).requestEncodedCredentials(myBuild);
    Mockito.verify(myLogger, Mockito.never()).message("Refreshed the AWS Credentials");
    Mockito.verify(myLogger, Mockito.times(1)).message("Creating a file with AWS Credentials...");
    Mockito.verify(myLogger, Mockito.times(1)).warning(ArgumentMatchers.contains("profile <default> more than once"));
    Mockito.verify(myRunner, Mockito.times(3)).addEnvironmentVariable(ArgumentMatchers.eq(AwsConnBuildFeatureParams.AWS_SHARED_CREDENTIALS_FILE_ENV), ArgumentMatchers.anyString());
  }

  @Test
  public void profile_name_with_a_comma_is_one_profile() throws IOException {
    givenBuildStartCredentials(profile("deploy,prod", "KEY_START", "SECRET_START", "TOKEN_START"), "deploy,prod");
    givenRefreshGranted();
    String refreshed = profile("deploy,prod", "KEY_1", "SECRET_1", "TOKEN_1");
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(refreshed));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    then(credentialsFileContent()).isEqualTo(refreshed);
    Mockito.verify(myLogger, Mockito.never()).warning(ArgumentMatchers.anyString());
  }

  @Test
  public void refresh_whose_file_cannot_be_written_is_not_kept_and_the_step_uses_the_previous_file() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshGranted();
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild))
           .thenReturn(encode(REFRESHED_CREDENTIALS_1))
           .thenThrow(new IOException("The server answered the AWS credentials refresh request with HTTP 502 Bad Gateway"));
    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);

    // The second step cannot write its file: the directory for the part file is gone.
    FileUtil.delete(myTempDirectory);
    then(myTempDirectory.createNewFile()).isTrue();
    myHandler.beforeRunnerStart(myRunner);
    Mockito.verify(myLogger).warning(ArgumentMatchers.contains("Failed to create temporary file for AWS credentials"));
    FileUtil.delete(myTempDirectory);
    then(myTempDirectory.mkdirs()).isTrue();

    // The third step cannot refresh and writes the credentials of the last written file.
    myHandler.beforeRunnerStart(myRunner);

    then(credentialsFileContent()).isEqualTo(START_CREDENTIALS);
    Mockito.verify(myLogger, Mockito.never()).message("Refreshed the AWS Credentials");
  }

  @Test
  public void step_whose_file_cannot_be_written_uses_the_file_of_the_previous_step() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshGranted();
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(REFRESHED_CREDENTIALS_1));
    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    String previousFile = credentialsFile().getAbsolutePath();

    // The second step cannot write its file: its temp directory is a regular file.
    File notADirectory = new File(myTempDirectory, "not-a-directory");
    then(notADirectory.createNewFile()).isTrue();
    Mockito.when(myBuild.getAgentTempDirectory()).thenReturn(notADirectory);
    myHandler.beforeRunnerStart(myRunner);

    then(credentialsFileContent()).isEqualTo(START_CREDENTIALS);
    Mockito.verify(myLogger).message("The step uses the AWS Credentials file of the previous step");
    Mockito.verify(myRunner, Mockito.times(2)).addEnvironmentVariable(ArgumentMatchers.eq(AwsConnBuildFeatureParams.AWS_SHARED_CREDENTIALS_FILE_ENV),
                                                                      ArgumentMatchers.argThat(path -> new File(path).getAbsolutePath().equalsIgnoreCase(previousFile)));
  }

  @Test
  public void single_profile_sets_aws_profile_env_var() {
    givenBuildStartCredentials(START_CREDENTIALS, "default");

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);

    Mockito.verify(myRunner).addEnvironmentVariable(AwsConnBuildFeatureParams.AWS_PROFILE_NAME_ENV, "default");
    Mockito.verify(myRunner).addEnvironmentVariable(ArgumentMatchers.eq(AwsConnBuildFeatureParams.AWS_SHARED_CREDENTIALS_FILE_ENV), ArgumentMatchers.anyString());
  }

  @Test
  public void two_profiles_do_not_set_aws_profile_env_var() throws IOException {
    String twoProfiles = profile("first", "KEY_A", "SECRET_A", "TOKEN_A") + profile("second", "KEY_B", "SECRET_B", "TOKEN_B");
    givenBuildStartCredentials(twoProfiles, "first, second");
    givenRefreshGranted();
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(twoProfiles));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    Mockito.verify(myRunner, Mockito.never()).addEnvironmentVariable(ArgumentMatchers.eq(AwsConnBuildFeatureParams.AWS_PROFILE_NAME_ENV), ArgumentMatchers.anyString());
    Mockito.verify(myRunner, Mockito.times(2)).addEnvironmentVariable(ArgumentMatchers.eq(AwsConnBuildFeatureParams.AWS_SHARED_CREDENTIALS_FILE_ENV), ArgumentMatchers.anyString());
  }

  @Test
  public void build_without_credentials_writes_no_file_and_never_refreshes() throws IOException {
    givenRefreshGranted();

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);

    then(credentialsFile()).doesNotExist();
    Mockito.verify(myRefreshClient, Mockito.never()).requestEncodedCredentials(ArgumentMatchers.any());
    Mockito.verify(myRunner, Mockito.never()).addEnvironmentVariable(ArgumentMatchers.anyString(), ArgumentMatchers.anyString());
  }

  @Test
  public void build_start_parameter_is_cleared() {
    givenBuildStartCredentials(START_CREDENTIALS, "default");

    myHandler.buildStarted(myBuild);

    then(mySharedConfigParameters.get(AwsConnBuildFeatureParams.AWS_INTERNAL_ENCODED_CREDENTIALS_CONTENT)).isEmpty();
  }

  @Test
  public void no_state_remains_after_build_finished() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshGranted();
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(REFRESHED_CREDENTIALS_1));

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

    then(credentialsFile()).doesNotExist();
    Mockito.verify(myRefreshClient, Mockito.times(1)).requestEncodedCredentials(myBuild);
  }

  @Test
  public void step_count_restarts_with_each_build() throws IOException {
    givenBuildStartCredentials(START_CREDENTIALS, "default");
    givenRefreshGranted();
    Mockito.when(myRefreshClient.requestEncodedCredentials(myBuild)).thenReturn(encode(REFRESHED_CREDENTIALS_1));

    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.beforeRunnerStart(myRunner);
    myHandler.buildFinished(myBuild, BuildFinishedStatus.FINISHED_SUCCESS);

    givenBuildStartCredentials(START_CREDENTIALS, "default");
    myHandler.buildStarted(myBuild);
    myHandler.beforeRunnerStart(myRunner);

    // The first step of the second build uses its build-start credentials.
    then(credentialsFileContent()).isEqualTo(START_CREDENTIALS);
    Mockito.verify(myRefreshClient, Mockito.times(1)).requestEncodedCredentials(myBuild);
  }

  private void givenBuildStartCredentials(@NotNull String content, @NotNull String profileNames) {
    mySharedConfigParameters.put(AwsConnBuildFeatureParams.AWS_INTERNAL_ENCODED_CREDENTIALS_CONTENT, encode(content));
    mySharedConfigParameters.put(AwsConnBuildFeatureParams.AWS_PROFILE_NAME_PARAM, profileNames);
    mySharedConfigParameters.put(AwsConnBuildFeatureParams.INJECTED_AWS_ACCESS_KEYS, "KEY_START");
  }

  private void givenRefreshGranted() {
    mySharedConfigParameters.put(AwsCredentialsRefreshParams.REFRESH_GRANTED_PARAM, "true");
  }

  private void givenProfileNamesOnly(@NotNull String profileNames) {
    mySharedConfigParameters.put(AwsConnBuildFeatureParams.AWS_INTERNAL_ENCODED_CREDENTIALS_CONTENT, "");
    mySharedConfigParameters.put(AwsConnBuildFeatureParams.AWS_PROFILE_NAME_PARAM, profileNames);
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
