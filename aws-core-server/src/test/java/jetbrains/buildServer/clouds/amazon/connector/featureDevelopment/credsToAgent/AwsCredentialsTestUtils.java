package jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import jetbrains.buildServer.ExtensionHolder;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCloudConnectorConstants;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsConnBuildFeatureParams;
import jetbrains.buildServer.serverSide.BuildPromotionEx;
import jetbrains.buildServer.serverSide.CustomDataStorage;
import jetbrains.buildServer.serverSide.RunningBuildEx;
import jetbrains.buildServer.serverSide.SBuildFeatureDescriptor;
import jetbrains.buildServer.serverSide.connections.ConnectionDescriptor;
import jetbrains.buildServer.serverSide.connections.ProjectConnectionsManager;
import jetbrains.buildServer.serverSide.connections.credentials.ConnectionCredentials;
import jetbrains.buildServer.serverSide.impl.BuildFeatureDescriptorImpl;
import jetbrains.buildServer.serverSide.oauth.aws.AwsConnectionProvider;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;
import org.mockito.ArgumentMatchers;
import org.mockito.Mockito;

import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsConnectionCredentialsConstants.*;
import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsSessionCredentialsParams.SESSION_DURATION_PARAM;
import static jetbrains.buildServer.testUtils.TestUtils.createConnectionDescriptor;
import static org.assertj.core.api.BDDAssertions.then;

/**
 * Fixtures of the tests of build start and the per-step refresh.
 */
final class AwsCredentialsTestUtils {
  static final String PROJECT_ID = "testProjectId";

  private AwsCredentialsTestUtils() {
  }

  @NotNull
  static ConnectionCredentials credentials(@NotNull String accessKey, @NotNull String secretKey, @Nullable String sessionToken,
                                           @NotNull String region, @Nullable String profileName) {
    Map<String, String> properties = new HashMap<>();
    properties.put(ACCESS_KEY_ID, accessKey);
    properties.put(SECRET_ACCESS_KEY, secretKey);
    if (sessionToken != null) {
      properties.put(SESSION_TOKEN, sessionToken);
    }
    properties.put(REGION, region);
    if (profileName != null) {
      properties.put(AwsConnBuildFeatureParams.AWS_PROFILE_NAME_PARAM, profileName);
    }
    return new ConnectionCredentials() {
      @NotNull
      @Override
      public Map<String, String> getProperties() {
        return properties;
      }

      @NotNull
      @Override
      public String getProviderType() {
        return AwsConnectionProvider.TYPE;
      }
    };
  }

  /**
   * @return the credentials file content of a Base64 encoded value, such as the build-start parameter or a refresh response
   */
  @NotNull
  static String decode(@Nullable String encoded) {
    then(encoded).isNotNull();
    return new String(Base64.getDecoder().decode(encoded), StandardCharsets.UTF_8);
  }

  /**
   * Lets the connections manager find a connection of the project {@link #PROJECT_ID} by its ID.
   */
  static void givenConnection(@NotNull ProjectConnectionsManager connectionsManager, @NotNull String connectionId, @NotNull Map<String, String> parameters) {
    ConnectionDescriptor connection = createConnectionDescriptor(PROJECT_ID, connectionId, parameters);
    Mockito.when(connectionsManager.findConnectionById(ArgumentMatchers.any(), ArgumentMatchers.eq(connectionId))).thenReturn(connection);
  }

  @NotNull
  static SBuildFeatureDescriptor awsCredentialsFeature(@NotNull String featureId, @NotNull String connectionId, @Nullable String profileName,
                                                       @Nullable String sessionDurationMinutes) {
    Map<String, String> parameters = new HashMap<>();
    parameters.put(AwsCloudConnectorConstants.CHOSEN_AWS_CONN_ID_PARAM, connectionId);
    if (profileName != null) {
      parameters.put(AwsConnBuildFeatureParams.AWS_PROFILE_NAME_PARAM, profileName);
    }
    if (sessionDurationMinutes != null) {
      parameters.put(SESSION_DURATION_PARAM, sessionDurationMinutes);
    }
    return new BuildFeatureDescriptorImpl(featureId, AwsConnBuildFeatureParams.AWS_CONN_TO_ENV_VARS_BUILD_FEATURE_TYPE, parameters, Mockito.mock(ExtensionHolder.class));
  }

  /**
   * Backs the build's temporary custom data storage with a map, as the server keeps it while the build runs:
   * {@code putValues} replaces every value, {@code updateValues} changes only the given ones.
   */
  @NotNull
  static Map<String, String> givenTemporaryCustomDataStorage(@NotNull RunningBuildEx build) {
    Map<String, String> values = new HashMap<>();
    CustomDataStorage storage = Mockito.mock(CustomDataStorage.class);
    Mockito.doAnswer(invocation -> values.put(invocation.getArgument(0), invocation.getArgument(1)))
           .when(storage).putValue(ArgumentMatchers.anyString(), ArgumentMatchers.any());
    Mockito.doAnswer(invocation -> {
      values.clear();
      values.putAll(invocation.getArgument(0));
      return null;
    }).when(storage).putValues(ArgumentMatchers.any());
    Mockito.doAnswer(invocation -> {
      values.keySet().removeAll(invocation.<Set<String>>getArgument(1));
      values.putAll(invocation.getArgument(0));
      return null;
    }).when(storage).updateValues(ArgumentMatchers.any(), ArgumentMatchers.any());
    Mockito.when(storage.getValue(ArgumentMatchers.anyString())).thenAnswer(invocation -> values.get(invocation.<String>getArgument(0)));
    Mockito.when(storage.getValues()).thenAnswer(invocation -> new HashMap<>(values));
    Mockito.when(build.getTemporaryCustomDataStorage()).thenReturn(storage);
    return values;
  }

  /**
   * Gives the build a promotion with these configured parameters. The promotion keeps the server's lookup of internal
   * parameters: {@link BuildPromotionEx#getBooleanInternalParameter} runs as it does on the server.
   */
  static void givenConfiguredParameters(@NotNull RunningBuildEx build, @NotNull Map<String, String> configuredParameters) {
    BuildPromotionEx promotion = Mockito.mock(BuildPromotionEx.class, Mockito.CALLS_REAL_METHODS);
    Mockito.doAnswer(invocation -> configuredParameters.get(invocation.<String>getArgument(0)))
           .when(promotion).getParameterValue(ArgumentMatchers.anyString());
    Mockito.doReturn(promotion).when(build).getBuildPromotion();
  }
}
