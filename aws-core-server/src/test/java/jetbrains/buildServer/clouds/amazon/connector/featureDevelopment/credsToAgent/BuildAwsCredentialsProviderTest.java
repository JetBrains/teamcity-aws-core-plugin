package jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent;

import java.util.*;
import jetbrains.buildServer.ExtensionHolder;
import jetbrains.buildServer.clouds.amazon.connector.LinkedAwsConnectionProvider;
import jetbrains.buildServer.clouds.amazon.connector.impl.LinkedAwsConnectionProviderImpl;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCloudConnectorConstants;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsConnBuildFeatureParams;
import jetbrains.buildServer.serverSide.*;
import jetbrains.buildServer.serverSide.connections.ConnectionDescriptor;
import jetbrains.buildServer.serverSide.connections.ProjectConnectionsManager;
import jetbrains.buildServer.serverSide.connections.credentials.ConnectionCredentials;
import jetbrains.buildServer.serverSide.connections.credentials.ConnectionCredentialsException;
import jetbrains.buildServer.serverSide.connections.credentials.ProjectConnectionCredentialsManager;
import jetbrains.buildServer.serverSide.impl.BuildFeatureDescriptorImpl;
import jetbrains.buildServer.serverSide.impl.NoOpBuildLog;
import jetbrains.buildServer.serverSide.impl.ProjectEx;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mockito.ArgumentCaptor;
import org.testng.annotations.BeforeMethod;
import org.testng.annotations.Test;

import static jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent.AwsCredentialsProfileFormatterTest.credentials;
import static jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent.AwsCredentialsProfileFormatterTest.decode;
import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsSessionCredentialsParams.SESSION_DURATION_PARAM;
import static jetbrains.buildServer.testUtils.TestUtils.createConnectionDescriptor;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.*;
import static org.testng.Assert.*;

public class BuildAwsCredentialsProviderTest {
  private SRunningBuild myBuild;
  private List<SBuildFeatureDescriptor> myFeatures;
  private ExtensionHolder myExtensionHolder;

  @BeforeMethod
  public void setUp() {
    myExtensionHolder = mock(ExtensionHolder.class);
    myFeatures = new ArrayList<>();
    myBuild = mock(SRunningBuild.class, RETURNS_DEEP_STUBS);
    when(myBuild.getBuildFeaturesOfType(AwsConnBuildFeatureParams.AWS_CONN_TO_ENV_VARS_BUILD_FEATURE_TYPE)).thenReturn(myFeatures);
    when(myBuild.getBuildLog()).thenReturn(new NoOpBuildLog());
    BuildTypeEx buildType = mock(BuildTypeEx.class);
    ProjectEx project = mock(ProjectEx.class);
    when(project.getProjectId()).thenReturn("testProjectId");
    when(buildType.getProject()).thenReturn(project);
    when(myBuild.getBuildType()).thenReturn(buildType);
  }

  @Test
  public void no_feature_returns_null_without_requesting_credentials() throws ConnectionCredentialsException {
    LinkedAwsConnectionProvider linkedProvider = mock(LinkedAwsConnectionProvider.class);

    assertNull(new BuildAwsCredentialsProvider(linkedProvider).getEncodedCredentials(myBuild));
    verify(linkedProvider, never()).getConnectionCredentialsFromBuild(any());
  }

  @Test
  public void returns_profiles_of_all_features() throws ConnectionCredentialsException {
    givenFeature("CONN_A", "first", null);
    givenFeature("CONN_B", "second", null);
    LinkedAwsConnectionProvider linkedProvider = mock(LinkedAwsConnectionProvider.class);
    when(linkedProvider.getConnectionCredentialsFromBuild(myBuild)).thenReturn(Arrays.asList(
      credentials("KEY_A", "SECRET_A", "TOKEN_A", "eu-west-1", "first"),
      credentials("KEY_B", "SECRET_B", "TOKEN_B", "eu-west-2", "second")));

    String content = decode(Objects.requireNonNull(new BuildAwsCredentialsProvider(linkedProvider).getEncodedCredentials(myBuild)));

    assertTrue(content.contains("[first]\n"), content);
    assertTrue(content.contains("aws_secret_access_key=SECRET_A\n"), content);
    assertTrue(content.contains("[second]\n"), content);
    assertTrue(content.contains("aws_secret_access_key=SECRET_B\n"), content);
  }

  @Test
  public void every_call_requests_new_credentials() throws ConnectionCredentialsException {
    givenFeature("CONN_A", null, null);
    LinkedAwsConnectionProvider linkedProvider = mock(LinkedAwsConnectionProvider.class);
    when(linkedProvider.getConnectionCredentialsFromBuild(myBuild)).thenReturn(
      Collections.singletonList(credentials("KEY_1", "SECRET_1", "TOKEN_1", "eu-west-1", null)),
      Collections.singletonList(credentials("KEY_2", "SECRET_2", "TOKEN_2", "eu-west-1", null)));
    BuildAwsCredentialsProvider provider = new BuildAwsCredentialsProvider(linkedProvider);

    String first = decode(Objects.requireNonNull(provider.getEncodedCredentials(myBuild)));
    String second = decode(Objects.requireNonNull(provider.getEncodedCredentials(myBuild)));

    assertTrue(first.contains("SECRET_1"), first);
    assertTrue(second.contains("SECRET_2"), second);
    verify(linkedProvider, times(2)).getConnectionCredentialsFromBuild(myBuild);
  }

  @Test
  public void no_accessible_connection_throws() throws ConnectionCredentialsException {
    givenFeature("CONN_A", null, null);
    LinkedAwsConnectionProvider linkedProvider = mock(LinkedAwsConnectionProvider.class);
    when(linkedProvider.getConnectionCredentialsFromBuild(myBuild)).thenReturn(Collections.emptyList());

    ConnectionCredentialsException e = expectThrows(() -> new BuildAwsCredentialsProvider(linkedProvider).getEncodedCredentials(myBuild));

    assertEquals(e.getMessage(), BuildAwsCredentialsProvider.NO_ACCESSIBLE_CONNECTIONS_MESSAGE);
  }

  @Test
  public void duplicated_profile_names_throw_before_requesting_credentials() throws ConnectionCredentialsException {
    givenFeature("CONN_A", "same", null);
    givenFeature("CONN_B", "same", null);
    LinkedAwsConnectionProvider linkedProvider = mock(LinkedAwsConnectionProvider.class);

    ConnectionCredentialsException e = expectThrows(() -> new BuildAwsCredentialsProvider(linkedProvider).getEncodedCredentials(myBuild));

    assertTrue(e.getMessage().contains("duplicated AWS Profile names: same"), e.getMessage());
    verify(linkedProvider, never()).getConnectionCredentialsFromBuild(any());
  }

  @Test
  public void invalid_profile_name_throws() {
    givenFeature("CONN_A", "two words", null);

    ConnectionCredentialsException e = expectThrows(() -> new BuildAwsCredentialsProvider(mock(LinkedAwsConnectionProvider.class)).getEncodedCredentials(myBuild));

    assertEquals(e.getMessage(), AwsConnBuildFeatureParams.AWS_PROFILE_ERROR);
  }

  /**
   * The refresh gets a new session only because the build feature request bypasses the credentials cache (TW-100758).
   * This test uses the real {@link LinkedAwsConnectionProviderImpl} of the server's aws-core-common.
   */
  @Test
  public void request_bypasses_the_cache_and_passes_the_session_duration() throws ConnectionCredentialsException {
    ProjectConnectionsManager connectionsManager = mock(ProjectConnectionsManager.class, RETURNS_DEEP_STUBS);
    ProjectConnectionCredentialsManager credentialsManager = mock(ProjectConnectionCredentialsManager.class, RETURNS_DEEP_STUBS);
    LinkedAwsConnectionProvider linkedProvider = new LinkedAwsConnectionProviderImpl(mock(ProjectManager.class, RETURNS_DEEP_STUBS), connectionsManager, credentialsManager);

    givenFeature("CONN_A", null, "30");
    ConnectionDescriptor connection = createConnectionDescriptor("PROJECT_ID", "CONN_A", Collections.emptyMap());
    when(connectionsManager.findConnectionById(any(), eq("CONN_A"))).thenReturn(connection);
    when(credentialsManager.requestConnectionCredentials(any(), eq("CONN_A"), any()))
      .thenReturn(credentials("KEY", "SECRET", "TOKEN", "eu-west-1", null));

    String content = decode(Objects.requireNonNull(new BuildAwsCredentialsProvider(linkedProvider).getEncodedCredentials(myBuild)));

    @SuppressWarnings("unchecked")
    ArgumentCaptor<Map<String, String>> additionalProperties = ArgumentCaptor.forClass(Map.class);
    verify(credentialsManager).requestConnectionCredentials(any(), eq("CONN_A"), additionalProperties.capture());
    assertEquals(additionalProperties.getValue().get(AwsConnBuildFeatureParams.DISABLE_CACHE_PROPERTY), "true");
    assertEquals(additionalProperties.getValue().get(SESSION_DURATION_PARAM), "30");
    assertTrue(content.contains("aws_secret_access_key=SECRET\n"), content);
  }

  private void givenFeature(@NotNull String connectionId, @Nullable String profileName, @Nullable String sessionDuration) {
    Map<String, String> parameters = new HashMap<>();
    parameters.put(AwsCloudConnectorConstants.CHOSEN_AWS_CONN_ID_PARAM, connectionId);
    if (profileName != null) {
      parameters.put(AwsConnBuildFeatureParams.AWS_PROFILE_NAME_PARAM, profileName);
    }
    if (sessionDuration != null) {
      parameters.put(SESSION_DURATION_PARAM, sessionDuration);
    }
    myFeatures.add(new BuildFeatureDescriptorImpl("FEATURE_" + connectionId + "_" + myFeatures.size(),
                                                  AwsConnBuildFeatureParams.AWS_CONN_TO_ENV_VARS_BUILD_FEATURE_TYPE,
                                                  parameters, myExtensionHolder));
  }

  @NotNull
  private static ConnectionCredentialsException expectThrows(@NotNull Call call) {
    try {
      call.run();
    } catch (ConnectionCredentialsException e) {
      return e;
    }
    fail("Expected ConnectionCredentialsException");
    return null;
  }

  private interface Call {
    void run() throws ConnectionCredentialsException;
  }
}
