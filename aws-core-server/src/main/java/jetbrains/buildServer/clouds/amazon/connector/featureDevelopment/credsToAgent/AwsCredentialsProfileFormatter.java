package jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.stream.Collectors;
import jetbrains.buildServer.clouds.amazon.connector.impl.AwsConnectionCredentials;
import jetbrains.buildServer.clouds.amazon.connector.utils.parameters.AwsConnBuildFeatureParams;
import jetbrains.buildServer.serverSide.connections.credentials.ConnectionCredentials;
import org.jetbrains.annotations.NotNull;
import org.jetbrains.annotations.Nullable;

import static jetbrains.buildServer.clouds.amazon.connector.utils.parameters.ParamUtil.getAwsProfileNameOrDefault;

/**
 * Formats AWS credentials as the shared credentials file content that the agent writes to {@code aws.credentials}.
 * The output matches what {@link AwsCredentialsInjector} puts into
 * {@link AwsConnBuildFeatureParams#AWS_INTERNAL_ENCODED_CREDENTIALS_CONTENT} at build start, so the agent decodes
 * both the same way. {@link AwsCredentialsInjector} formats the content only for a build start context, in private
 * methods, so this class repeats the format.
 */
public final class AwsCredentialsProfileFormatter {
  private AwsCredentialsProfileFormatter() {
  }

  /**
   * @param connectionsCredentials credentials of each AWS Credentials build feature, in feature order. The profile
   *                               name is read from the {@link AwsConnBuildFeatureParams#AWS_PROFILE_NAME_PARAM}
   *                               property, as at build start.
   * @return the Base64 encoded content of all profiles
   */
  @NotNull
  public static String encodeProfiles(@NotNull final List<ConnectionCredentials> connectionsCredentials) {
    StringBuilder content = new StringBuilder();
    for (ConnectionCredentials connectionCredentials : connectionsCredentials) {
      String awsProfileName = connectionCredentials.getProperties().get(AwsConnBuildFeatureParams.AWS_PROFILE_NAME_PARAM);
      content.append(formatProfile(new AwsConnectionCredentials(connectionCredentials), awsProfileName));
    }
    return Base64.getEncoder().encodeToString(content.toString().getBytes(StandardCharsets.UTF_8));
  }

  @NotNull
  static String formatProfile(@NotNull final AwsConnectionCredentials credentials, @Nullable final String awsProfileName) {
    String prefix = "[" + getAwsProfileNameOrDefault(awsProfileName) + "]" + "\n";
    return getParametersToWrite(credentials)
      .entrySet()
      .stream()
      .map(entry -> String.format("%s=%s", entry.getKey(), entry.getValue()))
      .collect(Collectors.joining("\n", prefix, "\n"));
  }

  @NotNull
  private static Map<String, String> getParametersToWrite(@NotNull final AwsConnectionCredentials credentials) {
    Map<String, String> parameters = new HashMap<>();
    parameters.put(AwsConnBuildFeatureParams.AWS_REGION_CONFIG_FILE_PARAM, credentials.getAwsRegion());
    parameters.put(AwsConnBuildFeatureParams.AWS_ACCESS_KEY_CONFIG_FILE_PARAM, credentials.getAccessKeyId());
    parameters.put(AwsConnBuildFeatureParams.AWS_SECRET_KEY_CONFIG_FILE_PARAM, credentials.getSecretAccessKey());
    if (credentials.getSessionToken() != null) {
      parameters.put(AwsConnBuildFeatureParams.AWS_SESSION_TOKEN_CONFIG_FILE_PARAM, credentials.getSessionToken());
    }
    return parameters;
  }
}
