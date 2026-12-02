package jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import jetbrains.buildServer.clouds.amazon.connector.LinkedAwsConnectionProvider;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsConnBuildFeatureParams;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.ParamUtil;
import jetbrains.buildServer.serverSide.SBuild;
import jetbrains.buildServer.serverSide.SBuildFeatureDescriptor;
import jetbrains.buildServer.serverSide.connections.credentials.ConnectionCredentials;
import jetbrains.buildServer.serverSide.connections.credentials.ConnectionCredentialsException;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsConnBuildFeatureParams.AWS_PROFILE_ERROR;

/**
 * Requests new credentials for the AWS Credentials build features of a running build, for the per-step refresh.
 * It applies the checks of {@link InjectAwsCredentialsToTheBuildContext}. The credentials come from
 * {@link LinkedAwsConnectionProvider#getConnectionCredentialsFromBuild}, which asks every connection for a new
 * session instead of the cached one.
 */
public class BuildAwsCredentialsProvider {
  public static final String NO_ACCESSIBLE_CONNECTIONS_MESSAGE =
    "Cannot access AWS connection(s) used in this build via AWS Credentials Build Feature. Check connection(s) settings and ensure they are shared with child subprojects and/or available for build steps.";

  @NotNull
  private final LinkedAwsConnectionProvider myLinkedAwsConnectionProvider;

  public BuildAwsCredentialsProvider(@NotNull final LinkedAwsConnectionProvider linkedAwsConnectionProvider) {
    myLinkedAwsConnectionProvider = linkedAwsConnectionProvider;
  }

  /**
   * @return the Base64 encoded credentials file content, or {@code null} when the build has no AWS Credentials build
   * feature
   * @throws ConnectionCredentialsException when a profile name is invalid or repeated, no connection is accessible,
   * or a connection fails to provide credentials
   */
  @Nullable
  public String getEncodedCredentials(@NotNull final SBuild build) throws ConnectionCredentialsException {
    Collection<SBuildFeatureDescriptor> awsCredentialsBuildFeatures = AwsConnToAgentBuildFeature.getAwsConnectionsToExpose(build);
    if (awsCredentialsBuildFeatures.isEmpty()) {
      return null;
    }

    validateAwsCredentialsBuildFeatures(awsCredentialsBuildFeatures);

    List<ConnectionCredentials> connectionsCredentials = myLinkedAwsConnectionProvider.getConnectionCredentialsFromBuild(build);
    if (connectionsCredentials.isEmpty()) {
      throw new ConnectionCredentialsException(NO_ACCESSIBLE_CONNECTIONS_MESSAGE);
    }

    return AwsCredentialsProfileFormatter.encodeProfiles(connectionsCredentials);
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
