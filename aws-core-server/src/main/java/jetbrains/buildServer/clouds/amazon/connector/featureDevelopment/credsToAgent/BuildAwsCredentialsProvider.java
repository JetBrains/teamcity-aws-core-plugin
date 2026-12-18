package jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import jetbrains.buildServer.clouds.amazon.connector.LinkedAwsConnectionProvider;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsConnBuildFeatureParams;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.ParamUtil;
import jetbrains.buildServer.log.Loggers;
import jetbrains.buildServer.messages.DefaultMessagesInfo;
import jetbrains.buildServer.messages.Status;
import jetbrains.buildServer.serverSide.SBuild;
import jetbrains.buildServer.serverSide.SBuildFeatureDescriptor;
import jetbrains.buildServer.serverSide.SBuildType;
import jetbrains.buildServer.serverSide.SProject;
import jetbrains.buildServer.serverSide.buildLog.MessageAttrs;
import jetbrains.buildServer.serverSide.connections.ConnectionDescriptor;
import jetbrains.buildServer.serverSide.connections.ProjectConnectionsManager;
import jetbrains.buildServer.serverSide.connections.credentials.ConnectionCredentials;
import jetbrains.buildServer.serverSide.connections.credentials.ConnectionCredentialsException;
import jetbrains.buildServer.serverSide.connections.credentials.ProjectConnectionCredentialsManager;
import jetbrains.buildServer.serverSide.impl.LogUtil;
import org.jetbrains.annotations.NotNull;

import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsCloudConnectorConstants.ALLOWED_IN_BUILDS_LABEL;
import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsConnBuildFeatureParams.AWS_PROFILE_ERROR;
import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsSessionCredentialsParams.SESSION_DURATION_PARAM;

/**
 * Chooses the connections of the AWS Credentials build features at build start and requests their credentials with one
 * request for build start and the per-step refresh, so a refresh gets a new session of the same connection with the same
 * session duration and profile name. It repeats the filter and the request of
 * {@link LinkedAwsConnectionProvider#getConnectionCredentialsFromBuild} because that method reads the build features,
 * while the refresh must use exactly the connections that build start injected.
 */
public class BuildAwsCredentialsProvider {
  public static final String NO_ACCESSIBLE_CONNECTIONS_MESSAGE =
    "Cannot access AWS connection(s) used in this build via AWS Credentials Build Feature. Check connection(s) settings and ensure they are shared with child subprojects and/or available for build steps.";

  @NotNull
  private final LinkedAwsConnectionProvider myLinkedAwsConnectionProvider;
  @NotNull
  private final ProjectConnectionsManager myProjectConnectionsManager;
  @NotNull
  private final ProjectConnectionCredentialsManager myProjectConnectionCredentialsManager;

  public BuildAwsCredentialsProvider(@NotNull final LinkedAwsConnectionProvider linkedAwsConnectionProvider,
                                     @NotNull final ProjectConnectionsManager projectConnectionsManager,
                                     @NotNull final ProjectConnectionCredentialsManager projectConnectionCredentialsManager) {
    myLinkedAwsConnectionProvider = linkedAwsConnectionProvider;
    myProjectConnectionsManager = projectConnectionsManager;
    myProjectConnectionCredentialsManager = projectConnectionCredentialsManager;
  }

  /**
   * @return the connections of the build's AWS Credentials build features that exist and are available for the build,
   * in feature order; a feature whose connection is not is skipped with a warning in the server log
   */
  @NotNull
  List<GrantedAwsConnection> findInjectableConnections(@NotNull final SBuild build) throws ConnectionCredentialsException {
    SProject project = projectOf(build);
    reportInfo(build, "Filter AWS connections. Include only those available for builds, and only if the project matches or the connection is allowed for use in subprojects.");

    List<GrantedAwsConnection> connections = new ArrayList<>();
    for (SBuildFeatureDescriptor feature : AwsConnToAgentBuildFeature.getAwsConnectionsToExpose(build)) {
      Map<String, String> parameters = feature.getParameters();
      try {
        ConnectionDescriptor connection = myLinkedAwsConnectionProvider.getLinkedConnectionFromParameters(project, parameters);
        if (ParamUtil.isAvailableForBuilds(connection, project)) {
          connections.add(new GrantedAwsConnection(parameters.get(AwsConnBuildFeatureParams.AWS_PROFILE_NAME_PARAM),
                                                   connection.getId(),
                                                   parameters.get(SESSION_DURATION_PARAM)));
        }
      } catch (ConnectionCredentialsException e) {
        Loggers.CLOUD.warn(String.format("Project %s, build %s, AWS Connection will not be injected: %s", project.getExternalId(), LogUtil.describe(build), e.getMessage()));
      }
    }
    return connections;
  }

  /**
   * @throws ConnectionCredentialsException when a connection no longer exists in the build's project, is no longer
   * available for builds, or fails to provide credentials
   */
  @NotNull
  List<ConnectionCredentials> requestCredentials(@NotNull final SBuild build, @NotNull final List<GrantedAwsConnection> connections) throws ConnectionCredentialsException {
    SProject project = projectOf(build);
    List<ConnectionCredentials> credentials = new ArrayList<>();
    for (GrantedAwsConnection connection : connections) {
      credentials.add(requestCredentials(project, connection));
    }
    return credentials;
  }

  /**
   * @return the Base64 encoded credentials file content of the connections, in the format of build start
   */
  @NotNull
  public String getEncodedCredentials(@NotNull final SBuild build, @NotNull final List<GrantedAwsConnection> connections) throws ConnectionCredentialsException {
    return AwsCredentialsProfileFormatter.encodeProfiles(requestCredentials(build, connections));
  }

  @NotNull
  private ConnectionCredentials requestCredentials(@NotNull final SProject project, @NotNull final GrantedAwsConnection granted) throws ConnectionCredentialsException {
    ConnectionDescriptor connection = findAvailableConnection(project, granted);

    // Without the cache the connection issues a new session, which is the point of the refresh (TW-100758).
    Map<String, String> additionalProperties = new HashMap<>();
    additionalProperties.put(AwsConnBuildFeatureParams.DISABLE_CACHE_PROPERTY, "true");
    if (granted.sessionDurationMinutes() != null) {
      additionalProperties.put(SESSION_DURATION_PARAM, granted.sessionDurationMinutes());
    }
    ConnectionCredentials credentials = myProjectConnectionCredentialsManager.requestConnectionCredentials(project, connection.getId(), additionalProperties);
    return granted.profileName() == null ? credentials : withProfileName(credentials, granted.profileName());
  }

  @NotNull
  private ConnectionDescriptor findAvailableConnection(@NotNull final SProject project, @NotNull final GrantedAwsConnection granted) throws ConnectionCredentialsException {
    String profileName = ParamUtil.getAwsProfileNameOrDefault(granted.profileName());
    ConnectionDescriptor connection = myProjectConnectionsManager.findConnectionById(project, granted.connectionId());
    if (connection == null) {
      throw new ConnectionCredentialsException(String.format("The AWS connection with ID <%s> of the AWS Profile %s no longer exists in the Project <%s>",
                                                             granted.connectionId(), profileName, project.getExternalId()));
    }
    if (!ParamUtil.isAvailableForBuilds(connection, project)) {
      throw new ConnectionCredentialsException(String.format("The AWS connection with ID <%s> of the AWS Profile %s cannot be used with the build context. Enable the '%s' option on the connection",
                                                             granted.connectionId(), profileName, ALLOWED_IN_BUILDS_LABEL));
    }
    return connection;
  }

  @NotNull
  private static SProject projectOf(@NotNull final SBuild build) throws ConnectionCredentialsException {
    SBuildType buildType = build.getBuildType();
    if (buildType == null) {
      throw new ConnectionCredentialsException("There is no BuildType for the Build with id: " + build.getBuildId());
    }
    return buildType.getProject();
  }

  /**
   * The credentials file names each section after the property, as at build start (TW-77603).
   */
  @NotNull
  private static ConnectionCredentials withProfileName(@NotNull final ConnectionCredentials credentials, @NotNull final String profileName) {
    Map<String, String> properties = new HashMap<>(credentials.getProperties());
    properties.put(AwsConnBuildFeatureParams.AWS_PROFILE_NAME_PARAM, profileName);
    return new ConnectionCredentials() {
      @NotNull
      @Override
      public Map<String, String> getProperties() {
        return properties;
      }

      @NotNull
      @Override
      public String getProviderType() {
        return credentials.getProviderType();
      }
    };
  }

  private static void reportInfo(@NotNull final SBuild build, @NotNull final String message) {
    build.getBuildLog().messageAsync(message, Status.NORMAL, MessageAttrs.fromMessage(DefaultMessagesInfo.createTextMessage(message)));
  }

  /**
   * @throws ConnectionCredentialsException when a profile name is invalid or two features use the same profile name
   */
  static void validateAwsCredentialsBuildFeatures(@NotNull final Collection<SBuildFeatureDescriptor> awsCredentialsBuildFeatures) throws ConnectionCredentialsException {
    List<String> injectedAwsProfileNames = new ArrayList<>();
    for (SBuildFeatureDescriptor awsCredentialsFeature : awsCredentialsBuildFeatures) {
      String awsProfileName = awsCredentialsFeature.getParameters().get(AwsConnBuildFeatureParams.AWS_PROFILE_NAME_PARAM);
      if (!ParamUtil.isValidAwsProfileName(awsProfileName)) {
        throw new ConnectionCredentialsException(AWS_PROFILE_ERROR);
      }
      injectedAwsProfileNames.add(awsProfileName);
    }
    throwExceptionIfDuplicatedProfileNames(injectedAwsProfileNames);
  }

  private static void throwExceptionIfDuplicatedProfileNames(@NotNull final List<String> awsProfileNames) throws ConnectionCredentialsException {
    Map<String, Long> profileNameCounts = awsProfileNames
      .stream()
      .collect(Collectors.groupingBy(
        profileName -> profileName != null ? profileName : "default",
        Collectors.counting()
      ));

    List<String> duplicates = profileNameCounts.entrySet()
      .stream()
      .filter(entry -> entry.getValue() > 1)
      .map(Map.Entry::getKey)
      .collect(Collectors.toList());

    if (!duplicates.isEmpty()) {
      String duplicateProfiles = String.join(", ", duplicates);
      throw new ConnectionCredentialsException("There are duplicated AWS Profile names: " + duplicateProfiles);
    }
  }
}
