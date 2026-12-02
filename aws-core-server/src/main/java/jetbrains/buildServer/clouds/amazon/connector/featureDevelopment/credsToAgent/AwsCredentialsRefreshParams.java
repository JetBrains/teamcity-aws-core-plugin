package jetbrains.buildServer.clouds.amazon.connector.featureDevelopment.credsToAgent;

/**
 * Parameters of the per-step refresh of the AWS Credentials build feature (TW-98735).
 * The agent module has a copy of these values in {@code AwsCredentialsRefreshParams}: the agent and server modules
 * share no module of this plugin, and the values must stay equal.
 */
public final class AwsCredentialsRefreshParams {
  /**
   * Build configuration parameter. When {@code true}, the agent requests new AWS credentials from the server before
   * every build step after the first.
   */
  public static final String REFRESH_BEFORE_EACH_STEP_PARAM = "teamcity.aws.credentials.refreshBeforeEachStep";

  /**
   * Path of the refresh endpoint. The agent calls it under {@code /httpAuth} with the credentials of the running build.
   */
  public static final String REFRESH_CONTROLLER_PATH = "/awsCredentials/refreshBuildCredentials.html";

  private AwsCredentialsRefreshParams() {
  }
}
