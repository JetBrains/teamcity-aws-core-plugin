package jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent;

import java.util.*;
import jetbrains.buildServer.BaseTestCase;
import jetbrains.buildServer.clouds.amazon.connector.LinkedAwsConnectionProvider;
import jetbrains.buildServer.clouds.amazon.connector.impl.LinkedAwsConnectionProviderImpl;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCloudConnectorConstants;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsConnBuildFeatureParams;
import jetbrains.buildServer.serverSide.*;
import jetbrains.buildServer.serverSide.connections.ProjectConnectionsManager;
import jetbrains.buildServer.serverSide.connections.credentials.ConnectionCredentialsException;
import jetbrains.buildServer.serverSide.connections.credentials.ProjectConnectionCredentialsManager;
import jetbrains.buildServer.serverSide.impl.NoOpBuildLog;
import jetbrains.buildServer.serverSide.impl.ProjectEx;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCredentialsRefreshParams.REFRESH_BEFORE_EACH_STEP_PARAM;
import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCredentialsRefreshParams.REFRESH_GRANTED_PARAM;
import static jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent.AwsCredentialsTestUtils.*;
import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsConnBuildFeatureParams.*;
import static org.assertj.core.api.BDDAssertions.then;

public class InjectAwsCredentialsToTheBuildContextTest extends BaseTestCase {
  private static final String TEST_AWS_CONNECTION_ID = "TEST_AWS_CONNECTION_ID";
  private static final String TEST_ACCESS_KEY_ID = "TEST_ACCESS_KEY_ID";
  private static final String TEST_SECRET_ACCESS_KEY = "TEST_SECRET_ACCESS_KEY";
  private static final String TEST_SESSION_TOKEN = "TEST_SESSION_TOKEN";
  private static final String TEST_AWS_REGION = "eu-west-1";

  private static final String TEST_AWS_CONNECTION_ID_2 = "TEST_AWS_CONNECTION_ID_2";
  private static final String TEST_ACCESS_KEY_ID_2 = "TEST_ACCESS_KEY_ID_2";
  private static final String TEST_SECRET_ACCESS_KEY_2 = "TEST_SECRET_ACCESS_KEY_2";
  private static final String TEST_SESSION_TOKEN_2 = "TEST_SESSION_TOKEN_2";
  private static final String TEST_AWS_REGION_2 = "eu-west-2";
  private static final String TEST_AWS_PROFILE = "test-profile";

  private InjectAwsCredentialsToTheBuildContext myInjectAwsCredentials;

  private BuildStartContext myBuildStartContext;
  private RunningBuildEx myRunningBuild;
  private ProjectConnectionsManager myConnectionsManager;
  private ProjectConnectionCredentialsManager myConnectionCredentialsManager;
  private Map<String, String> mySharedParameters;
  private Map<String, String> myConfiguredParameters;

  private Collection<SBuildFeatureDescriptor> myAwsCredentialsBuildFeatures;

  @BeforeMethod(alwaysRun = true)
  @Override
  protected void setUp() throws Exception {
    super.setUp();
    ProjectManager projectManager = Mockito.mock(ProjectManager.class, Mockito.RETURNS_DEEP_STUBS);
    myConnectionsManager = Mockito.mock(ProjectConnectionsManager.class, Mockito.RETURNS_DEEP_STUBS);
    myConnectionCredentialsManager = Mockito.mock(ProjectConnectionCredentialsManager.class, Mockito.RETURNS_DEEP_STUBS);

    LinkedAwsConnectionProvider linkedAwsConnectionProvider = new LinkedAwsConnectionProviderImpl(projectManager, myConnectionsManager, myConnectionCredentialsManager);
    myInjectAwsCredentials = new InjectAwsCredentialsToTheBuildContext(
      new BuildAwsCredentialsProvider(linkedAwsConnectionProvider, myConnectionsManager, myConnectionCredentialsManager));

    myBuildStartContext = Mockito.mock(BuildStartContext.class, Mockito.RETURNS_DEEP_STUBS);
    myRunningBuild = Mockito.mock(RunningBuildEx.class, Mockito.RETURNS_DEEP_STUBS);
    BuildTypeEx buildType = Mockito.mock(BuildTypeEx.class);
    Mockito.when(myBuildStartContext.getBuild()).thenReturn(myRunningBuild);
    Mockito.when(myRunningBuild.getBuildType()).thenReturn(buildType);
    Mockito.when(myRunningBuild.getBuildLog()).thenReturn(new NoOpBuildLog());
    givenTemporaryCustomDataStorage(myRunningBuild);
    myConfiguredParameters = new HashMap<>();
    givenConfiguredParameters(myRunningBuild, myConfiguredParameters);
    ProjectEx project = Mockito.mock(ProjectEx.class);
    Mockito.when(project.getProjectId()).thenReturn(PROJECT_ID);
    Mockito.when(buildType.getProject()).thenReturn(project);

    mySharedParameters = new HashMap<>();
    Mockito.when(myBuildStartContext.getSharedParameters()).thenReturn(mySharedParameters);
    Mockito.doAnswer(invocation -> mySharedParameters.put(invocation.getArgument(0), invocation.getArgument(1)))
           .when(myBuildStartContext).addSharedParameter(ArgumentMatchers.anyString(), ArgumentMatchers.anyString());

    myAwsCredentialsBuildFeatures = new ArrayList<>();
    Mockito.when(myRunningBuild.getBuildFeaturesOfType(AwsConnBuildFeatureParams.AWS_CONN_TO_ENV_VARS_BUILD_FEATURE_TYPE))
           .thenReturn(myAwsCredentialsBuildFeatures);
  }

  @Test
  public void given_aws_conn_with_credentials_then_inject_correct_file_contents() {
    givenAwsConnectionAndBuildFeature(TEST_AWS_CONNECTION_ID, "INJECT_AWS_CONN_TO_BUILD_ID", TEST_AWS_PROFILE,
                                      TEST_ACCESS_KEY_ID, TEST_SECRET_ACCESS_KEY, TEST_SESSION_TOKEN, TEST_AWS_REGION);

    myInjectAwsCredentials.updateParameters(myBuildStartContext);

    then(decode(mySharedParameters.get(AWS_INTERNAL_ENCODED_CREDENTIALS_CONTENT))).contains(
      AWS_ACCESS_KEY_CONFIG_FILE_PARAM + "=" + TEST_ACCESS_KEY_ID,
      AWS_SECRET_KEY_CONFIG_FILE_PARAM + "=" + TEST_SECRET_ACCESS_KEY,
      AWS_SESSION_TOKEN_CONFIG_FILE_PARAM + "=" + TEST_SESSION_TOKEN,
      AWS_REGION_CONFIG_FILE_PARAM + "=" + TEST_AWS_REGION);
    then(mySharedParameters).containsEntry(INJECTED_AWS_ACCESS_KEYS, TEST_ACCESS_KEY_ID)
                            .containsEntry(AWS_PROFILE_NAME_PARAM, TEST_AWS_PROFILE);
  }

  @Test
  public void given_multiple_aws_conns_with_credentials_then_inject_correct_file_contents() {
    givenAwsConnectionAndBuildFeature(TEST_AWS_CONNECTION_ID, "INJECT_AWS_CONN_TO_BUILD_ID", null,
                                      TEST_ACCESS_KEY_ID, TEST_SECRET_ACCESS_KEY, TEST_SESSION_TOKEN, TEST_AWS_REGION);
    givenAwsConnectionAndBuildFeature(TEST_AWS_CONNECTION_ID_2, "INJECT_AWS_CONN_TO_BUILD_ID_2", TEST_AWS_PROFILE,
                                      TEST_ACCESS_KEY_ID_2, TEST_SECRET_ACCESS_KEY_2, TEST_SESSION_TOKEN_2, TEST_AWS_REGION_2);

    myInjectAwsCredentials.updateParameters(myBuildStartContext);

    then(decode(mySharedParameters.get(AWS_INTERNAL_ENCODED_CREDENTIALS_CONTENT))).contains(
      "[default]",
      AWS_ACCESS_KEY_CONFIG_FILE_PARAM + "=" + TEST_ACCESS_KEY_ID + "\n",
      AWS_SECRET_KEY_CONFIG_FILE_PARAM + "=" + TEST_SECRET_ACCESS_KEY + "\n",
      AWS_SESSION_TOKEN_CONFIG_FILE_PARAM + "=" + TEST_SESSION_TOKEN + "\n",
      AWS_REGION_CONFIG_FILE_PARAM + "=" + TEST_AWS_REGION + "\n",
      "[test-profile]",
      AWS_ACCESS_KEY_CONFIG_FILE_PARAM + "=" + TEST_ACCESS_KEY_ID_2 + "\n",
      AWS_SECRET_KEY_CONFIG_FILE_PARAM + "=" + TEST_SECRET_ACCESS_KEY_2 + "\n",
      AWS_SESSION_TOKEN_CONFIG_FILE_PARAM + "=" + TEST_SESSION_TOKEN_2 + "\n",
      AWS_REGION_CONFIG_FILE_PARAM + "=" + TEST_AWS_REGION_2 + "\n");
  }

  @Test
  public void given_no_aws_credentials_buildFeature_then_do_nothing() {
    myConfiguredParameters.put(REFRESH_BEFORE_EACH_STEP_PARAM, "true");

    myInjectAwsCredentials.updateParameters(myBuildStartContext);

    Mockito.verify(myBuildStartContext, Mockito.never()).addSharedParameter(ArgumentMatchers.any(), ArgumentMatchers.any());
    then(AwsCredentialsRefreshState.getGrantedConnections(myRunningBuild)).isNull();
  }

  @Test
  public void granted_refresh_lists_the_injected_connections_and_tells_the_agent() {
    myConfiguredParameters.put(REFRESH_BEFORE_EACH_STEP_PARAM, "true");
    givenAwsConnectionAndBuildFeature(TEST_AWS_CONNECTION_ID, "FEATURE_1", null,
                                      TEST_ACCESS_KEY_ID, TEST_SECRET_ACCESS_KEY, TEST_SESSION_TOKEN, TEST_AWS_REGION);
    givenAwsConnectionAndBuildFeature(TEST_AWS_CONNECTION_ID_2, "FEATURE_2", TEST_AWS_PROFILE,
                                      TEST_ACCESS_KEY_ID_2, TEST_SECRET_ACCESS_KEY_2, TEST_SESSION_TOKEN_2, TEST_AWS_REGION_2);

    myInjectAwsCredentials.updateParameters(myBuildStartContext);

    then(AwsCredentialsRefreshState.getGrantedConnections(myRunningBuild)).containsExactly(
      new GrantedAwsConnection(null, TEST_AWS_CONNECTION_ID, null),
      new GrantedAwsConnection(TEST_AWS_PROFILE, TEST_AWS_CONNECTION_ID_2, null));
    then(mySharedParameters).containsEntry(REFRESH_GRANTED_PARAM, "true");
  }

  @Test
  public void grant_skips_a_connection_that_is_not_available_for_builds() {
    myConfiguredParameters.put(REFRESH_BEFORE_EACH_STEP_PARAM, "true");
    givenAwsConnectionAndBuildFeature(TEST_AWS_CONNECTION_ID, "FEATURE_1", null,
                                      TEST_ACCESS_KEY_ID, TEST_SECRET_ACCESS_KEY, TEST_SESSION_TOKEN, TEST_AWS_REGION);
    givenAwsConnectionAndBuildFeature(TEST_AWS_CONNECTION_ID_2, "FEATURE_2", TEST_AWS_PROFILE,
                                      TEST_ACCESS_KEY_ID_2, TEST_SECRET_ACCESS_KEY_2, TEST_SESSION_TOKEN_2, TEST_AWS_REGION_2);
    givenNotAvailableForBuilds(TEST_AWS_CONNECTION_ID_2);

    myInjectAwsCredentials.updateParameters(myBuildStartContext);

    then(AwsCredentialsRefreshState.getGrantedConnections(myRunningBuild)).containsExactly(new GrantedAwsConnection(null, TEST_AWS_CONNECTION_ID, null));
    then(decode(mySharedParameters.get(AWS_INTERNAL_ENCODED_CREDENTIALS_CONTENT))).contains(TEST_SECRET_ACCESS_KEY + "\n")
                                                                                .doesNotContain(TEST_SECRET_ACCESS_KEY_2);
    Mockito.verify(myRunningBuild, Mockito.never()).stop(ArgumentMatchers.any(), ArgumentMatchers.any());
  }

  @Test
  public void grant_records_the_connection_id_and_the_session_duration_of_the_feature() {
    myConfiguredParameters.put(REFRESH_BEFORE_EACH_STEP_PARAM, "true");
    givenAwsConnectionAndBuildFeature(TEST_AWS_CONNECTION_ID, "FEATURE_1", TEST_AWS_PROFILE, "45",
                                      TEST_ACCESS_KEY_ID, TEST_SECRET_ACCESS_KEY, TEST_SESSION_TOKEN, TEST_AWS_REGION);

    myInjectAwsCredentials.updateParameters(myBuildStartContext);

    then(AwsCredentialsRefreshState.getGrantedConnections(myRunningBuild)).containsExactly(new GrantedAwsConnection(TEST_AWS_PROFILE, TEST_AWS_CONNECTION_ID, "45"));
  }

  @Test
  public void refresh_off_gives_no_grant_and_no_parameter() {
    givenAwsConnectionAndBuildFeature(TEST_AWS_CONNECTION_ID, "FEATURE_1", null,
                                      TEST_ACCESS_KEY_ID, TEST_SECRET_ACCESS_KEY, TEST_SESSION_TOKEN, TEST_AWS_REGION);

    myInjectAwsCredentials.updateParameters(myBuildStartContext);

    then(AwsCredentialsRefreshState.getGrantedConnections(myRunningBuild)).isNull();
    then(mySharedParameters).doesNotContainKey(REFRESH_GRANTED_PARAM).containsKey(AWS_INTERNAL_ENCODED_CREDENTIALS_CONTENT);
  }

  @Test
  public void no_available_connection_stops_the_build_without_a_grant() {
    myConfiguredParameters.put(REFRESH_BEFORE_EACH_STEP_PARAM, "true");
    givenAwsConnectionAndBuildFeature(TEST_AWS_CONNECTION_ID, "FEATURE_1", null,
                                      TEST_ACCESS_KEY_ID, TEST_SECRET_ACCESS_KEY, TEST_SESSION_TOKEN, TEST_AWS_REGION);
    givenNotAvailableForBuilds(TEST_AWS_CONNECTION_ID);

    myInjectAwsCredentials.updateParameters(myBuildStartContext);

    Mockito.verify(myRunningBuild).stop(ArgumentMatchers.any(), ArgumentMatchers.eq(BuildAwsCredentialsProvider.NO_ACCESSIBLE_CONNECTIONS_MESSAGE));
    then(AwsCredentialsRefreshState.getGrantedConnections(myRunningBuild)).isNull();
    then(mySharedParameters).doesNotContainKey(REFRESH_GRANTED_PARAM);
  }

  private void givenAwsConnectionAndBuildFeature(@NotNull String connectionId,
                                                 @NotNull String awsCredentialsBuildFeatureId,
                                                 @Nullable String awsProfileName,
                                                 @NotNull String accessKeyId,
                                                 @NotNull String secretAccessKey,
                                                 @NotNull String sessionToken,
                                                 @NotNull String awsRegion) {
    givenAwsConnectionAndBuildFeature(connectionId, awsCredentialsBuildFeatureId, awsProfileName, null, accessKeyId, secretAccessKey, sessionToken, awsRegion);
  }

  private void givenAwsConnectionAndBuildFeature(@NotNull String connectionId,
                                                 @NotNull String awsCredentialsBuildFeatureId,
                                                 @Nullable String awsProfileName,
                                                 @Nullable String sessionDurationMinutes,
                                                 @NotNull String accessKeyId,
                                                 @NotNull String secretAccessKey,
                                                 @NotNull String sessionToken,
                                                 @NotNull String awsRegion) {
    myAwsCredentialsBuildFeatures.add(awsCredentialsFeature(awsCredentialsBuildFeatureId, connectionId, awsProfileName, sessionDurationMinutes));
    givenConnection(myConnectionsManager, connectionId, Collections.emptyMap());

    try {
      Mockito.when(myConnectionCredentialsManager.requestConnectionCredentials(ArgumentMatchers.any(), ArgumentMatchers.eq(connectionId), ArgumentMatchers.any()))
             .thenReturn(credentials(accessKeyId, secretAccessKey, sessionToken, awsRegion, null));
    } catch (ConnectionCredentialsException e) {
      throw new AssertionError(e);
    }
  }

  private void givenNotAvailableForBuilds(@NotNull String connectionId) {
    givenConnection(myConnectionsManager, connectionId, Collections.singletonMap(AwsCloudConnectorConstants.ALLOWED_IN_BUILDS_PARAM, "false"));
  }
}
